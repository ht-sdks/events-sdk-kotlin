@file:OptIn(InternalHightouchApi::class)

package com.hightouch.analytics.kotlin.push

import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.core.InternalHightouchApi
import com.hightouch.analytics.kotlin.push.internal.PushPreferences
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.verify
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class HightouchPushNotificationPermissionTest {

    private lateinit var context: Context
    private lateinit var analytics: Analytics
    private val tokenEvents = mutableListOf<JsonObject>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PushPreferences(context).clear()
        HightouchPush.resetForTesting()
        analytics = mockPushAnalytics(context)
        every { analytics.track("CEP Push Token Events", capture(tokenEvents), any()) } returns Unit
    }

    @After
    fun tearDown() {
        HightouchPush.resetForTesting()
        PushPreferences(context).clear()
    }

    // MARK: - stamping

    @Test
    fun `registered carries authorized when notifications are enabled`() {
        setNotificationsEnabled(true)
        initialize()

        HightouchPush.register("fcm-token")

        assertEquals("authorized", permissionOf(tokenEvents.single()))
        assertEquals("authorized", PushPreferences(context).lastReportedNotificationPermission)
    }

    @Test
    fun `registered carries denied when notifications are disabled`() {
        setNotificationsEnabled(false)
        initialize()

        HightouchPush.register("fcm-token")

        assertEquals("denied", permissionOf(tokenEvents.single()))
        assertEquals("denied", PushPreferences(context).lastReportedNotificationPermission)
    }

    @Test
    fun `logout stamps the current permission on the disabled event`() {
        initialize()
        HightouchPush.register("fcm-token")
        HightouchPush.identify("user-1")
        setNotificationsEnabled(false)
        tokenEvents.clear()

        HightouchPush.logout()

        val disabled = tokenEvents.single()
        assertEquals("disabled", providerEventType(disabled))
        assertEquals("denied", permissionOf(disabled))
    }

    @Test
    fun `logout stamps authorized on the disabled event when notifications are enabled`() {
        initialize()
        HightouchPush.register("fcm-token")
        HightouchPush.identify("user-1")
        tokenEvents.clear()

        HightouchPush.logout()

        assertEquals("authorized", permissionOf(tokenEvents.single()))
    }

    @Test
    fun `wipeData clears the reported permission and the deleted event has no permission`() {
        initialize()
        HightouchPush.register("fcm-token")
        HightouchPush.identify("user-1")
        val deleted = mutableListOf<JsonObject>()
        every {
            analytics.trackBypassingDataCollection("CEP Push Token Events", capture(deleted), any())
        } returns Unit

        HightouchPush.wipeData()

        assertEquals("deleted", providerEventType(deleted.single()))
        assertFalse(deleted.single().containsKey(PERMISSION_PROPERTY))
        assertNull(PushPreferences(context).lastReportedNotificationPermission)
    }

    @Test
    fun `turning data collection on after wipeData reports the permission again`() {
        initialize()
        HightouchPush.register("fcm-token")
        HightouchPush.wipeData()
        tokenEvents.clear()

        HightouchPush.setDataCollectionEnabled(true)

        assertEquals("authorized", permissionOf(tokenEvents.single()))
        assertEquals("authorized", PushPreferences(context).lastReportedNotificationPermission)
    }

    // MARK: - upload gate

    @Test
    fun `shouldUploadToken uploads when only the permission changed`() {
        val interval = TimeUnit.HOURS.toMillis(24)
        val now = interval * 10
        assertTrue(
            HightouchPush.shouldUploadToken(
                incomingToken = "same-token",
                lastUploadedToken = "same-token",
                lastUploadedAtMillis = now - 1,
                nowMillis = now,
                intervalMillis = interval,
                permissionChanged = true,
            ),
        )
    }

    @Test
    fun `a permission flip inside the heartbeat interval uploads once`() {
        initialize()
        HightouchPush.register("fcm-token")
        tokenEvents.clear()
        setNotificationsEnabled(false)

        assertTrue(HightouchPush.registerIfDue("fcm-token"))
        assertFalse(HightouchPush.registerIfDue("fcm-token"))

        assertEquals(listOf("denied"), tokenEvents.map(::permissionOf))
        assertEquals("denied", PushPreferences(context).lastReportedNotificationPermission)
    }

    @Test
    fun `a permission upload stamps the heartbeat so a racing token fetch finds nothing due`() {
        initialize()
        HightouchPush.register("fcm-token")
        PushPreferences(context).lastUploadedAtMillis =
            System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1)
        setNotificationsEnabled(false)
        val before = System.currentTimeMillis()

        HightouchPush.refreshNotificationPermission()
        tokenEvents.clear()
        HightouchPush.registerFetchedTokenIfDue("fcm-token", "fcm-token")

        assertTrue(PushPreferences(context).lastUploadedAtMillis >= before)
        assertTrue(tokenEvents.isEmpty())
    }

    @Test
    fun `a first run with no reported permission uploads inside the heartbeat interval`() {
        val prefs = PushPreferences(context)
        prefs.token = "fcm-token"
        prefs.lastUploadedAtMillis = System.currentTimeMillis()
        initialize()

        HightouchPush.refreshNotificationPermission()
        HightouchPush.refreshNotificationPermission()

        assertEquals(listOf("authorized"), tokenEvents.map(::permissionOf))
    }

    @Test
    fun `with data collection off nothing uploads and the reported permission stays cleared`() {
        initialize()
        HightouchPush.setDataCollectionEnabled(false)
        HightouchPush.register("fcm-token")
        assertNull(PushPreferences(context).lastReportedNotificationPermission)
        clearMocks(analytics, answers = false)
        tokenEvents.clear()

        setNotificationsEnabled(false)
        HightouchPush.refreshNotificationPermission()
        assertFalse(HightouchPush.registerIfDue("fcm-token"))

        verify(exactly = 0) { analytics.track(any<String>(), any<JsonObject>(), any()) }
        assertNull(PushPreferences(context).lastReportedNotificationPermission)

        HightouchPush.setDataCollectionEnabled(true)

        assertEquals(listOf("denied"), tokenEvents.map(::permissionOf))
        assertEquals("denied", PushPreferences(context).lastReportedNotificationPermission)
    }

    @Test
    fun `a register while analytics is disabled clears the reported permission`() {
        initialize()
        HightouchPush.register("fcm-token")
        assertEquals("authorized", PushPreferences(context).lastReportedNotificationPermission)

        every { analytics.enabled } returns false
        HightouchPush.register("fcm-token")

        assertNull(PushPreferences(context).lastReportedNotificationPermission)
    }

    // MARK: - refreshNotificationPermission

    @Test
    fun `refreshNotificationPermission before initialize does nothing`() {
        PushPreferences(context).token = "fcm-token"

        HightouchPush.refreshNotificationPermission()

        verify(exactly = 0) { analytics.track(any<String>(), any<JsonObject>(), any()) }
    }

    @Test
    fun `refreshNotificationPermission without a token does nothing`() {
        initialize()

        HightouchPush.refreshNotificationPermission()

        verify(exactly = 0) { analytics.track(any<String>(), any<JsonObject>(), any()) }
        assertNull(PushPreferences(context).lastReportedNotificationPermission)
    }

    @Test
    fun `refreshNotificationPermission uploads on change only`() {
        initialize()
        HightouchPush.register("fcm-token")
        tokenEvents.clear()

        HightouchPush.refreshNotificationPermission()
        assertTrue(tokenEvents.isEmpty())

        setNotificationsEnabled(false)
        HightouchPush.refreshNotificationPermission()
        setNotificationsEnabled(true)
        HightouchPush.refreshNotificationPermission()

        assertEquals(listOf("denied", "authorized"), tokenEvents.map(::permissionOf))
        assertEquals(listOf("registered", "registered"), tokenEvents.map(::providerEventType))
    }

    // MARK: - activity resume

    @Test
    fun `initialize registers the activity resume check and reset removes it`() {
        assertFalse(HightouchPush.hasActivityResumeCheck)

        initialize()
        assertTrue(HightouchPush.hasActivityResumeCheck)

        HightouchPush.resetForTesting()
        assertFalse(HightouchPush.hasActivityResumeCheck)
    }

    @Test
    fun `an activity resume after a permission flip uploads once`() {
        initialize()
        initialize()
        HightouchPush.register("fcm-token")
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        tokenEvents.clear()

        setNotificationsEnabled(false)
        activity.pause().resume()
        activity.pause().resume()

        assertEquals(listOf("denied"), tokenEvents.map(::permissionOf))
    }

    @Test
    fun `an activity resume with no permission change uploads nothing`() {
        initialize()
        HightouchPush.register("fcm-token")
        tokenEvents.clear()

        Robolectric.buildActivity(Activity::class.java).setup().pause().resume()

        assertTrue(tokenEvents.isEmpty())
    }

    @Test
    fun `reset unregisters the activity resume check`() {
        initialize()
        HightouchPush.resetForTesting()
        initializeWith(NonApplicationContext(context))
        HightouchPush.register("fcm-token")
        tokenEvents.clear()

        setNotificationsEnabled(false)
        Robolectric.buildActivity(Activity::class.java).setup()

        assertTrue("a leaked callback would have uploaded on resume", tokenEvents.isEmpty())
        HightouchPush.refreshNotificationPermission()
        assertEquals(listOf("denied"), tokenEvents.map(::permissionOf))
    }

    @Test
    fun `a non-Application context skips the activity resume check`() {
        initializeWith(NonApplicationContext(context))

        assertFalse(HightouchPush.hasActivityResumeCheck)
    }

    // MARK: - collection off or analytics disabled after a registration

    @Test
    fun `opting out after a registration uploads nothing when the permission flips`() {
        initialize()
        HightouchPush.register("fcm-token")
        val stampBefore = PushPreferences(context).lastUploadedAtMillis
        HightouchPush.setDataCollectionEnabled(false)
        clearMocks(analytics, answers = false)

        setNotificationsEnabled(false)
        HightouchPush.refreshNotificationPermission()
        HightouchPush.onPushReceived()
        Robolectric.buildActivity(Activity::class.java).setup()

        assertFalse(HightouchPush.registerIfDue("fcm-token"))
        verify(exactly = 0) { analytics.track(any<String>(), any<JsonObject>(), any()) }
        verify(exactly = 0) { analytics.trackAndFlush(any(), any(), any()) }
        assertEquals(stampBefore, PushPreferences(context).lastUploadedAtMillis)
        assertEquals("authorized", PushPreferences(context).lastReportedNotificationPermission)
    }

    @Test
    fun `opting back in after a flip while opted out reports the new permission`() {
        initialize()
        HightouchPush.register("fcm-token")
        HightouchPush.setDataCollectionEnabled(false)
        setNotificationsEnabled(false)
        HightouchPush.refreshNotificationPermission()
        tokenEvents.clear()

        HightouchPush.setDataCollectionEnabled(true)

        assertEquals(listOf("denied"), tokenEvents.map(::permissionOf))
    }

    @Test
    fun `while analytics is disabled, resumes and pushes register nothing for an unchanged token`() {
        initialize()
        HightouchPush.register("fcm-token")
        val stampBefore = PushPreferences(context).lastUploadedAtMillis
        every { analytics.enabled } returns false
        clearMocks(analytics, answers = false)
        tokenEvents.clear()

        setNotificationsEnabled(false)
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        activity.pause().resume()
        HightouchPush.onPushReceived()

        assertFalse(HightouchPush.registerIfDue("fcm-token"))
        verify(exactly = 0) { analytics.track(any<String>(), any<JsonObject>(), any()) }
        verify(exactly = 0) { analytics.trackAndFlush(any(), any(), any()) }
        assertEquals(stampBefore, PushPreferences(context).lastUploadedAtMillis)
        assertEquals("authorized", PushPreferences(context).lastReportedNotificationPermission)

        every { analytics.enabled } returns true
        activity.pause().resume()

        assertEquals(listOf("denied"), tokenEvents.map(::permissionOf))
    }

    @Test
    fun `while analytics is disabled a rotated token is still stored`() {
        initialize()
        HightouchPush.register("fcm-token")
        every { analytics.enabled } returns false

        assertTrue(HightouchPush.registerIfDue("fcm-token-2"))

        assertEquals("fcm-token-2", PushPreferences(context).token)
        assertEquals(0L, PushPreferences(context).lastUploadedAtMillis)
        assertNull(PushPreferences(context).lastReportedNotificationPermission)
    }

    // MARK: - receive-time re-check

    @Test
    fun `onPushReceived before initialize does nothing`() {
        PushPreferences(context).token = "fcm-token"

        HightouchPush.onPushReceived()

        verify(exactly = 0) { analytics.trackAndFlush(any(), any(), any()) }
    }

    @Test
    fun `onPushReceived uploads a flip through trackAndFlush only`() {
        initialize()
        HightouchPush.register("fcm-token")
        val flushed = mutableListOf<JsonObject>()
        every { analytics.trackAndFlush("CEP Push Token Events", capture(flushed), any()) } returns Unit
        clearMocks(analytics, answers = false)
        tokenEvents.clear()
        setNotificationsEnabled(false)

        HightouchPush.onPushReceived()
        HightouchPush.onPushReceived()

        assertEquals(listOf("denied"), flushed.map(::permissionOf))
        assertTrue(tokenEvents.isEmpty())
        verify(exactly = 0) { analytics.flush() }
    }

    private fun initialize() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
    }

    private fun initializeWith(application: Context) {
        every { analytics.configuration.application } returns application
        initialize()
    }

    private fun setNotificationsEnabled(enabled: Boolean) {
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(enabled)
    }

    private fun permissionOf(properties: JsonObject): String? =
        properties[PERMISSION_PROPERTY]?.jsonPrimitive?.content

    private fun providerEventType(properties: JsonObject): String? =
        properties["provider_event_type"]?.jsonPrimitive?.content

    /** A context whose application context is itself, so it is never an [android.app.Application]. */
    private class NonApplicationContext(base: Context) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
    }

    private companion object {
        const val PERMISSION_PROPERTY = "os_notification_permission"
    }
}
