@file:OptIn(InternalHightouchApi::class)

package com.hightouch.analytics.kotlin.core

import com.hightouch.analytics.kotlin.core.platform.DestinationPlugin
import com.hightouch.analytics.kotlin.core.platform.EventPlugin
import com.hightouch.analytics.kotlin.core.platform.Plugin
import com.hightouch.analytics.kotlin.core.platform.plugins.SegmentDestination
import com.hightouch.analytics.kotlin.core.platform.plugins.StartupQueue
import com.hightouch.analytics.kotlin.core.platform.plugins.UserInfoPlugin
import com.hightouch.analytics.kotlin.core.utils.TestCoroutineConfiguration
import com.hightouch.analytics.kotlin.core.utils.TestRunPlugin
import com.hightouch.analytics.kotlin.core.utils.clearPersistentStorage
import com.hightouch.analytics.kotlin.core.utils.mockHTTPClient
import com.hightouch.analytics.kotlin.core.utils.testAnalytics
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkStatic
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class DataCollectionTests {

    private val testDispatcher = UnconfinedTestDispatcher()
    private val testScope = TestScope(testDispatcher)
    private val processedEvents = mutableListOf<BaseEvent>()

    init {
        Telemetry.enable = false
    }

    @BeforeEach
    fun setup() {
        unmockkStatic(UUID::class)
        clearPersistentStorage(WRITE_KEY)
        mockHTTPClient()
        processedEvents.clear()
    }

    private fun newAnalytics(dataCollectionEnabledByDefault: Boolean = true): Analytics {
        val configuration = Configuration(
            writeKey = WRITE_KEY,
            application = "Test",
            autoAddSegmentDestination = false,
            dataCollectionEnabledByDefault = dataCollectionEnabledByDefault,
        )
        return testAnalytics(configuration, testScope, testDispatcher).also { analytics ->
            analytics.add(TestRunPlugin { event -> event?.let(processedEvents::add) })
        }
    }

    private fun processedTrackNames(): List<String> =
        processedEvents.filterIsInstance<TrackEvent>().map { it.event }

    @Test
    fun `data collection is on by default and events are processed`() {
        val analytics = newAnalytics()

        analytics.track("collected")

        assertTrue(analytics.dataCollectionEnabled)
        assertEquals(listOf("collected"), processedTrackNames())
    }

    @Test
    fun `a default of off drops every event type from construction`() {
        val analytics = newAnalytics(dataCollectionEnabledByDefault = false)

        analytics.track("dropped")
        analytics.identify("user-1")
        analytics.screen("Home")
        analytics.group("group-1")
        analytics.alias("user-2")

        assertFalse(analytics.dataCollectionEnabled)
        assertTrue(processedEvents.isEmpty())
    }

    @Test
    fun `identify with traits only while off records traits locally without sending an event`() {
        val analytics = newAnalytics(dataCollectionEnabledByDefault = false)
        val traits = buildJsonObject { put("plan", "pro") }

        analytics.identify(traits)

        assertEquals("pro", analytics.traits()?.get("plan")?.jsonPrimitive?.content)
        assertTrue(processedEvents.isEmpty())
    }

    @Test
    fun `the decision is made when the event is tracked`() {
        val analytics = newAnalytics()

        analytics.track("before off")
        analytics.dataCollectionEnabled = false
        analytics.track("while off")
        analytics.dataCollectionEnabled = true
        analytics.track("after on")

        assertEquals(listOf("before off", "after on"), processedTrackNames())
    }

    @Test
    fun `identify while off still records the user locally`() {
        val analytics = newAnalytics(dataCollectionEnabledByDefault = false)

        analytics.identify("user-1")

        assertEquals("user-1", analytics.userId())
        assertTrue(processedEvents.isEmpty())
    }

    @Test
    fun `a user identified while off is the one on events after turning on`() {
        val analytics = newAnalytics()
        analytics.identify("user-1")

        analytics.dataCollectionEnabled = false
        analytics.identify("user-2")
        analytics.dataCollectionEnabled = true
        analytics.track("after on")

        val tracked = processedEvents.filterIsInstance<TrackEvent>().single()
        assertEquals("user-2", tracked.userId)
    }

    @Test
    fun `a stored off choice wins over a default of on after a restart`() {
        newAnalytics().dataCollectionEnabled = false

        val restarted = newAnalytics(dataCollectionEnabledByDefault = true)
        restarted.track("dropped")

        assertFalse(restarted.dataCollectionEnabled)
        assertTrue(processedEvents.isEmpty())
    }

    @Test
    fun `a stored on choice wins over a default of off after a restart`() {
        newAnalytics(dataCollectionEnabledByDefault = false).dataCollectionEnabled = true

        val restarted = newAnalytics(dataCollectionEnabledByDefault = false)
        restarted.track("collected")

        assertTrue(restarted.dataCollectionEnabled)
        assertEquals(listOf("collected"), processedTrackNames())
    }

    @Test
    fun `the kill switch still drops events while data collection is on`() {
        val analytics = newAnalytics()

        analytics.enabled = false
        analytics.track("dropped")

        assertTrue(processedEvents.isEmpty())
    }

    @Test
    fun `a pre-switch event left in tmp rolls over after restart while collection is off`() = runTest(testDispatcher) {
        val first = newAnalytics()
        first.storage.write(Storage.Constants.Events, """{"type":"track","event":"before-restart"}""")
        first.dataCollectionEnabled = false
        first.storage.close()

        val restarted = newAnalytics(dataCollectionEnabledByDefault = true)
        assertFalse(restarted.dataCollectionEnabled)
        assertTrue(restarted.pendingUploads().isEmpty())

        restarted.storage.rollover()

        val uploads = restarted.pendingUploads()
        assertEquals(1, uploads.size)
        val contents = restarted.storage.readAsStream(uploads.single())!!.bufferedReader().use { it.readText() }
        assertTrue(contents.contains("before-restart"))
    }

    @Test
    fun `a pre-off identify replayed after turning collection off does not overwrite the newer user`() {
        val analytics = newAnalytics()
        val staleIdentify = IdentifyEvent(userId = "user-1", traits = emptyJsonObject).apply {
            anonymousId = analytics.anonymousId()
        }

        analytics.dataCollectionEnabled = false
        analytics.identify("user-2")
        analytics.find(com.hightouch.analytics.kotlin.core.platform.plugins.UserInfoPlugin::class)!!
            .execute(staleIdentify)

        assertEquals("user-2", analytics.userId())
    }

    @Test
    fun `queued tracks keep the identity from each call across logout and login`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val uploaded = mutableListOf<String>()
        val config = Configuration(
            writeKey = WRITE_KEY,
            application = "Test",
            flushInterval = 0,
            requestFactory = capturingRequestFactory(uploaded),
        )
        val analytics = testAnalytics(config, scope, dispatcher)
        scope.advanceUntilIdle()
        analytics.identify("alice")
        scope.advanceUntilIdle()
        val aliceId = analytics.anonymousId()

        // Hold the worker until after both identity transitions.
        analytics.track("before logout")
        analytics.reset()
        val loggedOutId = analytics.anonymousId()
        analytics.track("logged out")
        analytics.identify(buildJsonObject { put("plan", "free") })
        analytics.identify("bob")
        analytics.track("after login")
        scope.advanceUntilIdle()
        analytics.flush()
        scope.advanceUntilIdle()

        val events = uploaded.flatMap { Json.parseToJsonElement(it).jsonObject.getValue("batch").jsonArray }
            .map { it.jsonObject }
        val tracks = events.filter { it.getValue("type").jsonPrimitive.content == "track" }
            .associate { event ->
                event.getValue("event").jsonPrimitive.content to
                    (event["userId"]?.jsonPrimitive?.content to event.getValue("anonymousId").jsonPrimitive.content)
            }
        assertNotEquals(aliceId, loggedOutId)
        assertEquals("alice" to aliceId, tracks["before logout"])
        assertEquals(null to loggedOutId, tracks["logged out"])
        assertEquals("bob" to loggedOutId, tracks["after login"])

        val traitsOnly = events.single { it["traits"]?.jsonObject?.containsKey("plan") == true }
        assertFalse("userId" in traitsOnly)
        assertEquals(loggedOutId, traitsOnly.getValue("anonymousId").jsonPrimitive.content)
    }

    @Test
    fun `subscribers see each queued identity change without reverting the current user`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val config = Configuration(writeKey = WRITE_KEY, application = "Test", autoAddSegmentDestination = false)
        val analytics = testAnalytics(config, scope, dispatcher)
        scope.advanceUntilIdle()
        val users = mutableListOf<String?>()
        analytics.subscribeToUserInfo { users.add(it.userId) }
        scope.advanceUntilIdle()

        analytics.identify("alice")
        analytics.reset()
        analytics.identify("bob")
        scope.advanceUntilIdle()

        assertEquals(listOf(null, "alice", null, "bob"), users)
        assertEquals("bob", analytics.userId())
    }

    @Test
    fun `traits keep the identity set through the store at call time`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val config = Configuration(writeKey = WRITE_KEY, application = "Test", autoAddSegmentDestination = false)
        val analytics = testAnalytics(config, scope, dispatcher)
        analytics.add(TestRunPlugin { it?.let(processedEvents::add) })
        scope.advanceUntilIdle()

        analytics.store.dispatch(UserInfo.SetUserIdAction("alice"), UserInfo::class)
        analytics.identify(buildJsonObject { put("plan", "free") })
        analytics.identify(buildJsonObject { put("plan", "paid") })
        analytics.store.dispatch(UserInfo.SetUserIdAction("bob"), UserInfo::class)
        scope.advanceUntilIdle()
        assertEquals("bob", analytics.store.currentState(UserInfo::class)?.userId)
        analytics.identify(buildJsonObject { put("plan", "trial") })
        scope.advanceUntilIdle()

        assertEquals(listOf("alice", "alice", "bob"), processedEvents.filterIsInstance<IdentifyEvent>().map { it.userId })
    }

    @Test
    fun `a delayed identify write cannot attach the previous user to traits after reset`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val queues = TestCoroutineConfiguration(scope, dispatcher)
        val gate = object : CoroutineDispatcher() {
            var holdNext = false
            var held: Runnable? = null
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (holdNext) {
                    holdNext = false
                    held = block
                } else dispatcher.dispatch(context, block)
            }
        }
        val config = Configuration(writeKey = WRITE_KEY, application = "Test", autoAddSegmentDestination = false)
        val analytics = object : Analytics(config, object : CoroutineConfiguration by queues {
            override val analyticsDispatcher = gate
        }) {}
        analytics.add(TestRunPlugin { it?.let(processedEvents::add) })
        scope.advanceUntilIdle()

        // Let reset reach the store before the preceding identify.
        gate.holdNext = true
        analytics.identify("alice")
        analytics.reset()
        scope.advanceUntilIdle()
        val loggedOutId = analytics.anonymousId()
        checkNotNull(gate.held).run()
        scope.advanceUntilIdle()
        analytics.identify(buildJsonObject { put("plan", "free") })
        scope.advanceUntilIdle()

        val traits = processedEvents.filterIsInstance<IdentifyEvent>().single { it.traits.containsKey("plan") }
        assertEquals("", traits.userId)
        assertEquals(loggedOutId, traits.anonymousId)
        assertNull(analytics.userId())
        assertNull(analytics.store.currentState(UserInfo::class)?.userId)
    }

    @Test
    fun `queued alias and traits use the identity from each call`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val config = Configuration(writeKey = WRITE_KEY, application = "Test", autoAddSegmentDestination = false)
        val analytics = testAnalytics(config, scope, dispatcher)
        analytics.add(TestRunPlugin { it?.let(processedEvents::add) })
        scope.advanceUntilIdle()

        val originalId = analytics.anonymousId()
        analytics.identify("alice")
        analytics.alias("alice-new")
        analytics.identify(buildJsonObject { put("plan", "pro") })
        analytics.track("renamed")
        analytics.reset()
        scope.advanceUntilIdle()

        val alias = processedEvents.filterIsInstance<AliasEvent>().single()
        assertEquals("alice", alias.previousId)
        assertEquals("alice-new", alias.userId)
        assertEquals(listOf("alice", "alice-new"), processedEvents.filterIsInstance<IdentifyEvent>().map { it.userId })
        assertEquals("alice-new", processedEvents.filterIsInstance<TrackEvent>().single().userId)
        assertTrue(processedEvents.all { it.anonymousId == originalId })
        assertNull(analytics.userId())
    }

    @Test
    fun `rapid identify calls preserve each event userId and keep latest userInfo`() = runTest(testDispatcher) {
        val analytics = newAnalytics()
        analytics.pauseEventProcessing()

        analytics.identify("u1")
        analytics.identify("u2")

        assertEquals("u2", analytics.userId())

        analytics.resumeEventProcessing()

        val identifies = processedEvents.filterIsInstance<IdentifyEvent>()
        assertEquals(listOf("u1", "u2"), identifies.map { it.userId })
        assertEquals("u2", analytics.userId())
    }

    @Test
    fun `identify followed by reset preserves the outgoing identify event and keeps userInfo reset`() = runTest(testDispatcher) {
        val analytics = newAnalytics()
        val anonBeforeReset = analytics.anonymousId()
        analytics.pauseEventProcessing()

        analytics.identify("u1")
        analytics.reset()

        assertEquals(null, analytics.userId())
        assertTrue(analytics.anonymousId() != anonBeforeReset)

        analytics.resumeEventProcessing()

        val identify = processedEvents.filterIsInstance<IdentifyEvent>().single()
        assertEquals("u1", identify.userId)
        assertEquals(anonBeforeReset, identify.anonymousId)
        assertEquals(null, analytics.userId())
    }

    @Test
    fun `identify with traits updates userInfo synchronously when consent is on and off`() {
        val analytics = newAnalytics()
        analytics.identify("u1")

        val onTraits = buildJsonObject { put("tier", "gold") }
        analytics.identify(onTraits)
        assertEquals("gold", analytics.traits()?.get("tier")?.jsonPrimitive?.content)
        val onEvent = processedEvents.filterIsInstance<IdentifyEvent>().last()
        assertEquals("u1", onEvent.userId)
        assertEquals("gold", onEvent.traits["tier"]?.jsonPrimitive?.content)

        analytics.dataCollectionEnabled = false
        val offTraits = buildJsonObject { put("tier", "platinum") }
        analytics.identify(offTraits)
        assertEquals("u1", analytics.userId())
        assertEquals("platinum", analytics.traits()?.get("tier")?.jsonPrimitive?.content)
        assertEquals(2, processedEvents.filterIsInstance<IdentifyEvent>().size)
    }

    private fun newAnalyticsWithPipeline(
        dataCollectionEnabledByDefault: Boolean = true,
        requestFactory: RequestFactory,
        writeKey: String = WRITE_KEY,
    ): Analytics {
        val configuration = Configuration(
            writeKey = writeKey,
            application = "Test",
            autoAddSegmentDestination = true,
            flushAt = 20,
            flushInterval = 0,
            requestFactory = requestFactory,
            dataCollectionEnabledByDefault = dataCollectionEnabledByDefault,
        )
        return testAnalytics(configuration, testScope, testDispatcher)
    }

    private fun capturingRequestFactory(
        uploadedBodies: MutableList<String>,
        responseCodeProvider: () -> Int = { 200 },
    ): RequestFactory = object : RequestFactory() {
        override fun upload(apiHost: String): HttpURLConnection {
            val stream = ByteArrayOutputStream()
            return mockk<HttpURLConnection>(relaxed = true).also { conn ->
                every { conn.getRequestProperty("Content-Encoding") } returns null
                every { conn.outputStream } returns stream
                every { conn.responseCode } answers {
                    val code = responseCodeProvider()
                    if (code in 200..299) {
                        uploadedBodies.add(stream.toString(Charsets.UTF_8.name()))
                    }
                    code
                }
            }
        }
    }

    @Test
    fun `rapid identify and reset with consent off update userInfo synchronously and ignore stale identify in UserInfoPlugin`() {
        val analytics = newAnalytics(dataCollectionEnabledByDefault = false)
        val initialAnon = analytics.anonymousId()

        analytics.identify("u1")
        analytics.identify("u2")
        assertEquals("u2", analytics.userId())
        assertTrue(processedEvents.isEmpty())

        val delayedIdentify = IdentifyEvent("u1", emptyJsonObject).apply {
            anonymousId = initialAnon
        }
        val result = analytics.find(UserInfoPlugin::class)!!.execute(delayedIdentify) as IdentifyEvent
        assertEquals("u1", result.userId)
        assertEquals("u2", analytics.userId())

        analytics.reset()
        assertNull(analytics.userId())
        assertNotEquals(initialAnon, analytics.anonymousId())
        assertTrue(processedEvents.isEmpty())
    }

    @Test
    fun `alias followed by reset does not let UserInfoPlugin revert anonymousId`() = runTest(testDispatcher) {
        val analytics = newAnalytics()
        val anonBeforeReset = analytics.anonymousId()
        analytics.pauseEventProcessing()

        analytics.alias("aliased-user")
        analytics.reset()
        val anonAfterReset = analytics.anonymousId()
        assertNotEquals(anonBeforeReset, anonAfterReset)

        val staleAlias = AliasEvent(userId = "aliased-user", previousId = anonBeforeReset).apply {
            anonymousId = anonBeforeReset
        }
        analytics.find(UserInfoPlugin::class)!!.execute(staleAlias)
        assertEquals(anonAfterReset, analytics.anonymousId())

        analytics.resumeEventProcessing()
        assertEquals(anonAfterReset, analytics.anonymousId())
    }

    @Test
    fun `concurrent identify and reset calls preserve valid userInfo without losing anonymousId`() {
        val analytics = newAnalytics(dataCollectionEnabledByDefault = false)
        val threadCount = 8
        val iterations = 200
        val executor = Executors.newFixedThreadPool(threadCount)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threadCount)
        val failure = AtomicReference<Throwable?>(null)

        try {
            repeat(threadCount) { threadIndex ->
                executor.submit {
                    try {
                        startLatch.await()
                        repeat(iterations) { iter ->
                            when (iter % 3) {
                                0 -> analytics.identify("user-$threadIndex-$iter")
                                1 -> analytics.identify(buildJsonObject { put("iter", iter) })
                                else -> analytics.reset()
                            }
                            assertTrue(analytics.anonymousId().isNotBlank())
                            analytics.userId()
                            analytics.traits()
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        doneLatch.countDown()
                    }
                }
            }
            startLatch.countDown()
            doneLatch.await()
        } finally {
            executor.shutdownNow()
        }

        assertNull(failure.get())
        assertTrue(analytics.anonymousId().isNotBlank())
    }

    @Test
    fun `events held at startup are dropped when data collection turns off before startup finishes`() =
        runTest(testDispatcher) {
            val analytics = newAnalytics()
            analytics.pauseEventProcessing()

            analytics.track("held-track")
            analytics.identify("u-held")
            analytics.dataCollectionEnabled = false
            analytics.resumeEventProcessing()

            assertTrue(processedEvents.isEmpty())
            assertEquals("u-held", analytics.userId())
        }

    @Test
    fun `identify before startup while opted out updates local userInfo for later opt-in tracks`() =
        runTest(testDispatcher) {
            val analytics = newAnalytics(dataCollectionEnabledByDefault = false)
            analytics.pauseEventProcessing()

            analytics.identify("u-cold", buildJsonObject { put("plan", "pro") })
            assertEquals("u-cold", analytics.userId())
            assertEquals("pro", analytics.traits()?.get("plan")?.jsonPrimitive?.content)

            analytics.resumeEventProcessing()
            assertTrue(processedEvents.isEmpty())

            analytics.dataCollectionEnabled = true
            analytics.track("after-opt-in")

            val delivered = processedEvents.filterIsInstance<TrackEvent>().single()
            assertEquals("after-opt-in", delivered.event)
            assertEquals("u-cold", delivered.userId)
        }

    @Test
    fun `unfinished tmp batch written while opted in uploads valid JSON once after restart with collection off`() {
        val uploaded = mutableListOf<String>()
        val factory = capturingRequestFactory(uploaded)

        val first = newAnalyticsWithPipeline(dataCollectionEnabledByDefault = true, requestFactory = factory)
        first.track("event-1")
        first.track("event-2")
        first.dataCollectionEnabled = false
        first.storage.close()
        assertTrue(uploaded.isEmpty())

        val restarted = newAnalyticsWithPipeline(dataCollectionEnabledByDefault = true, requestFactory = factory)
        assertFalse(restarted.dataCollectionEnabled)

        restarted.flush()
        assertEquals(1, uploaded.size)
        val batch = Json.parseToJsonElement(uploaded.single()).jsonObject["batch"]!!.jsonArray
        assertEquals(
            listOf("event-1", "event-2"),
            batch.map { it.jsonObject["event"]!!.jsonPrimitive.content },
        )
        assertTrue(restarted.pendingUploads().isEmpty())

        restarted.flush()
        assertEquals(1, uploaded.size)
    }

    @Test
    fun `finalized batch and unfinished tmp file both upload cleanly after restart with collection off`() =
        runTest(testDispatcher) {
            val first = newAnalytics(dataCollectionEnabledByDefault = true)
            first.storage.write(Storage.Constants.Events, """{"type":"track","event":"finalized-event"}""")
            first.storage.rollover()
            first.storage.write(Storage.Constants.Events, """{"type":"track","event":"tmp-event"}""")
            first.dataCollectionEnabled = false
            first.storage.close()

            val uploaded = mutableListOf<String>()
            val restarted = newAnalyticsWithPipeline(
                dataCollectionEnabledByDefault = true,
                requestFactory = capturingRequestFactory(uploaded),
            )
            assertFalse(restarted.dataCollectionEnabled)

            restarted.flush()

            assertEquals(2, uploaded.size)
            val uploadedEventNames = uploaded.flatMap { body ->
                Json.parseToJsonElement(body).jsonObject["batch"]!!.jsonArray
                    .map { it.jsonObject["event"]!!.jsonPrimitive.content }
            }.toSet()
            assertEquals(setOf("finalized-event", "tmp-event"), uploadedEventNames)
            assertTrue(restarted.pendingUploads().isEmpty())

            restarted.flush()
            assertEquals(2, uploaded.size)
        }

    @Test
    fun `empty and header-only tmp files left by a crash do not upload empty batches or corrupt later writes`() {
        val scenarios = listOf("", "{\"bat", """{"batch":[""")
        val eventsDir = File("/tmp/events-sdk-kotlin/$WRITE_KEY/events")

        for (corruptPrefix in scenarios) {
            clearPersistentStorage(WRITE_KEY)
            eventsDir.mkdirs()
            File(eventsDir, "$WRITE_KEY-0.tmp").writeText(corruptPrefix)

            val uploaded = mutableListOf<String>()
            val restartedOff = newAnalyticsWithPipeline(
                dataCollectionEnabledByDefault = false,
                requestFactory = capturingRequestFactory(uploaded),
            )
            restartedOff.flush()
            assertTrue(uploaded.isEmpty())
            assertTrue(restartedOff.pendingUploads().isEmpty())

            restartedOff.dataCollectionEnabled = true
            restartedOff.track("after-cleanup")
            restartedOff.flush()
            assertEquals(1, uploaded.size)
            val cleanedBatch = Json.parseToJsonElement(uploaded.single()).jsonObject["batch"]!!.jsonArray
            assertEquals(listOf("after-cleanup"), cleanedBatch.map { it.jsonObject["event"]!!.jsonPrimitive.content })

            // Also verify writing immediately while opted in BEFORE any rollover happens.
            clearPersistentStorage(WRITE_KEY)
            eventsDir.mkdirs()
            File(eventsDir, "$WRITE_KEY-0.tmp").writeText(corruptPrefix)

            val directUploaded = mutableListOf<String>()
            val restartedOn = newAnalyticsWithPipeline(
                dataCollectionEnabledByDefault = true,
                requestFactory = capturingRequestFactory(directUploaded),
            )
            restartedOn.track("write-before-rollover")
            restartedOn.flush()
            assertEquals(1, directUploaded.size)
            val directBatch = Json.parseToJsonElement(directUploaded.single()).jsonObject["batch"]!!.jsonArray
            assertEquals(
                listOf("write-before-rollover"),
                directBatch.map { it.jsonObject["event"]!!.jsonPrimitive.content },
            )
        }
    }

    @Test
    fun `enabled false blocks uploads and re-enabling while dataCollectionEnabled is false flushes pending batches`() {
        val uploaded = mutableListOf<String>()
        val analytics = newAnalyticsWithPipeline(
            dataCollectionEnabledByDefault = true,
            requestFactory = capturingRequestFactory(uploaded),
        )

        analytics.track("pending-before-disable")
        analytics.enabled = false
        analytics.dataCollectionEnabled = false
        analytics.track("dropped-while-disabled")
        analytics.flush()
        assertTrue(uploaded.isEmpty())

        analytics.enabled = true
        analytics.track("dropped-while-collection-off")
        analytics.flush()

        assertEquals(1, uploaded.size)
        val batch = Json.parseToJsonElement(uploaded.single()).jsonObject["batch"]!!.jsonArray
        assertEquals(
            listOf("pending-before-disable"),
            batch.map { it.jsonObject["event"]!!.jsonPrimitive.content },
        )
    }

    @Test
    fun `persisted dataCollectionEnabled overrides default across true false true restarts`() {
        val first = newAnalytics(dataCollectionEnabledByDefault = false)
        assertFalse(first.dataCollectionEnabled)
        first.dataCollectionEnabled = true

        val second = newAnalytics(dataCollectionEnabledByDefault = false)
        assertTrue(second.dataCollectionEnabled)
        second.dataCollectionEnabled = false

        val third = newAnalytics(dataCollectionEnabledByDefault = true)
        assertFalse(third.dataCollectionEnabled)
        third.dataCollectionEnabled = true

        val fourth = newAnalytics(dataCollectionEnabledByDefault = false)
        assertTrue(fourth.dataCollectionEnabled)
    }

    @Test
    fun `public track and process drop deletion-shaped events while collection is off`() {
        val analytics = newAnalytics(dataCollectionEnabledByDefault = false)
        val deletionProps = buildJsonObject { put("provider_event_type", "deleted") }

        analytics.track("CEP Push Token Events", deletionProps)
        analytics.process(TrackEvent(event = "CEP Push Token Events", properties = deletionProps))

        assertTrue(processedEvents.isEmpty())
    }

    @Test
    fun `trackBypassingDataCollection delivers while collection is off and sets cloud-mode integrations`() {
        val analytics = newAnalytics(dataCollectionEnabledByDefault = false)
        val props = buildJsonObject { put("provider_event_type", "deleted") }

        analytics.track("dropped")
        analytics.trackBypassingDataCollection("CEP Push Token Events", props)

        val delivered = processedEvents.single() as TrackEvent
        assertEquals("CEP Push Token Events", delivered.event)
        assertEquals("deleted", delivered.properties["provider_event_type"]?.jsonPrimitive?.content)
        assertEquals("false", delivered.integrations[BaseEvent.ALL_INTEGRATIONS_KEY]?.jsonPrimitive?.content)
        assertEquals("true", delivered.integrations["Segment.io"]?.jsonPrimitive?.content)
    }

    @Test
    fun `the kill switch still drops trackBypassingDataCollection`() {
        val analytics = newAnalytics()

        analytics.enabled = false
        analytics.trackBypassingDataCollection(
            "CEP Push Token Events",
            buildJsonObject { put("provider_event_type", "deleted") },
        )

        assertTrue(processedEvents.isEmpty())
    }

    @Test
    fun `a bypass event held at startup is delivered, preserves timestamp and messageId, and flushes`() =
        runTest(testDispatcher) {
            val analytics = newAnalytics(dataCollectionEnabledByDefault = false)
            var flushCount = 0
            analytics.add(object : com.hightouch.analytics.kotlin.core.platform.EventPlugin {
                override val type = com.hightouch.analytics.kotlin.core.platform.Plugin.Type.Utility
                override lateinit var analytics: Analytics
                override fun flush() {
                    flushCount++
                }
            })
            analytics.pauseEventProcessing()

            analytics.trackBypassingDataCollection(
                "CEP Push Token Events",
                buildJsonObject { put("provider_event_type", "deleted") },
            )
            val startupQueue = analytics.find(com.hightouch.analytics.kotlin.core.platform.plugins.StartupQueue::class)!!
            val queuedField = startupQueue.javaClass.getDeclaredField("queuedEvents").apply { isAccessible = true }
            val queuedEvent = (queuedField.get(startupQueue) as java.util.ArrayDeque<*>).single() as BaseEvent
            val originalTimestamp = queuedEvent.timestamp
            val originalMessageId = queuedEvent.messageId

            analytics.resumeEventProcessing()

            val delivered = processedEvents.single() as TrackEvent
            assertEquals("CEP Push Token Events", delivered.event)
            assertEquals(originalTimestamp, delivered.timestamp)
            assertEquals(originalMessageId, delivered.messageId)
            assertEquals(1, flushCount)
        }

    @Test
    fun `mix of ordinary and bypass events queued before startup with opt-out replays only bypass and flushes`() =
        runTest(testDispatcher) {
            val analytics = newAnalytics(dataCollectionEnabledByDefault = true)
            var flushCount = 0
            analytics.add(object : EventPlugin {
                override val type = Plugin.Type.Utility
                override lateinit var analytics: Analytics
                override fun flush() {
                    flushCount++
                }
            })
            analytics.pauseEventProcessing()

            analytics.track("ordinary-1")
            analytics.identify("u-queued")
            analytics.trackBypassingDataCollection(
                "CEP Push Token Events",
                buildJsonObject { put("provider_event_type", "deleted") },
            )
            analytics.track("ordinary-2")
            analytics.dataCollectionEnabled = false

            assertTrue(processedEvents.isEmpty())
            assertEquals(0, flushCount)

            analytics.resumeEventProcessing()

            val delivered = processedEvents.single() as TrackEvent
            assertEquals("CEP Push Token Events", delivered.event)
            assertEquals("deleted", delivered.properties["provider_event_type"]?.jsonPrimitive?.content)
            assertEquals("u-queued", analytics.userId())
            assertEquals(1, flushCount)
        }

    @Test
    fun `bypass event wire JSON omits bypassDataCollection and preserves bypass across Before and Enrichment copy`() {
        val uploaded = mutableListOf<String>()
        val analytics = newAnalyticsWithPipeline(
            dataCollectionEnabledByDefault = false,
            requestFactory = capturingRequestFactory(uploaded),
        )
        val thirdPartyReceived = mutableListOf<TrackEvent>()
        analytics.add(object : DestinationPlugin() {
            override val key: String = "ThirdParty"
            override fun isDestinationEnabled(event: BaseEvent?): Boolean = true
            override fun track(payload: TrackEvent): BaseEvent {
                thirdPartyReceived.add(payload)
                return payload
            }
        })
        analytics.add(object : Plugin {
            override val type = Plugin.Type.Before
            override lateinit var analytics: Analytics
            override fun execute(event: BaseEvent): BaseEvent {
                if (event is TrackEvent) {
                    val cloned = event.copy<TrackEvent>()
                    cloned.properties = buildJsonObject {
                        cloned.properties.forEach { (k, v) -> put(k, v) }
                        put("before_copied", true)
                    }
                    return cloned
                }
                return event
            }
        })
        analytics.add(object : Plugin {
            override val type = Plugin.Type.Enrichment
            override lateinit var analytics: Analytics
            override fun execute(event: BaseEvent): BaseEvent {
                if (event is TrackEvent) {
                    val cloned = event.copy<TrackEvent>()
                    cloned.properties = buildJsonObject {
                        cloned.properties.forEach { (k, v) -> put(k, v) }
                        put("enrichment_copied", true)
                    }
                    return cloned
                }
                return event
            }
        })

        analytics.trackBypassingDataCollection(
            "CEP Push Token Events",
            buildJsonObject { put("provider_event_type", "deleted") },
        )

        assertTrue(thirdPartyReceived.isEmpty())
        assertEquals(1, uploaded.size)
        val rawBody = uploaded.single()
        assertFalse(rawBody.contains("bypassDataCollection"))
        val eventJson = Json.parseToJsonElement(rawBody).jsonObject["batch"]!!.jsonArray.single().jsonObject
        assertFalse(eventJson.containsKey("bypassDataCollection"))
        assertEquals("CEP Push Token Events", eventJson["event"]!!.jsonPrimitive.content)
        assertEquals("deleted", eventJson["properties"]!!.jsonObject["provider_event_type"]!!.jsonPrimitive.content)
        assertEquals("true", eventJson["properties"]!!.jsonObject["before_copied"]!!.jsonPrimitive.content)
        assertEquals("true", eventJson["properties"]!!.jsonObject["enrichment_copied"]!!.jsonPrimitive.content)
        assertEquals("false", eventJson["integrations"]!!.jsonObject[BaseEvent.ALL_INTEGRATIONS_KEY]!!.jsonPrimitive.content)
        assertEquals("true", eventJson["integrations"]!!.jsonObject["Segment.io"]!!.jsonPrimitive.content)
    }

    @Test
    fun `bypass event skips third-party DestinationPlugin even when opted in or toggling on in flight, while normal events reach both`() =
        runTest {
            val stdDispatcher = StandardTestDispatcher(testScheduler)
            val stdScope = TestScope(stdDispatcher)
            val configuration = Configuration(
                writeKey = WRITE_KEY,
                application = "Test",
                autoAddSegmentDestination = true,
                flushAt = 20,
                flushInterval = 0,
                requestFactory = capturingRequestFactory(mutableListOf()),
                dataCollectionEnabledByDefault = true,
            )
            val analytics = testAnalytics(configuration, stdScope, stdDispatcher)
            stdScope.advanceUntilIdle()

            val thirdPartyReceived = mutableListOf<TrackEvent>()
            val thirdParty = object : DestinationPlugin() {
                override val key: String = "ThirdParty"
                override fun isDestinationEnabled(event: BaseEvent?): Boolean = true
                override fun track(payload: TrackEvent): BaseEvent {
                    thirdPartyReceived.add(payload)
                    return payload
                }
            }
            analytics.add(thirdParty)

            val segmentReceived = mutableListOf<TrackEvent>()
            val segmentDestination = analytics.find(SegmentDestination::class)!!
            segmentDestination.add(object : Plugin {
                override val type = Plugin.Type.Before
                override lateinit var analytics: Analytics
                override fun execute(event: BaseEvent): BaseEvent {
                    if (event is TrackEvent) segmentReceived.add(event)
                    return event
                }
            })

            // 1. Bypass while opted in must still be blocked from third-party destinations.
            analytics.trackBypassingDataCollection(
                "CEP Push Token Events",
                buildJsonObject { put("provider_event_type", "deleted") },
            )
            // 2. Normal event while opted in must reach both SegmentDestination and third-party.
            analytics.track("normal-event")
            stdScope.advanceUntilIdle()

            assertEquals(listOf("normal-event"), thirdPartyReceived.map { it.event })
            assertEquals(listOf("CEP Push Token Events", "normal-event"), segmentReceived.map { it.event })

            // 3. Race: wipeData sets collection=false, enqueues bypass, then collection flips true before dispatch runs.
            thirdPartyReceived.clear()
            segmentReceived.clear()
            analytics.dataCollectionEnabled = false
            analytics.trackBypassingDataCollection(
                "CEP Push Token Events",
                buildJsonObject { put("provider_event_type", "deleted") },
            )
            analytics.dataCollectionEnabled = true
            stdScope.advanceUntilIdle()

            assertTrue(thirdPartyReceived.isEmpty())
            assertEquals(listOf("CEP Push Token Events"), segmentReceived.map { it.event })
        }

    @Test
    fun `steady-state trackBypassingDataCollection flushes after async dispatch without stranding in tmp`() =
        runTest {
            val stdDispatcher = StandardTestDispatcher(testScheduler)
            val stdScope = TestScope(stdDispatcher)
            val uploaded = mutableListOf<String>()
            val configuration = Configuration(
                writeKey = WRITE_KEY,
                application = "Test",
                autoAddSegmentDestination = true,
                flushAt = 20,
                flushInterval = 0,
                requestFactory = capturingRequestFactory(uploaded),
                dataCollectionEnabledByDefault = true,
            )
            val analytics = testAnalytics(configuration, stdScope, stdDispatcher)
            stdScope.advanceUntilIdle()

            // Mirrors HightouchPush.wipeData(): disable, track bypass, and immediately flush before dispatch runs.
            analytics.dataCollectionEnabled = false
            analytics.trackBypassingDataCollection(
                "CEP Push Token Events",
                buildJsonObject { put("provider_event_type", "deleted") },
            )
            analytics.flush()
            stdScope.advanceUntilIdle()

            assertEquals(1, uploaded.size)
            val eventJson = Json.parseToJsonElement(uploaded.single()).jsonObject["batch"]!!.jsonArray.single().jsonObject
            assertEquals("deleted", eventJson["properties"]!!.jsonObject["provider_event_type"]!!.jsonPrimitive.content)
            assertTrue(analytics.pendingUploads().isEmpty())
        }

    @Test
    fun `offline and HTTP 500 failures on deleted batch retry and upload after restart while collection stays off`() {
        // Case 1: HTTP 500 failure followed by restart with collection still off.
        val serverAttempts = AtomicInteger(0)
        val serverUploaded = mutableListOf<String>()
        val failing500Factory = capturingRequestFactory(serverUploaded) {
            serverAttempts.incrementAndGet()
            500
        }
        val first500 = newAnalyticsWithPipeline(
            dataCollectionEnabledByDefault = false,
            requestFactory = failing500Factory,
        )
        first500.trackBypassingDataCollection(
            "CEP Push Token Events",
            buildJsonObject { put("provider_event_type", "deleted") },
        )
        assertEquals(1, serverAttempts.get())
        assertTrue(serverUploaded.isEmpty())
        assertEquals(1, first500.pendingUploads().size)
        first500.storage.close()

        val restarted500 = newAnalyticsWithPipeline(
            dataCollectionEnabledByDefault = false,
            requestFactory = capturingRequestFactory(serverUploaded) { 200 },
        )
        assertFalse(restarted500.dataCollectionEnabled)
        restarted500.flush()
        assertEquals(1, serverUploaded.size)
        assertFalse(serverUploaded.single().contains("bypassDataCollection"))
        val batch500 = Json.parseToJsonElement(serverUploaded.single()).jsonObject["batch"]!!.jsonArray
        assertEquals("deleted", batch500.single().jsonObject["properties"]!!.jsonObject["provider_event_type"]!!.jsonPrimitive.content)
        assertTrue(restarted500.pendingUploads().isEmpty())

        // Case 2: Offline IOException followed by restart with collection still off.
        clearPersistentStorage(WRITE_KEY)
        val offlineFactory = object : RequestFactory() {
            override fun upload(apiHost: String): HttpURLConnection {
                throw IOException("offline")
            }
        }
        val firstOffline = newAnalyticsWithPipeline(
            dataCollectionEnabledByDefault = false,
            requestFactory = offlineFactory,
        )
        firstOffline.trackBypassingDataCollection(
            "CEP Push Token Events",
            buildJsonObject { put("provider_event_type", "deleted") },
        )
        assertEquals(1, firstOffline.pendingUploads().size)
        firstOffline.storage.close()

        val offlineUploaded = mutableListOf<String>()
        val restartedOffline = newAnalyticsWithPipeline(
            dataCollectionEnabledByDefault = false,
            requestFactory = capturingRequestFactory(offlineUploaded) { 200 },
        )
        restartedOffline.flush()
        assertEquals(1, offlineUploaded.size)
        val batchOffline = Json.parseToJsonElement(offlineUploaded.single()).jsonObject["batch"]!!.jsonArray
        assertEquals("deleted", batchOffline.single().jsonObject["properties"]!!.jsonObject["provider_event_type"]!!.jsonPrimitive.content)
        assertTrue(restartedOffline.pendingUploads().isEmpty())
    }

    @Test
    fun `bypass event while collection is off reaches SegmentDestination but skips third-party DestinationPlugins`() {
        val configuration = Configuration(
            writeKey = WRITE_KEY,
            application = "Test",
            autoAddSegmentDestination = true,
            dataCollectionEnabledByDefault = false,
        )
        val analytics = testAnalytics(configuration, testScope, testDispatcher)
        val thirdPartyReceived = mutableListOf<TrackEvent>()
        val thirdParty = object : com.hightouch.analytics.kotlin.core.platform.DestinationPlugin() {
            override val key: String = "ThirdParty"
            override fun isDestinationEnabled(event: BaseEvent?): Boolean = true
            override fun track(payload: TrackEvent): BaseEvent {
                thirdPartyReceived.add(payload)
                return payload
            }
        }
        analytics.add(thirdParty)

        val segmentReceived = mutableListOf<TrackEvent>()
        val segmentDestination = analytics.find(com.hightouch.analytics.kotlin.core.platform.plugins.SegmentDestination::class)!!
        segmentDestination.add(object : com.hightouch.analytics.kotlin.core.platform.Plugin {
            override val type = com.hightouch.analytics.kotlin.core.platform.Plugin.Type.Before
            override lateinit var analytics: Analytics
            override fun execute(event: BaseEvent): BaseEvent {
                if (event is TrackEvent) segmentReceived.add(event)
                return event
            }
        })

        analytics.trackBypassingDataCollection(
            "CEP Push Token Events",
            buildJsonObject { put("provider_event_type", "deleted") },
        )

        assertTrue(thirdPartyReceived.isEmpty())
        assertEquals(1, segmentReceived.size)
        assertEquals("false", segmentReceived.single().integrations[BaseEvent.ALL_INTEGRATIONS_KEY]?.jsonPrimitive?.content)
        assertEquals("true", segmentReceived.single().integrations["Segment.io"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a deleted event left in tmp rolls over and uploads valid JSON after restart while collection stays off`() =
        runTest(testDispatcher) {
            val first = newAnalytics(dataCollectionEnabledByDefault = false)
            first.storage.write(
                Storage.Constants.Events,
                """{"type":"track","event":"CEP Push Token Events","properties":{"provider_event_type":"deleted"},"integrations":{"All":false,"Segment.io":true}}""",
            )
            first.storage.close()

            val uploaded = mutableListOf<String>()
            val restarted = newAnalyticsWithPipeline(
                dataCollectionEnabledByDefault = false,
                requestFactory = capturingRequestFactory(uploaded),
            )
            restarted.flush()

            assertEquals(1, uploaded.size)
            assertFalse(uploaded.single().contains("bypassDataCollection"))
            val eventJson = Json.parseToJsonElement(uploaded.single()).jsonObject["batch"]!!.jsonArray.single().jsonObject
            assertEquals("deleted", eventJson["properties"]!!.jsonObject["provider_event_type"]!!.jsonPrimitive.content)
            assertTrue(restarted.pendingUploads().isEmpty())

            restarted.flush()
            assertEquals(1, uploaded.size)
        }

    private companion object {
        const val WRITE_KEY = "data-collection-tests"
    }
}
