package com.hightouch.analytics.kotlin.push.internal.mobile

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.StrictMode
import androidx.core.os.UserManagerCompat
import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.push.internal.OsNotificationPermission
import java.io.File
import java.util.Locale
import java.util.TimeZone
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class MobilePlatform(private val context: Context) {
    fun isMainProcess(): Boolean = try {
        val main = context.applicationInfo.processName ?: context.packageName
        val current = try {
            if (Build.VERSION.SDK_INT >= 28) {
                Application.getProcessName()
            } else {
                val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                manager.runningAppProcesses?.firstOrNull { it.pid == Process.myPid() }?.processName
            }
        } catch (_: Exception) {
            null
        }
        main.isNotEmpty() && main == (current?.takeIf { it.isNotEmpty() } ?: procName())
    } catch (_: Exception) {
        false
    }

    private fun procName(): String? {
        val policy = StrictMode.allowThreadDiskReads()
        try {
            // cmdline is NUL-delimited. Never accept a truncated name as the main process.
            return File("/proc/self/cmdline").inputStream().buffered().use { input ->
                val bytes = ByteArray(4096)
                for (i in bytes.indices) {
                    val byte = input.read()
                    if (byte <= 0) return@use String(bytes, 0, i, Charsets.UTF_8)
                    bytes[i] = byte.toByte()
                }
                null
            }
        } finally {
            StrictMode.setThreadPolicy(policy)
        }
    }

    fun unlocked(): Boolean = try {
        UserManagerCompat.isUserUnlocked(context)
    } catch (_: Exception) {
        false
    }

    /** Resolve the credential-protected storage location without creating it. */
    fun root(): File? {
        if (Build.VERSION.SDK_INT < 23 || !isMainProcess() || !unlocked()) return null
        return try {
            if (Build.VERSION.SDK_INT >= 24 && context.isDeviceProtectedStorage) return null
            val base = context.noBackupFilesDir?.canonicalFile ?: return null
            val root = File(base, "hightouch/mobile")
            root.takeIf { it.canonicalFile == it }
        } catch (_: Exception) {
            null
        }
    }
}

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
