package com.hightouch.analytics.kotlin.push.messages

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.push.CepEventTracking
import com.hightouch.analytics.kotlin.push.HightouchPush
import com.hightouch.analytics.kotlin.push.HightouchPushConfig
import com.hightouch.analytics.kotlin.push.internal.PushPreferences
import com.hightouch.analytics.kotlin.push.messages.internal.MessageOwner
import com.hightouch.analytics.kotlin.push.messages.internal.MessageStoreLocation
import com.hightouch.analytics.kotlin.push.messages.internal.MessagesPreferences
import io.mockk.every
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** `trackConsumed` end to end, through real syncs. Mirrors iOS `MessagesConsume_Tests`. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class MessagesConsumeTest {

    private lateinit var context: Context
    private lateinit var analytics: Analytics
    private val transport = FakeTransport()
    private val names = ArrayList<String>()
    private val events = ArrayList<JsonObject>()
    private val alice = MessageOwner(MessageOwner.Kind.USER_ID, "alice")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PushPreferences(context).clear()
        HightouchPush.resetForTesting()
        HightouchMessages.resetForTesting()
        analytics = messagesAnalytics(context, userId = "alice")
        every { analytics.track(capture(names), capture(events), any()) } returns Unit
        HightouchMessages.testStoreLocation = MessageStoreLocation.Ephemeral
        HightouchMessages.testTransport = transport

        val messages = HightouchMessagesConfig.Builder().setSyncOnLaunch(false).build()
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app-1").setMessages(messages).build())
        HightouchPush.register("fcm-token")
        // Let the token-change sync finish before the tests queue their responses.
        settle()
    }

    @After
    fun tearDown() {
        HightouchMessages.resetForTesting()
        HightouchPush.resetForTesting()
        PushPreferences(context).clear()
        MessagesPreferences(context).clear()
    }

    private fun syncReturning(vararg ids: String) = syncWith { transport.enqueueIds(*ids) }

    private fun syncWith(enqueue: () -> Unit) {
        enqueue()
        var done = false
        HightouchMessages.sync(force = true) { done = true }
        assertTrue("sync timed out", awaitMain { done })
    }

    private fun cachedIds(): List<String> =
        HightouchMessages.messages(HightouchMessageQuery()).map { it.messageId }.sorted()

    private fun consume(messageId: String): Boolean {
        var result: Boolean? = null
        HightouchMessages.trackConsumed(messageId) { result = it }
        assertTrue(awaitMain { result != null })
        return result!!
    }

    private fun consumedEvents(): List<JsonObject> =
        events.filterIndexed { i, _ -> names[i] == CepEventTracking.ENGAGEMENT_EVENTS }
            .filter { it["provider_event_type"]?.jsonPrimitive?.content == CepEventTracking.MESSAGE_CONSUMED }

    @Test
    fun `a sync that still returns a consumed id does not put it back`() {
        syncReturning("m1", "m2")

        assertTrue(consume("m1"))
        syncReturning("m1", "m2")

        assertEquals(listOf("m2"), cachedIds())
        assertEquals("the server hasn't dropped it, so it stays logged", setOf("m1"), HightouchMessages.consumedIds(alice))
    }

    @Test
    fun `a sync that omits the id clears it, and a later send delivers it again`() {
        syncReturning("m1", "m2")
        consume("m1")

        syncReturning("m2")
        assertEquals(emptySet<String>(), HightouchMessages.consumedIds(alice))

        syncReturning("m1", "m2")
        assertEquals("re-delivery works once the server has processed the consume", listOf("m1", "m2"), cachedIds())
    }

    /** The coordinator passes null `returnedIds` for an identity- or token-change sync. */
    @Test
    fun `suppression without returned ids leaves the log alone`() {
        syncReturning("m1")
        consume("m1")

        assertEquals(setOf("m1"), HightouchMessages.suppressedIds(alice, returnedIds = null))
        assertEquals(setOf("m1"), HightouchMessages.consumedIds(alice))

        assertEquals(emptySet<String>(), HightouchMessages.suppressedIds(alice, returnedIds = emptySet()))
        assertEquals(emptySet<String>(), HightouchMessages.consumedIds(alice))
    }

    @Test
    fun `a response with a malformed entry leaves the log alone`() {
        syncReturning("m1", "m2")
        consume("m1")

        syncWith {
            val body = buildJsonObject {
                put("messages", buildJsonArray {
                    add(buildJsonObject { put("messageId", "m2") })
                    add(buildJsonObject { put("notAnId", "oops") })
                })
            }.toString().toByteArray()
            transport.enqueue(200, body)
        }

        assertEquals(setOf("m1"), HightouchMessages.consumedIds(alice))
    }

    @Test
    fun `consuming twice sends one event and completes true once`() {
        syncReturning("m1")

        val results = ArrayList<Boolean>()
        HightouchMessages.trackConsumed("m1") { results.add(it) }
        HightouchMessages.trackConsumed("m1") { results.add(it) }
        assertTrue(awaitMain { results.size == 2 })

        assertEquals(listOf(false, true), results.sorted())
        assertEquals(1, consumedEvents().size)
    }

    @Test
    fun `consuming an uncached id sends nothing, completes false and logs nothing`() {
        syncReturning("m1")

        assertEquals(false, consume("missing"))

        assertEquals(emptyList<JsonObject>(), consumedEvents())
        assertEquals(emptySet<String>(), HightouchMessages.consumedIds(alice))
        assertEquals(listOf("m1"), cachedIds())
    }

    @Test
    fun `clearCachedMessages forgets consumptions`() {
        syncReturning("m1")
        consume("m1")

        var cleared = false
        HightouchMessages.clearCachedMessages { cleared = true }
        assertTrue(awaitMain { cleared })

        assertEquals(emptySet<String>(), HightouchMessages.consumedIds(alice))
    }
}
