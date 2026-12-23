package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult as Result
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus as Status
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason as Unavailable
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileResponse
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ConsentVersionsTest {
    @Test
    fun consentAvailabilityEveryCell() = runTest {
        val s = ConsentFixture(this).state
        val disabled = Result.Unavailable(Unavailable.SDK_DISABLED)
        val storage = Result.Unavailable(Unavailable.CREDENTIAL_STORAGE)
        val collection = Result.Unavailable(Unavailable.DATA_COLLECTION_DISABLED)
        val legacy = Result.Unavailable(Unavailable.MOBILE_API_NOT_CONFIGURED)
        val deletion = Result.Unavailable(Unavailable.DELETION_PENDING)
        val evidence = Result.Deferred("evidence_pending")
        val rate = Result.Deferred("rate_limited")
        fun check(row: String, state: ConsentSnapshot, expected: List<Result?>) {
            val actual = listOf(
                state.refusal(true, null, false),
                state.refusal(true, Status.SUBSCRIBED, false),
                state.refusal(true, Status.UNSUBSCRIBED, false),
                state.refusal(false, null, false),
                state.refusal(false, null, true),
                state.refusal(false, Status.SUBSCRIBED, false),
                state.refusal(false, Status.UNSUBSCRIBED, false),
            )
            assertEquals(expected, actual, row)
        }
        fun split(guest: Result?, profile: Result?) = List(3) { guest } + List(4) { profile }
        check("open", s, List(7) { null })
        check("kill switch", s.copy(enabled = false, wipePending = true), List(7) { disabled })
        check("engine off", s.copy(unavailable = Unavailable.CREDENTIAL_STORAGE), List(7) { storage })
        check("waiting on record", s.copy(recordReady = false), List(7) { storage })
        check("waiting on credential", s.copy(credentialReady = false), split(storage, null))
        check("inaccessible", s.copy(credentialInaccessible = true, credential = null), split(storage, null))
        check("collection", s.copy(collectionEnabled = false), listOf(null, collection, null, collection, null, collection, null))
        check("legacy", s.copy(unavailable = Unavailable.MOBILE_API_NOT_CONFIGURED), List(7) { legacy })
        check("wipe", s.copy(wipePending = true, logoutPending = true), split(Result.NotGuest, deletion))
        check("logout", s.copy(logoutPending = true, retired = true), split(Result.NotGuest, Result.Deferred("unlinking")))
        check("retired", s.copy(retired = true), split(Result.NotGuest, Result.Deferred("registration_required")))
        check("not confirmed", s.copy(guestLinkVersion = null), split(Result.NotGuest, null))
        check("desired", s.copy(userId = "U"), split(Result.NotGuest, null))
        check("pending", s.copy(linkPending = true), split(Result.NotGuest, null))
        check("probe", s.copy(evidencePending = true), listOf(null, evidence, evidence, null, null, null, null))
        check("standard", s.copy(standardLimited = true), listOf(rate, rate, null, rate, rate, rate, null))
        check("safety", s.copy(safetyLimited = true), listOf(null, null, rate, null, null, null, rate))
    }

    @Test
    fun guestHandleCannotCrossIdentityEpochs() = runTest {
        val f = ConsentFixture(this)
        val version = (f.consent.getGuestSubscription(f.topic) as Result.Loaded).subscription.version
        f.state = f.state.copy(identityEpoch = 3)
        assertEquals(Result.Superseded, f.consent.updateGuestSubscription(f.topic, Status.SUBSCRIBED, version))
        assertEquals(1, f.requests.size)
    }

    @Test
    fun preparedHandleCannotCrossSessionsEvenForSameUser() = runTest {
        val f = ConsentFixture(this).apply { session() }
        val version = (f.consent.prepareSubscriptionUpdate("U", f.topic) as Result.Prepared).version
        f.state = f.state.copy(sessionId = "again")
        assertEquals(Result.Superseded, f.consent.updateSubscription("U", f.topic, Status.UNSUBSCRIBED, version))
        assertEquals(1, f.requests.size)
        assertEquals(1, f.callbacks.size)
    }

    @Test
    fun serverDecidesVersionExpiryEvenIfLocalClockJumps() = runTest {
        val f = ConsentFixture(this)
        val version = (f.consent.getSubscription("P", f.topic) as Result.Loaded).subscription.version
        f.now += 86_400_000L
        f.respond = { MobileResponse(409, "stale_consent") }
        assertEquals(Result.StaleConsent, f.consent.updateSubscription("P", f.topic, Status.SUBSCRIBED, version))
        assertEquals(2, f.requests.size)
    }
}
