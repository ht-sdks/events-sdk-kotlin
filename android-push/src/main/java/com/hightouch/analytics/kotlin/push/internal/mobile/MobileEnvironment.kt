package com.hightouch.analytics.kotlin.push.internal.mobile

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/** The canonical routing values persisted for the lifetime of an installation. */
@Serializable
internal class MobileEnvironment(val appId: String, val baseUrl: String) {
    @Transient
    val key: String = MobileHash.sha256("${appId.lowercase()}\n$baseUrl").take(32)

    /** Stored values must already be canonical. The store also checks the directory name. */
    fun valid(): Boolean = MobileValidation.lowercaseUuid(appId) && canonicalUrl(baseUrl) == baseUrl

    override fun equals(other: Any?): Boolean =
        other is MobileEnvironment && appId == other.appId && baseUrl == other.baseUrl

    override fun hashCode(): Int = 31 * appId.hashCode() + baseUrl.hashCode()
    override fun toString(): String = "MobileEnvironment"

    companion object {
        // Match the original text before any URL parser can normalize escapes, dot segments,
        // backslashes or whitespace. The restricted host alphabet also rules out userinfo.
        private val endpoint = Regex("""([A-Za-z]{5})://([A-Za-z0-9.-]{1,253})(?::([1-9][0-9]{0,4}))?/v1/mobile/?""")

        private fun canonicalUrl(value: String): String? {
            val (scheme, rawHost, port) = endpoint.matchEntire(value)?.destructured ?: return null
            if (!scheme.equals("https", ignoreCase = true)) return null
            val host = rawHost.lowercase()
            if (host != "hightouch.com" && !host.endsWith(".hightouch.com") &&
                host != "hightouch.dev" && !host.endsWith(".hightouch.dev")
            ) return null
            if (host.split('.').any { it.length !in 1..63 || it.startsWith('-') || it.endsWith('-') }) return null
            if (port.isNotEmpty() && port.toInt() > 65535) return null
            val suffix = if (port.isEmpty() || port == "443") "" else ":$port"
            return "https://$host$suffix/v1/mobile"
        }
    }
}
