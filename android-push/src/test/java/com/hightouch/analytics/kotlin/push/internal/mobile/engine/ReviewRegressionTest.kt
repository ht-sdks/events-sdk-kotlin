package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushAuthFailure
import com.hightouch.analytics.kotlin.push.HightouchPushIdentifyResult as Identify
import com.hightouch.analytics.kotlin.push.HightouchPushJwtError as Error
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult as Subscription
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus.UNSUBSCRIBED
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation.*
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.FakeMobileServer.Companion.jwt
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Phase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReviewRegressionTest {
    private fun handset(test: MobileAcceptanceHarness.() -> Unit) {
        MobileAcceptanceHarness().apply {
            test()
            finish()
        }
    }

    @Test fun `a profile-rejected answer blocks the first link and settles every identify waiter`() = handset {
        start()
        val first = engine.identify("A", null)
        answer = { jwt("B") }
        result(consent(profile = "A", token = jwt("B")))
        assertNull(record.authBlock)
        val second = identify("A", null)
        assertEquals(Identify.AuthenticationFailed(Error.SUBJECT_MISMATCH), result(first))
        assertEquals(result(first), result(second))
        assertEquals(Error.SUBJECT_MISMATCH.code, record.authBlock)
        turn { engine.wake() }
        assertTrue(server.calls(LINK).isEmpty())
        assertEquals(1, failures.count { it.operation == HightouchPushAuthFailure.Operation.LINK })
        turn { engine.setJwt("A", jwt("A")) }
        assertTrue(state.linked)
    }

    @Test fun `gate closure during initial callback and rejection refresh never strands a waiter`() {
        for (initial in listOf(true, false)) handset {
            start()
            holdAuth = true
            val waiter = identify("A", if (initial) null else jwt("B"))
            drain()
            assertFalse(waiter.isCompleted)
            enabled = false
            callbacks.single().onJwt(null)
            assertEquals(Identify.Deferred("collection_disabled"), result(waiter))
            assertEquals(if (initial) 0 else 1, server.calls(LINK).size)
            if (!initial) {
                enabled = true
                turn { engine.wake() }
                assertEquals(Error.SUBJECT_MISMATCH.code, record.authBlock)
                assertEquals(1, server.calls(LINK).size)
            }
        }
    }

    @Test fun `setter during auth wait wins without losing an explicit reverify trigger`() = handset {
        start()
        holdAuth = true
        val waiter = identify("A", null)
        drain()
        turn { engine.setJwt("A", jwt("A")) }
        callbacks.single().onJwt(jwt("B"))
        assertEquals(Identify.Linked(true), result(waiter))
        assertEquals(jwt("A"), server.calls(LINK).single().request.jwt)
    }

    @Test fun `rejected replay probes for an invisible receipt then refreshes exactly once`() {
        for (refresh in listOf(true, false)) handset {
            start()
            server.reject(LINK, 0, "transport")
            answer = { if (refresh) jwt("A") else jwt("C") }
            turn { identify("A", jwt("B")) }
            advance(1_000)
            assertEquals(listOf(LINK, STATE, LINK, STATE, LINK), calls.takeLast(5).map { it.op })
            assertEquals(1, server.calls(LINK).map { it.key }.distinct().size)
            assertEquals(listOf("A"), authRequests)
            assertEquals(refresh, state.linked)
            assertEquals(if (refresh) null else Error.SUBJECT_MISMATCH.code, record.authBlock)
            assertEquals(if (refresh) 0 else 1, failures.size)
        }
    }

    @Test fun `unverified response to an explicit JWT stops further reverification for that session`() = handset {
        server.policy = FakeMobileServer.Policy.OFF
        answer = { null }
        start()
        assertEquals(Identify.Linked(false), result(identify("A", null)))
        assertEquals(Identify.Linked(false), result(identify("A")))
        assertEquals(Identify.Linked(false), result(identify("A", jwt("B"))))
        turn { engine.setJwt("A", jwt("C")) }
        assertEquals(2, server.calls(LINK).size)
        turn { logout() }
        turn { identify("A") }
        assertEquals(3, server.calls(LINK).size)
    }

    @Test fun `region refusal survives explicit retries but not a process restart`() = handset {
        server.reject(REGISTER, 400, "unsupported_region")
        start()
        turn { engine.foreground() }
        turn { engine.provider("explicit-token", explicit = true) }
        turn { identify("A") }
        assertEquals(1, server.calls(REGISTER).size)
        assertTrue(record.blocked.isEmpty())
        assertEquals(listOf("Push mobile region unsupported"), reports)
        start()
        assertTrue(state.linked)
    }

    @Test fun `404 and mobile not enabled report once and honor the configuration cooldown`() = handset {
        server.reject(REGISTER, 404, "unused")
        server.reject(REGISTER, 403, "mobile_not_enabled")
        start()
        advance(59_999)
        assertEquals(1, calls.size)
        advance(60_000)
        assertEquals(2, calls.size)
        assertEquals(listOf("Push mobile API not enabled"), reports)
        advance(1)
        assertEquals(Phase.CONFIRMED, record.phase)
    }

    @Test fun `failed state probes consume conflict budget and preserve Retry-After`() = handset {
        start()
        server.reject(TOKEN, 409, "stale_token")
        server.reject(STATE, 429, "rate_limited", seconds = 3, count = 2)
        turn { rotate() }
        advance(3_000)
        assertEquals("stale_token", record.blocked.values.single())
        assertEquals(3_000L, record.floors.getValue(Pool.STANDARD).duration)
        advance(10_000)
        assertEquals(2, server.calls(STATE).size)
        assertEquals(1, server.calls(TOKEN).size)
    }

    @Test fun `wipe interrupts a slow unsubscribe probe even with collection off`() = handset {
        start()
        turn { collection(false) }
        val version = (result(consent()) as Subscription.Loaded).subscription.version
        server.reject(GUEST_UPDATE, 409, "stale_link")
        server.hold(STATE)
        assertEquals(Subscription.NotGuest, result(consent(status = UNSUBSCRIBED, version = version)))
        val held = server.calls(STATE).single()
        turn { wipe() }
        assertEquals(Phase.REVOKED, record.phase)
        assertNull(held.answer)
        server.complete(held)
        drain()
        assertEquals(Phase.REVOKED, record.phase)
    }

    @Test fun `misconfigured unsubscribe probe stays parked while a wipe can still run`() = handset {
        start()
        turn { collection(false) }
        val version = (result(consent()) as Subscription.Loaded).subscription.version
        server.reject(GUEST_UPDATE, 409, "stale_link")
        server.reject(STATE, 400, "unsupported_region")
        assertEquals(Subscription.NotGuest, result(consent(status = UNSUBSCRIBED, version = version)))
        turn { engine.foreground() }
        assertEquals(1, server.calls(STATE).size)
        turn { wipe() }
        assertEquals(Phase.REVOKED, record.phase)
    }

    @Test fun `fetch started before invalidation cannot reenroll or refill the next token slot`() = handset {
        start()
        val late = fetches.first()
        server.reject(TOKEN, 401, "installation_invalid")
        turn { rotate() }
        turn { late("stale-provider-token") }
        assertEquals(Phase.INVALIDATED, record.phase)
        assertNull(record.observed)
        assertEquals(1, server.calls(REGISTER).size)
        turn { rotate("fresh-token") }
        assertEquals("fresh-token", device.token)
    }
}
