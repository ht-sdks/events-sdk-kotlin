package com.hightouch.analytics.kotlin.push.internal

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.hightouch.analytics.kotlin.android.AndroidStorageProvider
import com.hightouch.analytics.kotlin.android.plugins.AndroidContextPlugin
import com.hightouch.analytics.kotlin.core.AliasEvent
import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.core.BaseEvent
import com.hightouch.analytics.kotlin.core.Configuration
import com.hightouch.analytics.kotlin.core.CoroutineConfiguration
import com.hightouch.analytics.kotlin.core.EventType
import com.hightouch.analytics.kotlin.core.GroupEvent
import com.hightouch.analytics.kotlin.core.IdentifyEvent
import com.hightouch.analytics.kotlin.core.ScreenEvent
import com.hightouch.analytics.kotlin.core.Telemetry
import com.hightouch.analytics.kotlin.core.TrackEvent
import com.hightouch.analytics.kotlin.core.emptyJsonObject
import com.hightouch.analytics.kotlin.core.platform.Plugin
import com.hightouch.analytics.kotlin.push.CepEventTracking
import com.hightouch.analytics.kotlin.push.HightouchPush
import com.hightouch.analytics.kotlin.push.HightouchPushConfig
import io.mockk.every
import io.mockk.spyk
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestDispatcher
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sovran.kotlin.Store

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class DeviceIdPluginTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        Telemetry.enable = false
        context = ApplicationProvider.getApplicationContext()
        PushPreferences(context).clear()
        HightouchPush.resetForTesting()
        File(context.noBackupFilesDir, DeviceIdStore.FILE_NAME).delete()
    }

    @After
    fun tearDown() {
        HightouchPush.resetForTesting()
        PushPreferences(context).clear()
        File(context.noBackupFilesDir, DeviceIdStore.FILE_NAME).delete()
    }

    // MARK: - Direct plugin behavior

    @Test
    fun `plugin runs in the Enrichment phase`() {
        val plugin = DeviceIdPlugin { "dev-1" }
        assertEquals(Plugin.Type.Enrichment, plugin.type)
    }

    @Test
    fun `execute stamps context-htevents-device_id on every BaseEvent subtype`() {
        val plugin = DeviceIdPlugin { "dev-abc" }
        val events = listOf(
            TrackEvent(properties = emptyJsonObject, event = "Product Viewed"),
            ScreenEvent(name = "Home", category = "Main", properties = emptyJsonObject),
            IdentifyEvent(userId = "u1", traits = emptyJsonObject),
            GroupEvent(groupId = "g1", traits = emptyJsonObject),
            AliasEvent(userId = "u2", previousId = "u1"),
        ).onEach { it.context = emptyJsonObject }

        for (event in events) {
            val result = plugin.execute(event)
            assertEquals(
                "dev-abc",
                result.hteventsDeviceId(),
            )
        }
    }

    @Test
    fun `execute preserves context-device-id and existing sibling keys under context-htevents`() {
        val plugin = DeviceIdPlugin { "install-uuid" }
        val event = TrackEvent(properties = emptyJsonObject, event = "Checkout").apply {
            context = buildJsonObject {
                put("device", buildJsonObject {
                    put("id", "existing-analytics-device-id")
                    put("model", "Pixel")
                })
                put("htevents", buildJsonObject {
                    put("existing_flag", true)
                })
            }
        }

        plugin.execute(event)

        val device = event.context["device"]!!.jsonObject
        assertEquals("existing-analytics-device-id", device["id"]?.jsonPrimitive?.content)
        assertEquals("Pixel", device["model"]?.jsonPrimitive?.content)
        val htevents = event.context["htevents"]!!.jsonObject
        assertEquals("install-uuid", htevents["device_id"]?.jsonPrimitive?.content)
        assertEquals("true", htevents["existing_flag"]?.jsonPrimitive?.content)
    }

    @Test
    fun `execute omits context-htevents when device_id is null or empty`() {
        for (value in listOf(null, "")) {
            val plugin = DeviceIdPlugin { value }
            val event = TrackEvent(properties = emptyJsonObject, event = "Ping").apply {
                context = buildJsonObject {
                    put("device", buildJsonObject { put("id", "core-id") })
                }
            }

            plugin.execute(event)

            assertFalse(
                "htevents namespace should not be created when device_id is absent",
                event.context.containsKey("htevents"),
            )
            assertEquals(
                "core-id",
                event.context["device"]?.jsonObject?.get("id")?.jsonPrimitive?.content,
            )
        }
    }

    // MARK: - End-to-end Analytics + HightouchPush pipeline

    @Test
    fun `all analytics event types receive context-htevents-device_id while preserving context-device-id`() {
        val (analytics, captured) = createRealAnalytics(writeKey = "wk-all-types")
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        val expectedDeviceId = HightouchPush.cepDeviceId
        assertNotNull(expectedDeviceId)

        analytics.track("Item Viewed")
        analytics.screen("Catalog")
        analytics.identify("user-1")
        analytics.group("org-1")
        analytics.alias("user-2")

        val byType = captured.associateBy { it.type }
        assertEquals(
            setOf(EventType.Track, EventType.Screen, EventType.Identify, EventType.Group, EventType.Alias),
            byType.keys,
        )
        for (event in byType.values) {
            assertEquals(expectedDeviceId, event.hteventsDeviceId())
            // AndroidContextPlugin populates context.device.id separately; it must remain intact.
            assertTrue(
                "context.device should remain populated on ${event.type}",
                event.context["device"]?.jsonObject?.containsKey("id") == true,
            )
            assertFalse(
                "flat context.device_id must not be set (would collide with context.device.id in warehouse)",
                event.context.containsKey("device_id"),
            )
        }
    }

    @Test
    fun `same device_id is stamped before login, while logged in, and after logout`() {
        val (analytics, captured) = createRealAnalytics(writeKey = "wk-lifecycle")
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        val expectedDeviceId = HightouchPush.cepDeviceId!!

        // Pre-login (guest)
        HightouchPush.register("fcm-token-1")
        analytics.track("Guest Browse")
        analytics.screen("Landing")

        // Logged in
        HightouchPush.identify("user-1")
        analytics.track("Signed In Purchase")

        // Logged out (back to guest)
        HightouchPush.logout()
        analytics.track("Post Logout Browse")
        analytics.screen("Post Logout Home")

        val customerEvents = captured.filter {
            !(it is TrackEvent && it.event == CepEventTracking.PUSH_TOKEN_EVENTS)
        }
        // Guest Browse, Landing, identify(user-1), Signed In Purchase, Post Logout Browse, Post Logout Home
        assertEquals(6, customerEvents.size)
        for (event in customerEvents) {
            assertEquals(expectedDeviceId, event.hteventsDeviceId())
        }
    }

    @Test
    fun `wipeData deleted event carries context-htevents-device_id and properties-device_id`() {
        val (analytics, captured) = createRealAnalytics(writeKey = "wk-wipe-data")
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        val expectedDeviceId = HightouchPush.cepDeviceId!!
        HightouchPush.register("fcm-token-1")
        HightouchPush.identify("user-1")

        HightouchPush.wipeData()

        val deleted = captured
            .filterIsInstance<TrackEvent>()
            .single {
                it.event == CepEventTracking.PUSH_TOKEN_EVENTS &&
                    it.properties["provider_event_type"]?.jsonPrimitive?.content == CepEventTracking.TOKEN_DELETED
            }
        assertEquals(expectedDeviceId, deleted.hteventsDeviceId())
        assertEquals(expectedDeviceId, deleted.properties["device_id"]?.jsonPrimitive?.content)
    }

    @Test
    fun `CEP push token and engagement events keep properties-device_id alongside context-htevents-device_id`() {
        val (analytics, captured) = createRealAnalytics(writeKey = "wk-cep")
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        val expectedDeviceId = HightouchPush.cepDeviceId!!

        HightouchPush.register("fcm-token-1")
        CepEventTracking.track(
            name = CepEventTracking.ENGAGEMENT_EVENTS,
            properties = buildJsonObject { put("provider_event_type", CepEventTracking.PUSH_OPENED) },
        )

        val cepEvents = captured.filterIsInstance<TrackEvent>().filter {
            it.event == CepEventTracking.PUSH_TOKEN_EVENTS ||
                it.event == CepEventTracking.ENGAGEMENT_EVENTS
        }
        assertEquals(2, cepEvents.size)
        for (event in cepEvents) {
            assertEquals(expectedDeviceId, event.properties["device_id"]?.jsonPrimitive?.content)
            assertEquals(expectedDeviceId, event.hteventsDeviceId())
        }
    }

    @Test
    fun `omits context-htevents-device_id while stored file is unreadable and recovers once readable`() {
        val (analytics, captured) = createRealAnalytics(writeKey = "wk-unreadable")
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        val stored = HightouchPush.cepDeviceId!!
        val file = File(context.noBackupFilesDir, DeviceIdStore.FILE_NAME)
        val backup = File(context.noBackupFilesDir, "${DeviceIdStore.FILE_NAME}.bak")
        assertTrue(file.renameTo(backup))
        assertTrue(file.mkdir())
        HightouchPush.resetForTesting()

        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").build())
        analytics.track("While Unreadable")

        assertTrue(file.delete())
        assertTrue(backup.renameTo(file))
        analytics.track("After Recovery")

        val whileUnreadable = captured.filterIsInstance<TrackEvent>().first { it.event == "While Unreadable" }
        val afterRecovery = captured.filterIsInstance<TrackEvent>().first { it.event == "After Recovery" }
        assertNull(whileUnreadable.hteventsDeviceId())
        assertFalse(whileUnreadable.context.containsKey("htevents"))
        assertEquals(stored, afterRecovery.hteventsDeviceId())
    }

    @Test
    fun `analytics without HightouchPush does not stamp context-htevents-device_id`() {
        val (analytics, captured) = createRealAnalytics(writeKey = "wk-no-push")

        analytics.track("Solo Track")
        analytics.screen("Solo Screen")
        analytics.identify("solo-user")

        assertEquals(3, captured.size)
        for (event in captured) {
            assertNull(event.hteventsDeviceId())
            assertFalse(event.context.containsKey("htevents"))
        }
    }

    @Test
    fun `repeated initialize registers at most one DeviceIdPlugin per Analytics instance`() {
        val (firstAnalytics, firstCaptured) = createRealAnalytics(writeKey = "wk-reinit-1")
        val (secondAnalytics, secondCaptured) = createRealAnalytics(writeKey = "wk-reinit-2")

        HightouchPush.initialize(firstAnalytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.initialize(firstAnalytics, HightouchPushConfig.Builder("app-1").build())
        assertEquals(1, firstAnalytics.findAll(DeviceIdPlugin::class).size)

        HightouchPush.initialize(secondAnalytics, HightouchPushConfig.Builder("app-1").build())
        HightouchPush.initialize(secondAnalytics, HightouchPushConfig.Builder("app-1").build())
        assertEquals(1, firstAnalytics.findAll(DeviceIdPlugin::class).size)
        assertEquals(1, secondAnalytics.findAll(DeviceIdPlugin::class).size)

        firstAnalytics.track("On First Instance")
        secondAnalytics.track("On Second Instance")

        assertEquals(HightouchPush.cepDeviceId, firstCaptured.last().hteventsDeviceId())
        assertEquals(HightouchPush.cepDeviceId, secondCaptured.last().hteventsDeviceId())
    }

    // MARK: - Helpers

    private fun BaseEvent.hteventsDeviceId(): String? =
        context[DeviceIdPlugin.CONTEXT_NAMESPACE]
            ?.jsonObject
            ?.get(DeviceIdPlugin.DEVICE_ID_KEY)
            ?.jsonPrimitive
            ?.content

    private fun createRealAnalytics(writeKey: String): Pair<Analytics, MutableList<BaseEvent>> {
        val dispatcher: TestDispatcher = UnconfinedTestDispatcher()
        val scope = TestScope(dispatcher)
        val config = Configuration(
            writeKey = writeKey,
            application = context,
            storageProvider = AndroidStorageProvider,
            autoAddSegmentDestination = false,
        )
        val coroutineConfig = object : CoroutineConfiguration {
            override val store: Store = spyk(Store()).also { s ->
                every { s getProperty "sovranScope" } propertyType CoroutineScope::class returns scope
                every { s getProperty "syncQueue" } propertyType CoroutineContext::class returns dispatcher
                every { s getProperty "updateQueue" } propertyType CoroutineContext::class returns dispatcher
            }
            override val analyticsScope: CoroutineScope = scope
            override val analyticsDispatcher: CoroutineDispatcher = dispatcher
            override val networkIODispatcher: CoroutineDispatcher = dispatcher
            override val fileIODispatcher: CoroutineDispatcher = dispatcher
        }
        val analytics = object : Analytics(config, coroutineConfig) {}
        analytics.add(AndroidContextPlugin())

        val captured = mutableListOf<BaseEvent>()
        analytics.add(object : Plugin {
            override val type: Plugin.Type = Plugin.Type.After
            override lateinit var analytics: Analytics
            override fun execute(event: BaseEvent): BaseEvent {
                captured.add(event)
                return event
            }
        })
        return analytics to captured
    }
}
