@file:OptIn(InternalHightouchApi::class, ExperimentalCoroutinesApi::class)

package com.hightouch.analytics.kotlin.push.messages.internal

import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.core.InternalHightouchApi
import com.hightouch.analytics.kotlin.push.messages.FakeTransport
import com.hightouch.analytics.kotlin.push.messages.HightouchMessagesChange
import com.hightouch.analytics.kotlin.push.messages.HightouchMessagesConfig
import com.hightouch.analytics.kotlin.push.messages.messagesAnalytics
import io.mockk.every
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    private val probes = mutableListOf<String>()
    private var probe: suspend () -> Boolean = { true }
    private var onFetch: () -> Unit = {}
    private var view = MobileInboxScope("alice", "observed", "fence", 30_000)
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
            ownerProvider = { error("Mobile cannot consult the legacy owner") },
            deviceTokenProvider = { error("Mobile cannot consult push preferences") },
            suppressedIds = { owner, ids ->
                if (ids != null) MessageConsumptionLog(prefs).prune(owner, ids)
                emptySet()
            },
            onChange = { changes.add(it) },
            dispatcher = StandardTestDispatcher(scheduler),
            callbackPoster = { it() },
            nowMillis = { T0 + scheduler.currentTime },
            elapsedMillis = { scheduler.currentTime },
            mobileScope = { view },
            confirmFence = {
                probes.add(it)
                probe()
            },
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
                coordinator.sync(false) { results.add(it.getOrThrow()) } // Queued; inherits force.
            }
            transport.enqueueIds("stale")
            transport.enqueueIds("fresh")
            sync()
            assertEquals(next.deviceToken, transport.requests.last().headers["x-hightouch-device-token"])
            assertEquals(next.userId, transport.requests.last().headers["x-hightouch-user-id"])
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
    fun emptyAnswer_youngFence_discarded_revalidated() {
        view = MobileInboxScope("alice", "observed", "young", 20_000)
        store.seed(listOf(makeMessage("cached")), alice)
        sync()
        sync()
        assertTrue(results.all { it.isEmpty })
        scheduler.advanceTimeBy(10_000)
        assertEquals(2, transport.requestCount)
        assertEquals(listOf("cached"), store.ids(alice))
        assertEquals(0L, prefs.lastSyncedAtMillis)
        assertTrue(probes.isEmpty())

        view = MobileInboxScope("alice", "observed", "young", 30_000)
        scheduler.advanceUntilIdle()
        assertEquals(3, transport.requestCount)
        assertEquals(listOf("young"), probes)
        assertEquals(listOf("cached"), changes.single().removedIds)
        assertEquals(0, store.totalCount())
        assertEquals(T0 + 10_000, prefs.lastSyncedAtMillis)
    }

    @Test
    fun youngFence_timerNeverFetchesForReplacementSession() {
        view = MobileInboxScope("alice", "observed", "young")
        store.seed(listOf(makeMessage("cached")), alice)
        sync()
        view = MobileInboxScope("alice", "observed", "replacement")
        scheduler.advanceUntilIdle()
        assertEquals(1, transport.requestCount)
        assertTrue(probes.isEmpty())
        assertEquals(listOf("cached"), store.ids(alice))
    }

    @Test
    fun youngFence_completedTimerCanBeScheduledAgainAfterGateReopens() {
        view = MobileInboxScope("alice", "observed", "young", 20_000)
        store.seed(listOf(makeMessage("cached")), alice)
        sync()
        every { analytics.enabled } returns false
        scheduler.advanceUntilIdle()
        assertEquals(1, transport.requestCount)

        every { analytics.enabled } returns true
        sync()
        view = MobileInboxScope("alice", "observed", "young", 30_000)
        scheduler.advanceUntilIdle()
        assertEquals(3, transport.requestCount)
        assertEquals(listOf("young"), probes)
        assertEquals(listOf("cached"), changes.single().removedIds)
    }

    @Test
    fun cancelledProbe_cancelsFetchWithoutDroppingFollowUp() {
        store.seed(listOf(makeMessage("cached")), alice)
        lateinit var fetch: Job
        probe = {
            fetch = currentCoroutineContext().job
            throw CancellationException("probe cancelled")
        }
        transport.enqueueIds()
        transport.enqueueIds("cached", "fresh")
        coordinator.sync(true) { results.add(it.getOrThrow()) }
        coordinator.sync(true) { results.add(it.getOrThrow()) }
        scheduler.runCurrent()

        assertTrue(fetch.isCancelled)
        assertEquals(2, transport.requestCount)
        assertEquals(2, results.size)
        assertTrue(results.first().isEmpty)
        assertEquals(listOf("fresh"), results.last().insertedIds)
        assertTrue(changes.single().removedIds.isEmpty())
    }

    @Test
    fun closeDuringProbe_completesAllCallersOnceAndKeepsCache() {
        store.seed(listOf(makeMessage("cached")), alice)
        probe = { awaitCancellation() }
        sync()
        assertEquals(listOf("fence"), probes)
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

    @Test
    fun emptyAnswer_probeMismatch_discarded() {
        store.seed(listOf(makeMessage("cached")), alice)
        probe = { false }
        sync()
        probe = { error("probe unavailable") }
        sync()
        probe = {
            view = MobileInboxScope("alice", "observed", "new-session")
            true
        }
        sync()
        assertEquals(listOf("fence", "fence", "fence"), probes)
        assertEquals(listOf("cached"), store.ids(alice))
        assertEquals(0L, prefs.lastSyncedAtMillis)
        assertTrue(results.all { it.isEmpty })
        assertTrue(changes.isEmpty())
    }

    @Test
    fun emptyAnswer_emptyOwnerCacheDoesNotRequireProbe() {
        store.seed(listOf(makeMessage("other")), bob)
        view = MobileInboxScope("alice", "observed", "young")
        sync()
        scheduler.advanceUntilIdle()
        assertEquals(1, transport.requestCount)
        assertTrue(probes.isEmpty())
        assertEquals(T0, prefs.lastSyncedAtMillis)
        assertEquals(listOf("other"), store.ids(bob))
    }
}
