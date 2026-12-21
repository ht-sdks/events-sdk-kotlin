package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.Stamp
import com.hightouch.analytics.kotlin.push.internal.mobile.Wait
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileResponse
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Attempt
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Barrier
import com.hightouch.analytics.kotlin.push.internal.mobile.state.IntentKey
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Kind
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileRecord
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Phase
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Session
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Snapshot
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SafetyOutcomesTest {
    private val now = Stamp(2_000_000, 1_000_000, 1)
    private val snapshot = Snapshot("device", "linked", 2, 1, 7, "active", false, false)
    private val stale = MobileResponse(409, "stale_link")
    private val invalid = listOf(MobileResponse(401, "installation_invalid"), MobileResponse(409, "device_occupied"))

    private fun attempt(op: Operation) = Attempt(op, "key", null, 2, 2, null, null, "", "input", now)

    private fun record(kind: Kind): MobileRecord {
        val op = if (kind == Kind.LOGOUT) Operation.UNLINK else Operation.WIPE
        return MobileRecord(
            MobileEnvironment("app", "https://hightouch.com/v1/mobile"),
            deviceId = "device", phase = Phase.CONFIRMED, snapshot = snapshot, barrier = Barrier(2, kind),
            attempts = mapOf(op to attempt(op)), session = Session("queued", "user", 3),
        )
    }

    private fun action(r: MobileRecord, at: Stamp = now) =
        MobileScheduler.next(r, at, true, false, "launch", JsonObject(emptyMap()), 1000)

    private fun fail(r: MobileRecord, response: MobileResponse, at: Stamp = now): SafetyDecision {
        val decision = SafetyOutcomes.failure(r, response, at)
        if (decision is SafetyDecision.Continue) {
            val b = requireNotNull(decision.record.barrier)
            assertTrue(
                decision.backoff || b.mustProbe || b.parked ||
                    (decision.record.floors[Pool.SAFETY]?.remaining(at) ?: 0L) > 0,
                "Bare retry for ${b.kind}: $response",
            )
            assertEquals(r.session, decision.record.session)
        }
        return decision
    }

    private fun terminal(kind: Kind, result: SafetyDecision, reason: String) {
        if (kind == Kind.LOGOUT) {
            val parked = (result as SafetyDecision.Continue).record
            assertTrue(parked.barrier!!.parked)
            assertEquals(Action.Idle, action(parked))
        } else assertEquals(SafetyDecision.Finish(reason), result)
    }

    @Test
    fun ambiguousLogoutProbesButWipeAlwaysReplaysTheExactDelete() {
        val ambiguous = listOf(
            MobileResponse(0), MobileResponse(200), MobileResponse(408), MobileResponse(425),
            MobileResponse(500), MobileResponse(503, "dependency_unavailable"),
        )
        for (kind in Kind.entries) for (response in ambiguous) {
            val r = record(kind)
            val decision = fail(r, response) as SafetyDecision.Continue
            assertTrue(decision.backoff)
            assertEquals(r.attempts, decision.record.attempts)
            assertEquals(0, decision.record.barrier!!.noProgressCycles)
            val expected = if (r.wiping) Action.Send(Operation.WIPE) else Action.Probe(r.attempts[Operation.UNLINK])
            assertEquals(expected, action(decision.record))
        }
    }

    @Test
    fun definitiveTransientsKeepTheKeyWithBackoffAndNeverChargeAConflict() {
        val retryable = listOf(
            MobileResponse(429), MobileResponse(429, retryAfterSeconds = 7200),
            MobileResponse(503, "policy_unavailable"), MobileResponse(503, "verification_unavailable"),
            MobileResponse(503, "operation_paused"),
        )
        for (kind in Kind.entries) for (response in retryable) {
            val r = record(kind)
            val op = r.attempts.keys.single()
            val decision = fail(r, response) as SafetyDecision.Continue
            assertTrue(decision.backoff)
            assertFalse(decision.mobileNotEnabled)
            assertEquals(r.barrier, decision.record.barrier)
            assertEquals(r.attempts[op]!!.key, decision.record.attempts[op]!!.key)
            assertEquals(Action.Send(op), action(decision.record))
        }
    }

    @Test
    fun unexpectedDefinitiveAnswersParkLogoutAndFailEveryWipeKindWithTheSanitizedCode() {
        val terminal = listOf(
            MobileResponse(400, "unsupported_region"), MobileResponse(400, "invalid_request"),
            MobileResponse(401, "jwt_invalid"), MobileResponse(403, "forbidden"),
            MobileResponse(409, "workspace_misconfigured"), MobileResponse(409, "guest_unavailable"),
            MobileResponse(413, "payload_too_large"), MobileResponse(415, "unsupported_media_type"),
            MobileResponse(422, "unknown_topic"), MobileResponse(418, "proxy text"),
        )
        for (kind in Kind.entries) for (response in terminal) {
            terminal(kind, fail(record(kind), response), requireNotNull(response.code))
        }
    }

    @Test
    fun mobileNotEnabledAndPlain404ShareOneBoundedRefusalBudget() {
        val disabled = MobileResponse(403, "mobile_not_enabled")
        for (kind in Kind.entries) {
            var r = record(kind)
            repeat(11) { i ->
                val decision = fail(r, if (i % 2 == 0) disabled else MobileResponse(404)) as SafetyDecision.Continue
                assertTrue(decision.backoff && decision.mobileNotEnabled)
                r = decision.record
                assertEquals(now, r.barrier!!.firstRefusalAt)
                assertEquals(i + 1, r.barrier.refusals)
            }
            terminal(kind, fail(r, MobileResponse(404)), "mobile_not_enabled")
            val first = (fail(record(kind), disabled) as SafetyDecision.Continue).record
            for (at in listOf(now.copy(elapsed = now.elapsed + 86_400_000), Stamp(1, 1, 2))) {
                terminal(kind, fail(first, disabled, at), "mobile_not_enabled")
            }
        }
    }

    @Test
    fun idempotencyConflictForcesOneFreshKeyThenStops() {
        val response = MobileResponse(409, "idempotency_conflict")
        for (kind in Kind.entries) {
            val r = record(kind)
            val next = (fail(r, response) as SafetyDecision.Continue).record
            assertTrue(next.attempts.isEmpty())
            assertEquals(Action.Probe(null), action(next))
            val probed = (SafetyOutcomes.afterProbe(next, next, now) as SafetyDecision.Continue).record
            assertEquals(Action.Send(r.attempts.keys.single()), action(probed))
            terminal(kind, fail(probed.copy(attempts = r.attempts), response), "idempotency_conflict")
        }
    }

    @Test
    fun confirmedInvalidationNeverClaimsProofOfDeletion() {
        for (kind in Kind.entries) for (response in invalid) {
            val expected = if (kind == Kind.LOGOUT) SafetyDecision.Invalidate else SafetyDecision.Finish("no_server_record")
            assertEquals(expected, fail(record(kind), response))
        }
    }

    @Test
    fun unconfirmedDeleteOrProbeRechecksOnceRelativeToTheLastRegistrationSend() {
        val sent = now.copy(elapsed = now.elapsed - 100_000)
        val register = attempt(Operation.REGISTER).copy(created = sent.copy(elapsed = 1), sent = sent)
        for (kind in Kind.entries - Kind.LOGOUT) for (response in invalid) for (probe in listOf(true, false)) {
            val r = record(kind).copy(
                phase = Phase.UNCONFIRMED, snapshot = null, barrier = Barrier(2, kind, mustProbe = probe),
                attempts = mapOf(Operation.REGISTER to register, Operation.WIPE to attempt(Operation.WIPE)),
            )
            val next = (fail(r, response) as SafetyDecision.Continue).record
            assertEquals(Action.Sleep(500_000), action(next))
            assertTrue(next.barrier!!.rechecking)
            assertEquals(register, next.attempts[Operation.REGISTER])
            val deadline = now.copy(elapsed = now.elapsed + 500_000)
            assertEquals(Action.Send(Operation.WIPE), action(next, deadline))
            assertEquals(SafetyDecision.Finish("no_server_record"), fail(next, response, deadline))
            assertEquals(SafetyDecision.Finish("no_server_record"), fail(r, response, deadline))
            assertEquals(SafetyDecision.Finish("no_server_record"), fail(r, response, Stamp(0, 1, 2)))
        }
    }

    @Test
    fun staleDeleteDisablesFastPathAndOnlyThreeConfirmedRefusalsSpendTheBudget() {
        for (kind in Kind.entries) {
            val original = record(kind)
            var r = original
            // First refusal lacked a preceding probe. It establishes a baseline, not a strike.
            for (cycle in 0..3) {
                val refused = (fail(r, stale) as SafetyDecision.Continue).record
                assertTrue(refused.barrier!!.mustProbe)
                assertEquals(Action.Sleep(100), action(refused.copy(floors = mapOf(Pool.STANDARD to Wait(now, 100)))))
                val result = SafetyOutcomes.afterProbe(refused, refused, now)
                if (cycle == 3) {
                    terminal(kind, result, "conflict")
                } else {
                    val after = (result as SafetyDecision.Continue).record
                    assertEquals(cycle, after.barrier!!.noProgressCycles)
                    assertTrue(after.attempts.isEmpty())
                    assertEquals(Action.Send(original.attempts.keys.single()), action(after))
                    r = after.copy(attempts = original.attempts)
                }
            }
        }
    }

    @Test
    fun movingStateWrongDeleteVersionAndFastPathAreNotConfirmedRefusals() {
        val r = record(Kind.HOST)
        val probed = r.copy(barrier = r.barrier!!.copy(probedSeq = snapshot.stateSeq))
        val refused = (fail(probed, stale) as SafetyDecision.Continue).record
        val wrong = refused.copy(attempts = mapOf(Operation.WIPE to attempt(Operation.WIPE).copy(expected = 1)))
        val fast = (fail(r.copy(barrier = r.barrier.copy(fastPathUsed = true)), stale) as SafetyDecision.Continue).record
        for ((before, after) in listOf(
            refused to refused.copy(snapshot = snapshot.copy(stateSeq = 8)),
            refused to refused.copy(snapshot = snapshot.copy(linkVersion = 3)),
            wrong to wrong, fast to fast, probed to probed,
        )) {
            val next = (SafetyOutcomes.afterProbe(before, after, now) as SafetyDecision.Continue).record
            assertEquals(0, next.barrier!!.noProgressCycles)
            assertFalse(next.barrier.mustProbe)
        }
    }

    @Test
    fun guestOverflowWaitsForEveryInFlightKeyAndRequiresAConfirmingGuestProbe() {
        val r = record(Kind.LOGOUT).copy(
            snapshot = snapshot.copy(linkState = "guest"),
            attempts = mapOf(Operation.UNLINK to attempt(Operation.UNLINK).copy(cancel = "old")),
            outstanding = mapOf(
                "old" to IntentKey(2, now.copy(elapsed = now.elapsed - 60_000)),
                "new" to IntentKey(2, now.copy(elapsed = now.elapsed - 10_000)),
            ),
        )
        val response = MobileResponse(409, "guest_unavailable")
        val waiting = (fail(r, response) as SafetyDecision.Continue).record
        assertEquals(Action.Sleep(50_000), action(waiting))
        val early = (SafetyOutcomes.afterProbe(waiting, waiting, now) as SafetyDecision.Continue).record
        assertEquals(r.outstanding, early.outstanding)
        val deadline = now.copy(elapsed = now.elapsed + 50_000)
        assertEquals(Action.Probe(null), action(waiting, deadline))
        val guest = (SafetyOutcomes.afterProbe(waiting, waiting, deadline) as SafetyDecision.Continue).record
        assertTrue(guest.outstanding.isEmpty())
        assertEquals(Action.FinishLogout, action(guest, deadline))
        val linked = waiting.copy(snapshot = snapshot.copy(linkState = "link_pending", intentRequestId = "new"))
        val late = (SafetyOutcomes.afterProbe(waiting, linked, deadline) as SafetyDecision.Continue).record
        assertEquals(Action.Send(Operation.UNLINK), action(late, deadline))
    }
}
