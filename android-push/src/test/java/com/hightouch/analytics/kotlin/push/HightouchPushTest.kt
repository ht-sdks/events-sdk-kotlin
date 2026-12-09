@file:OptIn(InternalHightouchApi::class)

package com.hightouch.analytics.kotlin.push

import android.content.Context
import com.hightouch.analytics.kotlin.core.InternalHightouchApi
import androidx.test.core.app.ApplicationProvider
import com.hightouch.analytics.kotlin.push.internal.DeviceIdStore
import com.hightouch.analytics.kotlin.push.internal.PushPreferences
import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.core.BaseEvent
import com.hightouch.analytics.kotlin.core.Configuration
import com.hightouch.analytics.kotlin.core.TrackEvent
import com.hightouch.analytics.kotlin.core.platform.EnrichmentClosure
import com.hightouch.analytics.kotlin.core.platform.plugins.DeviceToken
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class HightouchPushTest {

    private lateinit var context: Context
    private lateinit var analytics: Analytics

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        // clear prefs from prior tests so token doesn't leak across cases
        PushPreferences(context).clear()
        HightouchPush.resetForTesting()
        analytics = newMockAnalytics(context, userId = null, anonymousId = "anon-123")
    }

    @After
    fun tearDown() {
        HightouchPush.resetForTesting()
        PushPreferences(context).clear()
    }

    @Test
    fun `initialize preserves cached token across SDK restarts`() {
        PushPreferences(context).token = "cached-fcm-token"

        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())

        // After init, the cached token should still be retrievable from preferences.
        assertEquals("cached-fcm-token", PushPreferences(context).token)
    }

    @Test
    fun `register persists token and fires Push Token Registered with expected properties`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())

        val capturedProps = slot<JsonObject>()
        every {
            analytics.track("CEP Push Token Events", capture(capturedProps), any())
        } returns Unit

        HightouchPush.register("fcm-token-xyz")

        assertEquals("fcm-token-xyz", PushPreferences(context).token)

        val props = capturedProps.captured
        assertEquals("registered", props["provider_event_type"]?.jsonPrimitive?.content)
        assertEquals("fcm-token-xyz", props["token"]?.jsonPrimitive?.content)
        assertEquals("android", props["platform"]?.jsonPrimitive?.content)
        assertEquals("push", props["channel_type"]?.jsonPrimitive?.content)
        assertEquals("push_sdk", props["_ht_cep_source"]?.jsonPrimitive?.content)
        assertEquals("app-1", props["app_id"]?.jsonPrimitive?.content)
    }

    @Test
    fun `identify calls analytics-identify and re-fires register when token is cached`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")

        HightouchPush.identify("user-1")

        // analytics.identify called for the new user
        verify { analytics.identify("user-1") }
        // register fires "registered" — once on the initial register, once after identify
        verify(exactly = 2) { analytics.track("CEP Push Token Events", any<JsonObject>(), any()) }
        assertEquals("user-1", HightouchPush.userId)
    }

    @Test
    fun `identify with traits forwards them to analytics-identify and re-fires register`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")
        val traits = buildJsonObject {
            put("email", "user-1@example.com")
            put("plan", "pro")
        }

        HightouchPush.identify("user-1", traits)

        verify { analytics.identify("user-1", traits) }
        verify(exactly = 2) { analytics.track("CEP Push Token Events", any<JsonObject>(), any()) }
        assertEquals("user-1", HightouchPush.userId)
    }

    @Test
    fun `identify with same userId twice does not invoke logout`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")

        HightouchPush.identify("user-1")
        HightouchPush.identify("user-1")

        // Only ever one reset() — none from the second identify since users match
        verify(exactly = 0) { analytics.reset() }
    }

    @Test
    fun `identify with different userId triggers logout then identifies the new user`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())

        // Capture from before the register call so all token events end up in the list, not
        // just the ones fired by identify.
        val captured = mutableListOf<JsonObject>()
        every { analytics.track("CEP Push Token Events", capture(captured), any()) } returns Unit

        HightouchPush.register("fcm-token-xyz")
        HightouchPush.identify("user-1")
        HightouchPush.identify("user-2")

        // Events fired (in order): Registered (from register), Registered (after identify user-1),
        // Disabled (from logout during user switch), Registered (after identify user-2)
        val eventTypes = captured.map { it["provider_event_type"]?.jsonPrimitive?.content }
        assertEquals(
            listOf(
                "registered",
                "registered",
                "disabled",
                "registered",
            ),
            eventTypes,
        )
        verify { analytics.reset() }
        assertEquals("user-2", HightouchPush.userId)
    }

    @Test
    fun `logout fires Push Token Disabled with outgoing userId and resets analytics`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")
        HightouchPush.identify("user-1")

        val captured = slot<JsonObject>()
        every { analytics.track("CEP Push Token Events", capture(captured), any()) } returns Unit

        HightouchPush.logout()

        val props = captured.captured
        assertEquals("disabled", props["provider_event_type"]?.jsonPrimitive?.content)
        assertEquals("user-1", props["userId"]?.jsonPrimitive?.content)
        assertEquals("fcm-token-xyz", props["token"]?.jsonPrimitive?.content)
        verify { analytics.reset() }
        assertNull(HightouchPush.userId)
    }

    @Test
    fun `device_id is sent on token events and survives logout, user switch and restart`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        val events = mutableListOf<JsonObject>()
        every { analytics.track("CEP Push Token Events", capture(events), any()) } returns Unit

        HightouchPush.register("fcm-token-xyz")
        HightouchPush.identify("user-1")
        HightouchPush.logout()
        HightouchPush.identify("user-2")
        PushPreferences(context).clear()
        HightouchPush.resetForTesting()
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-rotated")

        val deviceIds = events.map { it["device_id"]?.jsonPrimitive?.content }
        assertEquals(5, deviceIds.size)
        assertEquals(1, deviceIds.toSet().size)
        assertFalse(deviceIds.first().isNullOrEmpty())
    }

    @Test
    fun `a new device_id is minted once the stored one is gone`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        val before = HightouchPush.cepDeviceId

        assertTrue(File(context.noBackupFilesDir, DeviceIdStore.FILE_NAME).delete())
        HightouchPush.resetForTesting()
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())

        assertFalse(HightouchPush.cepDeviceId.isNullOrEmpty())
        assertFalse(before == HightouchPush.cepDeviceId)
    }

    @Test
    fun `device_id recovers after stored file becomes readable again`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        val stored = HightouchPush.cepDeviceId!!
        val file = File(context.noBackupFilesDir, DeviceIdStore.FILE_NAME)
        val backup = File(context.noBackupFilesDir, "${DeviceIdStore.FILE_NAME}.bak")
        assertTrue(file.renameTo(backup))
        assertTrue(file.mkdir())
        HightouchPush.resetForTesting()

        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        assertNull(HightouchPush.cepDeviceId)

        assertTrue(file.delete())
        assertTrue(backup.renameTo(file))
        assertEquals(stored, HightouchPush.cepDeviceId)
    }

    @Test
    fun `logout is a no-op when no user is currently identified`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")

        HightouchPush.logout()

        verify(exactly = 0) { analytics.track("CEP Push Token Events", match<JsonObject> {
            it["provider_event_type"]?.jsonPrimitive?.content == "disabled"
        }, any()) }
        verify(exactly = 0) { analytics.reset() }
    }

    @Test
    fun `register before initialize throws`() {
        assertThrows(IllegalStateException::class.java) {
            HightouchPush.register("token")
        }
    }

    @Test
    fun `register stamps lastUploadedAtMillis`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        val before = System.currentTimeMillis()

        HightouchPush.register("fcm-token-xyz")

        val stamped = PushPreferences(context).lastUploadedAtMillis
        assertTrue("expected lastUploadedAtMillis to be stamped", stamped >= before)
    }

    @Test
    fun `register while analytics is disabled clears the heartbeat stamp so the next heartbeat retries`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")
        assertTrue(PushPreferences(context).lastUploadedAtMillis > 0)

        // process() drops events silently while analytics is disabled; the stamp must not
        // claim the dropped upload succeeded.
        every { analytics.enabled } returns false
        HightouchPush.register("fcm-token-2")

        assertEquals("fcm-token-2", PushPreferences(context).token)
        assertEquals(0L, PushPreferences(context).lastUploadedAtMillis)
    }

    @Test
    fun `repeat identify with the same user does not emit a duplicate registered event`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")

        HightouchPush.identify("user-1") // user change: forced re-register
        HightouchPush.identify("user-1") // unchanged: gated, token fresh, no event

        verify(exactly = 2) { analytics.track("CEP Push Token Events", any<JsonObject>(), any()) }
    }

    @Test
    fun `register stamps the registered event with the current userId`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.identify("user-1") // no token cached yet, so no register fires here

        val enrichmentSlot = slot<EnrichmentClosure>()
        every {
            analytics.track("CEP Push Token Events", any<JsonObject>(), capture(enrichmentSlot))
        } returns Unit

        HightouchPush.register("fcm-token-xyz")

        // Run the closure as the pipeline would (after UserInfoPlugin) — it must pin the userId
        // captured at register() time even if the store hasn't applied SetUserIdAction yet.
        val event = TrackEvent(properties = JsonObject(emptyMap()), event = "CEP Push Token Events")
        val enriched = enrichmentSlot.captured(event) as TrackEvent
        assertEquals("user-1", enriched.userId)
    }

    @Test
    fun `logout stamps the disabled event with the pre-reset identity`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")
        HightouchPush.identify("user-1")

        val enrichmentSlot = slot<EnrichmentClosure>()
        every {
            analytics.track("CEP Push Token Events", any<JsonObject>(), capture(enrichmentSlot))
        } returns Unit

        HightouchPush.logout()

        // reset() swaps in a new anonymousId immediately; the enrichment must restore the
        // outgoing identity captured before the reset.
        val event = TrackEvent(properties = JsonObject(emptyMap()), event = "CEP Push Token Events")
        event.anonymousId = "post-reset-anon"
        val enriched = enrichmentSlot.captured(event) as TrackEvent
        assertEquals("user-1", enriched.userId)
        assertEquals("anon-123", enriched.anonymousId)
    }

    // MARK: - stale fetched-token guard

    @Test
    fun `registerFetchedTokenIfDue drops a fetch snapshot that raced a newer registration`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        // A token fetch started when no token was stored yet...
        val tokenAtFetchStart: String? = null
        // ...then onNewToken registered a fresh token while the fetch was in flight.
        HightouchPush.register("fresh-token")

        HightouchPush.registerFetchedTokenIfDue("stale-token", tokenAtFetchStart)

        assertEquals("fresh-token", PushPreferences(context).token)
    }

    @Test
    fun `registerFetchedTokenIfDue registers when no registration raced the fetch`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())

        HightouchPush.registerFetchedTokenIfDue("fetched-token", null)

        assertEquals("fetched-token", PushPreferences(context).token)
    }

    // MARK: - foreground heartbeat observer

    @Test
    fun `initialize registers the foreground heartbeat observer`() {
        assertFalse(HightouchPush.hasForegroundHeartbeatObserver)

        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())

        assertTrue(HightouchPush.hasForegroundHeartbeatObserver)
    }

    @Test
    fun `resetForTesting clears the foreground heartbeat observer`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        assertTrue(HightouchPush.hasForegroundHeartbeatObserver)

        HightouchPush.resetForTesting()

        assertFalse(HightouchPush.hasForegroundHeartbeatObserver)
    }

    // MARK: - shouldUploadToken (cold-start dedupe + heartbeat decision)

    private val interval = TimeUnit.HOURS.toMillis(24)

    @Test
    fun `shouldUploadToken uploads when token changed even within interval`() {
        assertTrue(
            HightouchPush.shouldUploadToken(
                incomingToken = "new-token",
                lastUploadedToken = "old-token",
                lastUploadedAtMillis = 1_000L,
                nowMillis = 1_000L,
                intervalMillis = interval,
                permissionChanged = false,
            ),
        )
    }

    @Test
    fun `shouldUploadToken skips when token unchanged and within interval`() {
        val now = interval * 10
        assertFalse(
            HightouchPush.shouldUploadToken(
                incomingToken = "same-token",
                lastUploadedToken = "same-token",
                lastUploadedAtMillis = now - (interval - 1),
                nowMillis = now,
                intervalMillis = interval,
                permissionChanged = false,
            ),
        )
    }

    @Test
    fun `shouldUploadToken uploads when token unchanged but interval elapsed`() {
        val now = interval * 10
        assertTrue(
            HightouchPush.shouldUploadToken(
                incomingToken = "same-token",
                lastUploadedToken = "same-token",
                lastUploadedAtMillis = now - interval,
                nowMillis = now,
                intervalMillis = interval,
                permissionChanged = false,
            ),
        )
    }

    @Test
    fun `shouldUploadToken uploads when clock rolled back past the last upload stamp`() {
        val now = interval * 10
        assertTrue(
            HightouchPush.shouldUploadToken(
                incomingToken = "same-token",
                lastUploadedToken = "same-token",
                lastUploadedAtMillis = now + 1, // stamped while the wall clock was ahead
                nowMillis = now,
                intervalMillis = interval,
                permissionChanged = false,
            ),
        )
    }

    @Test
    fun `shouldUploadToken uploads when never uploaded before`() {
        // lastUploadedAtMillis == 0 (the PushPreferences default) always uploads because a real
        // epoch `now` dwarfs any interval.
        assertTrue(
            HightouchPush.shouldUploadToken(
                incomingToken = "same-token",
                lastUploadedToken = "same-token",
                lastUploadedAtMillis = 0L,
                nowMillis = System.currentTimeMillis(),
                intervalMillis = interval,
                permissionChanged = false,
            ),
        )
    }

    @Test
    fun `shouldUploadToken uploads when no prior token recorded`() {
        val now = interval * 10
        assertTrue(
            HightouchPush.shouldUploadToken(
                incomingToken = "first-token",
                lastUploadedToken = null,
                lastUploadedAtMillis = now,
                nowMillis = now,
                intervalMillis = interval,
                permissionChanged = false,
            ),
        )
    }

    // MARK: - HightouchPushConfig heartbeat interval clamp

    @Test
    fun `config defaults token upload interval to 24h`() {
        val config = HightouchPushConfig.Builder("app-1").build()
        assertEquals(TimeUnit.HOURS.toMillis(24), config.tokenUploadIntervalMillis)
    }

    @Test
    fun `config clamps sub-minimum interval up to 12h`() {
        val config = HightouchPushConfig.Builder("app-1")
            .setTokenUploadInterval(TimeUnit.MINUTES.toMillis(5))
            .build()
        assertEquals(TimeUnit.HOURS.toMillis(12), config.tokenUploadIntervalMillis)
    }

    @Test
    fun `config preserves interval at or above the minimum`() {
        val sevenDays = TimeUnit.DAYS.toMillis(7)
        val config = HightouchPushConfig.Builder("app-1")
            .setTokenUploadInterval(sevenDays)
            .build()
        assertEquals(sevenDays, config.tokenUploadIntervalMillis)
    }

    // MARK: - data collection switch

    @Test
    fun `data collection defaults to on in the config`() {
        assertTrue(HightouchPushConfig.Builder("app-1").build().dataCollectionEnabledByDefault)
        assertFalse(
            HightouchPushConfig.Builder("app-1")
                .setDataCollectionEnabledByDefault(false)
                .build()
                .dataCollectionEnabledByDefault
        )
    }

    @Test
    fun `initialize rejects a default of off when the provided Analytics defaults to on`() {
        val analyticsConfiguration = analytics.configuration
        every { analyticsConfiguration.dataCollectionEnabledByDefault } returns true
        val config = HightouchPushConfig.Builder("app-1").setDataCollectionEnabledByDefault(false).build()

        val error = assertThrows(IllegalArgumentException::class.java) {
            HightouchPush.initialize(analytics, config)
        }

        assertTrue(error.message!!.contains("Configuration.dataCollectionEnabledByDefault = false"))
    }

    @Test
    fun `initialize accepts a default of off when the provided Analytics also defaults to off`() {
        val analyticsConfiguration = analytics.configuration
        every { analyticsConfiguration.dataCollectionEnabledByDefault } returns false
        stubDataCollectionSwitch(analytics, initiallyEnabled = false)
        val config = HightouchPushConfig.Builder("app-1").setDataCollectionEnabledByDefault(false).build()

        HightouchPush.initialize(analytics, config)

        assertFalse(HightouchPush.isDataCollectionEnabled)
    }

    @Test
    fun `setDataCollectionEnabled before initialize throws`() {
        assertThrows(IllegalStateException::class.java) {
            HightouchPush.setDataCollectionEnabled(false)
        }
    }

    @Test
    fun `isDataCollectionEnabled before initialize throws`() {
        assertThrows(IllegalStateException::class.java) {
            HightouchPush.isDataCollectionEnabled
        }
    }

    @Test
    fun `turning data collection off stores the choice and sends nothing`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")
        HightouchPush.identify("user-1")
        clearMocks(analytics, answers = false)

        HightouchPush.setDataCollectionEnabled(false)

        assertFalse(HightouchPush.isDataCollectionEnabled)
        verify(exactly = 1) { analytics.dataCollectionEnabled = false }
        verify(exactly = 0) { analytics.track(any<String>(), any<JsonObject>(), any()) }
        verify(exactly = 0) { analytics.reset() }
        assertEquals("user-1", HightouchPush.userId)
    }

    @Test
    fun `a token registered while data collection is off is not stamped as uploaded`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.setDataCollectionEnabled(false)

        HightouchPush.register("fcm-token-xyz")

        assertEquals("fcm-token-xyz", PushPreferences(context).token)
        assertEquals(0L, PushPreferences(context).lastUploadedAtMillis)
    }

    @Test
    fun `turning data collection back on registers the token for the user identified while off`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")
        HightouchPush.setDataCollectionEnabled(false)
        HightouchPush.identify("user-1")
        clearMocks(analytics, answers = false)
        val capturedProps = slot<JsonObject>()
        val enrichmentSlot = slot<EnrichmentClosure>()
        every {
            analytics.track("CEP Push Token Events", capture(capturedProps), capture(enrichmentSlot))
        } returns Unit

        HightouchPush.setDataCollectionEnabled(true)

        verify(exactly = 1) { analytics.track("CEP Push Token Events", any<JsonObject>(), any()) }
        assertEquals("registered", capturedProps.captured["provider_event_type"]?.jsonPrimitive?.content)
        assertEquals("fcm-token-xyz", capturedProps.captured["token"]?.jsonPrimitive?.content)
        val event = TrackEvent(properties = JsonObject(emptyMap()), event = "CEP Push Token Events")
        assertEquals("user-1", (enrichmentSlot.captured(event) as TrackEvent).userId)
        assertTrue(PushPreferences(context).lastUploadedAtMillis > 0L)
        verify { analytics.flush() }
    }

    @Test
    fun `turning data collection on when it is already on sends nothing`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")
        clearMocks(analytics, answers = false)

        HightouchPush.setDataCollectionEnabled(true)

        verify(exactly = 0) { analytics.track(any<String>(), any<JsonObject>(), any()) }
    }

    @Test
    fun `turning data collection on without a token sends nothing`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.setDataCollectionEnabled(false)

        HightouchPush.setDataCollectionEnabled(true)

        assertTrue(HightouchPush.isDataCollectionEnabled)
        verify(exactly = 0) { analytics.track(any<String>(), any<JsonObject>(), any()) }
    }

    @Test
    fun `heartbeat while off skips unchanged token but persists a rotated token`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.setDataCollectionEnabled(false)
        HightouchPush.register("fcm-token-1")
        clearMocks(analytics, answers = false)

        assertFalse(HightouchPush.registerIfDue("fcm-token-1"))
        verify(exactly = 0) { analytics.track(any<String>(), any<JsonObject>(), any()) }

        assertTrue(HightouchPush.registerIfDue("fcm-token-2"))
        assertEquals("fcm-token-2", PushPreferences(context).token)
        assertEquals(0L, PushPreferences(context).lastUploadedAtMillis)
    }

    @Test
    fun `identify while off does not flush`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")
        HightouchPush.setDataCollectionEnabled(false)
        clearMocks(analytics, answers = false)

        HightouchPush.identify("user-1")

        verify(exactly = 0) { analytics.flush() }
    }

    // MARK: - wipeData

    @Test
    fun `wipeData before initialize throws`() {
        assertThrows(IllegalStateException::class.java) {
            HightouchPush.wipeData()
        }
    }

    @Test
    fun `wipeData turns collection off, sends one deleted event for the user and logs out locally`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")
        HightouchPush.identify("user-1")
        clearMocks(analytics, answers = false)
        val trackedProperties = mutableListOf<JsonObject>()
        val enrichmentSlot = slot<EnrichmentClosure>()
        every {
            analytics.trackBypassingDataCollection("CEP Push Token Events", capture(trackedProperties), capture(enrichmentSlot))
        } returns Unit

        HightouchPush.wipeData()

        assertFalse(HightouchPush.isDataCollectionEnabled)
        verify(exactly = 1) { analytics.dataCollectionEnabled = false }
        // No regular track() calls (no "disabled" event) — only the internal bypass call.
        verify(exactly = 0) { analytics.track(any<String>(), any<JsonObject>(), any()) }
        verify(exactly = 1) { analytics.trackBypassingDataCollection(any(), any(), any()) }
        val deleted = trackedProperties.single()
        assertEquals("deleted", deleted["provider_event_type"]?.jsonPrimitive?.content)
        assertEquals("android", deleted["platform"]?.jsonPrimitive?.content)
        assertEquals("fcm-token-xyz", deleted["token"]?.jsonPrimitive?.content)
        assertEquals("user-1", deleted["userId"]?.jsonPrimitive?.content)
        assertEquals(HightouchPush.cepDeviceId, deleted["device_id"]?.jsonPrimitive?.content)
        verify(exactly = 1) { analytics.reset() }
        verify { analytics.flush() }
        assertNull(HightouchPush.userId)
        assertEquals("fcm-token-xyz", PushPreferences(context).token)
        assertEquals(0L, PushPreferences(context).lastUploadedAtMillis)

        // reset() swaps in a new anonymousId immediately; the enrichment must restore the
        // identity captured before the reset.
        val event = TrackEvent(properties = JsonObject(emptyMap()), event = "CEP Push Token Events")
        event.anonymousId = "post-reset-anon"
        val enriched = enrichmentSlot.captured(event) as TrackEvent
        assertEquals("user-1", enriched.userId)
        assertEquals("anon-123", enriched.anonymousId)
    }

    @Test
    fun `wipeData sends the deleted event when collection was already off`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")
        HightouchPush.identify("user-1")
        HightouchPush.setDataCollectionEnabled(false)
        val deletedEvents = captureDeletedEvents()

        HightouchPush.wipeData()

        assertEquals(listOf("deleted"), deletedEvents.map(::providerEventType))
        assertFalse(HightouchPush.isDataCollectionEnabled)
    }

    @Test
    fun `wipeData sends the deleted event and resets for an anonymous device`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")
        val trackedProperties = mutableListOf<JsonObject>()
        val enrichmentSlot = slot<EnrichmentClosure>()
        every {
            analytics.trackBypassingDataCollection("CEP Push Token Events", capture(trackedProperties), capture(enrichmentSlot))
        } returns Unit

        HightouchPush.wipeData()

        val deleted = trackedProperties.single()
        assertEquals("deleted", deleted["provider_event_type"]?.jsonPrimitive?.content)
        assertEquals("fcm-token-xyz", deleted["token"]?.jsonPrimitive?.content)
        assertFalse(deleted.containsKey("userId"))
        verify(exactly = 1) { analytics.reset() }

        // A later identify before replay must not attribute this anonymous deletion to the new user.
        val event = TrackEvent(properties = JsonObject(emptyMap()), event = "CEP Push Token Events").apply {
            userId = "later-user"
            anonymousId = "post-reset-anon"
        }
        val enriched = enrichmentSlot.captured(event) as TrackEvent
        assertEquals("", enriched.userId)
        assertEquals("anon-123", enriched.anonymousId)
    }

    @Test
    fun `wipeData sends the deleted event without a token property when no token is stored`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        val deletedEvents = captureDeletedEvents()

        HightouchPush.wipeData()

        val deleted = deletedEvents.single() as TrackEvent
        assertEquals("deleted", providerEventType(deleted))
        assertFalse(deleted.properties.containsKey("token"))
        assertEquals(HightouchPush.cepDeviceId, deleted.properties["device_id"]?.jsonPrimitive?.content)
    }

    @Test
    fun `wipeData sends nothing when neither device id nor token is available`() {
        val file = File(context.noBackupFilesDir, DeviceIdStore.FILE_NAME)
        assertTrue(file.mkdir())
        try {
            HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
            assertNull(HightouchPush.cepDeviceId)
            val deletedEvents = captureDeletedEvents()

            HightouchPush.wipeData()

            assertTrue(deletedEvents.isEmpty())
            assertFalse(HightouchPush.isDataCollectionEnabled)
            verify(exactly = 1) { analytics.reset() }
            assertEquals(0L, PushPreferences(context).lastUploadedAtMillis)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `wipeData sends the deleted event when only token is available and device id is unavailable`() {
        val file = File(context.noBackupFilesDir, DeviceIdStore.FILE_NAME)
        assertTrue(file.mkdir())
        try {
            HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
            assertNull(HightouchPush.cepDeviceId)
            HightouchPush.register("fcm-token-only")
            val deletedEvents = captureDeletedEvents()

            HightouchPush.wipeData()

            val deleted = deletedEvents.single() as TrackEvent
            assertEquals("deleted", providerEventType(deleted))
            assertEquals("fcm-token-only", deleted.properties["token"]?.jsonPrimitive?.content)
            assertFalse(deleted.properties.containsKey("device_id"))
            assertFalse(HightouchPush.isDataCollectionEnabled)
            verify(exactly = 1) { analytics.reset() }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `wipeData disables data collection before emitting deleted and emits again after opt-in and token rotation`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-1")
        HightouchPush.identify("user-1")
        val observedEnabledAtTrack = mutableListOf<Boolean>()
        val deletedTokens = mutableListOf<String?>()
        every { analytics.trackBypassingDataCollection("CEP Push Token Events", any(), any()) } answers {
            observedEnabledAtTrack.add(analytics.dataCollectionEnabled)
            val props = secondArg<JsonObject>()
            if (props["provider_event_type"]?.jsonPrimitive?.content == "deleted") {
                deletedTokens.add(props["token"]?.jsonPrimitive?.content)
            }
        }

        HightouchPush.wipeData()
        assertEquals(listOf(false), observedEnabledAtTrack)
        assertEquals(listOf("fcm-token-1"), deletedTokens)
        assertNull(HightouchPush.userId)
        assertFalse(HightouchPush.isDataCollectionEnabled)
        assertEquals(0L, PushPreferences(context).lastUploadedAtMillis)

        HightouchPush.setDataCollectionEnabled(true)
        HightouchPush.register("fcm-token-2")
        HightouchPush.wipeData()

        assertEquals(listOf(false, false), observedEnabledAtTrack)
        assertEquals(listOf("fcm-token-1", "fcm-token-2"), deletedTokens)
        assertFalse(HightouchPush.isDataCollectionEnabled)
    }

    @Test
    fun `wipeData can be called repeatedly and after collection is turned back on`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")
        val deletedEvents = captureDeletedEvents()

        HightouchPush.wipeData()
        HightouchPush.wipeData()
        HightouchPush.setDataCollectionEnabled(true)
        HightouchPush.wipeData()

        assertEquals(listOf("deleted", "deleted", "deleted"), deletedEvents.map(::providerEventType))
    }

    @Test
    fun `wipeData while analytics is disabled sends nothing and a later call retries`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")
        HightouchPush.identify("user-1")
        val deletedEvents = captureDeletedEvents()

        every { analytics.enabled } returns false
        HightouchPush.wipeData()

        assertTrue(deletedEvents.isEmpty())
        assertFalse(HightouchPush.isDataCollectionEnabled)
        assertNull(HightouchPush.userId)
        verify(exactly = 1) { analytics.reset() }

        every { analytics.enabled } returns true
        HightouchPush.wipeData()

        assertEquals(listOf("deleted"), deletedEvents.map(::providerEventType))
    }

    @Test
    fun `wipeData keeps the device id`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")
        val before = HightouchPush.cepDeviceId

        HightouchPush.wipeData()

        assertFalse(before.isNullOrEmpty())
        assertEquals(before, HightouchPush.cepDeviceId)
        HightouchPush.resetForTesting()
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        assertEquals(before, HightouchPush.cepDeviceId)
    }

    @Test
    fun `turning data collection on after wipeData registers the token with no user`() {
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.register("fcm-token-xyz")
        HightouchPush.identify("user-1")
        HightouchPush.wipeData()
        clearMocks(analytics, answers = false)
        val capturedProps = slot<JsonObject>()
        val enrichmentSlot = slot<EnrichmentClosure>()
        every {
            analytics.track("CEP Push Token Events", capture(capturedProps), capture(enrichmentSlot))
        } returns Unit

        HightouchPush.setDataCollectionEnabled(true)

        verify(exactly = 1) { analytics.track("CEP Push Token Events", any<JsonObject>(), any()) }
        assertEquals("registered", capturedProps.captured["provider_event_type"]?.jsonPrimitive?.content)
        assertEquals("fcm-token-xyz", capturedProps.captured["token"]?.jsonPrimitive?.content)
        assertFalse(capturedProps.captured.containsKey("userId"))
        val event = TrackEvent(properties = JsonObject(emptyMap()), event = "CEP Push Token Events").apply {
            userId = "later-user"
        }
        assertEquals("", (enrichmentSlot.captured(event) as TrackEvent).userId)
    }

    /** Collects the "deleted" token events tracked from here on, as the events core builds from them. */
    private fun captureDeletedEvents(): List<BaseEvent> {
        val events = mutableListOf<BaseEvent>()
        every { analytics.trackBypassingDataCollection("CEP Push Token Events", any(), any()) } answers {
            val event = TrackEvent(properties = secondArg(), event = firstArg())
            if (providerEventType(event) == "deleted") events.add(event)
        }
        return events
    }

    private fun providerEventType(event: BaseEvent): String? =
        (event as TrackEvent).properties["provider_event_type"]?.jsonPrimitive?.content

    /** Makes the mock's switch behave like the real property: a write is seen by later reads. */
    private fun stubDataCollectionSwitch(analytics: Analytics, initiallyEnabled: Boolean) {
        var enabled = initiallyEnabled
        every { analytics.dataCollectionEnabled } answers { enabled }
        every { analytics.dataCollectionEnabled = any() } answers { enabled = firstArg() }
    }

    private fun newMockAnalytics(
        appContext: Context,
        userId: String?,
        anonymousId: String,
    ): Analytics {
        val configuration = mockk<Configuration>(relaxed = true)
        every { configuration.application } returns appContext

        return mockk<Analytics>(relaxed = true).also {
            every { it.configuration } returns configuration
            every { it.userId() } returns userId
            every { it.anonymousId() } returns anonymousId
            // A relaxed mock returns false for Booleans; register() gates the heartbeat stamp
            // on enabled, so mirror the real default.
            every { it.enabled } returns true
            stubDataCollectionSwitch(it, initiallyEnabled = true)
            // setDeviceToken does `find(DeviceToken::class) as DeviceToken`. With a relaxed mock,
            // find() returns a generic Plugin mock from MockK's classloader; the cast then fails
            // with ClassCastException under Robolectric's separate classloader. Force null so
            // setDeviceToken takes the create-and-add branch instead.
            every { it.find(DeviceToken::class) } returns null
        }
    }
}
