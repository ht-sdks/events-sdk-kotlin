package com.hightouch.analytics.kotlin.push

/** Receives a push operation's result on the main thread. */
fun interface HightouchPushCallback<T> {
    fun onResult(result: T)
}

/** Why the Mobile API cannot service a request. New cases may be added. */
enum class HightouchPushUnavailableReason {
    MOBILE_API_NOT_CONFIGURED,
    UNSUPPORTED_PLATFORM,
    INVALID_CONFIGURATION,
    CREDENTIAL_STORAGE,
    SDK_DISABLED,
    DATA_COLLECTION_DISABLED,
    DELETION_PENDING,
    INVALID_USER_ID,
    SUPERSEDED,
}

/** Push identity, distinct from the local analytics user. New cases may be added. */
sealed class HightouchPushLinkState {
    class Unavailable(val reason: HightouchPushUnavailableReason) : HightouchPushLinkState() {
        override fun equals(other: Any?): Boolean = other is Unavailable && reason == other.reason
        override fun hashCode(): Int = reason.hashCode()
        override fun toString(): String = "Unavailable(reason=$reason)"
    }

    object RegistrationRequired : HightouchPushLinkState() {
        override fun toString(): String = "RegistrationRequired"
    }

    object Guest : HightouchPushLinkState() {
        override fun toString(): String = "Guest"
    }

    object Unlinking : HightouchPushLinkState() {
        override fun toString(): String = "Unlinking"
    }

    class Pending(val userId: String, val error: HightouchPushJwtError? = null) : HightouchPushLinkState() {
        override fun equals(other: Any?): Boolean =
            other is Pending && userId == other.userId && error == other.error

        override fun hashCode(): Int = 31 * userId.hashCode() + error.hashCode()
        override fun toString(): String = "Pending(error=$error)"
    }

    /** [verified] refers to the JWT that established this link, not a later replacement. */
    class Linked(val userId: String, val verified: Boolean) : HightouchPushLinkState() {
        override fun equals(other: Any?): Boolean =
            other is Linked && userId == other.userId && verified == other.verified

        override fun hashCode(): Int = 31 * userId.hashCode() + verified.hashCode()
        override fun toString(): String = "Linked(verified=$verified)"
    }
}

/** Result of a push identify call that requests confirmation. New cases may be added. */
sealed class HightouchPushIdentifyResult {
    /** The server established a new link. A warning means it accepted the link without verification. */
    class Linked(
        val verified: Boolean,
        val warning: HightouchPushJwtError? = null,
    ) : HightouchPushIdentifyResult() {
        init {
            require(!verified || warning == null) { "A verified link cannot carry a JWT warning" }
        }

        override fun equals(other: Any?): Boolean =
            other is Linked && verified == other.verified && warning == other.warning

        override fun hashCode(): Int = 31 * verified.hashCode() + warning.hashCode()
        override fun toString(): String = "Linked(verified=$verified, warning=$warning)"
    }

    /**
     * This user was already linked. No new link was requested, so this result says nothing
     * about the validity of a JWT supplied to this call. See [HightouchPush.linkState] for
     * the verification status of the original link.
     */
    object ReusedLink : HightouchPushIdentifyResult() {
        override fun toString(): String = "ReusedLink"
    }

    object RegistrationRequired : HightouchPushIdentifyResult() {
        override fun toString(): String = "RegistrationRequired"
    }

    class AuthenticationFailed(val error: HightouchPushJwtError) : HightouchPushIdentifyResult() {
        override fun equals(other: Any?): Boolean = other is AuthenticationFailed && error == other.error
        override fun hashCode(): Int = error.hashCode()
        override fun toString(): String = "AuthenticationFailed(error=$error)"
    }

    class Deferred(val reason: String) : HightouchPushIdentifyResult() {
        override fun equals(other: Any?): Boolean = other is Deferred && reason == other.reason
        override fun hashCode(): Int = reason.hashCode()
        override fun toString(): String = "Deferred"
    }

    /** A newer identity request took precedence. */
    object Superseded : HightouchPushIdentifyResult() {
        override fun toString(): String = "Superseded"
    }

    class Unavailable(val reason: HightouchPushUnavailableReason) : HightouchPushIdentifyResult() {
        override fun equals(other: Any?): Boolean = other is Unavailable && reason == other.reason
        override fun hashCode(): Int = reason.hashCode()
        override fun toString(): String = "Unavailable(reason=$reason)"
    }
}

/** Outcome of deleting the Mobile installation. New cases may be added. */
sealed class HightouchPushDataDeletionStatus {
    object NotRequested : HightouchPushDataDeletionStatus() {
        override fun toString(): String = "NotRequested"
    }

    object Pending : HightouchPushDataDeletionStatus() {
        override fun toString(): String = "Pending"
    }

    object Confirmed : HightouchPushDataDeletionStatus() {
        override fun toString(): String = "Confirmed"
    }

    object NoServerRecord : HightouchPushDataDeletionStatus() {
        override fun toString(): String = "NoServerRecord"
    }

    class Failed(val reason: String) : HightouchPushDataDeletionStatus() {
        override fun equals(other: Any?): Boolean = other is Failed && reason == other.reason
        override fun hashCode(): Int = reason.hashCode()
        override fun toString(): String = "Failed"
    }

    class Unavailable(val reason: HightouchPushUnavailableReason) : HightouchPushDataDeletionStatus() {
        override fun equals(other: Any?): Boolean = other is Unavailable && reason == other.reason
        override fun hashCode(): Int = reason.hashCode()
        override fun toString(): String = "Unavailable(reason=$reason)"
    }
}
