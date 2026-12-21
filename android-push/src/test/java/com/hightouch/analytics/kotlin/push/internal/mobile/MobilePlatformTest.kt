package com.hightouch.analytics.kotlin.push.internal.mobile

import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageInfo
import android.os.Process
import android.os.UserManager
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowApplication

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MobilePlatformTest {
    @get:Rule val temp = TemporaryFolder()

    private var directoryReads = 0
    private val context by lazy {
        object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getNoBackupFilesDir(): File {
                directoryReads++
                return temp.root
            }
        }
    }
    private val platform by lazy { MobilePlatform(context) }

    @Test
    @Config(sdk = [23, 33])
    fun freshInstallDistinguishesUpdatesAndFailsClosedOnMissingPackages() {
        val app = object : ContextWrapper(context) {
            override fun getPackageName() = "com.hightouch.fixture"
        }
        val fixture = MobilePlatform(app)
        assertTrue(fixture.freshInstall())
        fun install(updatedAt: Long) {
            shadowOf(app.packageManager).installPackage(PackageInfo().apply {
                packageName = app.packageName
                firstInstallTime = 100L
                lastUpdateTime = updatedAt
            })
        }
        install(100L)
        assertTrue(fixture.freshInstall())
        install(200L)
        assertFalse(fixture.freshInstall())
    }

    @Test
    fun customProcessAndUnlockAreRecheckedWithoutCreatingStorage() {
        context.applicationInfo.processName = "custom"
        ShadowApplication.setProcessName("custom:fcm")
        assertFalse(platform.isMainProcess())
        assertNull(platform.root())
        ShadowApplication.setProcessName("custom")
        assertTrue(platform.isMainProcess())
        val user = shadowOf(context.getSystemService(Context.USER_SERVICE) as UserManager)
        user.setUserUnlocked(false)
        assertFalse(platform.unlocked())
        assertNull(platform.root())
        assertEquals(0, directoryReads)
        user.setUserUnlocked(true)
        val expected = File(temp.root.canonicalFile, "hightouch/mobile")
        assertEquals(expected, platform.root())
        assertFalse(expected.exists())
        Files.createSymbolicLink(File(temp.root, "hightouch").toPath(), temp.newFolder().toPath())
        assertNull(platform.root())
    }

    @Test
    @Config(sdk = [23, 27])
    fun pre28UsesOwnPidAndNotAnotherProcessWithTheExpectedName() {
        context.applicationInfo.processName = "main"
        val manager = shadowOf(context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
        fun process(name: String, pid: Int) = ActivityManager.RunningAppProcessInfo(name, pid, emptyArray())
        manager.setProcesses(listOf(process("main", Process.myPid() + 1), process("secondary", Process.myPid())))
        assertFalse(platform.isMainProcess())
        manager.setProcesses(listOf(process("main", Process.myPid())))
        assertTrue(platform.isMainProcess())
    }

    @Test
    @Config(sdk = [22])
    fun unsupportedPlatformDoesNotReadFiles() {
        assertNull(platform.root())
        assertEquals(0, directoryReads)
    }
}
