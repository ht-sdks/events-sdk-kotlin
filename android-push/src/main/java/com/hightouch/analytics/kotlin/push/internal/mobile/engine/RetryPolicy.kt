package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.internal.mobile.Stamp
import kotlin.random.Random
import kotlinx.serialization.Serializable

@Serializable
internal enum class Pool { REGISTRATION, SAFETY, STANDARD }

internal class RetryPolicy(private val jitter: () -> Double = { Random.nextDouble(0.5, 1.0) }) {
    /** Zero-based attempt. Jitter scales the capped backoff, never the server's minimum. */
    fun delayMillis(
        attempt: Int,
        pool: Pool,
        retryAfterSeconds: Long?,
        mobileNotEnabled: Boolean = false,
    ): Long {
        val capSeconds = when {
            pool != Pool.SAFETY -> 300L
            mobileNotEnabled -> 3_600L
            else -> 60L
        }
        // 2^12 exceeds even the one-hour cap. Bound the shift before it can wrap.
        val seconds = minOf(capSeconds, 1L shl attempt.coerceIn(0, 12))
        val backoff = (seconds * 1_000 * jitter().coerceIn(0.5, 1.0)).toLong()
        val floor = (retryAfterSeconds ?: 0L).coerceIn(0L, DAY_MILLIS / 1_000) * 1_000
        return maxOf(backoff, floor)
    }

    companion object {
        const val MAX_ORDINARY_ATTEMPTS = 8
        const val MAX_CONFLICT_CYCLES = 3
        private const val DAY_MILLIS = 86_400_000L
        private const val MAX_REENROLLMENTS = 2

        /**
         * Returns the stamps to persist on mint, or null to deny automatic re-enrollment.
         * Only automatic replacements after invalidation spend the rolling budget.
         */
        fun reenrollmentsAfter(
            history: List<Stamp>,
            now: Stamp,
            invalidated: Boolean,
            tokenChanged: Boolean,
            explicit: Boolean,
        ): List<Stamp>? {
            val recent = history.filter { (it.age(now) ?: 0L) < DAY_MILLIS }
            if (!invalidated || explicit) return recent
            if (!tokenChanged && recent.size >= MAX_REENROLLMENTS) return null
            return (recent + now).takeLast(MAX_REENROLLMENTS)
        }

        /** A mobile_not_enabled refusal counts even if its age is unknown. */
        fun refusalsExhausted(refusals: Int, firstRefusalAt: Stamp, now: Stamp): Boolean =
            refusals >= 12 || (firstRefusalAt.age(now) ?: DAY_MILLIS) >= DAY_MILLIS

        /**
         * Evaluate on the next successful probe. Fast paths have no probed sequence; only a
         * DELETE answered stale_link supplies a staleDeleteVersion. A failed probe never counts.
         */
        fun confirmedNoProgress(
            probedSeq: Long?,
            probedLinkVersion: Long?,
            staleDeleteVersion: Long?,
            nextSeq: Long,
            nextLinkVersion: Long,
        ): Boolean = probedSeq == nextSeq && probedLinkVersion == nextLinkVersion &&
            staleDeleteVersion == nextLinkVersion
    }
}
