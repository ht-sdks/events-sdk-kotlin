package com.hightouch.analytics.kotlin.push.internal.mobile.installation

import com.hightouch.analytics.kotlin.push.internal.mobile.Base64Url
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import java.security.SecureRandom
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class InstallationCredential(
    val deviceId: String,
    val secret: ByteArray,
    val generation: String,
    val createdAt: Long,
) {
    override fun toString() = "InstallationCredential(redacted)"

    fun matches(other: InstallationCredential) =
        deviceId == other.deviceId && generation == other.generation &&
            createdAt == other.createdAt && secret.contentEquals(other.secret)

    private fun valid() = MobileValidation.lowercaseUuid(deviceId) &&
        deviceId[14] == '4' && deviceId[19] in "89ab" &&
        generation.isNotBlank() && secret.size == SECRET_SIZE

    fun plaintext(): ByteArray {
        require(valid())
        val encoded = Base64Url.encode(secret)
        check(encoded.length == 43 && secret.contentEquals(Base64Url.decode(encoded)))
        return Json.encodeToString(
            Plaintext.serializer(),
            Plaintext(1, deviceId, encoded, generation, createdAt),
        ).encodeToByteArray()
    }

    @Serializable
    private class Plaintext(
        val v: Int,
        val deviceId: String,
        val secret: String,
        val generation: String,
        val createdAt: Long,
    )

    companion object {
        private const val SECRET_SIZE = 32

        fun mint(deviceId: String, generation: String, createdAt: Long): InstallationCredential =
            InstallationCredential(
                deviceId,
                ByteArray(SECRET_SIZE).also { SecureRandom().nextBytes(it) },
                generation,
                createdAt,
            )

        fun parse(plaintext: ByteArray): CredentialResult {
            val corrupt = CredentialResult.Lost(LostReason.BLOB_CORRUPT)
            return try {
                val json = Json.parseToJsonElement(plaintext.decodeToString(throwOnInvalidSequence = true))
                if ((json.jsonObject["v"]?.jsonPrimitive?.intOrNull ?: 0) > 1) {
                    return CredentialResult.Inaccessible(InaccessibleReason.FUTURE_VERSION)
                }
                val value = Json.decodeFromJsonElement(Plaintext.serializer(), json)
                if (value.v != 1 || value.secret.length != 43) return corrupt
                val secret = Base64Url.decode(value.secret) ?: return corrupt
                val credential = InstallationCredential(value.deviceId, secret, value.generation, value.createdAt)
                if (credential.valid()) CredentialResult.Found(credential) else corrupt
            } catch (_: Exception) {
                corrupt
            }
        }
    }
}
