@file:OptIn(com.hightouch.analytics.kotlin.core.InternalHightouchApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.hightouch.analytics.kotlin.push

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.hightouch.analytics.kotlin.android.AndroidStorageProvider
import com.hightouch.analytics.kotlin.android.plugins.AndroidContextPlugin
import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.core.BaseEvent
import com.hightouch.analytics.kotlin.core.Configuration
import com.hightouch.analytics.kotlin.core.CoroutineConfiguration
import com.hightouch.analytics.kotlin.core.EventType
import com.hightouch.analytics.kotlin.core.Telemetry
import com.hightouch.analytics.kotlin.core.TrackEvent
import com.hightouch.analytics.kotlin.core.emptyJsonObject
import com.hightouch.analytics.kotlin.core.platform.Plugin
import com.hightouch.analytics.kotlin.core.platform.plugins.DeviceToken
import com.hightouch.analytics.kotlin.push.fcm.HightouchFirebaseMessagingService
import com.hightouch.analytics.kotlin.push.internal.DeviceIdPlugin
import com.hightouch.analytics.kotlin.push.internal.DeviceIdStore
import com.hightouch.analytics.kotlin.push.internal.PushPreferences
import io.mockk.every
import io.mockk.spyk
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sovran.kotlin.Store

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MobileDeviceIdPluginTest {
    private lateinit var context: Context
    private val legacy = HightouchPushConfig.Builder("legacy").build()
    // A disabled Mobile engine is still Mobile-bound. No real Android Keystore or network.
    private val mobile = HightouchPushConfig.Builder("invalid", HightouchMobileRegion.AWS_US_EAST_1).build()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        Telemetry.enable = false
        HightouchPush.resetForTesting()
        PushPreferences(context).clear()
        File(context.noBackupFilesDir, DeviceIdStore.FILE_NAME).delete()
    }

    @After
    fun tearDown() {
        HightouchPush.resetForTesting()
        PushPreferences(context).clear()
        File(context.noBackupFilesDir, DeviceIdStore.FILE_NAME).delete()
    }

    @Test
    fun `all event types redact the legacy token across in-place rebind and a second instance`() {
        val first = Collector("first")
        HightouchPush.initialize(first.analytics, legacy)
        HightouchPush.register("legacy-fcm")
        val plugin = first.analytics.find(DeviceIdPlugin::class)
        val legacyId = HightouchPush.cepDeviceId
        assertNotNull(legacyId)
        assertEquals("legacy-fcm", first.events.last().deviceToken())
        first.events.clear()

        HightouchPush.initialize(first.analytics, mobile)
        assertSame(plugin, first.analytics.findAll(DeviceIdPlugin::class).single())
        HightouchPush.register("new-fcm")
        HightouchFirebaseMessagingService.handleTokenRefresh("provider-fcm")
        HightouchPush.refreshNotificationPermission()
        HightouchPush.identify("a")
        HightouchPush.identify("b")
        HightouchPush.logout()
        HightouchPush.setDataCollectionEnabled(false)
        HightouchPush.setDataCollectionEnabled(true)
        HightouchPush.wipeData()
        HightouchPush.setDataCollectionEnabled(true)
        first.analytics.screen("inbox")
        first.analytics.group("group")
        first.analytics.alias("alias")
        CepEventTracking.track(CepEventTracking.ENGAGEMENT_EVENTS)
        CepEventTracking.track(CepEventTracking.ENGAGEMENT_EVENTS, channel = CepEventTracking.Channel.IN_APP)

        val second = Collector("second")
        HightouchPush.initialize(second.analytics, legacy)
        HightouchPush.register("second-fcm")
        first.analytics.track("still-mobile")
        assertEquals("second-fcm", second.events.last().deviceToken())
        assertEquals(legacyId, second.events.last().deviceId())
        assertEquals("legacy-fcm", first.analytics.find(DeviceToken::class)?.token)
        assertEquals(
            setOf(EventType.Track, EventType.Screen, EventType.Identify, EventType.Group, EventType.Alias),
            first.events.map { it.type }.toSet(),
        )
        for (event in first.events) {
            assertNull(event.deviceToken())
            assertNull(event.deviceId())
            assertTrue(event.context["device"]!!.jsonObject.containsKey("id"))
            assertFalse(event.context.toString().contains("-fcm"))
        }
        val tracked = first.events.filterIsInstance<TrackEvent>()
        assertEquals(2, tracked.count { it.event == CepEventTracking.ENGAGEMENT_EVENTS })
        assertTrue(tracked.none { it.event == CepEventTracking.PUSH_TOKEN_EVENTS })
        assertTrue(tracked.none { it.properties.toString().contains("-fcm") })
    }

    @Test
    fun `explicit cleanup uses the original route and only its properties can carry the token`() {
        val first = Collector("cleanup")
        HightouchPush.initialize(first.analytics, mobile)
        assertNull(first.analytics.find(DeviceToken::class))
        val plugin = first.analytics.find(DeviceIdPlugin::class)!!
        var id: String? = "mobile-id"
        plugin.rebind(mobile = true) { id }
        first.analytics.add(DeviceToken("host-fcm"))
        CepEventTracking.track(CepEventTracking.ENGAGEMENT_EVENTS)
        val engagement = first.events.single() as TrackEvent
        assertEquals("mobile-id", engagement.deviceId())
        // Only the plugin rebind changed here. The disabled facade still has no installation.
        assertNull(engagement.properties["device_id"])
        assertNull(engagement.deviceToken())

        val second = Collector("other")
        HightouchPush.initialize(second.analytics, legacy)
        for (override in listOf(DeviceIdOverride.Explicit("legacy-id"), DeviceIdOverride.Omit)) {
            CepEventTracking.track(
                name = CepEventTracking.PUSH_TOKEN_EVENTS,
                properties = buildJsonObject {
                    put("provider_event_type", "deleted")
                    put("token", "cleanup-fcm")
                    put("platform", "android")
                },
                messageContext = buildJsonObject { put("device_id", "wrong") },
                bypassDataCollection = true,
                analytics = first.analytics,
                appId = "Original-Case",
                deviceId = override,
            )
        }
        assertTrue(second.events.isEmpty())
        val cleanup = first.events.drop(1).filterIsInstance<TrackEvent>()
        assertEquals(listOf("legacy-id", null), cleanup.map { it.properties["device_id"]?.jsonPrimitive?.content })
        for (event in cleanup) {
            assertEquals("deleted", event.properties["provider_event_type"]?.jsonPrimitive?.content)
            assertEquals("cleanup-fcm", event.properties["token"]?.jsonPrimitive?.content)
            assertEquals("Original-Case", event.properties["app_id"]?.jsonPrimitive?.content)
            assertEquals("mobile-id", event.deviceId())
            assertNull(event.deviceToken())
        }
        id = null
        first.analytics.track("retired")
        assertNull(first.events.last().deviceId())
        assertNull(first.events.last().deviceToken())
    }

    @Test
    fun `readExisting never mints or trusts a cached or damaged ID`() {
        val store = DeviceIdStore(context)
        val file = File(context.noBackupFilesDir, DeviceIdStore.FILE_NAME)
        assertNull(store.readExisting())
        assertFalse(file.exists())
        val id = store.getOrCreate()
        assertNotNull(id)
        assertEquals(id, store.readExisting())
        file.writeText("damaged")
        assertNull(store.readExisting())
        assertEquals("damaged", file.readText())
        assertTrue(file.delete())
        assertNull(store.readExisting())
        assertFalse(file.exists())
    }

    @Test
    fun `redaction preserves sibling fields and removes stale IDs when no installation is readable`() {
        val event = TrackEvent(event = "test", properties = emptyJsonObject).apply {
            context = buildJsonObject {
                put("htevents", buildJsonObject { put("device_id", "stale"); put("flag", true) })
                put("device", buildJsonObject { put("id", "analytics"); put("token", "token") })
            }
        }
        DeviceIdPlugin(mobile = true) { null }.execute(event)
        assertNull(event.deviceId())
        assertNull(event.deviceToken())
        assertEquals("analytics", event.context["device"]!!.jsonObject["id"]?.jsonPrimitive?.content)
        assertEquals("true", event.context["htevents"]!!.jsonObject["flag"]?.jsonPrimitive?.content)
    }

    private fun BaseEvent.deviceToken() = context["device"]?.jsonObject?.get("token")?.jsonPrimitive?.content
    private fun BaseEvent.deviceId() = context["htevents"]?.jsonObject?.get("device_id")?.jsonPrimitive?.content

    /** Collect after enrichment, including bypass events, with an actual Analytics timeline. */
    private inner class Collector(key: String) {
        val events = mutableListOf<BaseEvent>()
        private val dispatcher = UnconfinedTestDispatcher()
        private val scope = TestScope(dispatcher)
        private val coroutineConfig = object : CoroutineConfiguration {
            override val store = spyk(Store()).also { store ->
                every { store getProperty "sovranScope" } propertyType CoroutineScope::class returns scope
                every { store getProperty "syncQueue" } propertyType CoroutineContext::class returns dispatcher
                every { store getProperty "updateQueue" } propertyType CoroutineContext::class returns dispatcher
            }
            override val analyticsScope = scope
            override val analyticsDispatcher = dispatcher
            override val networkIODispatcher = dispatcher
            override val fileIODispatcher = dispatcher
        }
        private val config = Configuration(
            writeKey = key,
            application = context,
            storageProvider = AndroidStorageProvider,
            autoAddSegmentDestination = false,
        )
        val analytics: Analytics = object : Analytics(config, coroutineConfig) {}

        init {
            analytics.add(AndroidContextPlugin())
            analytics.add(object : Plugin {
                override val type = Plugin.Type.After
                override lateinit var analytics: Analytics
                override fun execute(event: BaseEvent): BaseEvent {
                    events.add(event)
                    return event
                }
            })
        }
    }
}
