package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.internal.mobile.Stamp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RetryPolicyTest {
    private val policy = RetryPolicy { 1.0 }
    private val first = Stamp(100_000, 10_000, 1)
    private val second = first.copy(elapsed = first.elapsed + 100)

    @Test
    fun exponentialGrowthIsCappedBeforeJitterEvenAfterManySafetyFailures() {
        for (pool in Pool.entries) {
            assertEquals(1_000L, policy.delayMillis(0, pool, null))
            assertEquals(2_000L, policy.delayMillis(1, pool, null))
            assertEquals(24_000L, RetryPolicy { 0.75 }.delayMillis(5, pool, null))
            val cap = if (pool == Pool.SAFETY) 60_000L else 300_000L
            assertEquals(cap, policy.delayMillis(Int.MAX_VALUE, pool, null))
            assertEquals(cap / 2, RetryPolicy { 0.5 }.delayMillis(64, pool, null))
        }
        assertEquals(3_600_000L, policy.delayMillis(12, Pool.SAFETY, null, mobileNotEnabled = true))
    }

    @Test
    fun serverFloorIsNeitherJitteredNorShortenedByLocalCaps() {
        val low = RetryPolicy { 0.5 }
        for (pool in Pool.entries) {
            assertEquals(7_200_000L, low.delayMillis(10, pool, 7_200))
            assertEquals(86_400_000L, low.delayMillis(0, pool, Long.MAX_VALUE))
            assertEquals(4_000L, low.delayMillis(3, pool, 1))
            assertEquals(500L, low.delayMillis(0, pool, 0))
        }
    }

    @Test
    fun automaticReenrollmentUsesARollingDayAndCountsUnknownAges() {
        fun automatic(stamps: List<Stamp>, now: Stamp) =
            RetryPolicy.reenrollmentsAfter(stamps, now, invalidated = true, tokenChanged = false, explicit = false)

        val history = listOf(first, second)
        val dayLater = first.copy(elapsed = first.elapsed + 86_400_000)
        assertEquals(history, automatic(listOf(first), second))
        assertNull(automatic(history, dayLater.copy(elapsed = dayLater.elapsed - 1)))
        assertNull(automatic(history, Stamp(1, 1, 2)))
        assertEquals(listOf(second, dayLater), automatic(history, dayLater))
    }

    @Test
    fun wipeAndExplicitRegistrationSpendNothingAndChangedTokenCanReplaceOldest() {
        val history = listOf(first, second)
        val now = second.copy(elapsed = second.elapsed + 1)
        val wipe = RetryPolicy.reenrollmentsAfter(history, now, invalidated = false, tokenChanged = false, explicit = false)
        val host = RetryPolicy.reenrollmentsAfter(history, now, invalidated = true, tokenChanged = false, explicit = true)
        val changed = RetryPolicy.reenrollmentsAfter(history, now, invalidated = true, tokenChanged = true, explicit = false)
        assertEquals(history, wipe)
        assertEquals(history, host)
        assertEquals(listOf(second, now), changed)
    }

    @Test
    fun mobileNotEnabledStopsAtTwelveAnswersOrOneDayOrUnknownAge() {
        assertFalse(RetryPolicy.refusalsExhausted(11, first, second))
        assertTrue(RetryPolicy.refusalsExhausted(12, first, second))
        assertTrue(RetryPolicy.refusalsExhausted(2, first, first.copy(elapsed = first.elapsed + 86_400_000)))
        assertTrue(RetryPolicy.refusalsExhausted(2, first, Stamp(0, 0, 2)))
    }

    @Test
    fun safetyBudgetOnlyCountsAStaleDeleteAtTheUnchangedProbedVersion() {
        assertTrue(RetryPolicy.confirmedNoProgress(7, 2, 2, 7, 2))
        assertFalse(RetryPolicy.confirmedNoProgress(null, null, 2, 7, 2)) // Fast path
        assertFalse(RetryPolicy.confirmedNoProgress(7, 2, null, 7, 2)) // Transient
        assertFalse(RetryPolicy.confirmedNoProgress(7, 2, 1, 7, 2)) // Wrong version sent
        assertFalse(RetryPolicy.confirmedNoProgress(7, 2, 2, 8, 2))
        assertFalse(RetryPolicy.confirmedNoProgress(7, 2, 2, 7, 3))
    }
}
