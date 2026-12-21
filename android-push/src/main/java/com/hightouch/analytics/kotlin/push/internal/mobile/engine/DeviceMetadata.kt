package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import android.content.Context
import android.os.Build
import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.push.internal.OsNotificationPermission
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import java.util.Locale
import java.util.TimeZone
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal object DeviceMetadata {
    private val zone = Regex("""UTC|[A-Za-z0-9_+-]+(/[A-Za-z0-9_+-]+)+""")

    fun current(context: Context): JsonObject = build(
        osVersion = Build.VERSION.RELEASE,
        deviceModel = Build.MODEL,
        locale = Locale.getDefault().toLanguageTag(),
        timezone = TimeZone.getDefault().id,
        sdkVersion = Analytics.version(),
        permission = try {
            OsNotificationPermission.read(context).wireValue
        } catch (_: RuntimeException) {
            // An unavailable notification service is not a denial.
            null
        },
    )

    /** The compact text of this object is also the input to the metadata fingerprint. */
    fun build(
        osVersion: String?,
        deviceModel: String?,
        locale: String?,
        timezone: String?,
        sdkVersion: String?,
        permission: String?,
    ): JsonObject = buildJsonObject {
        val fields = sortedMapOf(
            "os" to "Android",
            "osVersion" to osVersion,
            "deviceModel" to deviceModel,
            "locale" to locale,
            "timezone" to timezone,
            "sdkVersion" to sdkVersion,
            "osNotificationPermission" to permission,
        )
        for ((name, value) in fields) {
            if (value == null || !MobileValidation.metadata(value)) continue
            if (name == "timezone" && !zone.matches(value)) continue
            put(name, value)
        }
    }
}
