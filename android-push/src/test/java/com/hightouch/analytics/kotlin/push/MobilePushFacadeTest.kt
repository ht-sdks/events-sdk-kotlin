@file:OptIn(com.hightouch.analytics.kotlin.core.InternalHightouchApi::class)

package com.hightouch.analytics.kotlin.push

import android.app.ActivityManager
import android.content.Context
import android.os.Looper
import android.os.Process
import android.os.UserManager
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.core.emptyJsonObject
import com.hightouch.analytics.kotlin.push.HightouchPushIdentifyResult as Identify
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult as Subscription
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus.UNSUBSCRIBED
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason as Reason
import com.hightouch.analytics.kotlin.push.fcm.HightouchFirebaseMessagingService
import com.hightouch.analytics.kotlin.push.internal.DeviceIdStore
import com.hightouch.analytics.kotlin.push.internal.PushPreferences
import com.hightouch.analytics.kotlin.push.messages.awaitMain
import io.mockk.every
import io.mockk.verify
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [25])
class MobilePushFacadeTest {
    private lateinit var context: Context
    private lateinit var analytics: Analytics
    private val config = HightouchPushConfig.Builder(APP_ID, HightouchMobileRegion.AWS_US_EAST_1).build()
    private val legacyFile get() = File(context.noBackupFilesDir, DeviceIdStore.FILE_NAME)
    private val root get() = File(context.noBackupFilesDir, "hightouch/mobile")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        HightouchPush.resetForTesting()
        PushPreferences(context).clear()
        legacyFile.delete()
        analytics = mockPushAnalytics(context)
        process(context.applicationInfo.processName ?: context.packageName)
    }

    private fun process(name: String) {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(manager).setProcesses(listOf(ActivityManager.RunningAppProcessInfo(name, Process.myPid(), null)))
    }

    @After
    fun tearDown() {
        HightouchPush.resetForTesting()
        PushPreferences(context).clear()
        legacyFile.delete()
    }

    @Test
    fun `all result APIs are unavailable before initialization and in legacy mode`() {
        checkUnavailable(Reason.MOBILE_API_NOT_CONFIGURED)
        HightouchFirebaseMessagingService.handleTokenRefresh("pre-init")
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder(APP_ID).build())
        checkUnavailable(Reason.MOBILE_API_NOT_CONFIGURED)
        assertNull(HightouchPush.fcmToken)
        HightouchPush.identify(" ")
        verify { analytics.identify(" ") }
    }

    @Test
    @Config(sdk = [21, 22])
    fun `old Android does local analytics but never creates legacy evidence or deletes by restored token`() {
        checkOff(config, Reason.UNSUPPORTED_PLATFORM)
    }

    @Test
    @Config(sdk = [22])
    fun `old Android can delete only a proven legacy row and capture its outgoing user`() {
        val prefs = PushPreferences(context)
        prefs.token = "legacy-token"
        val id = DeviceIdStore(context).getOrCreate()
        val events = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val caller = Thread.currentThread()
        every { analytics.trackBypassingDataCollection(allAny()) } answers {
            assertFalse(Thread.currentThread() === caller)
            events.add(secondArg())
        }
        HightouchPush.initialize(analytics, config)
        assertNull(HightouchPush.cepDeviceId)
        HightouchPush.identify("old")
        HightouchPush.register("ignored")
        HightouchPush.wipeData()
        verify(timeout = 5000) { analytics.flush() }
        val deleted = events.single()
        assertEquals("deleted", deleted["provider_event_type"]?.jsonPrimitive?.content)
        assertEquals(APP_ID, deleted["app_id"]?.jsonPrimitive?.content)
        assertEquals(id, deleted["device_id"]?.jsonPrimitive?.content)
        assertEquals("legacy-token", deleted["token"]?.jsonPrimitive?.content)
        assertEquals("old", deleted["userId"]?.jsonPrimitive?.content)
        legacyFile.delete()
        HightouchPush.wipeData()
        // Wait for the serial engine dispatcher to finish checking the missing file.
        runBlocking { HightouchPush.mobileBinding!!.withLegacyWipeEvidence { error("Unexpected ID") }!!.join() }
        assertEquals(1, events.size)
        assertFalse(legacyFile.exists())
        assertFalse(root.exists())
    }

    @Test
    fun `secondary process is inert for push`() {
        process("${context.packageName}:service")
        ShadowLog.clear()
        checkOff(config, Reason.UNSUPPORTED_PLATFORM)
        HightouchPush.initialize(analytics, config)
        HightouchPush.logout()
        assertEquals(1, identityWarnings())
    }

    private fun identityWarnings() = ShadowLog.getLogsForTag("HightouchPush")
        .count { it.type == Log.WARN && "main process" in it.msg }

    @Test
    fun `secondary process warns on whichever identity call comes first`() {
        process("${context.packageName}:service")
        val calls = listOf<() -> Unit>({ HightouchPush.identify("user") }, HightouchPush::logout, HightouchPush::wipeData)
        for (call in calls) {
            HightouchPush.resetForTesting()
            ShadowLog.clear()
            HightouchPush.initialize(analytics, config)
            HightouchPush.register("ignored")
            assertEquals(0, identityWarnings())
            call()
            assertEquals(1, identityWarnings())
        }
    }

    @Test
    fun `locked user is inert for push`() {
        shadowOf(context.getSystemService(Context.USER_SERVICE) as UserManager).setUserUnlocked(false)
        ShadowLog.clear()
        checkOff(config, Reason.CREDENTIAL_STORAGE)
        assertEquals(0, identityWarnings())
    }

    @Test
    fun `invalid configuration does not fall back to legacy`() {
        val invalid = HightouchPushConfig.Builder("not-an-app", HightouchMobileRegion.AWS_US_EAST_1).build()
        checkOff(invalid, Reason.INVALID_CONFIGURATION)
    }

    private fun checkOff(config: HightouchPushConfig, reason: Reason) {
        PushPreferences(context).token = "cached"
        HightouchFirebaseMessagingService.handleTokenRefresh("pre-init")
        HightouchPush.initialize(analytics, config)
        assertNull(HightouchPush.fcmToken)
        checkUnavailable(reason)
        HightouchPush.register("host")
        HightouchFirebaseMessagingService.handleTokenRefresh("provider")
        HightouchPush.refreshNotificationPermission()
        HightouchPush.setDataCollectionEnabled(false)
        HightouchPush.setDataCollectionEnabled(true)
        HightouchPush.identify("user")
        assertEquals("user", HightouchPush.userId)
        verify { analytics.identify("user") }
        HightouchPush.logout()
        assertNull(HightouchPush.userId)
        HightouchPush.wipeData()
        assertFalse(HightouchPush.isDataCollectionEnabled)
        assertNull(HightouchPush.cepDeviceId)
        assertEquals("cached", PushPreferences(context).token)
        assertFalse(legacyFile.exists())
        assertFalse(root.exists())
        verify(exactly = 0) { analytics.track(allAny<String>()) }
        verify(exactly = 0) { analytics.trackBypassingDataCollection(allAny()) }
    }

    private fun checkUnavailable(reason: Reason) {
        assertEquals(HightouchPushLinkState.Unavailable(reason), HightouchPush.linkState)
        assertEquals(HightouchPushDataDeletionStatus.Unavailable(reason), HightouchPush.dataDeletionStatus)
        val unavailable = Identify.Unavailable(reason)
        val subscription = Subscription.Unavailable(reason)
        val results = mutableListOf<Any>()
        fun receive(result: Any) {
            assertSame(Looper.getMainLooper(), Looper.myLooper())
            assertFalse(Thread.holdsLock(HightouchPush))
            results.add(result)
        }
        val id = HightouchPushCallback<Identify>(::receive)
        val consent = HightouchPushCallback<Subscription>(::receive)
        val version = HightouchPushConsentVersion.fromExternal("version")
        runBlocking(Dispatchers.Default) {
            with(HightouchPush) {
                setJwt("u", JWT)
                assertEquals(unavailable, identify("u", jwt = null))
                assertEquals(unavailable, identify("u", emptyJsonObject, JWT))
                assertEquals(subscription, getSubscription("u", TOPIC))
                assertEquals(subscription, prepareSubscriptionUpdate("u", TOPIC, JWT))
                assertEquals(subscription, updateSubscription("u", TOPIC, UNSUBSCRIBED, version))
                assertEquals(subscription, getGuestSubscription(TOPIC))
                assertEquals(subscription, updateGuestSubscription(TOPIC, UNSUBSCRIBED, null))
                identify("u", null, id)
                identify("u", emptyJsonObject, JWT, id)
                getSubscription("u", TOPIC, callback = consent)
                getSubscription("u", TOPIC, JWT, consent)
                prepareSubscriptionUpdate("u", TOPIC, callback = consent)
                prepareSubscriptionUpdate("u", TOPIC, JWT, consent)
                updateSubscription("u", TOPIC, UNSUBSCRIBED, version, callback = consent)
                updateSubscription("u", TOPIC, UNSUBSCRIBED, version, JWT, consent)
                getGuestSubscription(TOPIC, consent)
                updateGuestSubscription(TOPIC, UNSUBSCRIBED, null, consent)
            }
        }
        assertTrue(awaitMain { results.size == 10 })
        assertEquals(2, results.count { it == unavailable })
        assertEquals(8, results.count { it == subscription })
    }

    @Test
    @Config(sdk = [22])
    fun `consent checks SDK and platform availability before malformed arguments`() = runBlocking {
        HightouchPush.initialize(analytics, config)
        val unsupported = Subscription.Unavailable(Reason.UNSUPPORTED_PLATFORM)
        assertEquals(unsupported, HightouchPush.getSubscription("", "bad"))
        assertEquals(unsupported, HightouchPush.getGuestSubscription("bad"))
        assertEquals(unsupported, HightouchPush.prepareSubscriptionUpdate("user", TOPIC, "bad"))
        every { analytics.enabled } returns false
        assertEquals(Subscription.Unavailable(Reason.SDK_DISABLED), HightouchPush.getSubscription("", "bad"))
    }

    @Test
    fun `internal token fetch and activity test helpers are hidden from Java`() {
        val methods = HightouchPush::class.java.declaredMethods
        for (prefix in listOf("registerFetchedTokenIfDue", "getHasActivityResumeCheck")) {
            val helpers = methods.filter { it.name.startsWith(prefix) }
            assertTrue(helpers.isNotEmpty() && helpers.all { it.isSynthetic })
        }
    }

    @Test
    fun `input rejection precedes any local identity change`() = runBlocking {
        HightouchPush.initialize(analytics, config)
        for (invalid in listOf("", "  ", "a\nb")) {
            HightouchPush.identify(invalid)
            assertEquals(Identify.Unavailable(Reason.INVALID_USER_ID), HightouchPush.identify(invalid, JWT))
        }
        assertEquals(
            Identify.AuthenticationFailed(HightouchPushJwtError.INVALID),
            HightouchPush.identify("user", buildJsonObject { put("key", "value") }, "bad"),
        )
        assertNull(HightouchPush.userId)
        verify(exactly = 0) { analytics.identify(allAny<String>()) }
        verify(exactly = 0) { analytics.reset() }
    }

    @Test
    fun `getters complete while a writer holds the facade monitor`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder(APP_ID).build())
        HightouchPush.identify("u")
        HightouchPush.register("token")
        val reader = FutureTask {
            with(HightouchPush) {
                assertTrue(isInitialized)
                assertEquals("u", userId)
                assertEquals("token", fcmToken)
                assertEquals("anon-123", anonymousId)
                assertTrue(isDataCollectionEnabled)
                assertEquals(APP_ID, cepAppId)
                assertSame(analytics, cepAnalytics)
                assertFalse(cepDeviceId.isNullOrEmpty())
                assertNull(cepSilentPushListener)
                assertNull(cepChannelId)
                assertNull(cepSmallIconResId)
                assertNull(cepColorResId)
                assertTrue(cepAutoLaunchApp)
                assertTrue(linkState is HightouchPushLinkState.Unavailable)
                assertTrue(dataDeletionStatus is HightouchPushDataDeletionStatus.Unavailable)
            }
        }
        synchronized(HightouchPush) {
            Thread(reader).start()
            reader.get(3, TimeUnit.SECONDS)
        }
    }

    private companion object {
        const val APP_ID = "BA07BAAC-EC20-43AA-880E-4D28D05C4E54"
        const val TOPIC = "23456789-1234-4234-8234-123456789012"
        const val JWT = "header.payload.signature"
    }
}
