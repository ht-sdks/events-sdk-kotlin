package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushAuthFailure.Disposition
import com.hightouch.analytics.kotlin.push.HightouchPushConsentVersion
import com.hightouch.analytics.kotlin.push.HightouchPushConsentVersionReason
import com.hightouch.analytics.kotlin.push.HightouchPushDataDeletionStatus as Deletion
import com.hightouch.analytics.kotlin.push.HightouchPushIdentifyResult as Identify
import com.hightouch.analytics.kotlin.push.HightouchPushInstallationResetReason as Reset
import com.hightouch.analytics.kotlin.push.HightouchPushJwtError as JwtError
import com.hightouch.analytics.kotlin.push.HightouchPushLinkState as Link
import com.hightouch.analytics.kotlin.push.HightouchPushSubscription.Source
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult as Subscription
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus.*
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason as Reason
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation.*
import com.hightouch.analytics.kotlin.push.internal.mobile.api.flag
import com.hightouch.analytics.kotlin.push.internal.mobile.api.text
import com.hightouch.analytics.kotlin.push.internal.mobile.api.version
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.FakeMobileServer.Companion.jwt
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.MobileAcceptanceHarness.Companion.ORIGINAL
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.MobileAcceptanceHarness.Companion.ROTATED
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.MobileAcceptanceHarness.Companion.TOPIC
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.CredentialResult
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationCredential
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MobileAcceptanceTest {
    private fun handset(script: MobileAcceptanceHarness.() -> Unit) {
        MobileAcceptanceHarness().apply { script(); finish() }
    }

    private fun MobileAcceptanceHarness.signedInStart() {
        providerToken = null
        start()
        turn { identify("A") }
        assertTrue(calls.isEmpty())
        turn { rotate(ORIGINAL) }
        assertEquals(true, server.calls(REGISTER).single().fields.flag("startLinkIntent"))
    }

    @Test fun `identify before the first token links directly with the registration intent`() = handset {
        signedInStart()
        assertEquals(listOf(REGISTER, LINK), calls.map { it.op })
        val link = calls.last()
        assertEquals(0L, link.fields.version("expectedLinkVersion"))
        assertEquals(calls.first().key, link.fields.text("intentRequestId"))
        assertNotEquals(calls.first().key, link.key)
        assertEquals(Link.Linked("A", true), state.linkState)
        assertEquals("A", device.user)
    }

    @Test fun `invalid registration metadata is omitted once without losing the sign-in intent`() = handset {
        timezone = "Mars/Olympus"
        server.reject(REGISTER, 400, "invalid_request")
        providerToken = null
        start()
        turn { identify("A") }
        turn { rotate(ORIGINAL) }
        assertEquals(listOf(REGISTER, REGISTER, LINK), calls.map { it.op })
        val (first, retry, link) = calls
        assertTrue("metadata" in first.fields)
        assertFalse("metadata" in retry.fields)
        assertNotEquals(first.key, retry.key)
        assertEquals(first.deviceId, retry.deviceId)
        assertEquals(true, retry.fields.flag("startLinkIntent"))
        assertEquals(retry.key, link.fields.text("intentRequestId"))
        assertEquals(Link.Linked("A", true), state.linkState)
        start()
        assertTrue(server.calls(TOKEN).isEmpty())
    }

    @Test fun `token fallback uses a fresh key and retries metadata only after it changes`() = handset {
        start()
        timezone = "Mars/Olympus"
        server.reject(TOKEN, 400, "invalid_request")
        turn { rotate() }
        val updates = server.calls(TOKEN)
        assertEquals(2, updates.size)
        assertNotEquals(updates[0].key, updates[1].key)
        assertTrue("metadata" in updates.first().fields)
        assertFalse("metadata" in updates.last().fields)
        assertEquals(ROTATED, device.token)
        turn { engine.wake() }
        assertEquals(2, server.calls(TOKEN).size)
        timezone = "Asia/Kolkata"
        turn { engine.wake() }
        assertEquals(3, server.calls(TOKEN).size)
        assertTrue("metadata" in calls.last().fields)
    }

    @Test fun `invalid request even without metadata backs off instead of looping`() = handset {
        server.reject(REGISTER, 400, "invalid_request", count = 2)
        start()
        assertEquals(2, calls.size)
        assertNull(state.server)
        assertTrue(state.wait(Pool.REGISTRATION, time) > 0)
        advance(10_000)
        assertEquals(Link.Guest, state.linkState)
    }

    private fun MobileAcceptanceHarness.assertRegistrationCancelled() {
        val registration = calls.first()
        val cancel = server.calls(UNLINK).single()
        assertEquals(0L, cancel.request.linkVersion)
        assertEquals(registration.key, cancel.request.cancelIntent)
        assertEquals(registration.deviceId, cancel.deviceId)
        assertEquals("guest", device.state)
        assertEquals(Link.Guest, state.linkState)
        assertTrue(server.calls(LINK).isEmpty() && server.calls(LINK_INTENT).isEmpty())
        assertTrue(result(consent()) is Subscription.Loaded)
    }

    @Test fun `logout after commit but before the registration callback applies cancels version zero`() = handset {
        server.hold(REGISTER)
        signedInStart()
        assertTrue(server.complete(calls.single()).success)
        assertNull(state.server)
        turn { logout() }
        assertRegistrationCancelled()
    }

    @Test fun `logout probes a committed signed-in registration whose reply was dropped`() = handset {
        server.drop(REGISTER)
        signedInStart()
        assertEquals("link_pending", device.state)
        assertNull(state.server)
        logout()
        assertNull(disk.user)
        assertEquals(Link.Unlinking, disk.linkState)
        start() // die immediately after the synchronous logout
        advance(60_000)
        assertEquals(calls.first().key, server.calls(STATE).first().fields.text("requestId"))
        assertEquals(1, server.calls(REGISTER).size)
        assertRegistrationCancelled()
    }

    @Test fun `an early 401 during logout replays the original signed-in POST even if it commits late`() {
        for (originalWins in listOf(true, false)) handset {
            server.hold(REGISTER)
            signedInStart()
            val original = calls.single()
            server.hold(REGISTER)
            turn { logout() }
            advance(60_000)
            val probe = server.calls(STATE).first()
            assertEquals(original.key, probe.fields.text("requestId"))
            assertEquals("installation_invalid", probe.answer?.code)
            assertEquals(Link.Unlinking, state.linkState)
            val replay = server.calls(REGISTER)[1]
            assertEquals(original.key, replay.key)
            assertEquals(original.digest, replay.digest)
            val order = if (originalWins) listOf(original, replay) else listOf(replay, original)
            for (call in order) turn { server.complete(call) }
            assertEquals(listOf("applied", "duplicate"), order.map { it.answer?.outcome })
            assertRegistrationCancelled()
        }
    }

    @Test fun `probe failure cannot resolve logout while a signed-in registration can still land`() = handset {
        server.hold(REGISTER)
        signedInStart()
        val original = calls.single()
        server.reject(STATE, 429, "rate_limited", 60)
        turn { logout() }
        assertEquals(429, server.calls(STATE).single().answer?.status)
        turn { server.complete(original) }
        start()
        advance(59_999)
        assertEquals(Link.Unlinking, state.linkState)
        assertEquals("link_pending", device.state)
        assertEquals(1, server.calls(STATE).size)
        advance(1)
        assertRegistrationCancelled()
    }

    @Test fun `wipe rechecks a late registration without ever replaying it`() = handset {
        server.hold(REGISTER)
        signedInStart()
        val original = calls.single()
        turn { wipe() }
        assertEquals("installation_invalid", server.calls(STATE).first().answer?.code)
        assertEquals(Deletion.Pending, state.deletionStatus)
        assertTrue(server.complete(original).success)
        start()
        advance(60_000)
        assertTrue(server.device(checkNotNull(original.deviceId)).revoked)
        assertEquals(Deletion.Confirmed, state.deletionStatus)
        assertEquals(1, server.calls(REGISTER).size)
        assertTrue(server.calls(LINK).isEmpty())
    }

    @Test fun `lost link reply is recovered by receipt even after the JWT expires`() = handset {
        start()
        server.drop(LINK)
        turn { identify("A") }
        assertEquals("A", device.user)
        server.expired += jwt("A")
        start()
        advance(60_000)
        val link = server.calls(LINK).single()
        assertTrue(server.calls(STATE).any { it.fields.text("requestId") == link.key })
        assertEquals(Link.Linked("A", true), state.linkState)
        assertTrue(failures.isEmpty())
    }

    @Test fun `lost link reply followed by logout never replays the old link`() = handset {
        start()
        server.drop(LINK)
        turn { identify("A") }
        assertEquals("A", device.user)
        turn { logout() }
        advance(60_000)
        assertEquals(1, server.calls(LINK).size)
        assertEquals("guest", device.state)
        assertEquals(Link.Guest, state.linkState)
    }

    @Test fun `a link that won the race with logout cannot be adopted by a new session of the same user`() = handset {
        start()
        server.hold(LINK)
        turn { identify("A") }
        val stale = server.calls(LINK).single()
        logout()
        identify("A")
        assertTrue(server.complete(stale).success)
        start() // only the old LINK receipt and the new session survived
        assertEquals("A", device.user)
        assertNotEquals(stale.key, device.link)
        assertEquals(2, server.calls(LINK_INTENT).size)
        assertEquals(Link.Linked("A", true), state.linkState)
    }

    @Test fun `a hold arriving after a guest probe heals on the next foreground read`() = handset {
        start()
        server.hold(LINK_INTENT)
        turn { identify("A") }
        val late = server.calls(LINK_INTENT).single()
        logout()
        start()
        assertEquals("guest", device.state)
        assertTrue(server.complete(late).success)
        assertEquals("link_pending", device.state)
        advance(16 * 60_000L)
        turn { engine.foreground() }
        assertEquals(late.key, server.calls(UNLINK).single().request.cancelIntent)
        assertEquals("guest", device.state)
        assertTrue(server.calls(LINK).isEmpty())
    }

    @Test fun `an old rotation receipt alongside a newer token version does not acknowledge our token`() = handset {
        start()
        server.drop(TOKEN)
        turn { rotate() }
        device.rotate("competing-address")
        advance(60_000)
        val rotations = server.calls(TOKEN)
        assertEquals(listOf(1L, 3L), rotations.take(2).map { it.fields.version("expectedTokenVersion") })
        assertNotEquals(rotations.first().key, rotations[1].key)
        assertEquals(ROTATED, device.token)
        assertEquals(device.tokenVersion, state.server?.tokenVersion)
    }

    @Test fun `a stale unlink version forces a read and a new conditional delete`() = handset {
        start()
        result(identify("A"))
        val version = device.linkVersion
        device.identity("eeeeeeee-1111-4111-8111-111111111111", null, null, false)
        turn { logout() }
        advance(60_000)
        val deletes = server.calls(UNLINK)
        assertEquals(listOf(version, version + 1), deletes.map { it.request.linkVersion })
        assertEquals("stale_link", deletes.first().answer?.code)
        assertNotEquals(deletes.first().key, deletes.last().key)
        assertEquals(listOf(UNLINK, STATE, UNLINK), calls.takeLast(3).map { it.op })
        assertEquals("guest", device.state)
    }

    @Test fun `reusing a verified link does not report verification of a replacement JWT`() = handset {
        start()
        assertEquals(Identify.Linked(true), result(identify("A")))
        val requestId = device.link
        assertEquals(Identify.ReusedLink, result(identify("A", jwt("wrong-subject"))))
        turn { engine.setJwt("A", jwt("replacement")) }
        assertEquals(Link.Linked("A", true), state.linkState)
        assertEquals(1, server.calls(LINK).size)
        turn { logout() }
        assertEquals(Identify.Linked(true), result(identify("A")))
        assertNotEquals(requestId, device.link)
    }

    @Test fun `a fresh JWT upgrades an unverified link through identify or setJwt`() {
        for (setter in listOf(false, true)) handset {
            server.policy = FakeMobileServer.Policy.WARN
            answer = { null }
            start()
            assertEquals(Identify.Linked(false, JwtError.MISSING), result(identify("A", null)))
            server.policy = FakeMobileServer.Policy.ENFORCE
            val before = calls.size
            assertEquals(Identify.ReusedLink, result(identify("A", null)))
            turn { engine.setJwt("B", jwt("B")) }
            assertEquals(before, calls.size)
            if (setter) turn { engine.setJwt("A", jwt("A")) }
            else assertEquals(Identify.Linked(true), result(identify("A")))
            assertEquals(listOf(LINK_INTENT, LINK), calls.drop(before).map { it.op })
            assertTrue(device.verified)
            assertEquals(Link.Linked("A", true), state.linkState)
        }
    }

    @Test fun `verification off never retries a JWT already tried in this session`() = handset {
        server.policy = FakeMobileServer.Policy.OFF
        start()
        assertEquals(Identify.Linked(false), result(identify("A")))
        assertEquals(Identify.ReusedLink, result(identify("A")))
        turn { engine.setJwt("A", jwt("A")) }
        assertEquals(1, server.calls(LINK).size)
        turn { engine.setJwt("A", jwt("replacement")) }
        assertEquals(Identify.ReusedLink, result(identify("A", jwt("replacement"))))
        assertEquals(Identify.ReusedLink, result(identify("A")))
        assertEquals(2, server.calls(LINK).size)
        turn { logout() }
        assertEquals(Identify.Linked(false), result(identify("A", null)))
        assertEquals(Identify.Linked(false), result(identify("A", jwt("replacement"))))
    }

    @Test fun `a cold start retries a persisted rejection via the handler once per launch`() = handset {
        start()
        answer = { null }
        assertEquals(Identify.AuthenticationFailed(JwtError.MISSING), result(identify("A", null)))
        assertEquals(JwtError.MISSING, disk.authBlock)
        start()
        turn { engine.foreground() }
        advance(600_000)
        assertEquals(2, server.calls(LINK).size)
        val requests = authRequests.size
        answer = ::jwt
        start()
        assertEquals(requests + 1, authRequests.size)
        assertEquals(Link.Linked("A", true), state.linkState)
        assertNull(disk.authBlock)
    }

    @Test fun `cold start notifies the inbox when the acknowledged provider token arrives`() = handset {
        start()
        result(identify("A"))
        providerToken = null
        start()
        assertNull(engine.inboxScope().fence)
        val before = fenceChanges
        turn { fetches.single()(ORIGINAL) }
        assertNotNull(engine.inboxScope().fence)
        turn { rotate(ORIGINAL) }
        assertEquals(before + 1, fenceChanges)
        assertTrue(server.calls(TOKEN).isEmpty())
    }

    @Test fun `a rejected JWT can refresh once and a missing JWT blocks only linking`() = handset {
        start()
        assertEquals(Identify.Linked(true), result(identify("A", jwt("wrong"))))
        assertEquals(listOf(jwt("wrong"), jwt("A")), server.calls(LINK).map { it.request.jwt })
        assertEquals(listOf("A"), authRequests)
        answer = { null }
        assertEquals(Identify.AuthenticationFailed(JwtError.MISSING), result(identify("B", null)))
        assertEquals(Link.Pending("B", JwtError.MISSING), state.linkState)
        assertEquals("link_pending", device.state)
        turn { rotate() }
        assertEquals(ROTATED, device.token)
        assertTrue(result(consent("P")) is Subscription.Loaded)
        turn { engine.setJwt("B", jwt("B")) }
        assertEquals(Link.Linked("B", true), state.linkState)
        assertEquals("B", device.user)
    }

    @Test fun `warning links without verification or an automatic retry`() = handset {
        server.policy = FakeMobileServer.Policy.WARN
        answer = { null }
        start()
        assertEquals(Identify.Linked(false, JwtError.MISSING), result(identify("A", null)))
        turn { engine.foreground() }
        assertEquals(Disposition.ACCEPTED_WITH_WARNING, failures.single().disposition)
        assertEquals(1, server.calls(LINK).size)
        assertFalse(device.verified)
    }

    @Test fun `logout fences a delayed JWT callback even on immediate same-user sign-in`() = handset {
        start()
        holdAuth = true
        val first = identify("A", null)
        drain()
        val old = callbacks.single()
        val seq = state.userSeq
        logout()
        val next = identify("A")
        old.onJwt(jwt("stale"))
        assertEquals(Identify.Superseded, result(first))
        assertEquals(Identify.Linked(true), result(next))
        assertTrue(state.userSeq > seq)
        assertEquals(jwt("A"), server.calls(LINK).single().request.jwt)
        assertTrue(failures.isEmpty())
    }

    @Test fun `token rotation recovers after eight throttles without another provider event`() = handset {
        start()
        server.reject(TOKEN, 429, "rate_limited", 1, count = 8)
        turn { rotate() }
        advance(600_000)
        assertEquals(9, server.calls(TOKEN).size)
        assertEquals(ROTATED, device.token)
        assertNotNull(state.ack)
    }

    @Test fun `eight transient failures do not stop automatic recovery of an account switch`() {
        for (status in listOf(0, 429, 503)) handset {
            start()
            result(identify("C"))
            when (status) {
                0 -> {
                    server.reject(LINK_INTENT, 0, "offline")
                    server.reject(STATE, 0, "offline", count = 7)
                }
                429 -> server.reject(LINK_INTENT, 429, "rate_limited", 1, count = 8)
                503 -> server.reject(LINK, 503, "verification_unavailable", 1, count = 8)
            }
            assertEquals(Identify.Deferred("retry"), result(identify("A")))
            advance(600_000)
            assertEquals(8, calls.count { it.answer?.status == status })
            assertEquals("A", device.user)
            assertEquals(Link.Linked("A", true), state.linkState)
        }
    }

    @Test fun `explicit host activity re-arms the definitive rejection budget`() {
        for (event in listOf("foreground", "identify", "setJwt")) handset {
            start()
            server.reject(LINK_INTENT, 403, "mobile_not_enabled", count = 8)
            turn { identify("A") }
            advance(600_000)
            assertEquals(8, server.calls(LINK_INTENT).size)
            assertEquals("guest", device.state)
            turn {
                when (event) {
                    "foreground" -> engine.foreground()
                    "identify" -> identify("A")
                    "setJwt" -> engine.setJwt("A", jwt("A"))
                }
            }
            assertEquals(Link.Linked("A", true), state.linkState)
        }
    }

    @Test fun `a throttled cold start probe does not delay logout or wipe`() {
        for (erase in listOf(false, true)) handset {
            start()
            result(identify("A"))
            val original = device
            server.reject(STATE, 429, "rate_limited", 60)
            start()
            assertTrue(state.probe)
            assertEquals(60_000L, state.wait(Pool.STANDARD, time))
            val now = time
            turn { if (erase) wipe() else logout() }
            assertEquals(now, server.calls(if (erase) WIPE else UNLINK).single().at)
            if (erase) assertTrue(original.revoked) else assertEquals("guest", original.state)
        }
    }

    @Test fun `a backward clock correction drops impossible floors but preserves a one day floor`() = handset {
        start()
        val floors = mapOf(Pool.STANDARD to time + 30 * DAY, Pool.HOLD to time + DAY)
        assertTrue(disk.copy(retryAt = floors).write(files))
        start()
        assertEquals(mapOf(Pool.HOLD to time + DAY), disk.retryAt)
        turn { rotate() }
        assertEquals(ROTATED, device.token)
    }

    @Test fun `verification outage allows immediate rotation and profile read while link waits`() = handset {
        start()
        server.reject(LINK, 503, "verification_unavailable", 300)
        turn { identify("A") }
        assertTrue(state.retryAt.getValue(Pool.VERIFICATION) > time)
        assertNull(state.authBlock)
        turn { rotate() }
        assertEquals(ROTATED, device.token)
        assertTrue(result(consent("P")) is Subscription.Loaded)
        assertEquals(time, server.calls(PROFILE_READ).single().at)
        assertEquals(1, server.calls(LINK).size)
        advance(300_000)
        assertEquals(Link.Linked("A", true), state.linkState)
        server.reject(LINK, 503, "verification_unavailable")
        turn { identify("B") }
        assertTrue(state.wait(Pool.VERIFICATION, time) in 500L..1_000L)
        advance(1_000)
        assertEquals(Link.Linked("B", true), state.linkState)
    }

    @Test fun `a throttled hold never rotates onto A and cannot delay logout or wipe`() {
        for (erase in listOf(false, true)) handset {
            start()
            result(identify("A"))
            val original = device
            server.reject(LINK_INTENT, 429, "rate_limited", 120)
            turn { identify("B") }
            turn { rotate() }
            assertTrue(disk.retryAt.getValue(Pool.HOLD) >= time + 120_000)
            assertEquals("A", original.user)
            assertEquals(ORIGINAL, original.token)
            assertTrue(server.calls(TOKEN).isEmpty())
            val now = time
            turn { if (erase) wipe() else logout() }
            assertEquals(now, server.calls(if (erase) WIPE else UNLINK).single().at)
            if (erase) assertTrue(original.revoked) else assertEquals("guest", original.state)
        }
    }

    @Test fun `a paused account switch unlinks A and keeps B until collection resumes`() = handset {
        start()
        result(identify("A"))
        turn { collection(false) }
        val before = calls.size
        turn { identify("B") }
        assertEquals(listOf(UNLINK), calls.drop(before).map { it.op })
        assertEquals("guest", device.state)
        assertEquals("B", disk.user)
        assertFalse(engine.pending)
        start()
        assertEquals("guest", device.state)
        turn { collection(true) }
        assertEquals("B", device.user)
    }

    @Test fun `identifying B preserves a throttled logout across restart with collection off`() = handset {
        start()
        result(identify("A"))
        turn { collection(false) }
        server.reject(UNLINK, 429, "rate_limited", 60)
        turn { logout() }
        turn { identify("B") }
        start()
        advance(59_999)
        assertEquals("A", device.user)
        assertTrue(engine.pending)
        assertEquals(1, server.calls(UNLINK).size)
        advance(1)
        assertEquals(2, server.calls(UNLINK).size)
        assertEquals("guest", device.state)
        assertEquals("B", disk.user)
        assertFalse(engine.pending)
    }

    @Test fun `a dropped switch logout is resolved by receipt before linking B`() = handset {
        start()
        result(identify("A"))
        turn { collection(false) }
        server.drop(UNLINK)
        turn { identify("B") }
        val unlink = server.calls(UNLINK).single()
        assertEquals(unlink.key, disk.inFlight?.key)
        assertEquals("guest", device.state)
        start()
        advance(1_000)
        assertEquals(unlink.key, server.calls(STATE).single().fields.text("requestId"))
        assertFalse(engine.pending)
        assertEquals("B", disk.user)
        turn { collection(true) }
        assertEquals("B", device.user)
        assertEquals(1, server.calls(UNLINK).size)
    }

    @Test fun `pausing a throttled switch schedules cleanup without waiting for the hold budget`() = handset {
        start()
        result(identify("A"))
        server.reject(LINK_INTENT, 429, "rate_limited", 60)
        turn { identify("B") }
        assertEquals("A", device.user)
        start()
        turn { collection(false) }
        assertEquals(listOf(true), enqueued)
        assertEquals("guest", device.state)
        advance(60_000)
        assertEquals("guest", device.state)
        turn { collection(true) }
        assertEquals("B", device.user)
    }

    @Test fun `pausing while the switch intent commits preserves the new intent`() = handset {
        start()
        result(identify("A"))
        server.hold(LINK_INTENT)
        turn { identify("B") }
        val intent = calls.last()
        turn { collection(false) }
        turn { server.complete(intent) }
        start()
        assertTrue(disk.ownsIntent)
        assertFalse(engine.pending)
        assertTrue(server.calls(UNLINK).isEmpty())
        turn { collection(true) }
        assertEquals(intent.key, server.calls(LINK).last().fields.text("intentRequestId"))
        assertEquals("B", device.user)
    }

    @Test fun `a paused same-user JWT upgrade leaves the existing link in place`() = handset {
        server.policy = FakeMobileServer.Policy.OFF
        start()
        result(identify("A", null))
        turn { collection(false) }
        turn { engine.setJwt("A", "fresh.jwt.value") }
        assertFalse(state.linked)
        start()
        assertFalse(engine.pending)
        assertTrue(server.calls(UNLINK).isEmpty())
        assertEquals("A", device.user)
    }

    @Test fun `a rejected unlink defers unsubscribe but cannot block a later link version`() = handset {
        start()
        result(identify("A"))
        turn { collection(false) }
        server.reject(UNLINK, 400, "invalid_request")
        turn { identify("B") }
        val version = HightouchPushConsentVersion.fromExternal("choice")
        assertEquals(Subscription.Deferred("unlinking"), result(consent("B", status = UNSUBSCRIBED, version = version)))
        assertTrue(server.calls(PROFILE_UPDATE).isEmpty())
        turn { collection(true) }
        assertEquals("B", device.user)
        turn { collection(false) }
        turn { identify("C") }
        assertEquals("guest", device.state)
        assertEquals("C", disk.user)
    }

    @Test fun `a new link version still respects the server safety rate limit`() = handset {
        start()
        result(identify("A"))
        turn { collection(false) }
        server.reject(UNLINK, 429, "rate_limited", 60)
        turn { identify("B") }
        turn { collection(true) }
        assertEquals("B", device.user)
        turn { logout() }
        advance(59_999)
        assertEquals("B", device.user)
        assertEquals(1, server.calls(UNLINK).size)
        advance(1)
        assertEquals("guest", device.state)
    }

    @Test fun `a lost token reply and throttled probe do not delay logout or a paused switch`() {
        for (switch in listOf(false, true)) handset {
            start()
            result(identify("A"))
            server.drop(TOKEN)
            turn { rotate() }
            server.reject(STATE, 429, "rate_limited", 60)
            advance(1_000)
            assertTrue(state.wait(Pool.STANDARD, time) > 0)
            turn { collection(false) }
            turn { if (switch) identify("B") else logout() }
            assertEquals("guest", device.state)
            assertEquals(ROTATED, device.token)
            assertEquals(if (switch) "B" else null, disk.user)
            assertFalse(engine.pending)
        }
    }

    @Test fun `safety retry after survives restart and runs when the floor expires`() = handset {
        start()
        result(identify("A"))
        server.reject(UNLINK, 429, "rate_limited", 60)
        turn { logout() }
        assertEquals(time + 60_000, disk.retryAt[Pool.SAFETY])
        start()
        advance(59_999)
        assertEquals(1, server.calls(UNLINK).size)
        assertEquals("A", device.user)
        advance(1)
        assertEquals("guest", device.state)
        assertEquals(2, server.calls(UNLINK).size)
    }

    @Test fun `resume re-arms suspended safety work with KEEP even when offline`() {
        for (erase in listOf(false, true)) handset {
            start()
            result(identify("A"))
            enabled = false
            turn { if (erase) wipe() else logout() }
            assertTrue(enqueued.isEmpty())
            assertTrue(engine.pending)
            server.drop(if (erase) WIPE else UNLINK)
            enabled = true
            turn { engine.foreground() }
            assertEquals(listOf(false), enqueued)
            assertTrue(engine.pending)
            advance(60_000)
            assertFalse(engine.pending)
        }
    }

    @Test fun `registration throttling followed by restart keeps the requested user`() = handset {
        server.reject(REGISTER, 429, "rate_limited", 60)
        signedInStart()
        val id = calls.single().deviceId
        start()
        advance(60_000)
        assertEquals(id, state.deviceId)
        assertEquals("A", device.user)
        assertEquals(listOf(REGISTER, REGISTER, LINK), calls.map { it.op })
    }

    @Test fun `repeated conflicts probe but never spin or park logout`() = handset {
        start()
        result(identify("A"))
        server.reject(UNLINK, 409, "stale_link", count = 2)
        turn { logout() }
        assertTrue(engine.pending)
        assertEquals(2, server.calls(UNLINK).size)
        assertEquals(2, server.calls(STATE).size)
        advance(10_000)
        assertEquals("guest", device.state)
    }

    @Test fun `a throttled registration replay does not erase evidence of an earlier POST`() = handset {
        server.hold(REGISTER)
        signedInStart()
        val original = calls.single()
        server.reject(REGISTER, 429, "rate_limited", 10)
        turn { logout() }
        assertEquals(original.key, disk.inFlight?.key)
        assertEquals(Link.Unlinking, disk.linkState)
        turn { server.complete(original) }
        advance(10_000)
        assertRegistrationCancelled()
    }

    @Test fun `kill switch holds durable logout and wipe until a resume or worker wake`() {
        for (erase in listOf(false, true)) handset {
            start()
            result(identify("A"))
            val original = device
            val count = calls.size
            enabled = false
            if (erase) wipe() else logout()
            assertNull(disk.user)
            assertEquals(erase, disk.wipe)
            start()
            turn { engine.safetyWake() }
            assertTrue(engine.pending)
            assertEquals(count, calls.size)
            assertEquals("A", original.user)
            enabled = true
            turn { if (erase) engine.safetyWake() else engine.foreground() }
            if (erase) assertTrue(fetches.isEmpty())
            if (erase) {
                assertTrue(original.revoked)
                assertEquals(Deletion.Confirmed, disk.deletionStatus)
            } else {
                assertEquals("guest", original.state)
                assertEquals(Link.Guest, state.linkState)
            }
        }
    }

    @Test fun `collection off persists across launch but still permits logout and unsubscribes`() = handset {
        start()
        result(identify("A"))
        turn { collection(false) }
        collecting = true // Simulate a lost asynchronous host preference write.
        start()
        assertTrue(state.collectionOff)
        turn { rotate() }
        turn { logout() }
        assertEquals("guest", device.state)
        assertEquals(ORIGINAL, device.token)
        val prepared = (result(consent("P", prepare = true)) as Subscription.Prepared).version
        val refused = Subscription.Unavailable(Reason.DATA_COLLECTION_DISABLED)
        assertEquals(refused, result(consent("P")))
        assertEquals(refused, result(consent("P", status = SUBSCRIBED, version = prepared)))
        assertTrue(result(consent("P", status = UNSUBSCRIBED, version = prepared)) is Subscription.Saved)
        val guest = (result(consent()) as Subscription.Loaded).subscription.version
        assertEquals(refused, result(consent(status = SUBSCRIBED, version = guest)))
        assertTrue(result(consent(status = UNSUBSCRIBED, version = guest)) is Subscription.Saved)
        turn { collection(true) }
        assertEquals(ROTATED, device.token)
    }

    @Test fun `guest logout preserves choices while ending a linked session restores defaults`() = handset {
        start()
        val guest = (result(consent()) as Subscription.Loaded).subscription
        assertTrue(result(consent(status = UNSUBSCRIBED, version = guest.version)) is Subscription.Saved)
        turn { logout() }
        assertTrue(server.calls(UNLINK).isEmpty())
        assertEquals(UNSUBSCRIBED, (result(consent()) as Subscription.Loaded).subscription.status)
        result(identify("A"))
        assertEquals(Subscription.NotGuest, result(consent()))
        turn { logout() }
        val fresh = (result(consent()) as Subscription.Loaded).subscription
        assertEquals(Source.DEFAULT, fresh.source)
        assertEquals(SUBSCRIBED, fresh.status)
    }

    @Test fun `version reuse fails locally but competing screens are resolved by the server`() = handset {
        start()
        val one = (result(consent()) as Subscription.Loaded).subscription.version
        val other = (result(consent()) as Subscription.Loaded).subscription.version
        assertTrue(result(consent(status = UNSUBSCRIBED, version = one)) is Subscription.Saved)
        assertEquals(Subscription.NeedsVersion(HightouchPushConsentVersionReason.ALREADY_USED),
            result(consent(status = SUBSCRIBED, version = one)))
        assertEquals(1, server.calls(GUEST_UPDATE).size)
        assertEquals(Subscription.StaleConsent, result(consent(status = SUBSCRIBED, version = other)))
        assertEquals(2, server.calls(GUEST_UPDATE).size)
        assertEquals("unsubscribed", device.choices.getValue(TOPIC).status)
    }

    @Test fun `lost consent reply is indeterminate and never replayed across relaunch`() = handset {
        start()
        val version = (result(consent()) as Subscription.Loaded).subscription.version
        server.drop(GUEST_UPDATE)
        val outcome = result(consent(status = UNSUBSCRIBED, version = version)) as Subscription.Indeterminate
        assertEquals(UNSUBSCRIBED, outcome.current?.status)
        start()
        advance(DAY)
        assertEquals(1, server.calls(GUEST_UPDATE).size)
        assertEquals(1, device.choices.getValue(TOPIC).writes)
    }

    @Test fun `profile credentials stay separate and a late rejection cannot cross logout`() = handset {
        start()
        result(identify("A"))
        assertTrue(result(consent("P", token = null)) is Subscription.Loaded)
        assertTrue(result(consent("A", token = null)) is Subscription.Loaded)
        assertEquals(listOf("P"), authRequests)
        assertEquals(listOf(jwt("P"), jwt("A")), server.calls(PROFILE_READ).map { it.request.jwt })
        server.hold(PROFILE_READ)
        val pending = consent("P", token = jwt("wrong"))
        drain()
        val held = calls.last()
        logout()
        server.complete(held)
        assertEquals(Subscription.Superseded, result(pending))
        assertTrue(failures.isEmpty())
        assertEquals("guest", device.state)
    }

    @Test fun `a late token fetch cannot undo a provider rotation`() = handset {
        providerToken = null
        start()
        val old = fetches.single()
        turn { rotate() }
        turn { old(ORIGINAL) }
        assertEquals(ROTATED, device.token)
        assertTrue(server.calls(TOKEN).isEmpty())
    }

    @Test fun `invalid installation cannot silently reclaim a token or revive the retired user`() = handset {
        start()
        result(identify("A"))
        val old = (installations.read() as CredentialResult.Found).credential
        device.revoked = true
        turn { rotate() }
        assertEquals(listOf(Reset.INVALID_CREDENTIAL), resets)
        assertNull(state.user)
        assertEquals(1, server.calls(REGISTER).size)
        turn { rotate("fresh-token") }
        assertNotEquals(old.deviceId, state.deviceId)
        assertFalse(old.sameSecret((installations.read() as CredentialResult.Found).credential))
        assertEquals("guest", device.state)
        assertEquals("fresh-token", device.token)
    }

    @Test fun `state loss with a surviving credential defaults to guest and detaches the old user`() = handset {
        start()
        result(identify("A"))
        val saved = (installations.read() as CredentialResult.Found).credential
        files.delete("${env.key}/state.json")
        providerToken = null
        start()
        assertEquals(saved.deviceId, state.deviceId)
        assertTrue(saved.matches((installations.read() as CredentialResult.Found).credential))
        assertEquals("guest", device.state)
        assertEquals(Link.Guest, state.linkState)
        assertEquals(1, server.calls(REGISTER).size)
    }

    @Test fun `inaccessible credential delays logout whereas permanent loss makes wipe fail explicitly`() = handset {
        start()
        result(identify("A"))
        val original = device
        installations.unavailable = CredentialResult.Inaccessible
        logout()
        start()
        assertEquals("A", original.user)
        assertTrue(engine.pending)
        installations.unavailable = null
        start()
        advance(60_000)
        assertEquals("guest", original.state)
        installations.forgetKey()
        wipe()
        start()
        assertEquals(Deletion.Failed("credential_lost"), state.deletionStatus)
        assertFalse(original.revoked)
    }

    @Test fun `failed state or credential writes cannot hand off a registration`() {
        for (name in listOf("state.json", "credential.bin")) handset {
            files.denied += "${env.key}/$name"
            start()
            turn { engine.wake() }
            assertTrue(calls.isEmpty())
        }
    }

    @Test fun `wipe before any registration finishes locally and keeps collection disabled`() = handset {
        providerToken = null
        start()
        turn { wipe() }
        providerToken = ORIGINAL
        start()
        assertTrue(calls.isEmpty())
        assertTrue(state.collectionOff)
        assertEquals(Deletion.Confirmed, state.deletionStatus)
        turn { collection(true) }
        assertEquals("guest", device.state)
    }

    @Test fun `lost wipe reply recovers the same revocation receipt and deletes the credential`() = handset {
        start()
        val original = device
        server.drop(WIPE)
        turn { wipe() }
        assertTrue(original.revoked)
        assertEquals(Deletion.Pending, disk.deletionStatus)
        // Simulate an upgrade with an old credential and a pending wipe on disk.
        val saved = (installations.read() as CredentialResult.Found).credential
        val legacy = saved.plaintext().decodeToString().dropLast(1) + ""","generation":"${saved.deviceId}"}"""
        val restored = (InstallationCredential.parse(legacy.encodeToByteArray()) as CredentialResult.Found).credential
        assertTrue(installations.delete())
        assertTrue(installations.write(restored))
        start()
        advance(60_000)
        val deletes = server.calls(WIPE)
        assertTrue(deletes.all { saved.matches(requireNotNull(it.request.credential)) })
        assertEquals(listOf("applied", "duplicate"), deletes.map { it.answer?.outcome })
        assertEquals(1, deletes.map { it.key }.distinct().size)
        assertEquals(1, deletes.map { it.digest }.distinct().size)
        assertEquals(Deletion.Confirmed, disk.deletionStatus)
        assertEquals(Deletion.Confirmed, deletions.last())
        assertEquals(CredentialResult.NotFound, installations.read())
        assertTrue(state.collectionOff)
    }

    /** Discover the actual effects after the caller gets control back. Crash on both sides
     * of every one, including dispatch, commit, delivery and publication of the new state. */
    @Test fun `durable logout and wipe survive every subsequent crash boundary`() {
        for (erase in listOf(false, true)) {
            fun run(cut: Int?): List<String> {
                val phone = MobileAcceptanceHarness()
                return with(phone) {
                    start()
                    result(identify("A"))
                    val original = device
                    if (erase) wipe() else logout()
                    val first = cuts.trace.size
                    cuts.target = cut?.plus(first)
                    try {
                        drain()
                        assertNull(cut, "Crash point was not reached")
                    } catch (_: CrashPoints.Death) {
                        cuts.reboot()
                        val orphans = calls.filter { it.answer == null }
                        start()
                        orphans.forEach(server::complete)
                        advance(60_000)
                    }
                    assertNull(state.user)
                    if (erase) {
                        assertTrue(original.revoked)
                        assertEquals(Deletion.Confirmed, disk.deletionStatus)
                        assertEquals(CredentialResult.NotFound, installations.read())
                    } else {
                        assertEquals("guest", original.state)
                        assertEquals(Link.Guest, state.linkState)
                    }
                    finish()
                    cuts.trace.drop(first)
                }
            }
            val baseline = run(null)
            assertTrue(baseline.isNotEmpty())
            baseline.forEachIndexed { index, label ->
                try {
                    assertEquals(label, run(index)[index])
                } catch (error: Throwable) {
                    throw AssertionError("erase=$erase cut=$index $label", error)
                }
            }
        }
    }

    @Test fun `random host changes crashes and reordered commits converge on the last durable identity and token`() {
        repeat(64) { seed ->
            val phone = MobileAcceptanceHarness()
            try {
                with(phone) {
                    val random = Random(seed)
                    start()
                    var user: String? = null
                    var token = ORIGINAL
                    fun release() {
                        val held = calls.filter { it.answer == null }
                        if (held.isNotEmpty()) turn { server.complete(held.random(random)) }
                    }
                    fun invariant() {
                        assertEquals(user, state.user)
                        assertEquals(user, disk.user)
                        if (state.linked) {
                            assertEquals(user, device.user)
                            assertEquals(device.link, state.server?.linkRequestId)
                        }
                    }
                    repeat(18) { index ->
                        val op = listOf(LINK_INTENT, LINK, TOKEN, UNLINK).random(random)
                        when (random.nextInt(5)) {
                            0 -> server.hold(op)
                            1 -> server.drop(op)
                        }
                        when (random.nextInt(8)) {
                            0, 1, 2 -> {
                                user = listOf("A", "B", "C").random(random)
                                identify(checkNotNull(user))
                            }
                            3 -> { user = null; logout() }
                            4 -> { token = "provider-$index"; rotate(token) }
                            5 -> release()
                            6 -> start()
                            else -> advance(60_000)
                        }
                        if (random.nextInt(4) == 0) start() else drain()
                        invariant()
                    }
                    // Deliver abandoned writes in arbitrary order. A late guest hold may
                    // require the next foreground probe; do not reassert the host's identity.
                    repeat(12) {
                        release()
                        advance(60_000)
                        invariant()
                    }
                    advance(16 * 60_000L)
                    turn { engine.foreground() }
                    repeat(12) {
                        release()
                        advance(60_000)
                        invariant()
                    }
                    assertNull(state.inFlight)
                    assertEquals(user, device.user)
                    assertEquals(if (user == null) "guest" else "linked", device.state)
                    assertEquals(user != null, state.linked)
                    assertEquals(token, device.token)
                    assertEquals(1, server.calls(REGISTER).size)
                    finish()
                }
            } catch (error: Throwable) {
                throw AssertionError("seed=$seed calls=${phone.calls}", error)
            }
        }
    }
}
