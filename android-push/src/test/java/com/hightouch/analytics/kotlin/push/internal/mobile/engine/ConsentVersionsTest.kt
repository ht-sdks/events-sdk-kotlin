package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushConsentVersion as Version
import com.hightouch.analytics.kotlin.push.HightouchPushConsentVersionReason as Reason
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult as Result
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus as Status
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason as Unavailable
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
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
    fun sdkVersionsBindExactSubjectTopicAndEpoch() = runTest {
        val f = ConsentFixture(this)
        val versions = ConsentVersions(f.clock)
        val s = f.state
        val slot = versions.slot(s, "P", f.topic)
        val profile = versions.issue("raw", s, slot)
        val guest = versions.slot(s, null, f.topic)
        val guestHandle = versions.issue("raw", s, guest)
        assertEquals(Reason.MISSING, versions.check(null, s, slot))
        assertEquals(Reason.MISMATCHED, versions.check(profile, s, guest))
        assertEquals(Reason.MISMATCHED, versions.check(profile, s, versions.slot(s, "p", f.topic)))
        assertEquals(Reason.MISMATCHED, versions.check(profile, s, versions.slot(s, "P", "another")))
        assertEquals(Reason.INVALIDATED, versions.check(profile, s.copy(sessionId = "new"), slot))
        assertEquals(Reason.INVALIDATED, versions.check(profile, s.copy(identityEpoch = 3), slot))
        assertEquals(Reason.INVALIDATED, versions.check(guestHandle, s.copy(identityEpoch = 4), guest))
        assertEquals(Reason.INVALIDATED, versions.check(guestHandle, s.copy(guestLinkVersion = 0), guest))
        assertEquals(Reason.INVALIDATED, versions.check(guestHandle, s.copy(installationGeneration = "other"), guest))
        assertNull(versions.check(profile, s, slot))
        assertNull(versions.check(guestHandle, s, guest))
        val second = versions.issue("raw", s, slot)
        assertNull(versions.check(second, s, slot, start = true))
        assertEquals(Reason.INVALIDATED, versions.check(profile, s, slot))
        assertNull(versions.check(second, s, slot))
        versions.consume(second)
        assertEquals(Reason.ALREADY_USED, versions.check(second, s, slot))
    }

    @Test
    fun externalBoundByIdentityAtFirstUseEvenAcrossEngines() = runTest {
        val f = ConsentFixture(this)
        val versions = ConsentVersions(f.clock)
        val slot = versions.slot(f.state, "P", f.topic)
        val external = Version.fromExternal("raw")
        assertEquals(Reason.MISMATCHED, versions.check(external, f.state, versions.slot(f.state, null, f.topic)))
        assertNull(versions.check(external, f.state, slot))
        val other = versions.slot(f.state, "Q", f.topic)
        assertEquals(Reason.MISMATCHED, versions.check(external, f.state, other))
        assertNull(versions.check(Version.fromExternal("raw"), f.state, other))
        versions.consume(external)
        assertEquals(Reason.ALREADY_USED, versions.check(external, f.state, slot))
        assertEquals(Reason.MISMATCHED, versions.check(external, f.state, other))
        val next = ConsentVersions(f.clock)
        assertEquals(Reason.INVALIDATED, next.check(external, f.state, next.slot(f.state, "P", f.topic)))
    }

    @Test
    fun ageLifetimeAndUnknownAgeFailClosed() = runTest {
        val f = ConsentFixture(this)
        val versions = ConsentVersions(f.clock)
        val slot = versions.slot(f.state, "P", f.topic)
        val version = versions.issue("raw", f.state, slot)
        f.now = f.now.copy(wall = 1, elapsed = f.now.elapsed + 86_399_999)
        assertNull(versions.check(version, f.state, slot))
        f.now = f.now.copy(elapsed = f.now.elapsed + 1)
        assertEquals(Reason.EXPIRED, versions.check(version, f.state, slot))
        f.now = f.now.copy(boot = 2)
        assertEquals(Reason.EXPIRED, versions.check(version, f.state, slot))
    }
}
