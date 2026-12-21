package com.hightouch.analytics.kotlin.push.internal.mobile

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.StrictMode
import androidx.core.os.UserManagerCompat
import java.io.File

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

    /** No Mobile directory creation here: legacy initialization must be able to observe absence. */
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

    fun freshInstall(): Boolean = try {
        val info = if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        info.firstInstallTime == info.lastUpdateTime
    } catch (_: Exception) {
        // A failed lookup must not let a potentially restored token bypass the restore guard.
        true
    }
}
