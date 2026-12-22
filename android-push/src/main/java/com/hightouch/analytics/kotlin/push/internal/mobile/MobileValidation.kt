package com.hightouch.analytics.kotlin.push.internal.mobile

import java.security.MessageDigest
import kotlin.io.encoding.Base64
import kotlinx.serialization.json.JsonPrimitive

internal object MobileValidation {
    private const val MAX_BODY_BYTES = 16 * 1024
    private const val UUID_LENGTH = 36

    // Reserve room for the other wire fields, including the largest safe link version.
    // The JSON-encoded ID below includes its own quotes.
    private const val LINK_FIELDS =
        """{"deviceId":"","expectedLinkVersion":9007199254740991,"intentRequestId":"","userId":}"""
    private const val PROFILE_READ_FIELDS = """{"profileId":,"topicId":""}"""

    private val uuid = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val compactJwt = Regex("""[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+""")

    fun appId(value: String): Boolean = uuid.matches(value)

    fun lowercaseUuid(value: String): Boolean = appId(value) && value.none { it in 'A'..'F' }

    fun topicId(value: String): Boolean = lowercaseUuid(value)

    fun userId(value: String): Boolean = identifier(value, LINK_FIELDS.length + 2 * UUID_LENGTH)

    fun pkid(value: String): Boolean = identifier(value, PROFILE_READ_FIELDS.length + UUID_LENGTH)

    private fun identifier(value: String, otherBytes: Int): Boolean =
        value.length in 1..MAX_BODY_BYTES && validText(value) && !value.all { it.isMobileWhitespace() } &&
            JsonPrimitive(value).toString().encodeToByteArray().size <= MAX_BODY_BYTES - otherBytes

    fun token(value: String): Boolean =
        value.length in 1..2009 && validText(value) && value.none { it.isMobileWhitespace() } &&
            value.encodeToByteArray().size <= 2009

    fun metadata(value: String): Boolean = value.length in 1..256 && validText(value)

    fun headerExact(value: String): Boolean =
        value.isNotEmpty() && value.first() != ' ' && value.last() != ' ' && value.all { it in ' '..'~' }

    /** Shape only; the server checks the signature, audience and subject. */
    fun jwt(value: String): Boolean = value.length <= 4096 && compactJwt.matches(value)

    // ECMAScript trim includes the BOM. Cc characters (including tabs) already fail validText.
    private fun Char.isMobileWhitespace(): Boolean = isWhitespace() || this == '\uFEFF'

    /** Reject Cc and malformed UTF-16 before a UTF-8 encoder can silently replace it. */
    private fun validText(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            val c = value[i++]
            if (c.isISOControl() || c.isLowSurrogate()) return false
            if (c.isHighSurrogate() && (i == value.length || !value[i++].isLowSurrogate())) return false
        }
        return true
    }
}

internal object MobileHash {
    fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).toHexString()
}

/** RFC 4648 URL alphabet with no padding. Reject noncanonical encodings, including stray bits. */
internal object Base64Url {
    private val codec = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    fun encode(bytes: ByteArray): String = codec.encode(bytes)

    fun decode(value: String): ByteArray? = try {
        codec.decode(value).takeIf { encode(it) == value }
    } catch (_: IllegalArgumentException) {
        null
    }
}
