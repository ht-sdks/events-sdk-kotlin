package com.hightouch.analytics.kotlin.push.internal.mobile

import com.hightouch.analytics.kotlin.core.InternalHightouchApi
import com.hightouch.analytics.kotlin.push.HightouchMobileRegion
import com.hightouch.analytics.kotlin.push.HightouchPushConfig
import com.hightouch.analytics.kotlin.push.setMobileBaseUrlOverride
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(InternalHightouchApi::class)
class MobileEnvironmentTest {
    private val appId = "d76a8a65-fb33-41c7-bd0d-cfd434b9a3a1"
    private val east1 = HightouchMobileRegion.AWS_US_EAST_1
    private val east2 = HightouchMobileRegion.AWS_US_EAST_2
    private val east1Url = "https://api.us-east-1.hightouch.com/v1/mobile"

    private fun resolve(url: String? = null, region: HightouchMobileRegion? = east1, id: String = appId) =
        MobileEnvironment.from(
            HightouchPushConfig.Builder(id).setMobileRegion(region).setMobileBaseUrlOverride(url).build(),
        )

    @Test
    fun regionalUrlsAndSharedSwiftKey() {
        val config = HightouchPushConfig.Builder(appId.uppercase(), east1).build()
        val environment = requireNotNull(MobileEnvironment.from(config))
        assertEquals(appId.uppercase(), config.appId)
        assertEquals(appId, environment.appId)
        assertEquals(east1Url, environment.baseUrl)
        assertEquals("223d4183fe593eb94f062ee6dcec7e4e", environment.key)
        assertEquals(environment, resolve(region = HightouchMobileRegion.fromRawValue("aws-us-east-1")))
        assertEquals("https://api.us-east-2.hightouch.com/v1/mobile", resolve(region = east2)?.baseUrl)
        assertNotEquals(environment.key, requireNotNull(resolve(region = east2)).key)
        assertNotEquals(environment.key, requireNotNull(resolve(id = appId.replaceFirst('d', 'a'))).key)
        assertNotEquals(environment.key, requireNotNull(resolve("https://hightouch.dev/v1/mobile")).key)
    }

    @Test
    fun overrideNeverEnablesMobileWithoutAValidRegionAndAppId() {
        assertNull(resolve(region = null))
        assertNull(resolve(east1Url, region = null))
        for (raw in listOf("", "aws-us-east-3", "AWS-US-EAST-1", " aws-us-east-1")) {
            val region = HightouchMobileRegion.fromRawValue(raw)
            assertNull(resolve(region = region))
            assertNull(resolve(east1Url, region))
        }
        for (id in listOf("", "1-1-1-1-1", " $appId", "$appId\n", appId.replaceFirst('d', 'g'))) {
            assertNull(resolve(east1Url, id = id))
        }
    }

    @Test
    fun canonicalizesOnlySchemeHostDefaultPortAndTrailingSlash() {
        assertEquals(resolve(), resolve("HTTPS://API.US-EAST-1.HIGHTOUCH.COM:443/v1/mobile/"))
        val local = "https://cep-inapp-gateway.local.hightouch.dev:9443/v1/mobile"
        assertEquals(local, resolve("$local/")?.baseUrl)
        for (host in listOf("hightouch.com", "hightouch.dev", "a-1.hightouch.dev")) {
            for (port in listOf(1, 65535)) {
                val url = "https://$host:$port/v1/mobile"
                assertEquals(url, resolve(url)?.baseUrl)
            }
        }
    }

    @Test
    fun rejectsInvalidOverridesBeforeUrlNormalization() {
        val origin = "https://hightouch.com"
        val invalid = listOf(
            "", " $east1Url", "$east1Url\n", "$east1Url?", "$east1Url?x=1", "$east1Url#",
            "$east1Url//", origin, "$origin/v1/Mobile", "$origin//v1/mobile", "$origin/v1%2Fmobile",
            "$origin/a/../v1/mobile", "http://hightouch.com/v1/mobile", "https:\\\\hightouch.com/v1/mobile",
        )
        for (url in invalid) assertNull(resolve(url), url)
        for (host in listOf(
            "not-hightouch.dev", "hightouch.com.example.org", "127.0.0.1", "localhost",
            "user:pass@hightouch.com", "@hightouch.com", "hightouch.dev@hightouch.com",
            ".hightouch.dev", "hightouch.com.", "a..hightouch.com", "-a.hightouch.dev",
            "a-.hightouch.dev", "a_b.hightouch.com", "é.hightouch.dev", "%61.hightouch.dev",
            "hightouch.dev:", "hightouch.dev:0", "hightouch.dev:-1", "hightouch.dev:0443",
            "hightouch.dev:65536", "hightouch.dev:999999999999999999999",
        )) assertNull(resolve("https://$host/v1/mobile"), host)
    }

    @Test
    fun enforcesLabelAndHostLengthLimits() {
        val label = "a".repeat(63)
        val host = "$label.$label.$label.${"x".repeat(47)}.hightouch.com"
        assertEquals(253, host.length)
        assertTrue(requireNotNull(resolve("https://$host/v1/mobile")).valid())
        assertNull(resolve("https://a$label.hightouch.dev/v1/mobile"))
        assertNull(resolve("https://${host.replace(".x", ".xx")}/v1/mobile"))
    }

    @Test
    fun storedEnvironmentMustAlreadyBeCanonicalAndKeyIsComputed() {
        val environment = requireNotNull(resolve())
        val json = Json.encodeToString(environment)
        assertEquals("""{"appId":"$appId","baseUrl":"$east1Url"}""", json)
        val decoded = Json.decodeFromString<MobileEnvironment>(json)
        assertTrue(decoded.valid())
        assertEquals(environment.key, decoded.key)
        assertFalse(MobileEnvironment(appId.uppercase(), east1Url).valid())
        assertFalse(MobileEnvironment("1-1-1-1-1", east1Url).valid())
        assertFalse(MobileEnvironment(appId, "$east1Url/").valid())
        assertFalse(MobileEnvironment(appId, "https://other.com/v1/mobile").valid())
        assertFalse(MobileEnvironment(appId, "https://hightouch.dev:443/v1/mobile").valid())
    }
}
