package com.hightouch.analytics.kotlin.push.messages.internal

import android.os.SystemClock
import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.core.InternalHightouchApi
import com.hightouch.analytics.kotlin.core.reportInternalError
import com.hightouch.analytics.kotlin.push.messages.HightouchMessagesChange
import com.hightouch.analytics.kotlin.push.messages.HightouchMessagesConfig
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal typealias SyncCompletion = (Result<HightouchMessagesChange>) -> Unit

/**
 * Fetches messages and reconciles them into the store. Cooldown is per owner. A change of
 * owner (or, in Mobile mode, token or fence) queues a follow-up. Forced syncs also queue a
 * follow-up, since the in-flight response may predate whatever forced them.
 *
 * [sync] never blocks: the fetch and the store writes run on [dispatcher].
 *
 * @param ownerProvider legacy identity provider.
 * @param deviceTokenProvider legacy FCM token provider.
 * @param mobileScope when present, the only source of identity, token and fence.
 * @param confirmFence requests fresh engine evidence; false if unavailable or mismatched.
 * @param suppressedIds ids to keep out of the cache; read inside the store's write lock. Gets
 *   the response's ids when the response is complete and the sync stamps the cooldown, so it
 *   can prune consumptions the server has processed; null otherwise.
 * @param onChange told about every non-empty change.
 * @param callbackPoster runs completions; the main thread by default.
 */
internal class MessagesSyncCoordinator(
    private val analytics: Analytics,
    private val config: HightouchMessagesConfig,
    private val store: MessageStore,
    private val client: MessagesHTTPClient,
    private val preferences: MessagesPreferences,
    private val ownerProvider: (Analytics) -> MessageOwner?,
    private val deviceTokenProvider: () -> String?,
    private val suppressedIds: (owner: MessageOwner, returnedIds: Set<String>?) -> Set<String>,
    private val onChange: (HightouchMessagesChange) -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val callbackPoster: (() -> Unit) -> Unit = MessagesMainThread::post,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val mobileScope: (() -> MobileInboxScope)? = null,
    private val confirmFence: suspend (String) -> Boolean = { false },
    private val isBound: () -> Boolean = { true },
    private val elapsedMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    private data class Flight(val owner: MessageOwner, val token: String, val fence: String?) {
        override fun toString() = "Flight(redacted)"
    }

    private fun MobileInboxScope.flight(): Flight? {
        return Flight(owner ?: return null, deviceToken ?: return null, fence ?: return null)
    }

    private class FollowUp(
        val force: Boolean,
        val updatesCooldown: Boolean,
        val completions: List<SyncCompletion>,
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    @Volatile private var closed = false
    private var inFlight: Flight? = null
    private var inFlightForced = false
    private var inFlightCompletions: List<SyncCompletion> = emptyList()
    private var forceWhenReady = false
    private var observedFlight: Flight? = null
    private var firstSeenAt = 0L
    private var revalidation: Job? = null

    /** Re-resolves the owner when it starts. */
    private var queuedFollowUp: FollowUp? = null

    /**
     * [completion] always runs via [callbackPoster]. Skipped syncs report an empty success.
     * `updatesCooldown = false` leaves the cooldown unstamped, for a sync whose response may be
     * incomplete (see `HightouchMessages.identityDidChange`).
     */
    fun sync(force: Boolean, updatesCooldown: Boolean = true, completion: SyncCompletion? = null) {
        begin(force, updatesCooldown, listOfNotNull(completion))
    }

    /** Detach synchronously. Even a transport stuck in a blocking call cannot hold up callers. */
    fun close() {
        val pending = synchronized(lock) {
            if (closed) return
            closed = true
            val all = inFlightCompletions + queuedFollowUp?.completions.orEmpty()
            inFlightCompletions = emptyList()
            queuedFollowUp = null
            inFlight = null
            all
        }
        scope.cancel()
        deliverResult(unchanged(), pending)
    }

    @OptIn(InternalHightouchApi::class)
    private fun gatesOpen(): Boolean =
        analytics.dataCollectionEnabled && (mobileScope == null || analytics.enabled)

    private fun isCurrent(flight: Flight): Boolean =
        !closed && isBound() && (mobileScope == null || (gatesOpen() && mobileScope().flight() == flight))

    private fun begin(
        force: Boolean,
        updatesCooldown: Boolean,
        completions: List<SyncCompletion>,
        expected: Flight? = null,
    ) {
        if (closed || !isBound()) return deliverResult(unchanged(), completions)
        val enabled = gatesOpen()
        // Resolve legacy providers outside the lock. Mobile uses one immutable snapshot.
        val snapshot = mobileScope?.invoke()
        val flight = if (snapshot != null) {
            snapshot.flight()
        } else if (enabled) {
            val owner = ownerProvider(analytics)
            val token = deviceTokenProvider()
            if (owner?.kind == MessageOwner.Kind.USER_ID && !token.isNullOrEmpty()) Flight(owner, token, null) else null
        } else null
        synchronized(lock) {
            if (closed || !isBound() || (expected != null && expected != flight)) {
                return deliverResult(unchanged(), completions)
            }
            if (snapshot != null && observedFlight != flight) {
                revalidation?.cancel()
                revalidation = null
                observedFlight = flight
                firstSeenAt = elapsedMillis()
            }
            if (!enabled || flight == null) {
                if (mobileScope != null && force && expected == null) forceWhenReady = true
                return deliverResult(unchanged(), completions)
            }
            val forced = force || forceWhenReady
            forceWhenReady = false
            val stamp = updatesCooldown || (mobileScope != null && forced)

            val flying = inFlight
            if (flying != null) {
                val same = if (mobileScope == null) flying.owner == flight.owner else flying == flight
                if (same && !forced) {
                    inFlightCompletions = inFlightCompletions + completions
                } else {
                    val pending = queuedFollowUp
                    val forceNext = forced || pending?.force == true || (mobileScope != null && inFlightForced)
                    queuedFollowUp = FollowUp(
                        force = forceNext,
                        updatesCooldown = (mobileScope != null && forceNext) || (stamp && pending?.updatesCooldown != false),
                        completions = (pending?.completions ?: emptyList()) + completions,
                    )
                }
                return
            }

            val lastSyncedAt = if (preferences.lastSyncedOwner == flight.owner.storageKey) {
                preferences.lastSyncedAtMillis
            } else 0L
            if (!shouldSync(lastSyncedAt, nowMillis(), config.foregroundSyncCooldownMillis, forced)) {
                return deliverResult(unchanged(), completions)
            }

            inFlight = flight
            inFlightForced = forced
            inFlightCompletions = completions
            scope.launch { performFetch(flight, stamp) }
        }
    }

    private suspend fun performFetch(flight: Flight, updatesCooldown: Boolean) {
        var retriesRemaining = 1
        while (isCurrent(flight)) {
            val response = try {
                client.fetchMessages(flight.owner, flight.token)
            } catch (e: CancellationException) {
                return finish(unchanged())
            } catch (e: Exception) {
                if (!isCurrent(flight)) break
                if (retriesRemaining > 0 && isRetryable(e)) {
                    retriesRemaining--
                    delay(Random.nextLong(RETRY_DELAY_MIN_MILLIS, RETRY_DELAY_MAX_MILLIS + 1))
                    continue
                }
                analytics.reportInternalError(e)
                finish(Result.failure(e))
                return
            }
            finish(handleFetchSuccess(response, flight, updatesCooldown))
            return
        }
        finish(unchanged())
    }

    /**
     * Not retried: the retry exists for the network, and neither a malformed response nor a store
     * that cannot write will succeed on repeat.
     */
    private suspend fun handleFetchSuccess(
        response: MessagesFetchResponse,
        flight: Flight,
        updatesCooldown: Boolean,
    ): Result<HightouchMessagesChange> {
        if (!isCurrent(flight)) return unchanged()
        val owner = flight.owner
        if (response.malformedCount > 0) {
            val error = MalformedMessagesError(response.malformedCount)
            analytics.reportInternalError(error)
            // Replacing with an empty set would delete the owner's whole cache.
            if (response.messages.isEmpty()) return Result.failure(error)
        }

        val returnedIds = if (updatesCooldown && response.malformedCount == 0) {
            response.messages.mapTo(HashSet()) { it.messageId }
        } else {
            null
        }

        // The server still returns dismissed and not-yet-processed consumed messages; a lambda so
        // the logs are read inside the write lock, in order with dismissals' and consumptions' deletes.
        val outcome = try {
            val emptyMobile = flight.fence != null && response.messages.isEmpty()
            val needsProbe = emptyMobile && store.hasRows(owner)
            if (needsProbe && !confirmedEmpty(flight)) return unchanged()
            store.reconcile(
                response.messages,
                owner,
                config.maxStoredMessages,
                isStillCurrent = {
                    isCurrent(flight) && (!emptyMobile || needsProbe || !store.hasRows(owner))
                },
                suppressing = { suppressedIds(owner, returnedIds) },
            )
        } catch (e: Exception) {
            if (!isCurrent(flight)) return unchanged()
            analytics.reportInternalError(e)
            return Result.failure(e)
        }

        synchronized(lock) {
            if (!outcome.applied || !isCurrent(flight)) return unchanged()
            revalidation?.cancel()
            revalidation = null
            if (updatesCooldown) preferences.stampSync(owner, nowMillis())
        }

        val change = HightouchMessagesChange(outcome.insertedIds, outcome.updatedIds, outcome.removedIds)
        if (!isCurrent(flight)) return unchanged()
        if (!change.isEmpty) callbackPoster {
            if (isCurrent(flight)) onChange(change)
        }
        return Result.success(change)
    }

    /** Never hold a SQLite transaction or the coordinator lock across the engine probe. */
    private suspend fun confirmedEmpty(flight: Flight): Boolean {
        val snapshot = mobileScope?.invoke() ?: return false
        if (snapshot.flight() != flight || !isCurrent(flight)) return false
        synchronized(lock) {
            if (observedFlight != flight || closed) return false
            // A locally observed age is a conservative lower bound when a stored stamp is unknown.
            val age = snapshot.fenceAgeMillis?.takeIf { it >= 0L } ?: (elapsedMillis() - firstSeenAt)
            if (age < INDEX_LAG_MILLIS) {
                if (revalidation == null) {
                    revalidation = scope.launch {
                        delay(INDEX_LAG_MILLIS - age)
                        if (isCurrent(flight)) begin(true, true, emptyList(), expected = flight)
                    }
                }
                return false
            }
        }
        return try {
            confirmFence(checkNotNull(flight.fence)) && isCurrent(flight)
        } catch (_: Exception) {
            // A floor, cancellation or failed state read is not evidence of an empty inbox.
            false
        }
    }

    private fun unchanged() = Result.success(HightouchMessagesChange())

    private fun finish(result: Result<HightouchMessagesChange>) {
        val (completions, followUp) = synchronized(lock) {
            val done = inFlightCompletions
            inFlightCompletions = emptyList()
            inFlight = null
            val next = queuedFollowUp
            queuedFollowUp = null
            done to next
        }
        deliverResult(result, completions)
        followUp?.let { begin(it.force, it.updatesCooldown, it.completions) }
    }

    private fun deliverResult(result: Result<HightouchMessagesChange>, completions: List<SyncCompletion>) {
        if (completions.isEmpty()) return
        callbackPoster {
            val current = if (closed || !isBound()) unchanged() else result
            for (completion in completions) completion(current)
        }
    }

    companion object {
        private const val RETRY_DELAY_MIN_MILLIS = 50L
        private const val RETRY_DELAY_MAX_MILLIS = 250L
        private const val INDEX_LAG_MILLIS = 30_000L

        fun shouldSync(lastSyncedAtMillis: Long, nowMillis: Long, cooldownMillis: Long, force: Boolean): Boolean {
            if (force) return true
            // A stamp in the future (the clock moved backwards) must not hold syncs off.
            if (nowMillis < lastSyncedAtMillis) return true
            return (nowMillis - lastSyncedAtMillis) >= maxOf(cooldownMillis, HightouchMessagesConfig.MIN_COOLDOWN_MILLIS)
        }

        /** 5xx and transport failures retry once; a 4xx won't succeed on repeat. */
        private fun isRetryable(error: Throwable): Boolean {
            if (error is MessagesHttpStatusException) return error.statusCode >= 500
            return true
        }
    }
}
