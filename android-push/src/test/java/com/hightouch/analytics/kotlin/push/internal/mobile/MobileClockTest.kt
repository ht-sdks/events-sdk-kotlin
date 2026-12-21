package com.hightouch.analytics.kotlin.push.internal.mobile

import com.hightouch.analytics.kotlin.push.internal.mobile.engine.Pool
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class MobileClockTest {
    private val start = Stamp(wall = 100_000, elapsed = 10_000, boot = 4)

    @Test
    fun sameBootIgnoresBothDirectionsOfWallClockChange() {
        val wait = Wait(start, 5_000)
        for (wall in listOf(0L, 1_000_000L)) {
            val now = start.copy(wall = wall, elapsed = 12_000)
            assertEquals(2_000L, start.age(now))
            assertSame(wait, wait.rebase(now))
            assertEquals(3_000L, wait.remaining(now))
            assertEquals(0L, wait.remaining(now.copy(elapsed = 15_000)))
        }
        assertNull(start.age(start.copy(elapsed = 9_999)))
    }

    @Test
    fun rebootOrMissingBootCountUsesWallTimeIncludingApi23() {
        for ((before, after) in listOf(4 to 5, 4 to null, null to 5, null to null)) {
            val setAt = start.copy(boot = before)
            val now = Stamp(101_000, 20, after)
            assertEquals(1_000L, setAt.age(now))
            assertEquals(4_000L, Wait(setAt, 5_000).remaining(now))
            assertNull(setAt.age(now.copy(wall = 99_999)))
        }
    }

    @Test
    fun persistedRebaseDoesNotSlideOnLaterReads() {
        for (boot in listOf(5, null)) {
            val now = Stamp(1_000, 0, boot)
            val wait = Wait(start, 60_000)
            assertEquals(60_000L, wait.remaining(now))
            val saved = Json.encodeToString(wait.rebase(now))
            val restored = Json.decodeFromString<Wait>(saved)
            assertEquals(now, restored.setAt)
            for (age in listOf(1L, 59_999L, 60_000L, 60_001L)) {
                val later = Stamp(now.wall + age, age, boot)
                assertSame(restored, restored.rebase(later))
                assertEquals((60_000 - age).coerceAtLeast(0L), restored.remaining(later))
            }
        }
    }

    @Test
    fun independentPoolDeadlinesSurviveRelaunchAndReboot() {
        val floors = mapOf(
            Pool.REGISTRATION to Wait(start, 1_000),
            Pool.SAFETY to Wait(start, 60_000),
            Pool.STANDARD to Wait(start, 7_200_000),
        )
        val restored = Json.decodeFromString<Map<Pool, Wait>>(Json.encodeToString(floors))
        for (now in listOf(Stamp(0, 70_000, 4), Stamp(160_000, 1, 5))) {
            assertEquals(0L, restored.getValue(Pool.REGISTRATION).remaining(now))
            assertEquals(0L, restored.getValue(Pool.SAFETY).remaining(now))
            assertEquals(7_140_000L, restored.getValue(Pool.STANDARD).remaining(now))
        }
    }
}
