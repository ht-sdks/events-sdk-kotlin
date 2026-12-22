package com.hightouch.analytics.kotlin.push.messages.internal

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
 * @param ownerProvider resolves who the sync is for. Called once per [sync] and again when a
 *   queued follow-up starts.
 * @param deviceTokenProvider the registered FCM token, or null.
 * @param mobileScope when present, the only source of identity, token and fence.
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
    private val isBound: () -> Boolean = { true },
) {
    private data class Flight(val owner: MessageOwner, val token: String, val fence: String?) {
        override fun toString() = "Flight(redacted)"
    }

    private data class FollowUp(
        val force: Boolean,
        val updatesCooldown: Boolean,
        val completions: List<SyncCompletion>,
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    @Volatile private var closed = false
    private var inFlight: Flight? = null
    private var inFlightCompletions: List<SyncCompletion> = emptyList()
    private var forceWhenReady = false

    /** Remains reserved across completion delivery and re-resolving the owner. */
    private var queuedFollowUp: FollowUp? = null

    /**
     * [completion] always runs via [callbackPoster]. Skipped syncs report an empty success.
     * `updatesCooldown = false` leaves the cooldown unstamped, for a sync whose response may be
     * incomplete (see `HightouchMessages.identityDidChange`).
     */
    fun sync(force: Boolean, updatesCooldown: Boolean = true, completion: SyncCompletion? = null) {
        begin(FollowUp(force, updatesCooldown, listOfNotNull(completion)))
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
    private fun currentFlight(): Flight? {
        if (closed || !isBound() || !analytics.dataCollectionEnabled) return null
        if (mobileScope != null) {
            if (!analytics.enabled) return null
            val view = mobileScope()
            return Flight(view.owner ?: return null, view.token ?: return null, view.fence ?: return null)
        }
        val owner = ownerProvider(analytics)
        val deviceToken = deviceTokenProvider()
        if (owner?.kind != MessageOwner.Kind.USER_ID || deviceToken.isNullOrEmpty()) return null
        return Flight(owner, deviceToken, null)
    }

    private fun isCurrent(flight: Flight): Boolean =
        if (mobileScope == null) !closed && isBound() else currentFlight() == flight

    /** A null request drains the reserved follow-up. Only finish() does this. */
    private fun begin(incoming: FollowUp?) {
        while (true) {
            val request = incoming ?: synchronized(lock) { queuedFollowUp } ?: return
            // Providers can acquire HightouchPush's lock; never call them under ours.
            val flight = currentFlight()
            val (force, updatesCooldown, completions) = request
            val stamp = synchronized(lock) {
                if (incoming == null) {
                    // A caller merged while providers ran. Resolve again for the latest owner.
                    if (queuedFollowUp !== request) continue
                    queuedFollowUp = null
                }
                if (closed || flight == null) {
                    if (mobileScope != null && force) forceWhenReady = true
                    return@synchronized null
                }

                val flying = inFlight
                // A different Mobile identity cannot use the previous flight's result or cooldown.
                val forced = force || forceWhenReady || (mobileScope != null && flying != null && flying != flight)
                forceWhenReady = false
                val pending = queuedFollowUp
                if (flying != null || pending != null) {
                    if (flying?.owner == flight.owner && !forced) {
                        inFlightCompletions = inFlightCompletions + completions
                    } else {
                        queuedFollowUp = FollowUp(
                            force = forced || pending?.force == true,
                            updatesCooldown = updatesCooldown || pending?.updatesCooldown == true,
                            completions = pending?.completions.orEmpty() + completions,
                        )
                    }
                    return
                }

                val owner = flight.owner
                val lastSyncedAt =
                    if (preferences.lastSyncedOwner == owner.storageKey) preferences.lastSyncedAtMillis else 0L
                if (!shouldSync(lastSyncedAt, nowMillis(), config.foregroundSyncCooldownMillis, forced)) {
                    return@synchronized null
                }
                inFlight = flight
                inFlightCompletions = completions
                updatesCooldown || (mobileScope != null && forced)
            }
            if (flight == null || stamp == null) deliverResult(unchanged(), completions)
            else scope.launch { performFetch(flight, stamp) }
            return
        }
    }

    private suspend fun performFetch(flight: Flight, updatesCooldown: Boolean) {
        var retriesRemaining = 1
        while (isCurrent(flight)) {
            val response = try {
                client.fetchMessages(flight.owner, flight.token)
            } catch (e: CancellationException) {
                finish(unchanged())
                throw e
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
    private fun handleFetchSuccess(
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
            store.reconcile(
                response.messages,
                owner,
                config.maxStoredMessages,
                isStillCurrent = { isCurrent(flight) },
                suppressing = { suppressedIds(owner, returnedIds) },
            )
        } catch (e: Exception) {
            if (!isCurrent(flight)) return unchanged()
            analytics.reportInternalError(e)
            return Result.failure(e)
        }

        if (!outcome.applied || !isCurrent(flight)) return unchanged()
        if (updatesCooldown) preferences.stampSync(owner, nowMillis())

        val change = HightouchMessagesChange(outcome.insertedIds, outcome.updatedIds, outcome.removedIds)
        return Result.success(change)
    }

    private fun unchanged() = Result.success(HightouchMessagesChange())

    private fun finish(result: Result<HightouchMessagesChange>) {
        val (flight, completions, hasFollowUp) = synchronized(lock) {
            val done = Triple(inFlight, inFlightCompletions, queuedFollowUp != null)
            inFlightCompletions = emptyList()
            inFlight = null
            done
        }
        try {
            deliverResult(result, completions, flight)
        } finally {
            if (hasFollowUp) begin(incoming = null)
        }
    }

    private fun deliverResult(
        result: Result<HightouchMessagesChange>,
        completions: List<SyncCompletion>,
        flight: Flight? = null,
    ) {
        if (flight == null && completions.isEmpty()) return
        callbackPoster {
            val current = if (flight != null && !isCurrent(flight)) unchanged() else result
            current.onSuccess { if (!it.isEmpty) onChange(it) }
            for (completion in completions) completion(current)
        }
    }

    companion object {
        private const val RETRY_DELAY_MIN_MILLIS = 50L
        private const val RETRY_DELAY_MAX_MILLIS = 250L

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
