package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.internal.mobile.DeviceMetadata
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileHash
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

class DeviceMetadataTest {
    private fun metadata(timezone: String = "UTC", permission: String = "authorized") =
        DeviceMetadata.build("14", "Pixel", "en-GB", timezone, "0.3.0", permission)

    @Test
    fun compactJsonHasSortedKeysAndPermissionChangesItsFingerprint() {
        val text = metadata().toString()
        assertEquals(
            """{"deviceModel":"Pixel","locale":"en-GB","os":"Android","osNotificationPermission":"authorized","osVersion":"14","sdkVersion":"0.3.0","timezone":"UTC"}""",
            text,
        )
        val denied = metadata(permission = "denied")
        assertNotEquals(MobileHash.sha256(text), MobileHash.sha256(denied.toString()))
    }

    @Test
    fun timezoneRequiresUtcOrAnIanaShapedName() {
        for (name in listOf("UTC", "Europe/Paris", "America/Argentina/Buenos_Aires", "Etc/GMT+3")) {
            assertEquals(JsonPrimitive(name), metadata(name)["timezone"])
        }
        for (name in listOf("GMT+05:30", "GMT", "utc", "US/", "/Paris", "US//Eastern", "US/New York")) {
            assertFalse("timezone" in metadata(name))
        }
    }

    @Test
    fun invalidOptionalFieldsAreOmittedIndividuallyAndLengthCountsUtf16Units() {
        val model = "📱".repeat(128)
        val fields = DeviceMetadata.build("", model, "en\u0085", null, "a\uD800", "denied")
        assertEquals(setOf("deviceModel", "os", "osNotificationPermission"), fields.keys)
        assertEquals(JsonPrimitive(model), fields["deviceModel"])
        val oversized = DeviceMetadata.build(null, model + "a", null, "A/" + "b".repeat(255), null, null)
        assertEquals("""{"os":"Android"}""", oversized.toString())
    }
}
