package com.hightouch.analytics.kotlin.push.messages.internal

import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation

/** One snapshot of the effective Mobile session. A guest is a scope with no user. */
internal class MobileInboxScope(
    userId: String?,
    token: String? = null,
    fence: String? = null,
) {
    val cachedOwner = userId?.takeIf { it.isNotEmpty() }?.let { MessageOwner(MessageOwner.Kind.USER_ID, it) }

    // A pending link or an ID the gateway would trim still owns its exact local cache.
    val ready: InboxFlight.Mobile? = if (
        cachedOwner != null && !token.isNullOrEmpty() && !fence.isNullOrEmpty() &&
        MobileValidation.headerExact(cachedOwner.id)
    ) {
        InboxFlight.Mobile(cachedOwner, token, fence)
    } else {
        null
    }

    val fence: String? get() = ready?.fence
}
