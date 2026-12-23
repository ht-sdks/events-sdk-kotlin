package com.hightouch.analytics.kotlin.push

import com.hightouch.analytics.kotlin.core.InternalHightouchApi
import com.hightouch.analytics.kotlin.push.HightouchPushDataDeletionStatus as Deletion
import com.hightouch.analytics.kotlin.push.HightouchPushIdentifyResult as Identify
import com.hightouch.analytics.kotlin.push.HightouchPushLinkState as Link
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult as Consent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HightouchPushPublicTypesTest {
    private val user = "private-user-id"
    private val raw = "opaque-consent-version"
    private val error = HightouchPushJwtError.EXPIRED
    private val reason = HightouchPushUnavailableReason.CREDENTIAL_STORAGE

    @OptIn(InternalHightouchApi::class)
    @Test
    fun builderDefaultsSettersAndConstructor() {
        val legacy = HightouchPushConfig.Builder("legacy-id").build()
        assertNull(legacy.mobileRegion)
        assertNull(legacy.mobileBaseUrl)
        assertNull(legacy.authHandler)

        val region = HightouchMobileRegion.AWS_US_EAST_2
        val handler = object : HightouchPushAuthHandler {}
        val url = "https://hightouch.dev/v1/mobile"
        val builder = HightouchPushConfig.Builder("app", region)
            .setAuthHandler(handler)
            .setMobileBaseUrlOverride(url)
        val mobile = builder.build()
        val cleared = builder.setMobileRegion(null).setAuthHandler(null).setMobileBaseUrlOverride(null).build()
        assertSame(handler, mobile.authHandler)
        assertEquals(region, mobile.mobileRegion)
        assertEquals(url, mobile.mobileBaseUrl)
        assertNull(cleared.authHandler)
        assertNull(cleared.mobileRegion)
        assertNull(cleared.mobileBaseUrl)
        assertEquals(region, builder.setMobileRegion(region).build().mobileRegion)
    }

    @Test
    fun qaOverrideIsNotCallableFromJavaSource() {
        val extension = Class.forName("com.hightouch.analytics.kotlin.push.HightouchPushConfigKt")
            .getDeclaredMethod(
                "setMobileBaseUrlOverride",
                HightouchPushConfig.Builder::class.java,
                String::class.java,
            )
        assertTrue(extension.isSynthetic)
        assertTrue(HightouchPushConfig.Builder::class.java.methods
            .filter { it.name.contains("MobileBaseUrl") }.all { it.isSynthetic })
    }

    @Test
    fun handlerDefaultsAreJvmDefaultsAndAnswerNullSynchronously() {
        val handler = object : HightouchPushAuthHandler {}
        val answers = mutableListOf<String?>()
        handler.onJwtRequested(user, HightouchPushJwtRequestReason.Initial) { answers.add(it) }
        assertEquals(listOf<String?>(null), answers)
        handler.onAuthenticationFailed(failure())
        handler.onInstallationReset(HightouchPushInstallationResetReason.CREDENTIAL_LOST)
        handler.onDataDeletionStatusChanged(Deletion.Pending)
        assertEquals(4, HightouchPushAuthHandler::class.java.declaredMethods.count { it.isDefault })
    }

    @Test
    fun jwtErrorsExposeTheApiCodes() {
        assertEquals(
            mapOf(
                HightouchPushJwtError.MISSING to "jwt_missing",
                HightouchPushJwtError.INVALID to "jwt_invalid",
                HightouchPushJwtError.EXPIRED to "jwt_expired",
                HightouchPushJwtError.SUBJECT_MISMATCH to "jwt_subject_mismatch",
                HightouchPushJwtError.VERIFICATION_UNAVAILABLE to "verification_unavailable",
            ),
            HightouchPushJwtError.entries.associateWith { it.code },
        )
    }

    @Test
    fun verifiedLinksCannotCarryWarnings() {
        assertThrows(IllegalArgumentException::class.java) { Identify.Linked(true, error) }
        assertNull(Identify.Linked(false).warning)
    }

    @Test
    fun unknownRegionsRemainExplicitAndUnsupported() {
        assertEquals(MobileRegion.US_EAST_1, HightouchMobileRegion.AWS_US_EAST_1.supported)
        assertEquals(MobileRegion.US_EAST_2, HightouchMobileRegion.fromRawValue("aws-us-east-2").supported)
        val invalid = HightouchMobileRegion.fromRawValue("unknown")
        assertEquals("unknown", invalid.rawValue)
        assertNull(invalid.supported)
    }

    private fun failure() = HightouchPushAuthFailure(
        user, error, HightouchPushAuthFailure.Operation.LINK,
        HightouchPushAuthFailure.Disposition.REJECTED, true,
    )

    private fun publicValues(): List<Any> {
        val version = HightouchPushConsentVersion.fromExternal(raw)
        val subscription = HightouchPushSubscription(
            "topic", HightouchPushSubscriptionStatus.SUBSCRIBED,
            HightouchPushSubscription.Source.EXPLICIT, version,
        )
        return listOf(
            HightouchMobileRegion.fromRawValue(user), HightouchPushJwtRequestReason.Rejected(error), failure(),
            Link.Unavailable(reason), Link.Linked(user, true), Link.Pending(user, error), Link.Pending(user),
            Identify.Linked(true), Identify.Linked(false, error), Identify.ReusedLink, Identify.AuthenticationFailed(error),
            Identify.Deferred(user), Identify.Unavailable(reason), Deletion.Failed(user), Deletion.Unavailable(reason),
            version, subscription, Consent.Loaded(subscription), Consent.Saved(subscription), Consent.Prepared(version),
            Consent.SavedUnverified(error), Consent.SavedUnverified(null), Consent.Indeterminate(null),
            Consent.Indeterminate(subscription), Consent.NeedsVersion(HightouchPushConsentVersionReason.EXPIRED),
            Consent.AuthenticationFailed(error), Consent.Unavailable(reason), Consent.Deferred(user),
            Consent.Rejected(raw),
        )
    }

    @Test
    fun publicValuesCompareByContentWithoutDataClassMethodsOrSensitiveStrings() {
        val first = publicValues()
        assertEquals(first.size, first.toSet().size)
        for ((a, b) in first.zip(publicValues())) {
            assertEquals(a, b)
            assertEquals(a.hashCode(), b.hashCode())
            assertFalse(a.toString().contains(user))
            assertFalse(a.toString().contains(raw))
            assertFalse(a.javaClass.methods.any { it.name == "copy" || it.name.startsWith("component") })
        }
        assertNotEquals(Link.Linked(user, true), Link.Linked("$user ", true))
        assertNotEquals(Link.Linked(user, true), Link.Linked(user, false))
        assertEquals(HightouchMobileRegion.AWS_US_EAST_1, HightouchMobileRegion.fromRawValue("aws-us-east-1"))
    }

    @Test
    fun versionsKeepTheirOpaqueBindingInternal() {
        val binding = object : ConsentBinding {}
        val issued = HightouchPushConsentVersion.issued(raw, binding)
        val external = HightouchPushConsentVersion.fromExternal(raw)
        assertSame(binding, issued.binding)
        assertNull(external.binding)
        assertEquals(external, HightouchPushConsentVersion.fromExternal(raw))
        assertEquals(raw, external.rawValue)
        assertEquals(issued, HightouchPushConsentVersion.issued(raw, binding))
        assertNotEquals(issued, external)
        assertNotEquals(issued, HightouchPushConsentVersion.issued(raw, object : ConsentBinding {}))
        assertNotEquals(external, HightouchPushConsentVersion.fromExternal("other"))
        assertTrue(issued.javaClass.constructors.all { it.isSynthetic })
        assertFalse(issued.javaClass.methods.any { it.name.startsWith("getRawValue") && !it.isSynthetic })
    }
}
