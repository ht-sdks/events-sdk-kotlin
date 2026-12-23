@file:OptIn(InternalHightouchApi::class, ExperimentalCoroutinesApi::class)

package com.hightouch.analytics.kotlin.push.messages.internal

import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.core.InternalHightouchApi
import com.hightouch.analytics.kotlin.push.messages.FakeTransport
import com.hightouch.analytics.kotlin.push.messages.HightouchMessagesChange
import com.hightouch.analytics.kotlin.push.messages.HightouchMessagesConfig
import com.hightouch.analytics.kotlin.push.messages.messagesAnalytics
import io.mockk.every
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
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
class MobileMessagesSyncTest {
    private val scheduler = TestCoroutineScheduler()
    private val transport = FakeTransport()
    private val changes = mutableListOf<HightouchMessagesChange>()
    private val results = mutableListOf<HightouchMessagesChange>()
    private var onFetch: () -> Unit = {}
    private var post: (() -> Unit) -> Unit = { it() }
    private var view = MobileInboxScope("alice", "observed", "fence")
    private lateinit var store: MessageStore
    private lateinit var prefs: MessagesPreferences
    private lateinit var analytics: Analytics
    private lateinit var coordinator: MessagesSyncCoordinator

    @Before
    fun setUp() {
        analytics = messagesAnalytics(appContext())
        store = ephemeralStore()
        prefs = MessagesPreferences(appContext()).also { it.clear() }
        val config = HightouchMessagesConfig.Builder().build()
        coordinator = MessagesSyncCoordinator(
            analytics, config, store,
            MessagesHTTPClient(analytics, config) { request ->
                transport.execute(request).also { onFetch() }
            },
            prefs,
            identitySource = InboxIdentitySource.Mobile { view },
            suppressedIds = { owner, ids ->
                if (ids != null) MessageConsumptionLog(prefs).prune(owner, ids)
                emptySet()
            },
            onChange = { changes.add(it) },
            dispatcher = StandardTestDispatcher(scheduler),
            callbackPoster = { post(it) },
            nowMillis = { T0 + scheduler.currentTime },
        )
    }

    @After
    fun tearDown() {
        coordinator.close()
        store.close()
        prefs.clear()
    }

    private fun sync(force: Boolean = true) {
        coordinator.sync(force) { results.add(it.getOrThrow()) }
        scheduler.runCurrent()
    }

    @Test
    fun mobileIdentity_readsOneSnapshotPerFlightAndKeepsCacheWhilePending() {
        var reads = 0
        val source = InboxIdentitySource.Mobile {
            reads++
            view
        }
        val flight = checkNotNull(source.readyFlight(analytics))
        assertEquals(1, reads)
        assertEquals(alice, flight.owner)
        assertEquals("observed", flight.token)
        assertEquals("fence", flight.fence)
        assertEquals("Flight(redacted)", flight.toString())

        view = MobileInboxScope("bob", "rotated")
        assertEquals(bob, source.cachedOwner(analytics))
        assertNull(source.readyFlight(analytics))
        view = MobileInboxScope(null)
        assertNull(source.cachedOwner(analytics))
        assertNull(source.readyFlight(analytics))
    }

    @Test
    fun missingFence_remembersOneForceWithoutTouchingStoreOrCooldown() {
        store.seed(listOf(makeMessage("cached")), alice)
        prefs.stampSync(alice, T0 - 1)
        view = MobileInboxScope("alice")
        sync()
        sync()
        assertEquals(0, transport.requestCount)
        assertEquals(T0 - 1, prefs.lastSyncedAtMillis)
        assertEquals(listOf("cached"), store.ids(alice))
        assertEquals(2, results.count { it.isEmpty })

        view = MobileInboxScope("alice", "observed", "ready")
        transport.enqueueIds("fresh")
        sync(force = false)
        sync(force = false)
        assertEquals(1, transport.requestCount)
        assertEquals(T0, prefs.lastSyncedAtMillis)
        assertEquals(listOf("fresh"), store.ids(alice))
    }

    @Test
    fun flightsKeyedByOwnerTokenFence() {
        val scopes = listOf(
            MobileInboxScope("alice", "observed", "new-fence"),
            MobileInboxScope("alice", "rotated", "new-fence"),
            MobileInboxScope("bob", "rotated", "new-fence"),
        )
        for (next in scopes) {
            onFetch = {
                onFetch = {}
                coordinator.sync(false) { results.add(it.getOrThrow()) } // Same flight.
                view = next
                coordinator.sync(false) { results.add(it.getOrThrow()) } // Queued for the new identity.
            }
            transport.enqueueIds("stale")
            transport.enqueueIds("fresh")
            sync()
            val flight = checkNotNull(next.ready)
            assertEquals(flight.token, transport.requests.last().headers["x-hightouch-device-token"])
            assertEquals(flight.owner.id, transport.requests.last().headers["x-hightouch-user-id"])
        }
        assertEquals(6, transport.requestCount)
        assertEquals(9, results.size)
        assertEquals(listOf("fresh"), store.ids(alice))
        assertEquals(listOf("fresh"), store.ids(bob))
        assertTrue(changes.none { "stale" in it.insertedIds })
    }

    @Test
    fun inboxResponseAfterLogout_leavesStoreUntouched() {
        store.seed(listOf(makeMessage("cached")), alice)
        MessageConsumptionLog(prefs).record("consumed", alice)
        onFetch = { view = MobileInboxScope(null) }
        transport.enqueueIds("stale")
        sync()
        assertTrue(results.single().isEmpty)
        assertEquals(listOf("cached"), store.ids(alice))
        assertEquals(setOf("consumed"), MessageConsumptionLog(prefs).pendingIds(alice))
        assertEquals(0L, prefs.lastSyncedAtMillis)
        assertTrue(changes.isEmpty())
    }

    @Test
    fun staleResponse_consumptionLogNotPruned() {
        store.seed(listOf(makeMessage("expired", expiresAtMillis = T0)), bob)
        store.seed(listOf(makeMessage("cached")), alice)
        val log = MessageConsumptionLog(prefs)
        log.record("consumed", alice)
        val outcome = store.reconcile(
            emptyList(), alice, maxStoredMessages = 0, nowMillis = T0,
            isStillCurrent = {
                assertTrue(store.database.inTransaction())
                false
            },
            suppressing = {
                log.prune(alice, emptySet())
                emptySet()
            },
        )
        assertFalse(outcome.applied)
        assertEquals(setOf("consumed"), log.pendingIds(alice))
        assertEquals(2, store.totalCount())
    }

    @Test
    fun sdkDisabledDuringRetryDelay_noSecondFetch() {
        transport.enqueue(500)
        transport.enqueueIds("stale")
        sync()
        assertTrue(results.isEmpty())
        every { analytics.enabled } returns false
        scheduler.advanceUntilIdle()
        assertTrue(results.single().isEmpty)
        sync()
        assertEquals(1, transport.requestCount)
        assertEquals(0L, prefs.lastSyncedAtMillis)
    }

    @Test
    fun dataCollectionDisabledDuringFetch_discardsResponse() {
        onFetch = { every { analytics.dataCollectionEnabled } returns false }
        transport.enqueueIds("stale")
        sync()
        assertTrue(results.single().isEmpty)
        assertEquals(0, store.totalCount())
        assertEquals(0L, prefs.lastSyncedAtMillis)
        assertTrue(changes.isEmpty())
    }

    @Test
    fun emptyAnswer_reconcilesOnlyCurrentOwnerImmediately() {
        store.seed(listOf(makeMessage("cached")), alice)
        store.seed(listOf(makeMessage("other")), bob)
        MessageConsumptionLog(prefs).record("consumed", alice)
        transport.enqueueIds()
        sync()

        assertEquals(listOf("cached"), changes.single().removedIds)
        assertEquals(changes, results)
        assertTrue(store.ids(alice).isEmpty())
        assertEquals(listOf("other"), store.ids(bob))
        assertTrue(MessageConsumptionLog(prefs).pendingIds(alice).isEmpty())
        assertEquals(T0, prefs.lastSyncedAtMillis)
        scheduler.advanceUntilIdle()
        assertEquals(1, transport.requestCount)
    }

    @Test
    fun emptyAnswer_afterSameUserSignsInAgain_doesNotClearCache() {
        store.seed(listOf(makeMessage("cached")), alice)
        onFetch = { view = MobileInboxScope("alice", "observed", "replacement") }
        transport.enqueueIds()
        sync()
        assertTrue(results.single().isEmpty)
        assertTrue(changes.isEmpty())
        assertEquals(listOf("cached"), store.ids(alice))
        assertEquals(0L, prefs.lastSyncedAtMillis)
    }

    @Test
    fun identityChangedBeforeDispatch_skipsFetch() {
        coordinator.sync(true) { results.add(it.getOrThrow()) }
        view = MobileInboxScope("bob", "observed", "new-fence")
        scheduler.runCurrent()

        assertEquals(0, transport.requestCount)
        assertTrue(results.single().isEmpty)
        assertEquals(0L, prefs.lastSyncedAtMillis)
    }

    @Test
    fun logoutBeforeCallback_hidesChangesFromListenerAndCaller() {
        val callbacks = mutableListOf<() -> Unit>()
        post = { callbacks.add(it) }
        transport.enqueueIds("received")
        sync()
        assertEquals(listOf("received"), store.ids(alice))
        view = MobileInboxScope(null)
        callbacks.forEach { it() }
        assertTrue(results.single().isEmpty)
        assertTrue(changes.isEmpty())
    }

    @Test
    fun closeDuringRetryDelay_completesAllCallersOnceAndKeepsCache() {
        store.seed(listOf(makeMessage("cached")), alice)
        transport.enqueue(500)
        sync()
        assertTrue(results.isEmpty())
        coordinator.sync(true) { results.add(it.getOrThrow()) }
        coordinator.close()
        scheduler.advanceUntilIdle()

        assertEquals(2, results.size)
        assertTrue(results.all { it.isEmpty })
        assertEquals(1, transport.requestCount)
        assertEquals(listOf("cached"), store.ids(alice))
        assertEquals(0L, prefs.lastSyncedAtMillis)
        assertTrue(changes.isEmpty())
    }
}
