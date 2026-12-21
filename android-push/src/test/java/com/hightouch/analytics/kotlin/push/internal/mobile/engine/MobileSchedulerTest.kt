package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileHash
import com.hightouch.analytics.kotlin.push.internal.mobile.Stamp
import com.hightouch.analytics.kotlin.push.internal.mobile.Wait
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.CredentialHealth
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Ack
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Attempt
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Barrier
import com.hightouch.analytics.kotlin.push.internal.mobile.state.IntentKey
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Kind
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileRecord
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Phase
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Session
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Snapshot
import com.hightouch.analytics.kotlin.push.internal.mobile.state.TokenObservation
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MobileSchedulerTest {
    private val now = Stamp(10_000, 10_000, 1)
    private val metadata = buildJsonObject { put("os", "Android") }
    private val metadataHash = MobileHash.sha256(metadata.toString())
    private val provider = TokenObservation("current", true, 1, "launch", 1, 0)
    private val session = Session("session", "user", 2)
    private val ack = Ack(provider.hash, "rent", metadataHash, 1, now)
    private val snapshot = Snapshot("device", "guest", 2, 1, 3, "active", false, false)
    private val guest = MobileRecord(
        MobileEnvironment("app", "https://hightouch.com/v1/mobile"),
        deviceId = "device", phase = Phase.CONFIRMED, snapshot = snapshot, observed = provider, ack = ack,
    )
    private val pending = guest.copy(
        session = session, pendingSession = session.id,
        snapshot = snapshot.copy(linkState = "link_pending", intentRequestId = "intent"),
    )
    private val linked = guest.copy(
        session = session, linkedSession = session.id,
        snapshot = snapshot.copy(linkState = "linked", linkRequestId = "link"),
    )
    private val unconfirmed = guest.copy(phase = Phase.UNCONFIRMED, ack = null, snapshot = null)
    private val logout = Barrier(1, Kind.LOGOUT)
    private val wipe = Barrier(1, Kind.HOST)

    private fun next(
        r: MobileRecord,
        enabled: Boolean = true,
        collection: Boolean = true,
        safetyOnly: Boolean = false,
        ordinaryParked: Boolean = false,
        at: Stamp = now,
    ) = MobileScheduler.next(r, at, enabled, collection, "launch", metadata, 1_000, safetyOnly, ordinaryParked)

    private fun attempt(op: Operation) =
        Attempt(op, "key", null, 2, 3, null, null, "", "input", now)

    private fun MobileRecord.block(op: Operation) =
        copy(blocked = mapOf(AttemptResolver.fingerprint(this, op, metadata) to "invalid_request"))

    @Test
    fun safetyPreemptsOrdinaryGatesBlocksAndFloorsButNotTheKillSwitch() {
        for (kind in Kind.entries) {
            val record = linked.copy(
                barrier = Barrier(1, kind), authBlock = "jwt_missing", configurationBlock = Wait(now, 20),
                floors = mapOf(Pool.REGISTRATION to Wait(now, 30), Pool.STANDARD to Wait(now, 40)),
                attempts = mapOf(Operation.TOKEN to attempt(Operation.TOKEN)),
            )
            val delete = if (kind == Kind.LOGOUT) Operation.UNLINK else Operation.WIPE
            assertEquals(Action.Send(delete), next(record, collection = false, safetyOnly = true, ordinaryParked = true))
            assertEquals(Action.Idle, next(record, enabled = false))
            assertEquals(Action.Idle, next(record.copy(credentialHealth = CredentialHealth(now, 1, "launch"))))
            assertEquals(Action.Sleep(50), next(record.copy(floors = record.floors + (Pool.SAFETY to Wait(now, 50)))))
        }
    }

    @Test
    fun neverRegisteredAndRetiredFinishLocallyButAnUncertainRegistrationMustBeWiped() {
        for (phase in Phase.entries - Phase.CONFIRMED) {
            val local = unconfirmed.copy(phase = phase, floors = mapOf(Pool.SAFETY to Wait(now, 500)))
            assertEquals(Action.FinishLogout, next(local.copy(barrier = logout)))
            assertEquals(Action.FinishWipe, next(local.copy(barrier = wipe)))
        }
        val uncertain = unconfirmed.copy(attempts = mapOf(Operation.REGISTER to attempt(Operation.REGISTER)))
        assertEquals(Action.Send(Operation.WIPE), next(uncertain.copy(barrier = wipe), collection = false))
        assertEquals(Action.FinishLogout, next(uncertain.copy(barrier = logout)))
        assertEquals(Action.Send(Operation.WIPE), next(linked.copy(
            barrier = wipe, attempts = mapOf(Operation.WIPE to attempt(Operation.WIPE)),
        )))
    }

    @Test
    fun safetyProbeHasOneFastPathAndNeverBypassesStaleLinkOrRecovery() {
        for (op in listOf(Operation.LINK_INTENT, Operation.LINK, Operation.UNLINK)) {
            val evidence = attempt(op)
            val r = guest.copy(barrier = logout, attempts = mapOf(op to evidence))
            assertEquals(Action.Probe(evidence), next(r))
            val limited = r.copy(floors = mapOf(Pool.STANDARD to Wait(now, 100)))
            assertEquals(Action.Send(Operation.UNLINK, fastPath = true), next(limited))
            assertEquals(Action.Sleep(100), next(limited.copy(barrier = logout.copy(fastPathUsed = true))))
        }
        for (b in listOf(wipe, logout)) {
            val probing = linked.copy(barrier = b.copy(mustProbe = true))
            assertEquals(Action.Probe(null), next(probing))
            val limited = probing.copy(floors = mapOf(Pool.STANDARD to Wait(now, 100)))
            val op = if (b == wipe) Operation.WIPE else Operation.UNLINK
            assertEquals(Action.Send(op, true), next(limited))
            assertEquals(Action.Sleep(100), next(limited.copy(barrier = b.copy(mustProbe = true, refusedSeq = 3))))
            assertEquals(Action.Sleep(100), next(limited.copy(barrier = Barrier(1, Kind.RECOVERY, mustProbe = true))))
        }
    }

    @Test
    fun guestOnlyNeedsLiveCancelsAndAParkedLogoutCanBeSuperseded() {
        val r = guest.copy(barrier = logout)
        assertEquals(Action.FinishLogout, next(r))
        assertEquals(Action.FinishLogout, next(r.copy(outstanding = mapOf("dead" to IntentKey(1, now)))))
        assertEquals(Action.Send(Operation.UNLINK), next(r.copy(outstanding = mapOf("live" to IntentKey(2, now)))))
        val newer = r.copy(session = session, barrier = logout.copy(parked = true))
        assertEquals(Action.Send(Operation.LINK_INTENT), next(newer))
        assertEquals(Action.Idle, next(newer, safetyOnly = true))
    }

    @Test
    fun ordinaryWorkHonorsEveryGateAndExpiresConfigurationBlocks() {
        for (r in listOf(unconfirmed, pending, guest.copy(ack = null), guest.copy(session = session))) {
            assertEquals(Action.Idle, next(r, enabled = false))
            assertEquals(Action.Idle, next(r, collection = false))
            assertEquals(Action.Idle, next(r, safetyOnly = true))
            assertEquals(Action.Idle, next(r, ordinaryParked = true))
        }
        val blocked = pending.copy(configurationBlock = Wait(now, 60_000), observed = null)
        assertEquals(Action.Sleep(60_000), next(blocked))
        assertEquals(Action.Send(Operation.LINK), next(blocked, at = now.copy(elapsed = 70_000)))
        assertEquals(Action.Probe(null), next(pending.copy(stateReadOwed = true)))
        assertEquals(Action.Idle, next(pending.copy(stateReadOwed = true), collection = false))
        assertEquals(Action.Idle, next(guest.copy(stateReadOwed = true), collection = false))
        val consent = guest.copy(stateReadOwed = true, unsubscribeProbeOwed = true)
        assertEquals(Action.Probe(null), next(consent, collection = false))
        assertEquals(Action.Idle, next(consent, enabled = false))
        assertEquals(Action.Idle, next(consent, safetyOnly = true))
        assertEquals(Action.Sleep(100), next(consent.copy(floors = mapOf(Pool.STANDARD to Wait(now, 100))), collection = false))
    }

    @Test
    fun registrationAndReenrollmentRequireFreshProviderEvidenceAndRespectTheRollingBudget() {
        val retired = unconfirmed.copy(phase = Phase.INVALIDATED, retiredHash = provider.hash)
        for (r in listOf(unconfirmed, retired, retired.copy(phase = Phase.REVOKED))) {
            assertEquals(Action.Idle, next(r.copy(observed = null)))
            assertEquals(Action.Idle, next(r.copy(observed = provider.copy(provider = false))))
            assertEquals(Action.Idle, next(r.copy(observed = provider.copy(launchId = "old"))))
            assertEquals(Action.Idle, next(r.copy(retirementEpoch = 1)))
            assertEquals(Action.Idle, next(r, collection = false))
        }
        assertEquals(Action.Send(Operation.REGISTER), next(unconfirmed))
        assertEquals(Action.Idle, next(unconfirmed.block(Operation.REGISTER)))
        assertEquals(Action.Sleep(100), next(unconfirmed.copy(floors = mapOf(Pool.REGISTRATION to Wait(now, 100)))))
        assertEquals(Action.Reenroll, next(retired))
        val capped = retired.copy(reenrollments = listOf(now, now))
        assertEquals(Action.Idle, next(capped))
        assertEquals(Action.Reenroll, next(capped.copy(observed = provider.copy(explicit = true))))
        assertEquals(Action.Reenroll, next(capped.copy(observed = provider.copy(token = "different"))))
        assertEquals(Action.Reenroll, next(capped.copy(phase = Phase.REVOKED)))
    }

    @Test
    fun evidenceBlocksOnlyDependentWritesAndTheEarliestRelevantPoolWakes() {
        for (op in listOf(Operation.REGISTER, Operation.LINK_INTENT, Operation.LINK, Operation.TOKEN)) {
            val evidence = attempt(op)
            val r = guest.copy(session = session, attempts = mapOf(op to evidence))
            assertEquals(Action.Probe(evidence), next(r))
            val limited = r.copy(floors = mapOf(Pool.STANDARD to Wait(now, 100)))
            val expected = if (op == Operation.TOKEN) Action.Send(Operation.LINK_INTENT) else Action.Sleep(100)
            assertEquals(expected, next(limited))
            val both = limited.copy(floors = limited.floors + (Pool.SAFETY to Wait(now, 50)))
            assertEquals(Action.Sleep(if (op == Operation.TOKEN) 50 else 100), next(both))
        }
        val confirmed = attempt(Operation.TOKEN).copy(uncertain = false)
        assertEquals(Action.Send(Operation.LINK), next(pending.copy(attempts = mapOf(Operation.TOKEN to confirmed))))
    }

    @Test
    fun noAddressRotationOntoAFormerProfileEvenWithParkedLogoutOrBlockedDetach() {
        val rotation = provider.copy(token = "rotation")
        for (r in listOf(linked, pending)) {
            val old = r.copy(observed = rotation, session = null, barrier = logout.copy(parked = true))
            assertEquals(Action.Idle, next(old))
            val switched = old.copy(session = Session("new", "other", 3))
            assertEquals(Action.Send(Operation.LINK_INTENT), next(switched))
            assertEquals(Action.Idle, next(switched.block(Operation.LINK_INTENT)))
            val limited = switched.copy(floors = mapOf(Pool.SAFETY to Wait(now, 2_000)))
            assertEquals(Action.Sleep(2_000), next(limited))
            assertEquals(Action.Send(Operation.TOKEN), next(limited.copy(observed = provider), at = now.copy(elapsed = 11_000)))
            assertEquals(Action.Send(Operation.TOKEN), next(r.copy(observed = rotation)))
        }
    }

    @Test
    fun cachedHeartbeatsRequireTheAcknowledgedAddressAndAnActiveProvider() {
        val cache = provider.copy(provider = false)
        val r = guest.copy(observed = cache)
        assertEquals(Action.Idle, next(r))
        assertEquals(Action.Send(Operation.TOKEN), next(r, at = now.copy(elapsed = 11_000)))
        assertEquals(Action.Send(Operation.TOKEN), next(r, at = Stamp(1, 1, 2)))
        assertEquals(Action.Idle, next(r.copy(ack = null)))
        assertEquals(Action.Idle, next(r.copy(ack = ack.copy(tokenVersion = 2))))
        assertEquals(Action.Idle, next(r.copy(observed = cache.copy(token = "cached"))))
        assertEquals(Action.Idle, next(r.copy(observed = provider.copy(token = "old", launchId = "last"))))
        for (status in listOf("unregistered", "invalid")) {
            val rejected = r.copy(snapshot = snapshot.copy(providerStatus = status))
            assertEquals(Action.Idle, next(rejected, at = now.copy(elapsed = 11_000)))
            assertEquals(Action.Send(Operation.TOKEN), next(rejected.copy(observed = provider.copy(token = "new"))))
        }
    }

    @Test
    fun metadataSuppressionAndBlockedFingerprintsDoNotStarveTheLink() {
        val changed = pending.copy(ack = ack.copy(metadataHash = "previous"))
        assertEquals(Action.Send(Operation.TOKEN), next(changed))
        assertEquals(Action.Send(Operation.TOKEN), next(changed.copy(authBlock = "jwt_missing")))
        assertEquals(Action.Send(Operation.LINK), next(changed.copy(suppressedMetadataHash = metadataHash)))
        assertEquals(Action.Send(Operation.LINK), next(changed.block(Operation.TOKEN)))
        assertEquals(Action.Idle, next(pending.block(Operation.LINK)))
        assertEquals(Action.Idle, next(pending.copy(authBlock = "jwt_missing")))
        assertEquals(Action.Idle, next(linked))
    }
}
