package com.hightouch.analytics.kotlin.push.messages.internal

import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation

/** One lock-free read of the effective Mobile session. A guest is a scope with no user. */
internal class MobileInboxScope(
    val userId: String?,
    val token: String? = null,
    fence: String? = null,
) {
    val owner = userId?.takeIf { it.isNotEmpty() }?.let { MessageOwner(MessageOwner.Kind.USER_ID, it) }

    // The gateway trims this header. Never send an approximation of a user's identity.
    val fence = fence?.takeIf {
        it.isNotEmpty() && !token.isNullOrEmpty() && userId != null && MobileValidation.headerExact(userId)
    }
}
