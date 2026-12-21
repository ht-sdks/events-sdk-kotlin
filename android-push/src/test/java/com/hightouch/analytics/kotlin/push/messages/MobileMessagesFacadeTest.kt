package com.hightouch.analytics.kotlin.push.messages

import com.hightouch.analytics.kotlin.push.HightouchPush
import com.hightouch.analytics.kotlin.push.HightouchPushConfig
import com.hightouch.analytics.kotlin.push.internal.PushPreferences
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.Stamp
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Ack
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileIntent
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileRecord
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileState
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Phase
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Snapshot
import com.hightouch.analytics.kotlin.push.internal.mobile.state.TokenObservation
import com.hightouch.analytics.kotlin.push.messages.internal.MessageConsumptionLog
import com.hightouch.analytics.kotlin.push.messages.internal.MessageDismissalLog
import com.hightouch.analytics.kotlin.push.messages.internal.MessageOwner
import com.hightouch.analytics.kotlin.push.messages.internal.MessageStore
import com.hightouch.analytics.kotlin.push.messages.internal.MessageStoreLocation
import com.hightouch.analytics.kotlin.push.messages.internal.MessagesPreferences
import com.hightouch.analytics.kotlin.push.messages.internal.MessagesTransport
import com.hightouch.analytics.kotlin.push.messages.internal.MobileInboxScope
import com.hightouch.analytics.kotlin.push.messages.internal.alice
import com.hightouch.analytics.kotlin.push.messages.internal.appContext
import com.hightouch.analytics.kotlin.push.messages.internal.bob
import com.hightouch.analytics.kotlin.push.messages.internal.makeMessage
import com.hightouch.analytics.kotlin.push.messages.internal.seed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class MobileMessagesFacadeTest {
    private val config = HightouchMessagesConfig.Builder().setSyncOnLaunch(false).build()
    private val transport = FakeTransport()
    @Volatile private var view = MobileInboxScope("bob", "observed", "fence")

    @Before
    fun setUp() {
        HightouchPush.resetForTesting()
        HightouchMessages.resetForTesting()
        MessagesPreferences(appContext()).clear()
        PushPreferences(appContext()).clear()
        HightouchMessages.testStoreLocation = MessageStoreLocation.Ephemeral
        HightouchMessages.testTransport = transport
    }

    @After
    fun tearDown() {
        HightouchMessages.resetForTesting()
        HightouchPush.resetForTesting()
        MessagesPreferences(appContext()).clear()
        PushPreferences(appContext()).clear()
    }

    private fun initialize(): MessageStore {
        HightouchMessages.initialize(messagesAnalytics(appContext()), appContext(), config, mobileScope = { view })
        return checkNotNull(HightouchMessages.openStoreForTesting)
    }

    private fun sync(force: Boolean = true): HightouchSyncOutcome {
        var outcome: HightouchSyncOutcome? = null
        HightouchMessages.sync(force) { outcome = it }
        assertTrue(awaitMain { outcome != null })
        return checkNotNull(outcome)
    }

    @Test
    fun reinitializeWithoutMessages_tearsDownCoordinator() {
        val analytics = messagesAnalytics(appContext())
        val foreground = HightouchMessagesConfig.Builder().setSyncOnLaunch(false).setSyncOnForeground(true).build()
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app").setMessages(foreground).build())
        val store = checkNotNull(HightouchMessages.openStoreForTesting)
        store.seed(listOf(makeMessage("cached")), alice)
        assertTrue(HightouchMessages.isForegroundObserverRegistered)

        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("app").build())
        assertFalse(HightouchMessages.isInitialized)
        assertFalse(HightouchMessages.isForegroundObserverRegistered)
        assertEquals(0, HightouchMessages.messageCount())
        assertEquals(HightouchSyncOutcome.Unchanged, sync())
        assertEquals(0, transport.requestCount)
        assertEquals(1, store.totalCount())
    }

    @Test
    fun mobileMode_ownerNeverFallsBackToAnalyticsUser() {
        val store = initialize()
        store.seed(listOf(makeMessage("legacy")), alice)
        store.seed(listOf(makeMessage("mine")), bob)
        view = MobileInboxScope("bob") // pending link still owns its cache
        assertEquals(listOf("mine"), HightouchMessages.messages().map { it.messageId })
        view = MobileInboxScope(null)
        assertTrue(HightouchMessages.messages().isEmpty())
        assertNull(HightouchMessages.message("legacy"))
        assertEquals(0, HightouchMessages.messageCount())
        assertEquals(HightouchSyncOutcome.Unchanged, sync())
        assertEquals(0, transport.requestCount)
        assertEquals(2, store.totalCount())
    }

    @Test
    fun fenceNeedsActiveProviderAndTokenVersion() {
        val env = MobileEnvironment("app", "https://api.hightouch.com/v1/mobile")
        val intent = MobileIntent(env).identify("bob")
        val session = checkNotNull(intent.session)
        val observed = TokenObservation("observed", true, 1, "launch", 1, 0)
        val ack = Ack(observed.hash, "rved", "metadata", 1, Stamp(0, 0, 1))
        val snapshot = Snapshot("device", "linked", 1, 1, 2, "active", false, true, linkRequestId = "link")
        val record = MobileRecord(
            env, session = session, linkedSession = session.id, deviceId = "device", generation = "g",
            phase = Phase.CONFIRMED, observed = observed, ack = ack, snapshot = snapshot,
        )
        val fence = checkNotNull(MobileState(intent, record).inboxFence)
        for (invalid in listOf(
            record.copy(phase = Phase.UNCONFIRMED),
            record.copy(linkedSession = "old"),
            record.copy(snapshot = snapshot.copy(providerStatus = "unregistered")),
            record.copy(snapshot = snapshot.copy(tokenVersion = 2)),
            record.copy(observed = observed.copy(token = "rotated")),
            record.copy(ack = null),
        )) {
            assertNull(MobileState(intent, invalid).inboxFence)
        }
        assertNull(MobileState(intent.leaving(), record).inboxFence)
        assertNull(MobileState(intent.logout(), record).inboxFence)
        assertNull(MobileState(intent.wipe(), record).inboxFence)
        val rotated = record.copy(ack = ack.copy(tokenVersion = 2), snapshot = snapshot.copy(tokenVersion = 2))
        assertTrue(fence != checkNotNull(MobileState(intent, rotated).inboxFence))
    }

    @Test
    fun userIdWithEdgeSpaceOrNonAscii_noSync_cacheKept() {
        val store = initialize()
        for (id in listOf(" alice", "alice ", "álîce", "a\tb", "a\u007fb")) {
            store.seed(listOf(makeMessage("mine")), MessageOwner(MessageOwner.Kind.USER_ID, id))
            view = MobileInboxScope(id, "observed", "fence")
            assertEquals(HightouchSyncOutcome.Unchanged, sync())
            assertEquals(1, HightouchMessages.messageCount())
        }
        assertEquals(0, transport.requestCount)
        assertEquals(0L, MessagesPreferences(appContext()).lastSyncedAtMillis)
        view = MobileInboxScope("a b~", "observed", "fence")
        sync()
        assertEquals("a b~", transport.requests.single().headers["x-hightouch-user-id"])
    }

    @Test
    fun fenceChange_forcesSyncDespiteCooldown() {
        initialize()
        transport.enqueueIds("first")
        sync()
        view = MobileInboxScope("bob", "rotated", "new-fence")
        transport.enqueueIds("second")
        HightouchMessages.mobileFenceDidChange()
        assertTrue(awaitMain { HightouchMessages.message("second") != null })
        // The row is visible before finish() clears the flight. Join it if still in progress;
        // only a call made after its completion must observe the cooldown.
        val joined = sync(force = false)
        assertTrue(joined is HightouchSyncOutcome.Changed || joined == HightouchSyncOutcome.Unchanged)
        assertEquals(HightouchSyncOutcome.Unchanged, sync(force = false))
        assertEquals(2, transport.requestCount)
        assertEquals("rotated", transport.requests.last().headers["x-hightouch-device-token"])
        assertEquals("bob", transport.requests.last().headers["x-hightouch-user-id"])
    }

    @Test
    fun rebind_doesNotWaitForOldFetchAndCompletesCallersUnchanged() {
        // Reuse the same database across both bindings, as a production re-initialize does.
        HightouchMessages.testStoreLocation = null
        val started = Completions()
        val release = Completions()
        val returned = Completions()
        HightouchMessages.testTransport = MessagesTransport {
            started.done()
            release.await()
            returned.done()
            FakeTransport.response(200, messagesBody("late"))
        }
        initialize()
        val results = mutableListOf<HightouchSyncOutcome>()
        HightouchMessages.sync(force = true) { results.add(it) }
        try {
            assertTrue(started.await())
            HightouchMessages.sync(force = true) { results.add(it) }
            HightouchMessages.testTransport = transport
            initialize()
            assertTrue(awaitMain { results.size == 2 })
            assertTrue(results.all { it == HightouchSyncOutcome.Unchanged })
        } finally {
            release.done()
        }
        assertTrue(returned.await())
        assertNull(HightouchMessages.message("late"))
        assertEquals(0L, MessagesPreferences(appContext()).lastSyncedAtMillis)
        assertEquals(0, transport.requestCount)
    }

    @Test
    fun decommission_clearsMessagesCacheAndPrefs() {
        val store = initialize()
        store.seed(listOf(makeMessage("first")), alice)
        store.seed(listOf(makeMessage("second")), bob)
        val prefs = MessagesPreferences(appContext())
        MessageConsumptionLog(prefs).record("consumed", alice)
        MessageDismissalLog(prefs).record(listOf("dismissed"), bob)
        prefs.stampSync(bob, 123L)
        HightouchMessages.tearDown()
        assertTrue(HightouchMessages.clearLocalState(appContext()))
        assertEquals(0, store.totalCount())
        assertNull(prefs.consumedJson)
        assertNull(prefs.dismissedJson)
        assertNull(prefs.lastSyncedOwner)
        assertEquals(0L, prefs.lastSyncedAtMillis)
    }

    @Test
    fun decommission_alsoPurgesClosedDatabaseWithoutMessagesConfiguration() {
        HightouchMessages.testStoreLocation = null
        val previous = MessageStore(appContext())
        try {
            previous.seed(listOf(makeMessage("old-workspace")), alice)
        } finally {
            previous.close()
        }
        assertTrue(HightouchMessages.clearLocalState(appContext()))
        assertFalse(HightouchMessages.isInitialized)
        assertEquals(0, initialize().totalCount())
    }
}
