package com.hightouch.analytics.kotlin.push.messages.internal

import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation

/** One lock-free read of the effective Mobile session. A guest is a scope with no user. */
internal class MobileInboxScope(
    val userId: String?,
    val deviceToken: String? = null,
    /** The entire validated MobileState.inboxFence, including installation, session and token version. */
    fence: String? = null,
    /** Age of this exact fence, not of the last heartbeat. Unknown ages start at zero. */
    val fenceAgeMillis: Long? = null,
) {
    val owner = userId?.takeIf { it.isNotEmpty() }?.let { MessageOwner(MessageOwner.Kind.USER_ID, it) }

    // The gateway trims this header. Never send an approximation of a user's identity.
    val fence = fence?.takeIf {
        it.isNotEmpty() && !deviceToken.isNullOrEmpty() && userId != null && MobileValidation.headerExact(userId)
    }
}
