package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileHash
import com.hightouch.analytics.kotlin.push.internal.mobile.Stamp
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileBodies
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation.LINK
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation.LINK_INTENT
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation.REGISTER
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation.TOKEN
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation.UNLINK
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation.WIPE
import com.hightouch.analytics.kotlin.push.internal.mobile.api.flag
import com.hightouch.analytics.kotlin.push.internal.mobile.api.text
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationCredential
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AttemptResolverTest {
    private val now = Stamp(1_000L, 500L, 1)
    private val day = 86_400_000L
    private val id = "7d93acd8-533c-4d08-aec5-941582b971ab"
    private val key1 = "ef025954-555f-4eda-a969-9d599c659d97"
    private val key2 = "9320dc19-4ee3-4047-83a0-8711c9a1daef"
    private val credential = InstallationCredential(id, ByteArray(32), "generation", 1L)
    private val user = Session(key1, " U ", 1)
    private val token = TokenObservation("token:1234", true, 1, "launch", 1, 0)
    private val metadata = buildJsonObject {
        put("locale", "en")
        put("os", "Android")
    }
    private val initial = MobileRecord(
        environment = MobileEnvironment(key2, "https://api.us-east-1.hightouch.com/v1/mobile"),
        deviceId = id, generation = credential.generation, phase = Phase.UNCONFIRMED, observed = token,
    )
    private val guest = Snapshot(id, "guest", 0, 1, 1, "active", false, false)
    private val registered = initial.copy(
        phase = Phase.CONFIRMED, snapshot = guest,
        ack = Ack(token.hash, "1234", MobileHash.sha256(metadata.toString()), 1, now),
    )
    private val pending = guest.copy(linkState = "link_pending", linkVersion = 1, stateSeq = 2, intentRequestId = key1)
    private val linking = registered.copy(session = user, snapshot = pending, pendingSession = user.id)
    private val cancels = registered.copy(outstanding = mapOf(key1 to IntentKey(0, now), key2 to IntentKey(0, now)))

    private fun after(ms: Long) = now.copy(wall = now.wall + ms, elapsed = now.elapsed + ms)
    private fun MobileRecord.build(op: Operation, at: Stamp = now) = AttemptResolver.build(this, op, metadata, at)
    private fun MobileRecord.journal(attempt: Attempt) = copy(attempts = attempts + (attempt.operation to attempt))

    private fun Snapshot.data(receipt: String? = null, outcome: String? = "applied") = buildJsonObject {
        put("deviceId", deviceId)
        put("linkState", linkState)
        put("linkVersion", linkVersion)
        put("tokenVersion", tokenVersion)
        put("stateSeq", stateSeq)
        put("providerStatus", providerStatus)
        guestPaused?.let { put("guestPaused", it) }
        put("linkVerified", linkVerified)
        intentRequestId?.let { put("intentRequestId", it) }
        linkRequestId?.let { put("linkRequestId", it) }
        if (receipt != null) {
            put("requestId", receipt)
            if (outcome != null) put("outcome", outcome)
        }
    }

    private fun MobileRecord.resolve(attempt: Attempt, data: JsonObject, at: Stamp = after(1)): MobileRecord {
        val applied = AttemptResolver.applySnapshot(journal(attempt), data)
        return AttemptResolver.completeAttempt(applied, attempt, data, at)
    }

    private fun assertReplay(attempt: Attempt, record: MobileRecord) {
        assertEquals(attempt.copy(uncertain = false, replay = true), record.attempts[attempt.operation])
        val sent = record.build(attempt.operation, after(2))
        assertEquals(attempt.copy(sent = after(2), replay = true), sent)
    }

    @Test
    fun registerStartsIntentOnlyForDesiredSessionAndAcknowledgesFrozenInputs() {
        val post = initial.build(REGISTER)
        assertNull(MobileBodies.parse(REGISTER, post.body!!).flag("startLinkIntent"))
        val signedIn = initial.copy(session = user).build(REGISTER)
        assertTrue(MobileBodies.parse(REGISTER, signedIn.body!!).flag("startLinkIntent") == true)
        assertNotEquals(post.fingerprint, signedIn.fingerprint)
        val changed = initial.copy(observed = token.copy(token = "new-token"))
        val result = changed.resolve(post, guest.data(post.key))
        assertEquals(Phase.CONFIRMED, result.phase)
        assertEquals(registered.ack?.copy(at = after(1)), result.ack)
        assertTrue(result.attempts.isEmpty())
    }

    @Test
    fun registrationIntentBelongsOnlyToTheRequestAndSessionThatCreatedIt() {
        val signingIn = initial.copy(session = user)
        val post = signingIn.build(REGISTER)
        val snapshot = pending.copy(intentRequestId = post.key, guestPaused = null)
        val receipt = snapshot.data(post.key)
        val linked = signingIn.resolve(post, receipt)
        assertEquals(user.id, linked.pendingSession)
        assertEquals(post.key, MobileBodies.parse(LINK, linked.build(LINK).body!!).text("intentRequestId"))
        assertNull(signingIn.copy(session = user.copy(id = key2)).resolve(post, receipt).pendingSession)
        assertNull(initial.resolve(post, receipt).pendingSession)
        assertNull(signingIn.resolve(post, snapshot.copy(intentRequestId = key2).data(post.key)).pendingSession)
    }

    @Test
    fun addressReceiptSurvivesSessionChangeButNotWipe() {
        val rotation = registered.copy(observed = token.copy(token = "token:5678"))
        for ((base, op) in listOf(initial to REGISTER, rotation to TOKEN)) {
            val attempt = AttemptResolver.build(base, op, metadata, now, omitMetadata = true)
            val changed = base.copy(session = user)
            val data = guest.copy(tokenVersion = attempt.resulting, stateSeq = 2).data(attempt.key)
            val confirmed = changed.resolve(attempt, data)
            assertEquals(base.observed?.hash, confirmed.ack?.hash)
            assertEquals(attempt.resulting, confirmed.ack?.tokenVersion)
            assertEquals(attempt.metadataHash, confirmed.suppressedMetadataHash)
            assertTrue(confirmed.attempts.isEmpty())
            assertNull(confirmed.linkedSession)

            val wiping = changed.copy(barrier = Barrier(2, Kind.HOST)).resolve(attempt, data)
            assertNull(wiping.ack)
            assertNull(wiping.suppressedMetadataHash)
            assertTrue(changed.resolve(attempt, guest.data()).attempts.isEmpty())
        }
    }

    @Test
    fun registrationProbe200WithoutReceiptConfirmedButTokenResent() {
        val post = initial.build(REGISTER)
        for (data in listOf(guest.data(), guest.data(key1), guest.data(post.key, null),
            guest.copy(tokenVersion = 2, stateSeq = 2).data(post.key))) {
            val adopted = initial.resolve(post, data)
            assertEquals(Phase.CONFIRMED, adopted.phase)
            assertNull(adopted.ack)
            assertTrue(adopted.attempts.isEmpty())
            val put = adopted.build(TOKEN)
            val snapshot = requireNotNull(adopted.snapshot)
            assertEquals(snapshot.tokenVersion, put.expected)
            val proof = snapshot.copy(stateSeq = snapshot.stateSeq + 1).data(put.key)
            assertEquals(token.hash, adopted.resolve(put, proof).ack?.hash)
        }
    }

    @Test
    fun tokenReceiptWithHigherVersionNotAcknowledgedReasserted() {
        val rotated = registered.copy(observed = token.copy(token = "new-token"))
        val put = rotated.build(TOKEN)
        assertEquals(2L, put.resulting)
        val applied = guest.copy(tokenVersion = 2, stateSeq = 2)
        assertEquals(rotated.observed?.hash, rotated.resolve(put, applied.data(put.key)).ack?.hash)
        for (data in listOf(applied.data(), applied.copy(tokenVersion = 3, stateSeq = 3).data(put.key))) {
            val superseded = rotated.resolve(put, data)
            assertNull(superseded.ack)
            assertTrue(superseded.attempts.isEmpty())
            assertNotEquals(put.key, superseded.build(TOKEN).key)
        }
        // The receipt's own snapshot can be older than the latest state already on disk.
        val ahead = AttemptResolver.applySnapshot(rotated, guest.copy(stateSeq = 4, tokenVersion = 3).data())
        assertNull(ahead.resolve(put, applied.data(put.key)).ack)
    }

    @Test
    fun heartbeatAcceptsEqualSequenceReceiptAndReplaysOnlyUnchangedInputs() {
        val put = registered.build(TOKEN)
        assertEquals(put.expected, put.resulting)
        val confirmed = registered.resolve(put, guest.data(put.key))
        assertEquals(after(1), confirmed.ack?.at)
        assertReplay(put, registered.resolve(put, guest.data()))
        assertEquals(now, registered.resolve(put, guest.data(key1)).ack?.at)
        val changed = registered.copy(observed = token.copy(token = "changed"))
        assertTrue(changed.resolve(put, guest.data()).attempts.isEmpty())
        assertTrue(registered.resolve(put, guest.data(), after(day)).attempts.isEmpty())
    }

    @Test
    fun cacheCanOnlyHeartbeatAndRetiredEvidenceCannotClaim() {
        val cache = token.copy(provider = false)
        registered.copy(observed = cache).build(TOKEN)
        assertThrows(IllegalArgumentException::class.java) { initial.copy(observed = cache).build(REGISTER) }
        assertThrows(IllegalArgumentException::class.java) {
            registered.copy(observed = cache.copy(token = "other")).build(TOKEN)
        }
        assertThrows(IllegalArgumentException::class.java) { initial.copy(retirementEpoch = 1).build(REGISTER) }
    }

    @Test
    fun replayReusesFrozenTextWithoutRestartingReceiptLifetime() {
        val original = initial.build(REGISTER)
        val journal = initial.journal(original)
        val reordered = buildJsonObject {
            put("os", "Android")
            put("locale", "en")
        }
        val reused = AttemptResolver.build(journal, REGISTER, reordered, after(day - 1))
        assertEquals(original.key, reused.key)
        assertEquals(original.body, reused.body)
        assertEquals(original.created, reused.created)
        assertEquals(after(day - 1), reused.sent)
        assertNotEquals(original.key, journal.journal(reused).build(REGISTER, after(day)).key)
        assertNotEquals(original.key, journal.build(REGISTER, Stamp(0, 600, 2)).key)
        assertEquals(original.key, journal.build(REGISTER, Stamp(0, 600, 1)).key)
        assertNotEquals(original.key, journal.copy(generation = "replacement").build(REGISTER).key)
        assertNotEquals(original.key, journal.copy(session = user).build(REGISTER).key)
        assertNotEquals(original.key, journal.copy(observed = token.copy(token = "other")).build(REGISTER).key)
        assertNotEquals(original.key, AttemptResolver.build(journal, REGISTER, JsonObject(emptyMap()), now).key)
    }

    @Test
    fun metadataFreeRetryGetsNewKeyThenReplaysAndSuppressesOnlyThatMetadata() {
        for ((base, op) in listOf(initial to REGISTER, registered to TOKEN)) {
            val full = base.build(op)
            val retry = AttemptResolver.build(base.journal(full), op, metadata, now, omitMetadata = true)
            assertNotEquals(full.key, retry.key)
            assertEquals(AttemptResolver.fingerprint(base, op, metadata), retry.fingerprint)
            assertFalse("metadata" in MobileBodies.parse(op, retry.body!!))
            assertEquals(retry.key, base.journal(retry).build(op).key)
            val confirmed = base.resolve(retry, guest.data(retry.key))
            assertEquals(full.metadataHash, confirmed.suppressedMetadataHash)
            assertTrue(confirmed.build(TOKEN).omittedMetadata)
            val changed = buildJsonObject { put("locale", "fr") }
            val fresh = AttemptResolver.build(confirmed, TOKEN, changed, now)
            assertFalse(fresh.omittedMetadata)
            assertNull(confirmed.resolve(fresh, guest.data(fresh.key)).suppressedMetadataHash)
        }
    }

    @Test
    fun snapshotIsMonotonicAndIdentityProofFollowsOnlyMatchingRequestIds() {
        val linked = pending.copy(linkState = "linked", linkRequestId = key2, linkVersion = 2, stateSeq = 3)
        val record = linking.copy(snapshot = linked, linkedSession = user.id, pendingSession = null)
        for (stale in listOf(guest, guest.copy(stateSeq = 3), guest.copy(deviceId = key1, stateSeq = 4))) {
            assertSame(record, AttemptResolver.applySnapshot(record, stale.data()))
        }
        val next = linked.copy(stateSeq = 4)
        assertEquals(user.id, AttemptResolver.applySnapshot(record, next.data()).linkedSession)
        assertNull(AttemptResolver.applySnapshot(record, next.copy(linkRequestId = key1).data()).linkedSession)
        assertNull(AttemptResolver.applySnapshot(record, next.copy(linkState = "guest").data()).linkedSession)
        assertNull(AttemptResolver.applySnapshot(linking, linked.data()).pendingSession)
    }

    @Test
    fun intentProbeCanProveAnExpiredKeyOrRequireNewWorkAtANewVersion() {
        val r = registered.copy(session = user)
        val intent = r.build(LINK_INTENT)
        val sent = r.copy(outstanding = mapOf(intent.key to IntentKey(intent.expected, now)))
        assertReplay(intent, sent.resolve(intent, guest.data()))
        val applied = sent.resolve(intent, pending.copy(intentRequestId = intent.key).data(), after(day))
        assertEquals(user.id, applied.pendingSession)
        assertTrue(applied.outstanding.isEmpty())
        assertEquals(intent.key, MobileBodies.parse(LINK, applied.build(LINK).body!!).text("intentRequestId"))
        val other = sent.resolve(intent, pending.data(intent.key))
        assertNull(other.pendingSession)
        assertTrue(other.attempts.isEmpty())
        assertTrue(other.outstanding.isEmpty())
        val fresh = other.build(LINK_INTENT)
        assertNotEquals(intent.key, fresh.key)
        assertEquals(1L, fresh.expected)
        val loggedOut = sent.copy(session = null).resolve(intent, guest.data())
        assertTrue(loggedOut.attempts.isEmpty())
        assertEquals(intent.key, loggedOut.build(UNLINK).cancel)
    }

    @Test
    fun linkIsProvedByCurrentKeyNotByAnOldReceiptOrSession() {
        val link = linking.build(LINK)
        assertEquals(user.userId, MobileBodies.parse(LINK, link.body!!).text("userId"))
        assertReplay(link, linking.resolve(link, pending.data()))
        val linked = guest.copy(linkState = "linked", linkVersion = 2, stateSeq = 3, linkRequestId = link.key)
        val success = linking.resolve(link, linked.data())
        assertEquals(user.id, success.linkedSession)
        assertNull(success.pendingSession)
        for (other in listOf(linked.copy(linkRequestId = key2), guest.copy(linkVersion = 2, stateSeq = 3),
            pending.copy(stateSeq = 3, intentRequestId = key2))) {
            val resolved = linking.resolve(link, other.data(link.key))
            assertNull(resolved.linkedSession)
            assertNull(resolved.pendingSession)
            assertTrue(resolved.attempts.isEmpty())
        }
        val switched = linking.copy(session = user.copy(id = key2))
        assertNull(switched.resolve(link, linked.data(link.key)).linkedSession)
        assertTrue(switched.resolve(link, pending.data()).attempts.isEmpty())
    }

    @Test
    fun guestNoopCancelsExactlyOneKeyEvenAtEqualSequence() {
        val first = cancels.build(UNLINK)
        assertEquals(key1, first.cancel)
        assertEquals(first.expected, first.resulting)
        assertReplay(first, cancels.resolve(first, guest.data()))
        val remaining = cancels.resolve(first, guest.data(first.key, "noop"))
        assertEquals(setOf(key2), remaining.outstanding.keys)
        val next = remaining.journal(first).build(UNLINK)
        assertEquals(key2, next.cancel)
        assertNotEquals(first.key, next.key)
        assertTrue(remaining.resolve(next, guest.data(next.key, "noop")).outstanding.isEmpty())
        val late = pending.copy(intentRequestId = key2)
        val raced = cancels.resolve(first, late.data())
        assertTrue(raced.outstanding.isEmpty())
        val unlink = raced.build(UNLINK)
        assertEquals(key2, unlink.cancel)
        assertEquals(1L, unlink.expected)
        assertEquals(2L, unlink.resulting)
        assertNotEquals(first.key, unlink.key)
    }

    @Test
    fun fastPathUnlinkRetiresOnlyCancelledOrVersionFencedIdentityAttempts() {
        val intent = registered.copy(session = user).build(LINK_INTENT)
        val tokenWrite = registered.build(TOKEN)
        val r = cancels.journal(intent.copy(key = key1)).journal(tokenWrite)
        val cancel = r.build(UNLINK)
        val done = r.resolve(cancel, guest.data(cancel.key, "noop"))
        assertEquals(mapOf(TOKEN to tokenWrite), done.attempts)
        val different = r.journal(intent.copy(key = key2)).resolve(cancel, guest.data(cancel.key, "noop"))
        assertEquals(key2, different.attempts[LINK_INTENT]?.key)

        val pendingLogout = linking.copy(session = null).journal(linking.build(LINK))
        val unlink = pendingLogout.build(UNLINK)
        val unlinked = guest.copy(stateSeq = 3, linkVersion = 2)
        assertTrue(pendingLogout.resolve(unlink, unlinked.data(unlink.key)).attempts.isEmpty())
    }

    @Test
    fun safetyReplaysIgnoreSessionButRequireVersionCancelAndAge() {
        for (op in listOf(UNLINK, WIPE)) {
            val life = if (op == WIPE) 30 * day else day
            val delete = cancels.build(op)
            val r = cancels.journal(delete).copy(session = user)
            assertEquals(delete.key, r.build(op, after(life - 1)).key)
            assertNotEquals(delete.key, r.build(op, after(life)).key)
            assertNotEquals(delete.key, r.copy(snapshot = pending).build(op).key)
            assertNotEquals(delete.key, r.build(op, now.copy(wall = 0, boot = null)).key)
        }
        val wipe = initial.build(WIPE)
        assertEquals(0L, wipe.expected)
        assertNull(wipe.cancel)
        assertTrue(initial.resolve(wipe, buildJsonObject { put("revoked", true) }).attempts.isEmpty())
    }

    @Test
    fun requestsAddCredentialsOnlyAtSendTimeAndStateUsesNestedRequestId() {
        val jwt = "a.b.c"
        for ((r, op) in listOf(initial to REGISTER, registered to TOKEN, linking to LINK_INTENT,
            linking to LINK, cancels to UNLINK, initial to WIPE)) {
            val attempt = r.build(op)
            val request = AttemptResolver.request(r, attempt, credential, jwt)
            assertSame(credential, request.credential)
            assertEquals(attempt.key, request.idempotencyKey)
            assertEquals(attempt.body, request.body)
            assertFalse(attempt.body.orEmpty().contains(jwt))
            assertEquals(if (op == LINK) jwt else null, request.jwt)
            assertEquals(if (op == UNLINK) key1 else null, request.cancelIntent)
            assertEquals(if (op.method == "DELETE") 0L else null, request.linkVersion)
        }
        for (key in listOf(null, key1)) {
            val probe = AttemptResolver.probe(initial, credential, key)
            assertEquals(Operation.STATE, probe.operation)
            assertNull(probe.idempotencyKey)
            assertEquals(MobileBodies.state(id, key), probe.body)
        }
    }

    @Test
    fun lateResultsCannotResolveReplacementAttemptsOrGenerations() {
        val old = registered.build(TOKEN)
        val data = guest.data(old.key)
        val next = registered.journal(registered.build(TOKEN))
        assertSame(next, AttemptResolver.completeAttempt(next, old, data, after(1)))
        val replaced = registered.journal(old).copy(generation = "replacement")
        assertSame(replaced, AttemptResolver.completeAttempt(replaced, old, data, after(1)))
        assertThrows(IllegalArgumentException::class.java) { AttemptResolver.request(replaced, old, credential, null) }
    }
}
