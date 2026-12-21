package com.hightouch.analytics.kotlin.push.internal.mobile.installation

import android.security.KeyStoreException
import androidx.annotation.DoNotInline
import androidx.annotation.RequiresApi

/** Keep the API 33 Android exception (not java.security.KeyStoreException) out of older verifiers. */
@RequiresApi(33)
internal object KeystoreFailureInspector33 {
    @DoNotInline
    fun inspect(error: Throwable): CredentialResult? {
        for (cause in generateSequence(error) { it.cause }) {
            if (cause !is KeyStoreException) continue
            val code = cause.numericErrorCode
            when {
                code == KeyStoreException.ERROR_KEY_DOES_NOT_EXIST -> return CredentialResult.Lost(LostReason.KEY_ABSENT)
                code == KeyStoreException.ERROR_KEY_CORRUPTED -> return CredentialResult.Lost(LostReason.KEY_INVALIDATED)
                cause.isTransientFailure -> return CredentialResult.Inaccessible(InaccessibleReason.TRANSIENT)
            }
        }
        return null
    }
}
