package com.hightouch.analytics.kotlin.push.internal.mobile

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.google.firebase.messaging.FirebaseMessagingService
import com.hightouch.analytics.kotlin.android.Analytics
import com.hightouch.analytics.kotlin.push.HightouchMobileRegion
import com.hightouch.analytics.kotlin.push.HightouchPush
import com.hightouch.analytics.kotlin.push.HightouchPushConfig
import com.hightouch.analytics.kotlin.push.HightouchPushLinkState
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason
import com.hightouch.analytics.kotlin.push.fcm.HightouchFirebaseMessagingService
import com.hightouch.analytics.kotlin.push.internal.DeviceIdStore
import com.hightouch.analytics.kotlin.push.internal.PushPreferences
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val PROBE = "secondary-token-result"
private val config = HightouchPushConfig.Builder(
    "d76a8a65-fb33-41c7-bd0d-cfd434b9a3a1", HightouchMobileRegion.AWS_US_EAST_1,
).build()

/** An app-owned FCM service, started by the OS in :push_probe. */
class SecondaryTokenService : FirebaseMessagingService() {
    override fun onCreate() {
        super.onCreate()
        val platform = MobilePlatform(this)
        val analytics = Analytics("secondary", applicationContext) { autoAddSegmentDestination = false }
        HightouchPush.initialize(analytics, config)
        onNewToken("secondary-token")

        // Read the preference in the writing process: the main process's cached copy could
        // otherwise hide a regression. Deliberately bypass root() for the independent lock probe.
        val acquired = EngineLock.acquire(File(noBackupFilesDir, "hightouch/mobile"))
        val unsupported = HightouchPushLinkState.Unavailable(HightouchPushUnavailableReason.UNSUPPORTED_PLATFORM)
        val result = JSONObject()
            .put("pid", Process.myPid())
            .put("main", platform.isMainProcess())
            .put("hasRoot", platform.root() != null)
            .put("acquired", acquired)
            .put("unsupported", HightouchPush.linkState == unsupported)
            .put("tokenUnchanged", PushPreferences(this).token == "main-token")
        File(cacheDir, PROBE).writeText(result.toString())
    }

    override fun onNewToken(token: String) {
        HightouchFirebaseMessagingService.handleTokenRefresh(token)
    }
}

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 23)
class MobileProcessTest {
    @Test
    fun secondInitializeKeepsLockAndSecondaryTokenIsInert() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        resetMobileTestStorage(context)
        val root = requireNotNull(MobilePlatform(context).root())
        val analytics = Analytics("main", context) { autoAddSegmentDestination = false }
        val connected = CountDownLatch(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) = connected.countDown()
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        val probe = File(context.cacheDir, PROBE)
        probe.delete()
        val prefs = context.getSharedPreferences(PushPreferences.FILE_NAME, Context.MODE_PRIVATE)
        val original = prefs.getString(PushPreferences.KEY_FCM_TOKEN, null)
        try {
            repeat(2) { HightouchPush.initialize(analytics, config) }
            assertFalse(HightouchPush.linkState is HightouchPushLinkState.Unavailable)
            assertTrue(File(root, "engine.lock").isFile)
            // Wait for the engine to finish the initial credential mint and journal merge.
            // This host has no Firebase credentials and supplies no provider token.
            runBlocking { withTimeout(30_000) { HightouchPush.identify("probe", jwt = null) } }
            assertTrue(prefs.edit().putString(PushPreferences.KEY_FCM_TOKEN, "main-token").commit())
            val legacy = File(context.noBackupFilesDir, DeviceIdStore.FILE_NAME)
            assertFalse(legacy.exists())
            val before = snapshot(root)
            val intent = Intent(context, SecondaryTokenService::class.java)
            assertTrue(context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
            try {
                assertTrue(connected.await(20, TimeUnit.SECONDS))
                val result = JSONObject(probe.readText())
                assertNotEquals(Process.myPid(), result.getInt("pid"))
                assertFalse(result.getBoolean("main"))
                assertFalse(result.getBoolean("hasRoot"))
                assertFalse(result.getBoolean("acquired"))
                assertTrue(result.getBoolean("unsupported"))
                assertTrue(result.getBoolean("tokenUnchanged"))
                assertFalse(legacy.exists())
                assertEquals(before, snapshot(root))
            } finally {
                context.unbindService(connection)
            }
        } finally {
            probe.delete()
            prefs.edit().putString(PushPreferences.KEY_FCM_TOKEN, original).commit()
            instrumentation.runOnMainSync { HightouchPush.resetForTesting() }
            analytics.shutdown()
        }
    }

    // Never open engine.lock here: closing a second descriptor would release the POSIX lock.
    private fun snapshot(root: File) = root.walkTopDown().associate {
        val hash = if (it.isFile && it.name != "engine.lock") it.readBytes().contentHashCode() else null
        it.relativeTo(root).path to (it.lastModified() to hash)
    }
}
