package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushConsentVersion as Version
import com.hightouch.analytics.kotlin.push.HightouchPushConsentVersionReason as VersionReason
import com.hightouch.analytics.kotlin.push.HightouchPushJwtError as Error
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult as Result
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus as Status
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason as Reason
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileResponse
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation
import com.hightouch.analytics.kotlin.push.internal.mobile.api.jsonObjectOrNull
import com.hightouch.analytics.kotlin.push.internal.mobile.api.text
import com.hightouch.analytics.kotlin.push.internal.mobile.api.version
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationCredential
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConsentCoordinatorTest {
    private suspend fun ConsentFixture.update(version: Version?, jwt: String? = null) =
        consent.updateSubscription("P", topic, Status.UNSUBSCRIBED, version, jwt)

    private suspend fun ConsentFixture.guestVersion() =
        (consent.getGuestSubscription(topic) as Result.Loaded).subscription.version

    @Test
    fun engineRefusalsPrecedeValidationButDynamicRefusalsDoNot() = runTest {
        val f = ConsentFixture(this)
        f.state = f.state.copy(enabled = false, unavailable = Reason.DELETION_PENDING)
        assertEquals(Result.Unavailable(Reason.SDK_DISABLED), f.consent.getSubscription("", "bad"))
        f.state = f.state.copy(enabled = true)
        assertEquals(Result.Unavailable(Reason.DELETION_PENDING), f.consent.getSubscription("", "bad"))

        f.state = f.state.copy(unavailable = null, collectionEnabled = false, standardLimited = true)
        assertEquals(Result.Unavailable(Reason.INVALID_USER_ID), f.consent.getSubscription("", "bad"))
        assertEquals(Result.Rejected("invalid_request"), f.consent.getGuestSubscription("bad"))
        assertEquals(Result.Deferred("rate_limited"), f.consent.getGuestSubscription(f.topic))
        f.state = f.state.copy(wipePending = true)
        assertEquals(Result.AuthenticationFailed(Error.INVALID), f.update(null, "bad"))
        assertEquals(Result.Unavailable(Reason.DELETION_PENDING), f.update(null))
        f.state = f.state.copy(credentialReady = false)
        f.onWait = { error("Invalid input must not wait for credential resolution") }
        assertEquals(Result.Rejected("invalid_request"), f.consent.getGuestSubscription("bad"))
        assertTrue(f.requests.isEmpty())
        assertTrue(f.callbacks.isEmpty())
    }

    @Test
    fun invalidPkidTopicJwtAndMissingVersionAreLocal() = runTest {
        val f = ConsentFixture(this)
        val version = Version.fromExternal("v")
        assertEquals(Result.Unavailable(Reason.INVALID_USER_ID), f.consent.getSubscription("\uFEFF", f.topic))
        assertEquals(Result.Rejected("invalid_request"), f.consent.getGuestSubscription(f.topic.uppercase()))
        assertEquals(Result.AuthenticationFailed(Error.INVALID), f.update(version, "a,b.c.d"))
        assertEquals(Result.NeedsVersion(VersionReason.MISSING), f.update(null))
        assertEquals(Result.NeedsVersion(VersionReason.MISMATCHED), f.consent.updateGuestSubscription(
            f.topic, Status.SUBSCRIBED, version,
        ))
        assertTrue(f.requests.isEmpty())
        assertTrue(f.callbacks.isEmpty())
        assertTrue(f.update(version) is Result.Saved)
    }

    @Test
    fun earlyGuestWaitsWithTimeoutAndProfileDoesNotNeedCredential() = runTest {
        val f = ConsentFixture(this)
        f.state = f.state.copy(credentialReady = false)
        f.onWait = { delay(11_000) }
        assertTrue(f.consent.getSubscription("P", f.topic) is Result.Loaded)
        assertEquals(0L, currentTime)
        assertEquals(Result.Unavailable(Reason.CREDENTIAL_STORAGE), f.consent.getGuestSubscription(f.topic))
        assertEquals(10_000L, currentTime)
        f.onWait = { guest ->
            assertTrue(guest)
            f.state = f.state.copy(credentialReady = true)
        }
        assertTrue(f.consent.getGuestSubscription(f.topic) is Result.Loaded)
        f.state = f.state.copy(credential = null, credentialInaccessible = true)
        assertTrue(f.consent.getSubscription("P", f.topic) is Result.Loaded)
    }

    @Test
    fun guestWriteUsesExactVersionsAndServerDecidesCompetingScreenStaleness() = runTest {
        val f = ConsentFixture(this)
        val a = f.guestVersion()
        val b = f.guestVersion()
        f.state = f.state.copy(evidencePending = true)
        assertEquals(Result.Deferred("evidence_pending"), f.consent.updateGuestSubscription(f.topic, Status.SUBSCRIBED, a))
        f.state = f.state.copy(evidencePending = false)
        val saved = f.consent.updateGuestSubscription(f.topic, Status.SUBSCRIBED, a) as Result.Saved
        assertEquals(Status.SUBSCRIBED, saved.subscription.status)
        assertEquals("v3", saved.subscription.version.rawValue)
        val request = f.requests.last()
        assertSame(f.credential, request.credential)
        assertNull(request.jwt)
        val fields = request.body!!.jsonObjectOrNull()!!
        assertEquals(8_000_000_001L, fields.version("expectedLinkVersion"))
        assertEquals("v1", fields.text("expectedConsentVersion"))
        assertEquals("subscribed", fields.text("consentStatus"))
        f.respond = { MobileResponse(409, "stale_consent") }
        assertEquals(Result.StaleConsent, f.consent.updateGuestSubscription(f.topic, Status.SUBSCRIBED, b))
        assertEquals("v2", f.requests.last().body!!.jsonObjectOrNull()!!.text("expectedConsentVersion"))
        assertEquals(Result.NeedsVersion(VersionReason.ALREADY_USED), f.consent.updateGuestSubscription(f.topic, Status.SUBSCRIBED, a))
        assertEquals(4, f.requests.size)
        assertTrue(f.callbacks.isEmpty())
    }

    @Test
    fun profileBlindUnsubscribeWithCollectionOffWarnsButNeverReadsForDisplay() = runTest {
        val f = ConsentFixture(this).apply { session() }
        f.state = f.state.copy(collectionEnabled = false)
        val prepared = f.consent.prepareSubscriptionUpdate("P", f.topic) as Result.Prepared
        assertNull(f.requests.single().credential)
        val disabled = Result.Unavailable(Reason.DATA_COLLECTION_DISABLED)
        assertEquals(disabled, f.consent.getSubscription("P", f.topic))
        assertEquals(disabled, f.consent.updateSubscription("P", f.topic, Status.SUBSCRIBED, prepared.version))
        f.respond = {
            MobileResponse.decode(it, 200, """{"requestId":"r","outcome":"accepted","warning":"jwt_missing","data":{}}""")
        }
        assertEquals(Result.SavedUnverified(Error.MISSING), f.update(prepared.version))
        assertEquals("P", f.failures.single().userId)
        assertEquals(listOf(false, true), f.pools)
        assertEquals(Result.NeedsVersion(VersionReason.ALREADY_USED), f.update(prepared.version))
        f.respond = { MobileResponse(0) }
        assertEquals(Result.Indeterminate(), f.update(Version.fromExternal("blind")))
        assertEquals(3, f.requests.size)
    }

    @Test
    fun rejectionRetriesSameChoiceOnceAndDoesNotTouchOtherSession() = runTest {
        val f = ConsentFixture(this).apply { session() }
        assertTrue(f.cache.setJwt("U", "session.jwt.value"))
        f.answer = { it.onJwt("token.${f.callbacks.size}.new") }
        f.respond = { MobileResponse(401, "jwt_expired") }
        val version = Version.fromExternal("choice")
        assertEquals(Result.AuthenticationFailed(Error.EXPIRED), f.update(version))
        assertEquals(listOf("P", "P"), f.subjects)
        assertEquals(listOf("token.1.new", "token.2.new"), f.requests.map { it.jwt })
        assertEquals(1, f.requests.map { it.body }.distinct().size)
        assertEquals("P", f.failures.single().userId)
        assertEquals("session.jwt.value", f.cache.link(f.state).initial(askIfMissing = false))
        f.respond = { f.success(it) }
        assertEquals(Result.NeedsVersion(VersionReason.ALREADY_USED), f.update(version, "third.jwt.value"))
        assertTrue(f.update(Version.fromExternal("new-choice"), "third.jwt.value") is Result.Saved)
        assertEquals("session.jwt.value", f.cache.link(f.state).initial(askIfMissing = false))
    }

    @Test
    fun versionIsSingleUseOnceDispatchedEvenOnRefusal() = runTest {
        val f = ConsentFixture(this)
        for ((response, expected) in listOf(
            MobileResponse(429) to Result.Deferred("rate_limited"),
            MobileResponse(503, "verification_unavailable") to Result.Deferred("retry"),
            MobileResponse(403, "forbidden") to Result.Rejected("forbidden"),
            MobileResponse(409, "stale_consent") to Result.StaleConsent,
        )) {
            f.respond = { response }
            val version = Version.fromExternal("choice")
            assertEquals(expected, f.update(version))
            assertEquals(Result.NeedsVersion(VersionReason.ALREADY_USED), f.update(version))
        }
        assertEquals(4, f.requests.size)
    }

    @Test
    fun twoQueuedCallsCanOnlyDispatchTheSameHandleOnce() = runTest {
        val f = ConsentFixture(this)
        val version = Version.fromExternal("choice")
        f.slot.lock()
        val first = async { f.update(version, "a.b.c") }
        val second = async { f.update(version, "a.b.c") }
        runCurrent()
        f.slot.unlock()
        assertTrue(first.await() is Result.Saved)
        assertEquals(Result.NeedsVersion(VersionReason.ALREADY_USED), second.await())
        assertEquals(1, f.requests.size)
    }

    @Test
    fun ambiguousWriteGetsOneRereadNoReplay() = runTest {
        val f = ConsentFixture(this)
        val version = Version.fromExternal("choice")
        f.respond = { if (it.operation == Operation.PROFILE_UPDATE) MobileResponse(503, "dependency_unavailable") else f.success(it) }
        val result = f.update(version, "a.b.c") as Result.Indeterminate
        assertEquals("v2", result.current?.version?.rawValue)
        assertEquals(listOf(Operation.PROFILE_UPDATE, Operation.PROFILE_READ), f.requests.map { it.operation })
        assertEquals(listOf(true, false), f.pools)
        assertTrue(f.requests.all { it.jwt == "a.b.c" && it.credential == null })
        assertEquals(Result.NeedsVersion(VersionReason.ALREADY_USED), f.update(version))
    }

    @Test
    fun gateRecheckedAfterHandlerAndInsideSharedNetworkSlot() = runTest {
        val f = ConsentFixture(this).apply { answer = {} }
        val version = Version.fromExternal("v")
        val pending = async { f.update(version) }
        runCurrent()
        f.state = f.state.copy(enabled = false)
        f.callbacks.single().onJwt("one.two.three")
        assertEquals(Result.Unavailable(Reason.SDK_DISABLED), pending.await())
        f.state = f.state.copy(enabled = true)
        f.atSlot = { f.state = f.state.copy(safetyLimited = true) }
        assertEquals(Result.Deferred("rate_limited"), f.update(version, "one.two.three"))
        assertTrue(f.requests.isEmpty())
        f.atSlot = {}
        f.state = f.state.copy(safetyLimited = false)
        assertTrue(f.update(version, "one.two.three") is Result.Saved)
    }

    @Test
    fun queuedGuestWriteChecksLoadedCredentialEvenWhenStateIdIsUnchanged() = runTest {
        val f = ConsentFixture(this)
        val version = f.guestVersion()
        f.slot.lock()
        val pending = async { f.consent.updateGuestSubscription(f.topic, Status.SUBSCRIBED, version) }
        runCurrent()
        f.state = f.state.copy(credential = InstallationCredential.mint(2))
        f.slot.unlock()
        assertEquals(Result.NotGuest, pending.await())
        assertEquals(listOf(Operation.GUEST_READ), f.requests.map { it.operation })
        assertTrue(!version.alreadyUsed)
    }

    @Test
    fun cancelledBeforeHandoffLeavesVersionUsableAfterHandoffFinishesAndSerializes() = runTest {
        val f = ConsentFixture(this)
        val version = Version.fromExternal("v")
        f.slot.lock()
        val cancelled = async { f.update(version) }
        runCurrent()
        cancelled.cancelAndJoin()
        f.slot.unlock()
        assertTrue(f.requests.isEmpty())
        val response = CompletableDeferred<MobileResponse>()
        f.respond = { response.await() }
        val dispatched = async { f.update(version) }
        runCurrent()
        dispatched.cancelAndJoin()
        val competing = async { f.update(version) }
        runCurrent()
        assertEquals(1, f.requests.size)
        response.complete(MobileResponse(429))
        assertEquals(Result.NeedsVersion(VersionReason.ALREADY_USED), competing.await())
        assertEquals(1, f.requests.size)
    }

    @Test
    fun staleLinkDoesNotFallBackAndIdentityChangesSupersedeLateResponses() = runTest {
        val f = ConsentFixture(this)
        f.respond = { MobileResponse(409, "stale_link") }
        assertEquals(Result.NotGuest, f.consent.getGuestSubscription(f.topic))
        f.respond = {
            f.state = f.state.copy(identityEpoch = 10)
            MobileResponse(401, "jwt_expired")
        }
        assertEquals(Result.Superseded, f.consent.getSubscription("P", f.topic, "a.b.c"))
        assertTrue(f.failures.isEmpty())
        assertEquals(2, f.requests.size)
    }
}
