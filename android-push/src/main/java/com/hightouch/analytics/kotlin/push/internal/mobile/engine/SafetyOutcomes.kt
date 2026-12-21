package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.internal.mobile.Stamp
import com.hightouch.analytics.kotlin.push.internal.mobile.Wait
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileResponse
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Kind
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileRecord
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Phase

internal sealed class SafetyDecision {
    object Invalidate : SafetyDecision()
    data class Finish(val outcome: String) : SafetyDecision()
    data class Continue(
        val record: MobileRecord,
        val backoff: Boolean = false,
        val mobileNotEnabled: Boolean = false,
    ) : SafetyDecision()
}

/** The engine persists this transition and any requested backoff together, before the next pass. */
internal object SafetyOutcomes {
    private const val REGISTRATION_WINDOW = 600_000L
    private const val CANCEL_WINDOW = 60_000L

    fun failure(r: MobileRecord, response: MobileResponse, now: Stamp): SafetyDecision {
        val b = requireNotNull(r.barrier)
        val op = if (r.wiping) Operation.WIPE else Operation.UNLINK
        val attempt = r.attempts[op]
        return when (val code = response.code) {
            null -> {
                // An ambiguous wipe must keep its exact DELETE. An unlink can have a no-op receipt.
                val next = r.copy(barrier = b.copy(mustProbe = !r.wiping, probedSeq = null))
                SafetyDecision.Continue(next, backoff = true)
            }
            "rate_limited", "operation_paused", "policy_unavailable", "verification_unavailable" ->
                SafetyDecision.Continue(r.definitiveRetry(op), backoff = true)
            "stale_link" -> {
                // A refusal disallows the fast path even if this barrier never needed it before.
                val next = b.copy(mustProbe = true, fastPathUsed = true, refusedSeq = r.snapshot?.stateSeq)
                SafetyDecision.Continue(r.copy(barrier = next), backoff = true)
            }
            "guest_unavailable" -> {
                if (r.wiping || r.snapshot?.linkState != "guest" || attempt?.cancel == null) {
                    return terminal(r, code)
                }
                // We will retire *all* remaining keys if the next snapshot is still guest.
                // Wait for the youngest send; an unknown age is not proof that it is off the wire.
                val youngest = r.outstanding.values.minOfOrNull { it.sent.age(now) ?: 0L } ?: 0L
                val next = b.copy(mustProbe = true, cancelOverflow = true)
                SafetyDecision.Continue(
                    r.copy(barrier = next, attempts = r.attempts - op).waitAtLeast(now, CANCEL_WINDOW - youngest),
                )
            }
            "idempotency_conflict" -> {
                val withoutKey = r.copy(attempts = r.attempts - op)
                if (b.keyConflict) terminal(withoutKey, code)
                else SafetyDecision.Continue(
                    withoutKey.copy(barrier = b.copy(keyConflict = true, mustProbe = true, probedSeq = null)),
                )
            }
            "installation_invalid", "device_occupied" -> {
                if (!r.wiping) return SafetyDecision.Invalidate
                val registration = r.attempts[Operation.REGISTER]
                if (r.phase == Phase.UNCONFIRMED && !b.rechecking && registration != null) {
                    val age = registration.sent.age(now) ?: REGISTRATION_WINDOW
                    if (age < REGISTRATION_WINDOW) {
                        val next = b.copy(rechecking = true, mustProbe = false, refusedSeq = null)
                        return SafetyDecision.Continue(
                            r.copy(barrier = next).waitAtLeast(now, REGISTRATION_WINDOW - age),
                        )
                    }
                }
                SafetyDecision.Finish("no_server_record")
            }
            "mobile_not_enabled" -> {
                val first = b.firstRefusalAt ?: now
                val count = b.refusals + 1
                val next = r.definitiveRetry(op).copy(barrier = b.copy(firstRefusalAt = first, refusals = count))
                if (RetryPolicy.refusalsExhausted(count, first, now)) terminal(next, code)
                else SafetyDecision.Continue(next, backoff = true, mobileNotEnabled = true)
            }
            else -> terminal(r, code)
        }
    }

    /** Called only after a successful state read, with the snapshot and receipt already applied. */
    fun afterProbe(before: MobileRecord, after: MobileRecord, now: Stamp): SafetyDecision {
        val b = requireNotNull(before.barrier)
        val snapshot = requireNotNull(after.snapshot)
        val op = if (before.wiping) Operation.WIPE else Operation.UNLINK
        val stale = b.refusedSeq != null && b.refusedSeq == before.snapshot?.stateSeq
        val noProgress = stale && RetryPolicy.confirmedNoProgress(
            b.probedSeq, before.snapshot.linkVersion, before.attempts[op]?.expected,
            snapshot.stateSeq, snapshot.linkVersion,
        )
        val cycles = b.noProgressCycles + if (noProgress) 1 else 0
        val next = b.copy(
            mustProbe = false, probedSeq = snapshot.stateSeq, refusedSeq = null,
            noProgressCycles = cycles, cancelOverflow = false,
        )
        var record = after.copy(barrier = next)
        if (b.refusedSeq != null) record = record.copy(attempts = record.attempts - op)
        if (noProgress && cycles >= RetryPolicy.MAX_CONFLICT_CYCLES) return terminal(record, "conflict")
        if (b.cancelOverflow && b.kind == Kind.LOGOUT && snapshot.linkState == "guest") {
            // A probe before the fixed floor cannot prove a late intent has drained.
            if ((before.floors[Pool.SAFETY]?.remaining(now) ?: 0L) > 0) {
                return SafetyDecision.Continue(after.copy(barrier = b))
            }
            record = record.copy(
                outstanding = emptyMap(),
                attempts = record.attempts - Operation.LINK_INTENT - Operation.LINK - Operation.UNLINK,
            )
        }
        return SafetyDecision.Continue(record)
    }

    private fun terminal(r: MobileRecord, reason: String): SafetyDecision =
        if (r.wiping) SafetyDecision.Finish(reason)
        else SafetyDecision.Continue(r.copy(barrier = requireNotNull(r.barrier).copy(parked = true)))

    private fun MobileRecord.waitAtLeast(now: Stamp, millis: Long): MobileRecord {
        if (millis <= (floors[Pool.SAFETY]?.remaining(now) ?: 0L)) return this
        return copy(floors = floors + (Pool.SAFETY to Wait(now, millis)))
    }

    private fun MobileRecord.definitiveRetry(op: Operation): MobileRecord {
        val attempt = attempts[op] ?: return this
        if (barrier?.mustProbe == true) return this
        return copy(attempts = attempts + (op to attempt.copy(uncertain = false)))
    }
}
