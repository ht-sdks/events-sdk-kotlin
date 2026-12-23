package com.hightouch.analytics.kotlin.push

import java.util.concurrent.atomic.AtomicBoolean

enum class HightouchPushSubscriptionStatus { SUBSCRIBED, UNSUBSCRIBED }

/** Identity of the session that issued a version. Only external imports are unbound. */
internal interface ConsentBinding

/** A consent snapshot. Pass its [version] back when saving the choice the user made. */
class HightouchPushSubscription(
    val topicId: String,
    val status: HightouchPushSubscriptionStatus,
    val source: Source,
    val version: HightouchPushConsentVersion,
) {
    enum class Source { DEFAULT, EXPLICIT }

    override fun equals(other: Any?): Boolean =
        other is HightouchPushSubscription &&
            topicId == other.topicId && status == other.status && source == other.source && version == other.version

    override fun hashCode(): Int {
        var result = topicId.hashCode()
        result = 31 * result + status.hashCode()
        result = 31 * result + source.hashCode()
        return 31 * result + version.hashCode()
    }

    override fun toString(): String =
        "HightouchPushSubscription(status=$status, source=$source)"
}

/**
 * Opaque, single-use version for a consent update. Keep it with the choice shown to the user.
 * The server checks the subject, topic and expiry. A dispatched update consumes this handle.
 */
class HightouchPushConsentVersion private constructor(
    @get:JvmSynthetic internal val rawValue: String,
    @get:JvmSynthetic internal val binding: ConsentBinding?,
) {
    private val used = AtomicBoolean()

    @get:JvmSynthetic internal val alreadyUsed: Boolean get() = used.get()
    @JvmSynthetic internal fun consume(): Boolean = used.compareAndSet(false, true)

    override fun equals(other: Any?): Boolean =
        other is HightouchPushConsentVersion && rawValue == other.rawValue && binding === other.binding

    override fun hashCode(): Int = 31 * rawValue.hashCode() + System.identityHashCode(binding)
    override fun toString(): String = "HightouchPushConsentVersion(redacted)"

    companion object {
        /** Import a profile version from Consent Center batch-get. Not valid for guest updates. */
        @JvmStatic
        fun fromExternal(value: String): HightouchPushConsentVersion = HightouchPushConsentVersion(value, null)

        // An internal constructor would still let Java callers supply an arbitrary binding.
        @JvmSynthetic
        internal fun issued(rawValue: String, binding: ConsentBinding): HightouchPushConsentVersion =
            HightouchPushConsentVersion(rawValue, binding)
    }
}

/** Why a write requires another consent version. New cases may be added. */
enum class HightouchPushConsentVersionReason { MISSING, MISMATCHED, EXPIRED, ALREADY_USED, INVALIDATED }

/** Result of a profile or guest consent operation. New cases may be added. */
sealed class HightouchPushSubscriptionResult {
    class Loaded(val subscription: HightouchPushSubscription) : HightouchPushSubscriptionResult() {
        override fun equals(other: Any?): Boolean = other is Loaded && subscription == other.subscription
        override fun hashCode(): Int = subscription.hashCode()
        override fun toString(): String = "Loaded(subscription=$subscription)"
    }

    class Prepared(val version: HightouchPushConsentVersion) : HightouchPushSubscriptionResult() {
        override fun equals(other: Any?): Boolean = other is Prepared && version == other.version
        override fun hashCode(): Int = version.hashCode()
        override fun toString(): String = "Prepared"
    }

    class Saved(val subscription: HightouchPushSubscription) : HightouchPushSubscriptionResult() {
        override fun equals(other: Any?): Boolean = other is Saved && subscription == other.subscription
        override fun hashCode(): Int = subscription.hashCode()
        override fun toString(): String = "Saved(subscription=$subscription)"
    }

    /** The server accepted the update without returning the current subscription. */
    class SavedUnverified(val warning: HightouchPushJwtError? = null) : HightouchPushSubscriptionResult() {
        override fun equals(other: Any?): Boolean = other is SavedUnverified && warning == other.warning
        override fun hashCode(): Int = warning.hashCode()
        override fun toString(): String = "SavedUnverified(warning=$warning)"
    }

    class NeedsVersion(val reason: HightouchPushConsentVersionReason) : HightouchPushSubscriptionResult() {
        override fun equals(other: Any?): Boolean = other is NeedsVersion && reason == other.reason
        override fun hashCode(): Int = reason.hashCode()
        override fun toString(): String = "NeedsVersion(reason=$reason)"
    }

    object StaleConsent : HightouchPushSubscriptionResult() {
        override fun toString(): String = "StaleConsent"
    }

    /** The write may have succeeded. [current] is a subsequent read when available, not a receipt. */
    class Indeterminate(val current: HightouchPushSubscription? = null) : HightouchPushSubscriptionResult() {
        override fun equals(other: Any?): Boolean = other is Indeterminate && current == other.current
        override fun hashCode(): Int = current.hashCode()
        override fun toString(): String = "Indeterminate(current=$current)"
    }

    object NotGuest : HightouchPushSubscriptionResult() {
        override fun toString(): String = "NotGuest"
    }

    class AuthenticationFailed(val error: HightouchPushJwtError) : HightouchPushSubscriptionResult() {
        override fun equals(other: Any?): Boolean = other is AuthenticationFailed && error == other.error
        override fun hashCode(): Int = error.hashCode()
        override fun toString(): String = "AuthenticationFailed(error=$error)"
    }

    class Unavailable(val reason: HightouchPushUnavailableReason) : HightouchPushSubscriptionResult() {
        override fun equals(other: Any?): Boolean = other is Unavailable && reason == other.reason
        override fun hashCode(): Int = reason.hashCode()
        override fun toString(): String = "Unavailable(reason=$reason)"
    }

    class Deferred(val reason: String) : HightouchPushSubscriptionResult() {
        override fun equals(other: Any?): Boolean = other is Deferred && reason == other.reason
        override fun hashCode(): Int = reason.hashCode()
        override fun toString(): String = "Deferred"
    }

    class Rejected(val code: String) : HightouchPushSubscriptionResult() {
        override fun equals(other: Any?): Boolean = other is Rejected && code == other.code
        override fun hashCode(): Int = code.hashCode()
        override fun toString(): String = "Rejected"
    }

    object Superseded : HightouchPushSubscriptionResult() {
        override fun toString(): String = "Superseded"
    }
}
