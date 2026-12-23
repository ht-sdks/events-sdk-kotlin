package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushAuthFailure.Disposition
import com.hightouch.analytics.kotlin.push.HightouchPushAuthFailure.Operation
import com.hightouch.analytics.kotlin.push.HightouchPushJwtError as Error
import com.hightouch.analytics.kotlin.push.HightouchPushJwtRequestReason as Reason
import com.hightouch.analytics.kotlin.push.internal.mobile.Base64Url
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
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
    fun setterChecksShapeAndExactSessionWithoutLoggingTokens() = runTest {
        val f = ConsentFixture(this)
        assertFalse(f.cache.setJwt("U", "a.b.c"))
        f.session()
        assertFalse(f.cache.setJwt("u", "a.b.c"))
        assertFalse(f.cache.setJwt("U", "a,b.c.d"))
        assertFalse(f.cache.setJwt("a.b.c", "U"))
        assertEquals(2, f.reports.size)
        assertTrue(f.reports.last().contains("swapped"))
        assertTrue(f.reports.none { "a.b.c" in it })
        f.answer = { it.onJwt("a.b.c\n") }
        assertNull(f.cache.link(f.state).initial())
        assertTrue(f.cache.setJwt("U", "one.two.three"))
        assertEquals("one.two.three", f.cache.profile(f.state, "U", null).initial())
        assertNull(f.cache.profile(f.state, "P", null).initial(askIfMissing = false))
        f.cache.clear()
        assertNull(f.cache.link(f.state).initial(askIfMissing = false))
    }

    @Test
    fun expiryUsesWallClockAndTimeoutOrThrowKeepsOriginal() = runTest {
        val f = ConsentFixture(this).apply { session() }
        val jwt = "h.${Base64Url.encode("""{"exp":161}""".encodeToByteArray())}.s"
        assertTrue(f.cache.setJwt("U", jwt))
        assertEquals(jwt, f.cache.link(f.state).initial())
        assertTrue(f.reasons.isEmpty())
        f.now = 101_000L
        f.answer = { throw IllegalStateException(jwt) }
        assertEquals(jwt, f.cache.link(f.state).initial())
        assertFalse(f.reports.single().contains(jwt))
        assertEquals(Reason.Expiring, f.reasons.single())
        f.answer = {}
        assertEquals(jwt, f.cache.link(f.state).initial())
        assertEquals(10_000L, currentTime)
        f.callbacks.last().onJwt("late.answer.here")
        f.handler = null
        assertEquals(jwt, f.cache.link(f.state).initial())
    }

    @Test
    fun concurrentReadsShareOneExpiryRefreshEvenIfFirstCallerCancels() = runTest {
        val f = ConsentFixture(this).apply { session(); answer = {} }
        val jwt = "h.${Base64Url.encode("""{"exp":120}""".encodeToByteArray())}.s"
        assertTrue(f.cache.setJwt("U", jwt))
        val reads = List(8) { i ->
            async { f.cache.profile(f.state, "U", if (i % 2 == 0) null else jwt).initial() }
        }
        runCurrent()
        assertEquals(listOf(Reason.Expiring), f.reasons)
        reads.first().cancel()
        runCurrent()
        f.callbacks.single().onJwt("new.jwt.value")
        reads.drop(1).forEach { assertEquals("new.jwt.value", it.await()) }
        assertEquals("new.jwt.value", f.cache.link(f.state).initial())
    }

    @Test
    fun sharedExpiryTimeoutKeepsTheCurrentTokenAndAllowsALaterRefresh() = runTest {
        val f = ConsentFixture(this).apply { session(); answer = {} }
        val jwt = "h.${Base64Url.encode("""{"exp":120}""".encodeToByteArray())}.s"
        f.cache.setJwt("U", jwt)
        val link = async { f.cache.link(f.state).initial() }
        val read = async { f.cache.profile(f.state, "U", null).initial() }
        assertEquals(jwt, link.await())
        assertEquals(jwt, read.await())
        assertEquals(10_000L, currentTime)
        f.callbacks.single().onJwt("late.jwt.value")
        f.answer = { it.onJwt("fresh.jwt.value") }
        assertEquals("fresh.jwt.value", f.cache.link(f.state).initial())
        assertEquals(listOf(Reason.Expiring, Reason.Expiring), f.reasons)
    }

    @Test
    fun expiryRefreshCannotCrossSessionsOrOverwriteANewerToken() = runTest {
        val f = ConsentFixture(this).apply { session(); answer = {} }
        val jwt = "h.${Base64Url.encode("""{"exp":120}""".encodeToByteArray())}.s"
        f.cache.setJwt("U", jwt)
        val first = async { f.cache.link(f.state).initial() }
        runCurrent()
        f.cache.clear()
        f.state = f.state.copy(sessionId = "next")
        f.cache.setJwt("U", jwt)
        val second = async { f.cache.link(f.state).initial() }
        runCurrent()
        assertEquals(2, f.callbacks.size)
        f.callbacks.first().onJwt("old.session.value")
        assertNull(first.await())
        f.cache.setJwt("U", "new.jwt.value")
        f.callbacks.last().onJwt("late.jwt.value")
        assertEquals("new.jwt.value", second.await())
        assertEquals("new.jwt.value", f.cache.link(f.state).initial())
    }

    @Test
    fun passiveRetriesRefreshExpiringTokensWithoutRequestingAnInitialToken() = runTest {
        val f = ConsentFixture(this).apply { session() }
        assertNull(f.cache.link(f.state).initial(askIfMissing = false))
        assertTrue(f.reasons.isEmpty())
        val jwt = "h.${Base64Url.encode("""{"exp":120}""".encodeToByteArray())}.s"
        assertTrue(f.cache.setJwt("U", jwt))
        f.answer = { it.onJwt("replacement.jwt.value") }
        assertEquals("replacement.jwt.value", f.cache.link(f.state).initial(askIfMissing = false))
        assertEquals(listOf(Reason.Expiring), f.reasons)
    }

    @Test
    fun refreshIsSingleShotAndNeverResendsRejectedValue() = runTest {
        val f = ConsentFixture(this).apply { session() }
        f.answer = {
            it.onJwt("valid.jwt.value")
            it.onJwt("second.jwt.value")
        }
        val attempt = f.cache.link(f.state)
        val sent = attempt.initial()
        assertEquals("valid.jwt.value", sent)
        assertNull(attempt.refresh(Error.EXPIRED, sent))
        assertNull(attempt.refresh(Error.INVALID, sent))
        assertEquals(listOf(Reason.Initial, Reason.Rejected(Error.EXPIRED)), f.reasons)
        assertNull(f.cache.link(f.state).initial(askIfMissing = false))
        assertEquals("valid.jwt.value", f.cache.link(f.state).initial())
    }

    @Test
    fun linkAndProfileShareTheInitialPromptEvenIfTheFirstCallerCancels() = runTest {
        val f = ConsentFixture(this).apply { session(); answer = {} }
        val first = async { f.cache.profile(f.state, "U", null).initial() }
        val link = async { f.cache.link(f.state).initial() }
        runCurrent()
        assertEquals(listOf(Reason.Initial), f.reasons)
        first.cancel()
        runCurrent()
        f.callbacks.single().onJwt("shared.jwt.value")
        assertEquals("shared.jwt.value", link.await())
        assertEquals("shared.jwt.value", f.cache.link(f.state).initial())
    }

    @Test
    fun concurrentRejectionsNeverRestoreTheRejectedJwt() = runTest {
        val f = ConsentFixture(this).apply { session(); answer = {} }
        val token = "rejected.jwt.value"
        f.cache.setJwt("U", token)
        val attempts = List(2) { f.cache.link(f.state) }
        val retries = attempts.map { async { it.refresh(Error.EXPIRED, token) } }
        runCurrent()
        assertEquals(Reason.Rejected(Error.EXPIRED), f.reasons.single())
        f.callbacks.single().onJwt(token)
        retries.forEach { assertNull(it.await()) }
        assertNull(f.cache.link(f.state).initial(askIfMissing = false))
    }

    @Test
    fun clearingSessionReleasesWaitersBeforeAnyCallback() = runTest {
        val f = ConsentFixture(this).apply { session(); answer = {} }
        val first = async { f.cache.link(f.state).initial() }
        runCurrent()
        f.cache.clear()
        f.state = f.state.copy(sessionId = "new session")
        val second = async { f.cache.link(f.state).initial() }
        runCurrent()
        assertTrue(first.isCompleted)
        assertNull(first.await())
        f.callbacks.first().onJwt("old.jwt.value")
        runCurrent()
        assertFalse(second.isCompleted)
        f.callbacks.last().onJwt("new.jwt.value")
        assertEquals("new.jwt.value", second.await())
    }

    @Test
    fun otherProfilesKeepIndependentPrompts() = runTest {
        val f = ConsentFixture(this).apply { session(); answer = {} }
        val reads = List(2) { async { f.cache.profile(f.state, "P", null).initial() } }
        runCurrent()
        assertEquals(listOf("P", "P"), f.subjects)
        f.cache.setJwt("U", "session.jwt.value")
        runCurrent()
        assertTrue(reads.none { it.isCompleted })
        f.callbacks.forEachIndexed { i, callback -> callback.onJwt("profile.jwt.$i") }
        assertEquals(listOf("profile.jwt.0", "profile.jwt.1"), reads.map { it.await() })
        assertEquals("session.jwt.value", f.cache.link(f.state).initial())
    }

    @Test
    fun setterWinsOverLateCallbackAndLateRejection() = runTest {
        val f = ConsentFixture(this).apply { session(); answer = {} }
        val attempt = f.cache.link(f.state)
        val initial = async { attempt.initial() }
        runCurrent()
        assertTrue(f.cache.setJwt("U", "new.jwt.value"))
        runCurrent()
        assertTrue(initial.isCompleted)
        f.callbacks.single().onJwt("stale.jwt.value")
        assertEquals("new.jwt.value", initial.await())
        assertEquals("new.jwt.value", attempt.refresh(Error.EXPIRED, "old.jwt.value"))
        assertEquals("new.jwt.value", f.cache.link(f.state).initial())
        assertEquals(1, f.callbacks.size)
    }

    @Test
    fun staleCallbackAndQueuedOperationCannotPopulateNewSession() = runTest {
        val f = ConsentFixture(this).apply { session(); answer = {} }
        val old = f.state
        val link = async { f.cache.link(old).initial() }
        runCurrent()
        f.state = old.copy(sessionId = "again")
        assertTrue(f.cache.setJwt("U", "current.jwt.value"))
        f.callbacks.single().onJwt("too.late.now")
        assertNull(link.await())
        assertNull(f.cache.profile(old, "U", "stale.jwt.value").initial())
        assertEquals("current.jwt.value", f.cache.link(f.state).initial())
    }

    @Test
    fun queuedMainRequestDoesNotRunAfterTimeout() = runTest {
        val queue = mutableListOf<() -> Unit>()
        val f = ConsentFixture(this).apply { session(); post = { queue.add(it) } }
        assertNull(f.cache.link(f.state).initial())
        queue.single().invoke()
        assertTrue(f.reasons.isEmpty())
    }

    @Test
    fun delayedLinkNoticeChecksStateDeviceIdIndependentlyOfCredentialAndSession() = runTest {
        val queue = mutableListOf<() -> Unit>()
        val f = ConsentFixture(this).apply { session(); post = { queue.add(it) } }
        assertTrue(f.cache.setJwt("U", "session.jwt.value"))
        f.cache.notifyLink(f.state, Error.INVALID)
        f.state = f.state.copy(deviceId = null)
        queue.single().invoke()
        assertTrue(f.failures.isEmpty())

        f.cache.notifyLink(f.state, Error.INVALID)
        f.state = f.state.copy(deviceId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
        queue.last().invoke()
        assertTrue(f.failures.isEmpty())
        assertEquals("session.jwt.value", f.cache.link(f.state).initial(askIfMissing = false))

        f.cache.notifyLink(f.state, Error.EXPIRED)
        f.state = f.state.copy(credential = null)
        queue.last().invoke()
        assertEquals(Error.EXPIRED, f.failures.single().error)
    }

    @Test
    fun noticesRecheckSessionAndGatesAtDelivery() = runTest {
        val queue = mutableListOf<() -> Unit>()
        val f = ConsentFixture(this).apply { session(); post = { queue.add(it) } }
        f.cache.notifyLink(f.state, Error.INVALID)
        f.cache.notify(f.state, "P", Error.MISSING, Operation.SUBSCRIPTION_UPDATE, true)
        f.state = f.state.copy(collectionEnabled = false)
        queue.forEach { it() }
        assertEquals("P", f.failures.single().userId)
        assertEquals(Disposition.ACCEPTED_WITH_WARNING, f.failures.single().disposition)
        f.cache.notify(f.state, "P", Error.EXPIRED, Operation.SUBSCRIPTION_UPDATE, false)
        f.state = f.state.copy(identityEpoch = 9)
        queue.last().invoke()
        assertEquals(1, f.failures.size)
    }
}
