package com.hightouch.analytics.kotlin.push.internal.mobile.installation

import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.Stamp
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationResolver.Action
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationResolver.assess
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationResolver.resolve
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Barrier
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Kind
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileRecord
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Phase
import com.hightouch.analytics.kotlin.push.internal.mobile.state.ReadResult
import java.util.UUID
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InstallationResolverTest {
    private val env = MobileEnvironment(UUID.randomUUID().toString(), "https://api.hightouch.com/v1/mobile")
    private val id = UUID.randomUUID().toString()
    private val credential = InstallationCredential.mint(id, "g", 0)
    private val found = CredentialResult.Found(credential)
    private val old = CredentialResult.Found(InstallationCredential.mint(UUID.randomUUID().toString(), "old", 0))
    private val wrongGeneration = CredentialResult.Found(InstallationCredential.mint(id, "other", 0))
    private val missing = CredentialResult.NotFound
    private val lost = CredentialResult.Lost(LostReason.KEY_ABSENT)
    private val blocked = CredentialResult.Inaccessible(InaccessibleReason.KEY_LOOKUP_NEGATIVE)
    private val minting = MobileRecord(env, deviceId = id, generation = "g")
    private val day = 86_400_000L

    private fun record(phase: Phase) = ReadResult.Ok(minting.copy(phase = phase))

    @Test
    fun missingOrCorruptRecordCannotSilentlyAdoptAnExistingCredential() {
        assertEquals(Action.MINT, resolve(ReadResult.Missing, missing))
        assertEquals(Action.CONFIRM_WIPE, resolve(ReadResult.Missing, missing, pendingWipe = true))
        assertEquals(Action.INVALIDATE, resolve(ReadResult.Corrupt, missing))
        for (record in listOf(ReadResult.Missing, ReadResult.Corrupt)) {
            assertEquals(Action.RECOVER, resolve(record, found))
            assertEquals(Action.INVALIDATE, resolve(record, lost))
            assertEquals(Action.FAIL_WIPE, resolve(record, lost, pendingWipe = true))
            assertEquals(Action.UNAVAILABLE, resolve(record, blocked))
        }
    }

    @Test
    fun inaccessibleCredentialsOrUnreadableRecordsNeverStartWork() {
        for (result in listOf(found, missing, lost, blocked)) {
            assertEquals(Action.UNAVAILABLE, resolve(ReadResult.FutureVersion, result))
            assertEquals(Action.UNAVAILABLE, resolve(ReadResult.Inaccessible, result))
        }
        for (phase in Phase.entries) {
            for (reason in InaccessibleReason.entries) {
                assertEquals(Action.UNAVAILABLE, resolve(record(phase), CredentialResult.Inaccessible(reason), true))
            }
        }
    }

    @Test
    fun everyMintBoundaryCanResume() {
        val store = FakeInstallationStore()
        val journal = ReadResult.Ok(minting)
        assertEquals(Action.CONTINUE_MINT, resolve(journal, store.read()))
        assertEquals(Action.DELETE_AND_CONTINUE_MINT, resolve(journal, old))
        assertEquals(Action.DELETE_AND_CONTINUE_MINT, resolve(journal, lost))
        assertEquals(Action.RECOVER, resolve(journal, wrongGeneration))
        assertEquals(Action.CONFIRM_WIPE, resolve(journal, missing, pendingWipe = true))
        for (failure in FakeInstallationStore.Step.entries - FakeInstallationStore.Step.DELETE_BLOB) {
            store.fail = failure
            assertFalse(store.write(credential))
            store.fail = null
            assertEquals(Action.CONTINUE_MINT, resolve(journal, store.read()))
        }
        assertTrue(store.write(credential))
        assertEquals(Action.FINISH_MINT, resolve(journal, store.read()))
        assertEquals(Action.USE, resolve(record(Phase.UNCONFIRMED), store.read()))
        assertTrue(store.calls.all { it.second == Thread.currentThread() })
    }

    @Test
    fun crashesBetweenKeyAndBlobOperationsLeaveOnlyAnOrphan() {
        class Crash : Error()
        val store = FakeInstallationStore()
        for (step in listOf(FakeInstallationStore.Step.GENERATE_KEY, FakeInstallationStore.Step.DELETE_BLOB)) {
            if (step == FakeInstallationStore.Step.DELETE_BLOB) assertTrue(store.write(credential))
            store.after = { if (it == step) throw Crash() }
            org.junit.jupiter.api.Assertions.assertThrows(Crash::class.java) {
                if (step == FakeInstallationStore.Step.GENERATE_KEY) store.write(credential) else store.delete()
            }
            store.after = {}
            assertTrue(store.hasKey)
            assertEquals(missing, store.read())
            assertFalse(store.hasKey)
        }
    }

    @Test
    fun liveAndRetiredMatrix() {
        for (phase in listOf(Phase.CONFIRMED, Phase.UNCONFIRMED)) {
            assertEquals(Action.USE, resolve(record(phase), found))
            assertEquals(Action.RECOVER, resolve(record(phase), old))
            assertEquals(Action.RECOVER, resolve(record(phase), wrongGeneration))
        }
        for (phase in listOf(Phase.REVOKED, Phase.INVALIDATED)) {
            for (result in listOf(found, old, missing, lost)) {
                assertEquals(Action.RETIRED, resolve(record(phase), result))
            }
        }
        for (result in listOf(missing, lost)) {
            assertEquals(Action.INVALIDATE, resolve(record(Phase.CONFIRMED), result))
            assertEquals(Action.REMINT, resolve(record(Phase.UNCONFIRMED), result))
            for (kind in listOf(Kind.HOST, Kind.RECOVERY, Kind.DECOMMISSION)) {
                val pending = minting.copy(barrier = Barrier(2, kind), phase = Phase.CONFIRMED)
                assertEquals(Action.FAIL_WIPE, resolve(ReadResult.Ok(pending), result))
                val unconfirmed = ReadResult.Ok(pending.copy(phase = Phase.UNCONFIRMED))
                assertEquals(Action.CONFIRM_WIPE, resolve(unconfirmed, result))
                assertEquals(Action.FAIL_WIPE, resolve(unconfirmed, result, registrationAttempted = true))
            }
        }
    }

    @Test
    fun onlyPersistentKeystoreFailuresEscalateOncePerLaunchAfterADay() {
        val start = Stamp(10, 10, 1)
        val first = assess(null, blocked, "a", start).health!!
        assertEquals(1, first.failedLaunches)
        assertEquals(first, Json.decodeFromString(CredentialHealth.serializer(), Json.encodeToString(CredentialHealth.serializer(), first)))
        val later = Stamp(day + 10, day + 10, 1)
        assertEquals(first, assess(first, blocked, "a", later).health)
        val error = CredentialResult.Inaccessible(InaccessibleReason.KEYSTORE_ERROR)
        val second = assess(first, error, "b", later)
        assertEquals(error, second.credential)
        assertEquals(2, second.health!!.failedLaunches)
        val third = assess(second.health, blocked, "c", later.copy(elapsed = day + 9))
        assertEquals(blocked, third.credential)
        assertEquals(3, third.health!!.failedLaunches)
        for (reason in InaccessibleReason.entries - setOf(InaccessibleReason.KEYSTORE_ERROR, InaccessibleReason.KEY_LOOKUP_NEGATIVE)) {
            val other = CredentialResult.Inaccessible(reason)
            val outcome = assess(third.health, other, "d", later)
            assertEquals(third.health, outcome.health)
            assertEquals(other, outcome.credential)
        }
        val escalated = assess(third.health, blocked, "c", later)
        assertEquals(CredentialResult.Lost(LostReason.KEYSTORE_UNUSABLE), escalated.credential)
        assertNull(assess(escalated.health, found, "d", later).health)
    }

    @Test
    fun rollbackAndUnknownAgeCanOnlyDelayLoss() {
        val previous = CredentialHealth(Stamp(500, 500, 1), 3, "a")
        val now = Stamp(400, day + 500, 1)
        val outcome = assess(previous, blocked, "a", now)
        assertEquals(now, outcome.health!!.firstFailureAt)
        assertEquals(blocked, outcome.credential)
        assertEquals(blocked, assess(previous, blocked, "b", Stamp(day + 500, 1, 1)).credential)
        assertEquals(lost.copy(reason = LostReason.KEYSTORE_UNUSABLE),
            assess(previous, blocked, "b", Stamp(day + 500, 1, null)).credential)
    }
}
