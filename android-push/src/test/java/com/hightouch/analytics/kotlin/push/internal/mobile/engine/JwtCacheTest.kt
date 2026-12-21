package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushAuthFailure.Operation
import com.hightouch.analytics.kotlin.push.HightouchPushJwtError as Error
import com.hightouch.analytics.kotlin.push.HightouchPushJwtRequestReason as Reason
import com.hightouch.analytics.kotlin.push.internal.mobile.Base64Url
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class JwtCacheTest {
    @Test
    fun shapeAndExactSessionCheckedForEverySource() = runTest {
        val f = ConsentFixture(this).apply { session() }
        val cache = f.cache
        assertFalse(cache.setJwt("u", "a.b.c"))
        assertFalse(cache.setJwt("U", "a,b.c.d"))
        assertFalse(cache.setJwt("a.b.c", "U"))
        assertEquals(2, f.reports.size)
        assertTrue(f.reports.last().contains("swapped"))
        assertTrue(f.reports.none { "a.b.c" in it })
        f.answer = { it.onJwt("a.b.c\n") }
        assertNull(cache.link(f.state).initial())
        val malformed = cache.profile(f.state, "U", "x.y.")
        assertNull(malformed.initial())
        assertEquals(Error.INVALID, malformed.blockedError)
        assertFalse(malformed.canSend(null))
        assertTrue(cache.setJwt("U", "one.two.three"))
        val first = cache.link(f.state)
        assertEquals("one.two.three", first.initial())
        cache.markLinkTried(f.state, "one.two.three")
        f.state = f.state.copy(installationGeneration = "collision")
        assertTrue(cache.wasLinkTried(f.state, "one.two.three"))
        assertEquals("one.two.three", cache.link(f.state).initial())
        cache.clear()
        f.state = f.state.copy(sessionId = "again", identityEpoch = 4)
        assertFalse(first.canSend("one.two.three"))
        assertFalse(cache.wasLinkTried(f.state, "one.two.three"))
        assertNull(cache.link(f.state).initial(ask = false))
    }

    @Test
    fun expiryUsesInjectedClockAndNullThrowOrTimeoutKeepsToken() = runTest {
        val f = ConsentFixture(this).apply { session() }
        val jwt = "h.${Base64Url.encode("""{"exp":161}""".encodeToByteArray())}.s"
        assertTrue(f.cache.setJwt("U", jwt))
        assertEquals(jwt, f.cache.link(f.state).initial())
        assertTrue(f.reasons.isEmpty())
        f.now = f.now.copy(wall = 101_000)
        assertEquals(jwt, f.cache.link(f.state).initial())
        assertEquals(Reason.Expiring, f.reasons.single())
        f.answer = { throw IllegalStateException(jwt) }
        assertEquals(jwt, f.cache.link(f.state).initial())
        assertFalse(f.reports.single().contains(jwt))
        f.answer = {}
        assertEquals(jwt, f.cache.link(f.state).initial())
        assertEquals(10_000L, currentTime)
        f.callbacks.last().onJwt("late.answer.here")
        assertEquals(jwt, f.cache.link(f.state).initial(ask = false))
    }

    @Test
    fun passiveRetriesRefreshExpiringTokensWithoutRequestingAnInitialToken() = runTest {
        val f = ConsentFixture(this).apply { session() }
        assertNull(f.cache.link(f.state).initial(automatic = true, ask = false))
        assertTrue(f.reasons.isEmpty())
        val jwt = "h.${Base64Url.encode("""{"exp":120}""".encodeToByteArray())}.s"
        assertTrue(f.cache.setJwt("U", jwt))
        f.answer = { it.onJwt("replacement.jwt.value") }
        assertEquals("replacement.jwt.value", f.cache.link(f.state).initial(automatic = true, ask = false))
        assertEquals(listOf(Reason.Expiring), f.reasons)
    }

    @Test
    fun pendingBlockIsDeliveredOncePerHandlerAfterRebinding() = runTest {
        val f = ConsentFixture(this).apply { session() }
        val replacement = ConsentFixture(this).apply { session() }
        repeat(2) { f.cache.notifyLink(f.state, Error.EXPIRED) }
        f.handler = replacement
        repeat(2) { f.cache.notifyLink(f.state, Error.EXPIRED) }
        assertEquals(Error.EXPIRED, f.failures.single().error)
        assertEquals(Error.EXPIRED, replacement.failures.single().error)
    }

    @Test
    fun coalescedBySubjectEpochAndGeneration_singleShot_newSetterWins() = runTest {
        val f = ConsentFixture(this).apply { session(); answer = {} }
        val link = async { f.cache.link(f.state).initial() }
        val same = async { f.cache.profile(f.state, "U", null).initial() }
        val other = async { f.cache.profile(f.state, "P", null).initial() }
        val another = async { f.cache.profile(f.state, "P", null).initial() }
        runCurrent()
        assertEquals(listOf("U", "P"), f.subjects)
        assertTrue(f.cache.setJwt("U", "new.jwt.value"))
        runCurrent()
        assertTrue(link.isCompleted)
        assertTrue(same.isCompleted)
        f.callbacks.first().onJwt("stale.jwt.value")
        f.callbacks.last().onJwt("valid.other.profile")
        f.callbacks.last().onJwt("second.other.answer")
        assertEquals("new.jwt.value", link.await())
        assertEquals("new.jwt.value", same.await())
        assertEquals("valid.other.profile", other.await())
        assertEquals("valid.other.profile", another.await())
        assertNull(f.cache.profile(f.state, "P", null).initial(ask = false))
        assertEquals("new.jwt.value", f.cache.link(f.state).initial())
        val stale = async { f.cache.profile(f.state, "P", null).initial() }
        runCurrent()
        f.state = f.state.copy(identityEpoch = 3)
        f.cache.clear()
        f.callbacks.last().onJwt("too.late.now")
        assertNull(stale.await())
    }

    @Test
    fun staleOperationCannotEvictNewSessionsToken() = runTest {
        val f = ConsentFixture(this).apply { session() }
        val old = f.state
        f.cache.clear()
        f.state = old.copy(identityEpoch = 4, sessionId = "new")
        assertTrue(f.cache.setJwt("U", "current.jwt.value"))
        assertNull(f.cache.profile(old, "U", "stale.jwt.value").initial())
        assertEquals("current.jwt.value", f.cache.link(f.state).initial())
        assertTrue(f.callbacks.isEmpty())
    }

    @Test
    fun rejectionGuardsAllSourcesAndLateRejectionDoesNotClearNewerToken() = runTest {
        val f = ConsentFixture(this).apply { session() }
        val attempt = f.cache.link(f.state)
        f.answer = { it.onJwt("first.jwt.here") }
        val sent = attempt.initial()
        assertTrue(attempt.canSend(sent))
        assertNull(attempt.rejected(sent, Error.EXPIRED))
        assertFalse(attempt.canSend(sent))
        assertFalse(attempt.canSend(null))
        assertFalse(f.cache.setJwt("U", "first.jwt.here"))
        assertNull(attempt.rejected(sent, Error.INVALID))
        assertEquals(listOf(Reason.Initial, Reason.Rejected(Error.EXPIRED)), f.reasons)
        val repeated = f.cache.link(f.state)
        assertNull(repeated.initial(Error.EXPIRED))
        assertEquals(Error.EXPIRED, repeated.blockedError)
        assertFalse(repeated.canSend(null))
        f.cache.setJwt("U", "old.jwt.value")
        val next = f.cache.link(f.state)
        val old = next.initial()
        f.cache.setJwt("U", "new.jwt.value")
        assertFalse(next.canSend(old))
        assertEquals("new.jwt.value", next.rejected(old, Error.INVALID))
        assertEquals("new.jwt.value", f.cache.link(f.state).initial())
    }

    @Test
    fun launchAndForegroundCooldownIsByReasonAndExplicitTriggersBypassIt() = runTest {
        val f = ConsentFixture(this).apply { session() }
        f.cache.link(f.state).initial(automatic = true)
        f.now = f.now.copy(elapsed = f.now.elapsed + 59_999)
        f.cache.link(f.state).initial(automatic = true)
        f.cache.link(f.state).initial(Error.MISSING, automatic = true)
        assertEquals(listOf(Reason.Initial, Reason.Rejected(Error.MISSING)), f.reasons)
        f.now = f.now.copy(elapsed = f.now.elapsed + 1)
        f.cache.link(f.state).initial(automatic = true)
        f.cache.link(f.state).initial()
        f.cache.link(f.state).initial(ask = false)
        assertEquals(4, f.reasons.size)
    }

    @Test
    fun queuedMainRequestDoesNotRunAfterTimeout() = runTest {
        val queue = mutableListOf<() -> Unit>()
        val f = ConsentFixture(this).apply { session(); post = { queue.add(it) } }
        val waiting = async { f.cache.link(f.state).initial() }
        advanceTimeBy(10_001)
        assertNull(waiting.await())
        queue.single().invoke()
        assertTrue(f.reasons.isEmpty())
    }

    @Test
    fun noticesRecheckGatesAndFenceAtDeliveryAndDeduplicateByOperationAndDisposition() = runTest {
        val queue = mutableListOf<() -> Unit>()
        val f = ConsentFixture(this).apply { session(); post = { queue.add(it) } }
        fun drain() {
            queue.toList().forEach { it() }
            queue.clear()
        }
        f.handler = null
        f.cache.notifyLink(f.state, Error.INVALID)
        drain()
        f.handler = f
        repeat(2) { f.cache.notifyLink(f.state, Error.INVALID) }
        f.cache.notifyLink(f.state, Error.INVALID, warning = true)
        f.cache.notify(f.state, "U", Error.INVALID, Operation.SUBSCRIPTION_READ, false)
        drain()
        assertEquals(3, f.failures.size)
        f.cache.notifyLink(f.state, Error.MISSING)
        f.cache.notify(f.state, "P", Error.MISSING, Operation.SUBSCRIPTION_UPDATE, true)
        f.state = f.state.copy(collectionEnabled = false)
        drain()
        assertEquals("P", f.failures.last().userId)
        assertEquals(4, f.failures.size)
        f.cache.notify(f.state, "P", Error.EXPIRED, Operation.SUBSCRIPTION_UPDATE, true)
        f.state = f.state.copy(identityEpoch = 9)
        drain()
        assertEquals(4, f.failures.size)
    }
}
