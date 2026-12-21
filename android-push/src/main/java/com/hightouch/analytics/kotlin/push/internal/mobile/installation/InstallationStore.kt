package com.hightouch.analytics.kotlin.push.internal.mobile.installation

/** Engine-thread only. Writes are for a new, already journaled mint, not updates. */
internal interface InstallationStore {
    fun read(): CredentialResult
    fun write(credential: InstallationCredential): Boolean
    fun delete(): Boolean
}

internal sealed class CredentialResult {
    class Found(val credential: InstallationCredential) : CredentialResult() {
        override fun toString() = "Found(redacted)"
    }
    data class Lost(val reason: LostReason) : CredentialResult()
    object NotFound : CredentialResult()
    data class Inaccessible(val reason: InaccessibleReason) : CredentialResult()
}

internal enum class LostReason {
    KEY_ABSENT, AUTH_TAG, KEY_INVALIDATED, BLOB_CORRUPT, KEYSTORE_UNUSABLE
}

internal enum class InaccessibleReason {
    USER_LOCKED, KEY_LOOKUP_NEGATIVE, TRANSIENT, KEYSTORE_ERROR, BLOB_IO, FUTURE_VERSION
}
