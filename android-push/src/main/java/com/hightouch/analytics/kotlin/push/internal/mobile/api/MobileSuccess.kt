package com.hightouch.analytics.kotlin.push.internal.mobile.api

import com.hightouch.analytics.kotlin.push.HightouchPushSubscription.Source
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal enum class LinkStatus {
    @SerialName("guest") GUEST,
    @SerialName("link_pending") LINK_PENDING,
    @SerialName("linked") LINKED;

    val wire get() = name.lowercase()
}

@Serializable
internal enum class ProviderStatus {
    @SerialName("active") ACTIVE,
    @SerialName("unregistered") UNREGISTERED,
    @SerialName("invalid") INVALID;

    val wire get() = name.lowercase()
}

@Serializable
internal data class Snapshot(
    val linkState: LinkStatus, val linkVersion: Long, val tokenVersion: Long, val stateSeq: Long,
    val providerStatus: ProviderStatus, val linkVerified: Boolean,
    val intentRequestId: String? = null, val linkRequestId: String? = null,
) {
    override fun toString() = "Snapshot($linkState, $providerStatus)"
}

internal class Receipt(val requestId: String, val applied: Boolean)

/** A receipt describes a past write, not necessarily the current snapshot. */
internal sealed class MobileSuccess {
    class Device(val deviceId: String, val snapshot: Snapshot, val receipt: Receipt? = null) : MobileSuccess()
    object Revoked : MobileSuccess()
    class Subscription(
        val topicId: String, val status: HightouchPushSubscriptionStatus, val source: Source, val version: String,
    ) : MobileSuccess()
    class Prepared(val version: String) : MobileSuccess()
    object Accepted : MobileSuccess()
}
