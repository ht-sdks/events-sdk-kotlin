package com.hightouch.analytics.kotlin.push.internal.mobile.installation

import android.os.Build
import android.security.KeyStoreException
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.annotation.DoNotInline
import androidx.annotation.RequiresApi
import com.hightouch.analytics.kotlin.push.internal.mobile.Base64Url
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import com.hightouch.analytics.kotlin.push.internal.mobile.state.DurableFiles
import com.hightouch.analytics.kotlin.push.internal.mobile.state.ReadResult
import com.hightouch.analytics.kotlin.push.internal.mobile.state.WriteResult
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

/** Serialized by the engine. Writes create a credential; they never replace an existing one. */
internal interface InstallationStore {
    fun read(): CredentialResult
    fun write(credential: InstallationCredential): Boolean
    fun delete(): Boolean
}

internal sealed class CredentialResult {
    class Found(val credential: InstallationCredential) : CredentialResult()
    object NotFound : CredentialResult()
    object Lost : CredentialResult()
    object Inaccessible : CredentialResult()
}

internal class InstallationCredential(
    val deviceId: String,
    secret: ByteArray,
    val createdAt: Long,
) {
    private val secret = secret.copyOf()

    init {
        require(secret.size == SECRET_SIZE)
    }

    fun secretHeader() = Base64Url.encode(secret)
    fun sameSecret(other: InstallationCredential) = secret.contentEquals(other.secret)

    override fun toString() = "InstallationCredential(redacted)"

    fun matches(other: InstallationCredential) =
        deviceId == other.deviceId && createdAt == other.createdAt && sameSecret(other)

    @Serializable
    private class Plaintext(val v: Int, val deviceId: String, val secret: String, val createdAt: Long)

    fun plaintext() = Json.encodeToString(Plaintext(1, deviceId, secretHeader(), createdAt))
        .encodeToByteArray()

    companion object {
        private const val SECRET_SIZE = 32

        // A new installation secret always gets a new ID, even after a reset in the same environment.
        fun mint(createdAt: Long) = InstallationCredential(
            UUID.randomUUID().toString(), ByteArray(SECRET_SIZE).also(SecureRandom()::nextBytes), createdAt,
        )

        fun parse(plaintext: ByteArray): CredentialResult = try {
            // Older v1 blobs included a redundant generation. Keep all other fields strict.
            val fields = Json.decodeFromString<JsonObject>(plaintext.decodeToString(throwOnInvalidSequence = true))
            val value = Json.decodeFromJsonElement<Plaintext>(JsonObject(fields - "generation"))
            val id = value.deviceId
            require(value.v == 1 && MobileValidation.deviceId(id))
            val secret = requireNotNull(Base64Url.decode(value.secret))
            CredentialResult.Found(InstallationCredential(id, secret, value.createdAt))
        } catch (_: Exception) {
            CredentialResult.Lost
        }
    }
}

private const val PROVIDER = "AndroidKeyStore"
private const val CIPHER = "AES/GCM/NoPadding"
private const val VERSION: Byte = 1
private const val IV_SIZE = 12
private const val HEADER_SIZE = 2 + IV_SIZE
private const val TAG_BITS = 128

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

    private inline fun <T> ByteArray.usePlaintext(block: (ByteArray) -> T): T = try {
        block(this)
    } finally {
        fill(0)
    }

    // Only called without a blob. A crash after deleting it may have left an orphan key.
    private fun deleteAlias(): CredentialResult = try {
        keyStore().deleteEntry(alias)
        CredentialResult.NotFound
    } catch (e: Exception) {
        failure(e, deleting = true)
    }

    override fun read(): CredentialResult {
        if (!unlocked()) return CredentialResult.Inaccessible
        val blob = when (val result = files.read(path)) {
            ReadResult.Missing -> return deleteAlias()
            ReadResult.Inaccessible -> return CredentialResult.Inaccessible
            ReadResult.Corrupt -> return CredentialResult.Lost
            is ReadResult.Ok -> result.value
        }
        if (blob.isNotEmpty() && blob[0].toUByte() > VERSION.toUByte()) return CredentialResult.Inaccessible
        if (blob.size <= HEADER_SIZE + TAG_BITS / 8 || blob[0] != VERSION || blob[1].toInt() != IV_SIZE) {
            return CredentialResult.Lost
        }

        // Confirm a missing key or bad tag with a fresh lookup. Mixed failures prove neither.
        var missing = false
        var badTag = false
        repeat(2) {
            try {
                val key = keyStore().getKey(alias, null)
                if (key == null) {
                    // Pre-Android 12 the provider also returns null on service errors.
                    if (Build.VERSION.SDK_INT < 31) return CredentialResult.Inaccessible
                    if (missing) return CredentialResult.Lost
                    missing = true
                    return@repeat
                }
                val cipher = Cipher.getInstance(CIPHER)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, blob, 2, IV_SIZE))
                cipher.updateAAD(aad)
                return cipher.doFinal(blob, HEADER_SIZE, blob.size - HEADER_SIZE).usePlaintext { InstallationCredential.parse(it) }
            } catch (e: BadPaddingException) {
                if (badTag) return CredentialResult.Lost
                badTag = true
            } catch (e: Exception) {
                return failure(e)
            }
        }
        return CredentialResult.Inaccessible
    }

    private fun failure(error: Exception, deleting: Boolean = false): CredentialResult {
        val causes = generateSequence<Throwable>(error) { it.cause }
        if (Build.VERSION.SDK_INT >= 33) Api33.inspect(causes, deleting)?.let { return it }
        if (!deleting && causes.any { it is KeyPermanentlyInvalidatedException }) return CredentialResult.Lost
        return CredentialResult.Inaccessible
    }

    override fun write(credential: InstallationCredential): Boolean {
        if (!unlocked() || files.read(path) != ReadResult.Missing || deleteAlias() != CredentialResult.NotFound) return false
        var verified = false
        try {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
            val purposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            generator.init(
                KeyGenParameterSpec.Builder(alias, purposes)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.ENCRYPT_MODE, generator.generateKey())
            val iv = cipher.iv
            if (iv.size != IV_SIZE) return false
            cipher.updateAAD(aad)
            val ciphertext = credential.plaintext().usePlaintext { cipher.doFinal(it) }
            val blob = byteArrayOf(VERSION, IV_SIZE.toByte()) + iv + ciphertext
            if (files.replace(path, blob) == WriteResult.Failed) return false
            verified = (read() as? CredentialResult.Found)?.credential?.matches(credential) == true
            return verified
        } catch (_: Exception) {
            return false
        } finally {
            if (!verified) delete()
        }
    }

    override fun delete() = unlocked() && files.delete(path) && deleteAlias() == CredentialResult.NotFound

    // Keep android.security.KeyStoreException out of older Android verifiers.
    @RequiresApi(33)
    private object Api33 {
        @DoNotInline
        fun inspect(causes: Sequence<Throwable>, deleting: Boolean): CredentialResult? {
            for (cause in causes) {
                if (cause !is KeyStoreException) continue
                when (cause.numericErrorCode) {
                    KeyStoreException.ERROR_KEY_DOES_NOT_EXIST -> return if (deleting) CredentialResult.NotFound else CredentialResult.Lost
                    KeyStoreException.ERROR_KEY_CORRUPTED -> return if (deleting) CredentialResult.Inaccessible else CredentialResult.Lost
                    else -> if (cause.isTransientFailure) return CredentialResult.Inaccessible
                }
            }
            return null
        }
    }
}
