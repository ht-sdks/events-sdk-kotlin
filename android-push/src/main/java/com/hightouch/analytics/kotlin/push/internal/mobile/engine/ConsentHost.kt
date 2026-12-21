package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult as Result
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus as Status
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason as Reason
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileRequest
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileResponse
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationCredential

internal interface ConsentHost {
    /** A coherent view including synchronous intents. Also called at delivery on main. */
    fun consentSnapshot(): ConsentSnapshot

    /** Await the initial record read, and, for guests only, the credential resolution. */
    suspend fun awaitConsentReady(guest: Boolean)

    /**
     * Reserve the same slot as lifecycle calls. Check [beforeSend] exactly once at handoff;
     * return null if refused. Apply pool floors, installation invalidation and guest stale_link
     * probes before releasing the slot. Only unsubscribes use the safety pool.
     */
    suspend fun sendConsent(request: MobileRequest, safety: Boolean, beforeSend: () -> Boolean): MobileResponse?
}

internal data class ConsentSnapshot(
    val environment: MobileEnvironment,
    val engineGeneration: Long,
    val identityEpoch: Long,
    val sessionId: String? = null,
    val userId: String? = null,
    val installationGeneration: String? = null,
    val credential: InstallationCredential? = null,
    /** Non-null only for a confirmed guest with no pending or uncertain link intent. */
    val guestLinkVersion: Long? = null,
    val enabled: Boolean = true,
    val collectionEnabled: Boolean = true,
    val unavailable: Reason? = null,
    val recordReady: Boolean = true,
    val credentialReady: Boolean = true,
    val credentialInaccessible: Boolean = false,
    val wipePending: Boolean = false,
    val logoutPending: Boolean = false,
    val retired: Boolean = false,
    val evidencePending: Boolean = false,
    val standardLimited: Boolean = false,
    val safetyLimited: Boolean = false,
    val linkPending: Boolean = false,
) {
    override fun toString() = "ConsentSnapshot"

    fun sameIdentity(other: ConsentSnapshot) =
        environment.key == other.environment.key && engineGeneration == other.engineGeneration &&
            identityEpoch == other.identityEpoch

    fun sameSession(other: ConsentSnapshot) =
        sameIdentity(other) && userId == other.userId && sessionId == other.sessionId

    fun ready(guest: Boolean) = recordReady && (!guest || credentialReady)

    fun engineRefusal(): Result? = when {
        !enabled -> Result.Unavailable(Reason.SDK_DISABLED)
        unavailable != null && unavailable != Reason.MOBILE_API_NOT_CONFIGURED -> Result.Unavailable(unavailable)
        else -> null
    }

    /** Order is significant. A null status is a read; prepare is the blind-write read. */
    fun refusal(
        guest: Boolean,
        status: Status?,
        prepare: Boolean,
        expectedLinkVersion: Long? = guestLinkVersion,
    ): Result? {
        engineRefusal()?.let { return it }
        return when {
            !ready(guest) || (guest && credentialInaccessible) -> Result.Unavailable(Reason.CREDENTIAL_STORAGE)
            !collectionEnabled && (status == Status.SUBSCRIBED || (!guest && !prepare && status == null)) ->
                Result.Unavailable(Reason.DATA_COLLECTION_DISABLED)
            unavailable != null -> Result.Unavailable(unavailable)
            wipePending -> if (guest) Result.NotGuest else Result.Unavailable(Reason.DELETION_PENDING)
            logoutPending -> if (guest) Result.NotGuest else Result.Deferred("unlinking")
            retired -> if (guest) Result.NotGuest else Result.Deferred("registration_required")
            guest && (credential == null || guestLinkVersion == null || guestLinkVersion != expectedLinkVersion ||
                userId != null || sessionId != null || linkPending) -> Result.NotGuest
            guest && status != null && evidencePending -> Result.Deferred("evidence_pending")
            (if (status == Status.UNSUBSCRIBED) safetyLimited else standardLimited) -> Result.Deferred("rate_limited")
            else -> null
        }
    }
}
