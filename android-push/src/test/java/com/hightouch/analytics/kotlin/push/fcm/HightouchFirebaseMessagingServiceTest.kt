@file:OptIn(InternalHightouchApi::class)

package com.hightouch.analytics.kotlin.push.fcm

import com.hightouch.analytics.kotlin.core.InternalHightouchApi

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.firebase.messaging.RemoteMessage
import com.hightouch.analytics.kotlin.push.HightouchPush
import com.hightouch.analytics.kotlin.push.HightouchPushConfig
import com.hightouch.analytics.kotlin.push.internal.PushPreferences
import com.hightouch.analytics.kotlin.push.mockPushAnalytics
import com.hightouch.analytics.kotlin.core.Analytics
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class HightouchFirebaseMessagingServiceTest {

    private lateinit var context: Context
    private lateinit var analytics: Analytics

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PushPreferences(context).clear()
        HightouchPush.resetForTesting()
        analytics = mockPushAnalytics(context)
    }

    @After
    fun tearDown() {
        HightouchPush.resetForTesting()
        PushPreferences(context).clear()
    }

    @Test
    fun `handleTokenRefresh forwards the token to HightouchPush register`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())

        HightouchFirebaseMessagingService.handleTokenRefresh("fcm-abc")

        assertEquals("fcm-abc", PushPreferences(context).token)
        verify {
            analytics.track(eq("CEP Push Token Events"), match<JsonObject> {
                it["token"]?.jsonPrimitive?.content == "fcm-abc"
            }, any())
        }
    }

    @Test
    fun `handleTokenRefresh with an unchanged token within the heartbeat interval is a no-op`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())

        HightouchFirebaseMessagingService.handleTokenRefresh("fcm-abc")
        HightouchFirebaseMessagingService.handleTokenRefresh("fcm-abc")

        verify(exactly = 1) { analytics.track("CEP Push Token Events", any<JsonObject>(), any()) }
    }

    @Test
    fun `handleTokenRefresh does not crash when SDK is uninitialized`() {
        // No HightouchPush.initialize() call.
        HightouchFirebaseMessagingService.handleTokenRefresh("fcm-abc")
    }

    @Test
    fun `handleMessageReceived returns true for a Hightouch payload`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        val msg = mockRemoteMessage(mapOf("hightouch" to """{"messageId":"m-1"}"""))

        val claimed = HightouchFirebaseMessagingService.handleMessageReceived(context, msg)

        assertTrue(claimed)
    }

    @Test
    fun `handleMessageReceived returns false for a non-Hightouch payload so host can keep handling`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        val msg = mockRemoteMessage(mapOf("other_provider" to """{"campaignId":1}"""))

        val claimed = HightouchFirebaseMessagingService.handleMessageReceived(context, msg)

        assertFalse(claimed)
    }

    @Test
    fun `handleMessageReceived returns false for a malformed Hightouch JSON wrapper`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        val msg = mockRemoteMessage(mapOf("hightouch" to "not-json"))

        val claimed = HightouchFirebaseMessagingService.handleMessageReceived(context, msg)

        assertFalse(claimed)
    }

    // MARK: - receive-time permission re-check

    @Test
    fun `a Hightouch push after a permission flip uploads registered with an ordered flush`() {
        initializeWithToken()
        val events = captureTokenEvents()
        setNotificationsEnabled(false)

        val claimed = deliver("""{"messageId":"m-1"}""")

        assertTrue(claimed)
        assertEquals(listOf("registered"), events.flushed.map { it["provider_event_type"]?.jsonPrimitive?.content })
        assertEquals("denied", events.flushed.single()["os_notification_permission"]?.jsonPrimitive?.content)
        assertTrue("the upload must not go through an unordered track() + flush()", events.tracked.isEmpty())
        verify(exactly = 0) { analytics.flush() }
    }

    @Test
    fun `a silent Hightouch push after a permission flip uploads registered with an ordered flush`() {
        initializeWithToken()
        val events = captureTokenEvents()
        setNotificationsEnabled(false)

        deliver("""{"messageId":"m-1","isSilent":true}""")

        assertEquals("denied", events.flushed.single()["os_notification_permission"]?.jsonPrimitive?.content)
        assertTrue(events.tracked.isEmpty())
    }

    @Test
    fun `a command push after a permission flip uploads registered with an ordered flush`() {
        initializeWithToken()
        val events = captureTokenEvents()
        setNotificationsEnabled(false)

        val claimed = deliver("""{"command":{"verb":"syncMessages"}}""")

        assertTrue(claimed)
        assertEquals("denied", events.flushed.single()["os_notification_permission"]?.jsonPrimitive?.content)
        assertTrue(events.tracked.isEmpty())
    }

    @Test
    fun `a Hightouch push with no permission change uploads nothing`() {
        initializeWithToken()
        val events = captureTokenEvents()

        deliver("""{"messageId":"m-1"}""")

        assertTrue(events.isEmpty())
        verify(exactly = 0) { analytics.flush() }
    }

    @Test
    fun `a non-Hightouch message does not re-check the permission`() {
        initializeWithToken()
        val events = captureTokenEvents()
        setNotificationsEnabled(false)

        HightouchFirebaseMessagingService.handleMessageReceived(
            context,
            mockRemoteMessage(mapOf("other_provider" to """{"campaignId":1}""")),
        )

        assertTrue(events.isEmpty())
        verify(exactly = 0) { analytics.flush() }
        assertEquals("authorized", PushPreferences(context).lastReportedNotificationPermission)
    }

    @Test
    fun `a Hightouch push after opting out of data collection uploads nothing`() {
        initializeWithToken()
        HightouchPush.setDataCollectionEnabled(false)
        val events = captureTokenEvents()
        setNotificationsEnabled(false)

        deliver("""{"messageId":"m-1"}""")

        assertTrue(events.isEmpty())
        verify(exactly = 0) { analytics.flush() }
    }

    @Test
    fun `a Hightouch push while analytics is disabled uploads nothing`() {
        initializeWithToken()
        every { analytics.enabled } returns false
        val events = captureTokenEvents()
        setNotificationsEnabled(false)

        deliver("""{"messageId":"m-1"}""")

        assertTrue(events.isEmpty())
        assertEquals("authorized", PushPreferences(context).lastReportedNotificationPermission)
    }

    @Test
    fun `a Hightouch push before initialize is claimed and does not throw`() {
        PushPreferences(context).token = "fcm-from-a-prior-process"

        val claimed = deliver("""{"messageId":"m-1"}""")

        assertTrue(claimed)
        verify(exactly = 0) { analytics.track(any<String>(), any<JsonObject>(), any()) }
        verify(exactly = 0) { analytics.trackAndFlush(any(), any(), any()) }
    }

    private fun initializeWithToken() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-abc")
    }

    private fun deliver(hightouchJson: String): Boolean =
        HightouchFirebaseMessagingService.handleMessageReceived(
            context,
            mockRemoteMessage(mapOf("hightouch" to hightouchJson)),
        )

    private class TokenEvents {
        val tracked = mutableListOf<JsonObject>()
        val flushed = mutableListOf<JsonObject>()
        fun isEmpty() = tracked.isEmpty() && flushed.isEmpty()
    }

    /** Collects the token events sent from here on, split by whether they flush once processed. */
    private fun captureTokenEvents(): TokenEvents {
        clearMocks(analytics, answers = false)
        val events = TokenEvents()
        every { analytics.track("CEP Push Token Events", capture(events.tracked), any()) } returns Unit
        every { analytics.trackAndFlush("CEP Push Token Events", capture(events.flushed), any()) } returns Unit
        return events
    }

    private fun setNotificationsEnabled(enabled: Boolean) {
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(enabled)
    }

    private fun mockRemoteMessage(data: Map<String, String>): RemoteMessage {
        return mockk<RemoteMessage>(relaxed = true).also {
            every { it.data } returns data
        }
    }
}
