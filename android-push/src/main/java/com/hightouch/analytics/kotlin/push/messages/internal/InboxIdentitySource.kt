package com.hightouch.analytics.kotlin.push.messages.internal

import com.hightouch.analytics.kotlin.core.Analytics

/** Cache access needs an owner; a fetch also needs a usable token and, on Mobile, a confirmed link. */
internal sealed class InboxIdentitySource {
    abstract fun cachedOwner(analytics: Analytics): MessageOwner?
    abstract fun readyFlight(analytics: Analytics): InboxFlight?

    class Legacy(
        private val ownerProvider: (Analytics) -> MessageOwner?,
        private val deviceTokenProvider: () -> String?,
    ) : InboxIdentitySource() {
        override fun cachedOwner(analytics: Analytics) = ownerProvider(analytics)

        override fun readyFlight(analytics: Analytics): InboxFlight.Legacy? {
            val owner = cachedOwner(analytics)
            val token = deviceTokenProvider()
            if (owner?.kind != MessageOwner.Kind.USER_ID || token.isNullOrEmpty()) return null
            return InboxFlight.Legacy(owner, token)
        }
    }

    class Mobile(private val snapshot: () -> MobileInboxScope) : InboxIdentitySource() {
        override fun cachedOwner(analytics: Analytics) = snapshot().cachedOwner

        // Resolve all three fields from the same session, never from separate provider reads.
        override fun readyFlight(analytics: Analytics): InboxFlight.Mobile? =
            if (analytics.enabled) snapshot().ready else null
    }
}

internal sealed class InboxFlight {
    abstract val owner: MessageOwner
    abstract val token: String

    data class Legacy(override val owner: MessageOwner, override val token: String) : InboxFlight()

    /** Signing out and back in changes the fence even if both the user and token are identical. */
    data class Mobile(override val owner: MessageOwner, override val token: String, val fence: String) : InboxFlight()

    final override fun toString() = "Flight(redacted)"
}
