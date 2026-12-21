package com.hightouch.analytics.kotlin.push.internal.mobile.installation

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import com.hightouch.analytics.kotlin.push.internal.mobile.state.DurableFiles
import com.hightouch.analytics.kotlin.push.internal.mobile.state.ReadResult
import com.hightouch.analytics.kotlin.push.internal.mobile.state.WriteResult
import java.security.KeyStore
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

@RequiresApi(23)
internal class KeystoreInstallationStore(
    private val files: DurableFiles,
    key: String,
    private val unlocked: () -> Boolean,
) : InstallationStore {
    private val alias = "hightouch.push.mobile.$key"
    private val path = "$key/credential.bin"
    private val aad = "hightouch-mobile-credential-v1\n$key".encodeToByteArray()

    private fun keyStore() = KeyStore.getInstance(PROVIDER).apply { load(null) }

    // Only called without a blob. A crash after deleting it may have left an orphan key.
    private fun deleteAlias(): CredentialResult = try {
        keyStore().deleteEntry(alias)
        CredentialResult.NotFound
    } catch (e: Exception) {
        aliasDeletionFailure(failure(e))
    }

    override fun read(): CredentialResult {
        if (!unlocked()) return CredentialResult.Inaccessible(InaccessibleReason.USER_LOCKED)
        val blob = when (val result = files.read(path)) {
            ReadResult.Missing -> return deleteAlias()
            ReadResult.Inaccessible -> return CredentialResult.Inaccessible(InaccessibleReason.BLOB_IO)
            ReadResult.FutureVersion -> return CredentialResult.Inaccessible(InaccessibleReason.FUTURE_VERSION)
            ReadResult.Corrupt -> return CredentialResult.Lost(LostReason.BLOB_CORRUPT)
            is ReadResult.Ok -> result.value
        }
        if (blob.isNotEmpty() && blob[0].toUByte() > VERSION.toUByte()) {
            return CredentialResult.Inaccessible(InaccessibleReason.FUTURE_VERSION)
        }
        if (blob.size <= HEADER_SIZE + TAG_BITS / 8 || blob[0] != VERSION || blob[1].toInt() != IV_SIZE) {
            return CredentialResult.Lost(LostReason.BLOB_CORRUPT)
        }

        // A negative lookup or bad tag must repeat with a newly loaded store and key.
        var missing = false
        var badTag = false
        repeat(2) {
            try {
                val key = keyStore().getKey(alias, null)
                if (key == null) {
                    // Pre-Android 12 the provider also returns null on service errors.
                    if (Build.VERSION.SDK_INT < 31) {
                        return CredentialResult.Inaccessible(InaccessibleReason.KEY_LOOKUP_NEGATIVE)
                    }
                    if (missing) return CredentialResult.Lost(LostReason.KEY_ABSENT)
                    missing = true
                    return@repeat
                }
                val cipher = Cipher.getInstance(CIPHER)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, blob, 2, IV_SIZE))
                cipher.updateAAD(aad)
                val plaintext = cipher.doFinal(blob, HEADER_SIZE, blob.size - HEADER_SIZE)
                return try {
                    InstallationCredential.parse(plaintext)
                } finally {
                    plaintext.fill(0)
                }
            } catch (e: BadPaddingException) {
                if (badTag) return CredentialResult.Lost(LostReason.AUTH_TAG)
                badTag = true
            } catch (e: Exception) {
                return failure(e)
            }
        }
        // Two different failures do not constitute confirmation of either.
        return CredentialResult.Inaccessible(InaccessibleReason.KEYSTORE_ERROR)
    }

    private fun failure(error: Exception): CredentialResult {
        if (Build.VERSION.SDK_INT >= 33) {
            KeystoreFailureInspector33.inspect(error)?.let { return it }
        }
        if (generateSequence<Throwable>(error) { it.cause }.any { it is KeyPermanentlyInvalidatedException }) {
            return CredentialResult.Lost(LostReason.KEY_INVALIDATED)
        }
        return CredentialResult.Inaccessible(InaccessibleReason.KEYSTORE_ERROR)
    }

    override fun write(credential: InstallationCredential): Boolean {
        // Creation only: collision re-mints must remove the previous blob before rotating the key.
        if (!unlocked() || files.read(path) != ReadResult.Missing) return false
        if (deleteAlias() != CredentialResult.NotFound) return false
        var verified = false
        try {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
            val purposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            generator.init(
                KeyGenParameterSpec.Builder(alias, purposes)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setUserAuthenticationRequired(false)
                    .build(),
            )
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.ENCRYPT_MODE, generator.generateKey())
            val iv = cipher.iv
            if (iv.size != IV_SIZE) return false
            cipher.updateAAD(aad)
            val plaintext = credential.plaintext()
            val ciphertext = try {
                cipher.doFinal(plaintext)
            } finally {
                plaintext.fill(0)
            }
            val blob = byteArrayOf(VERSION, IV_SIZE.toByte()) + iv + ciphertext
            if (files.replace(path, blob) == WriteResult.Failed) return false
            val stored = read() as? CredentialResult.Found ?: return false
            verified = stored.credential.matches(credential)
            return verified
        } catch (_: Exception) {
            return false
        } finally {
            if (!verified) delete()
        }
    }

    override fun delete(): Boolean {
        if (!unlocked() || !files.delete(path)) return false
        return deleteAlias() == CredentialResult.NotFound
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val CIPHER = "AES/GCM/NoPadding"
        const val VERSION: Byte = 1
        const val IV_SIZE = 12
        const val HEADER_SIZE = 2 + IV_SIZE
        const val TAG_BITS = 128
    }
}

/** An absent alias is already deleted. Other cleanup failures aren't evidence of credential loss. */
internal fun aliasDeletionFailure(failure: CredentialResult): CredentialResult = when (failure) {
    CredentialResult.Lost(LostReason.KEY_ABSENT) -> CredentialResult.NotFound
    is CredentialResult.Inaccessible -> failure
    else -> CredentialResult.Inaccessible(InaccessibleReason.KEYSTORE_ERROR)
}
