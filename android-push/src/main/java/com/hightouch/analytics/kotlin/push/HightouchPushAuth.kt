package com.hightouch.analytics.kotlin.push

/**
 * Application-scoped authentication and installation lifecycle callbacks. The SDK holds
 * the handler strongly and delivers callbacks on the main thread. Implement only the
 * callbacks you need, e.g. [onDataDeletionStatusChanged] without a JWT provider.
 */
interface HightouchPushAuthHandler {
    /**
     * Obtain a JWT for this exact [userId] without blocking the main thread. Answer via
     * [callback] from any thread, passing null if no JWT is available.
     */
    fun onJwtRequested(
        userId: String,
        reason: HightouchPushJwtRequestReason,
        callback: HightouchPushJwtCallback,
    ) {
        callback.onJwt(null)
    }

    fun onAuthenticationFailed(failure: HightouchPushAuthFailure) {}

    /** The installation lost its identity. Call identify again to re-establish the link. */
    fun onInstallationReset(reason: HightouchPushInstallationResetReason) {}

    /** Reports progress and completion of the asynchronous installation wipe. */
    fun onDataDeletionStatusChanged(status: HightouchPushDataDeletionStatus) {}
}

/** Only the first answer is used. Late answers after the request times out are ignored. */
fun interface HightouchPushJwtCallback {
    fun onJwt(jwt: String?)
}

/** Why the SDK needs a JWT. New cases may be added. */
sealed class HightouchPushJwtRequestReason {
    object Initial : HightouchPushJwtRequestReason() {
        override fun toString(): String = "Initial"
    }

    object Expiring : HightouchPushJwtRequestReason() {
        override fun toString(): String = "Expiring"
    }

    class Rejected(val error: HightouchPushJwtError) : HightouchPushJwtRequestReason() {
        override fun equals(other: Any?): Boolean = other is Rejected && error == other.error
        override fun hashCode(): Int = error.hashCode()
        override fun toString(): String = "Rejected(error=$error)"
    }
}

/** Authentication error and its Mobile API code. New cases may be added. */
enum class HightouchPushJwtError(val code: String) {
    MISSING("jwt_missing"),
    INVALID("jwt_invalid"),
    EXPIRED("jwt_expired"),
    SUBJECT_MISMATCH("jwt_subject_mismatch"),
    VERIFICATION_UNAVAILABLE("verification_unavailable"),
}

/** The outcome of one authentication attempt, not the app's verification policy. */
class HightouchPushAuthFailure(
    val userId: String,
    val error: HightouchPushJwtError,
    val operation: Operation,
    val disposition: Disposition,
    val deviceIsLinkPending: Boolean,
) {
    enum class Operation { LINK, SUBSCRIPTION_READ, SUBSCRIPTION_UPDATE }
    enum class Disposition { REJECTED, ACCEPTED_WITH_WARNING }

    override fun equals(other: Any?): Boolean =
        other is HightouchPushAuthFailure &&
            userId == other.userId && error == other.error && operation == other.operation &&
            disposition == other.disposition && deviceIsLinkPending == other.deviceIsLinkPending

    override fun hashCode(): Int {
        var result = userId.hashCode()
        result = 31 * result + error.hashCode()
        result = 31 * result + operation.hashCode()
        result = 31 * result + disposition.hashCode()
        return 31 * result + deviceIsLinkPending.hashCode()
    }

    override fun toString(): String =
        "HightouchPushAuthFailure(error=$error, operation=$operation, " +
            "disposition=$disposition, deviceIsLinkPending=$deviceIsLinkPending)"
}

/** Why the SDK retired an installation. New cases may be added. */
enum class HightouchPushInstallationResetReason {
    /** The server no longer accepts the installation credential. */
    INVALID_CREDENTIAL,

    /** The credential or installation state could not be recovered locally. */
    CREDENTIAL_LOST,
}
