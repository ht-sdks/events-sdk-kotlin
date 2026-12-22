package com.hightouch.analytics.kotlin.push.internal.mobile

import com.hightouch.analytics.kotlin.push.HightouchMobileRegion
import com.hightouch.analytics.kotlin.push.HightouchPushConfig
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

        /** Null means legacy only if both region and override are absent; otherwise invalid. */
        fun from(config: HightouchPushConfig): MobileEnvironment? {
            val regionalUrl = when (config.mobileRegion) {
                HightouchMobileRegion.AWS_US_EAST_1 -> "https://api.us-east-1.hightouch.com/v1/mobile"
                HightouchMobileRegion.AWS_US_EAST_2 -> "https://api.us-east-2.hightouch.com/v1/mobile"
                else -> return null
            }
            if (!MobileValidation.appId(config.appId)) return null
            val url = canonicalUrl(config.mobileBaseUrl ?: regionalUrl) ?: return null
            return MobileEnvironment(config.appId.lowercase(), url)
        }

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
