package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushConsentVersion
import com.hightouch.analytics.kotlin.push.HightouchPushIdentifyResult as Identify
import com.hightouch.analytics.kotlin.push.HightouchPushInstallationResetReason as Reset
import com.hightouch.analytics.kotlin.push.HightouchPushJwtError as JwtError
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult as Subscription
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason as Reason
import com.hightouch.analytics.kotlin.push.internal.mobile.*
import com.hightouch.analytics.kotlin.push.internal.mobile.api.*
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.*
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationResolver.Action as Resolution
import com.hightouch.analytics.kotlin.push.internal.mobile.state.*
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

/**
 * Intent commits run on the calling thread. All other durable transitions run on the engine
 * dispatcher. The network mutex is coroutine-only: a caller can always publish a new intent
 * and interrupt the old exchange, even while waiting for the host's JWT callback.
 */
internal class MobileSyncEngine(
    host: MobileHost,
    files: DurableFiles,
    private val installations: InstallationStore,
    private val transport: MobileTransport,
    private val clock: MobileClock,
    dispatcher: CoroutineDispatcher,
    private val launchId: String,
    private val bindingEpoch: Long,
    initial: MobileState,
    private var corrupt: Boolean = false,
    private val retry: RetryPolicy = RetryPolicy(),
    @Volatile private var handoffPending: Boolean = false,
) : ConsentHost {
    @Volatile var host = host
    @Volatile var state = initial
        private set
    @Volatile var storageError = false
        private set
    @Volatile var credentialStatus = "pending"
        private set
    @Volatile var slowestWrite = 0L
        private set
    @Volatile var writesOver200Millis = 0L
        private set
    @Volatile private var credential: InstallationCredential? = null
    @Volatile private var ordinary: Job? = null
    @Volatile private var pendingToken: TokenObservation? = null
    private enum class AuthTrigger { AUTOMATIC, EXPLICIT }
    private val authTrigger = AtomicReference<AuthTrigger?>()
    private val reverify = AtomicReference<String?>()
    private val unblock = AtomicBoolean()
    private val unpark = AtomicBoolean()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val slot = Mutex()
    private val ready = CompletableDeferred<Unit>()
    private val records = MobileRecordStore(files, initial.intent.environment.key)
    private val index = MobileIndexStore(files)
    private val intents = IntentStore(files, initial.intent.environment.key)
    private val epoch = AtomicLong()
    private val jwts = JwtCache(this, clock, scope, { this.host.post(it) }, { this.host.auth }, { this.host.report(it) })
    private val subscriptions = ConsentCoordinator(this, scope, jwts, clock)
    private val waiters = ConcurrentLinkedQueue<Pair<String, CompletableDeferred<Identify>>>()
    private val failures = mutableMapOf<Pool, Int>()
    private var timer: Job? = null
    private var attempts = 0
    private var regionUnsupported = false
    private var reportedDisabled = false
    private var missingRetry = true
    @Volatile private var needsResolution = true
    private var launchProbe = initial.record.phase == Phase.CONFIRMED
    private var requestedRotation = false
    private var initialFetchDone = false
    private val launchEpoch = initial.record.retirementEpoch
    private var cleanupScheduled = false
    private val r get() = state.record
    private val enabled get() = scope.isActive && host.enabled()
    private val collection get() = state.intent.collectionOffRevision == 0L && host.collection()
    private val synchronizedState get() = state.durable && !storageError && state.intent.revision == r.appliedRevision
    val pending get() = handoffPending || state.let { it.wipe || it.logout || it.leaving || it.record.wiping }
    val waitMillis get() = r.floors[Pool.SAFETY]?.remaining(clock.now()) ?: 0L

    fun start(preInitToken: String? = null) {
        if (preInitToken != null) observe(preInitToken, false, null, initial = true)
        authTrigger.compareAndSet(null, AuthTrigger.AUTOMATIC)
        unpark.set(true)
        trigger(reconcile = true)
    }

    fun foreground() {
        authTrigger.compareAndSet(null, AuthTrigger.AUTOMATIC)
        unpark.set(true)
        trigger(reconcile = true, fetch = true)
    }

    fun wake() = trigger()
    fun safetyWake() = trigger(safetyOnly = true)

    fun close() {
        scope.cancel()
        jwts.clear()
        credential = null
        settle(Identify.Superseded)
    }

    private fun mutate(stale: Boolean = true, wipe: Boolean = false, change: (MobileState) -> MobileIntent) {
        val before = synchronized(IntentStore.lock) {
            val old = state
            val next = change(old)
            if (next === old.intent && old.durable) return
            val start = System.nanoTime()
            val durable = intents.write(next, stale, wipe)
            val elapsedNanos = System.nanoTime() - start
            slowestWrite = maxOf(slowestWrite, elapsedNanos / 1_000_000)
            if (elapsedNanos > 200_000_000L) writesOver200Millis++
            if (wipe) pendingToken = null
            state = MobileState(next, old.record, durable, pendingToken?.hash)
            old
        }
        if (before.session != state.session || wipe || before.intent.logoutRevision != state.intent.logoutRevision) {
            epoch.incrementAndGet()
            jwts.clear()
            reverify.set(null)
        }
        ordinary?.cancel()
        if (!state.durable && before.durable) host.report("Push intent could not be stored")
        deletionChanged(before)
    }

    fun identify(userId: String, jwt: String?): Deferred<Identify> {
        val result = CompletableDeferred<Identify>()
        if (state.leaving || !scope.isActive) {
            result.complete(Identify.Unavailable(Reason.DELETION_PENDING))
            return result
        }
        mutate { it.intent.identify(userId, it.record.sessionFloor) }
        val current = state
        val session = current.session ?: return result.apply { complete(Identify.Superseded) }
        val supplied = jwt != null && jwts.setJwt(userId, jwt)
        if (supplied && current.linked && current.record.snapshot?.linkVerified == false &&
            !jwts.wasLinkTried(consentSnapshot(), requireNotNull(jwt))
        ) reverify.set(session.id)
        authTrigger.set(AuthTrigger.EXPLICIT)
        unblock.set(true)
        unpark.set(true)
        when {
            !current.durable -> result.complete(Identify.Deferred("storage"))
            current.wipe || current.record.wiping -> result.complete(Identify.Deferred("wipe_pending"))
            current.linked && reverify.get() == null -> result.complete(Identify.Linked(current.record.snapshot!!.linkVerified))
            else -> {
                val waiter = session.id to result
                waiters.add(waiter)
                if (!ready.isCompleted) scope.launch {
                    if (withTimeoutOrNull(10_000) { ready.await() } == null && waiters.remove(waiter)) {
                        result.complete(Identify.Deferred("credential_storage"))
                    }
                }
            }
        }
        return result
    }

    fun setJwt(userId: String, jwt: String) {
        if (!jwts.setJwt(userId, jwt)) return
        if (state.linked && r.snapshot?.linkVerified == false && !jwts.wasLinkTried(consentSnapshot(), jwt)) {
            reverify.set(state.session?.id)
        }
        authTrigger.set(AuthTrigger.EXPLICIT)
        trigger()
    }

    fun logout() {
        val identity = epoch.get()
        if (!state.leaving) mutate {
            if (it.session == null && !it.logout && it.record.outstanding.isEmpty() &&
                it.record.snapshot?.linkState.let { link -> link == null || link == "guest" }
            ) it.intent else it.intent.logout()
        }
        if (identity == epoch.get()) epoch.incrementAndGet()
        jwts.clear()
        unblock.set(true)
        unpark.set(true)
    }

    fun wipe() {
        mutate(wipe = true) { it.intent.wipe() }
    }

    fun collection(enabled: Boolean) {
        mutate(stale = false) { it.intent.collection(enabled) }
        if (enabled) trigger(reconcile = true, fetch = true)
    }

    fun provider(token: String, explicit: Boolean = false) = observe(token, explicit, null)

    private fun observe(token: String, explicit: Boolean, fetch: Pair<Long, Long>?, initial: Boolean = false) {
        if (!MobileValidation.token(token)) return
        synchronized(IntentStore.lock) {
            val view = state
            if (!scope.isActive || view.leaving || view.wipe || view.record.wiping) return
            val observedEpoch = view.record.retirementEpoch
            // A refresh may have reached the published binding while initialize was opening messages.
            if (initial && (pendingToken != null || observedEpoch != launchEpoch)) return
            if (fetch != null && (observedEpoch != fetch.second ||
                    sequence.get() != fetch.first && pendingToken?.token != token)
            ) return
            val migration = view.intent.migration
            if (fetch != null && migration?.looksRestored == true && migration.legacyToken == token &&
                view.record.phase != Phase.CONFIRMED
            ) return
            pendingToken = TokenObservation(token, true, sequence.incrementAndGet(), launchId,
                bindingEpoch, observedEpoch, explicit)
            // A link response can arrive before the engine folds this observation into its record.
            // Close the previous inbox fence immediately, including for an in-flight inbox response.
            state = MobileState(view.intent, view.record, view.durable, pendingToken?.hash)
            host.saveToken(token)
        }
        if (explicit) unblock.set(true)
        if (!initial) trigger(provider = true)
    }

    private fun fetch() {
        if (!enabled || !collection || state.leaving || state.wipe || r.wiping) return
        val tag = sequence.get() to r.retirementEpoch
        host.fetch { observe(it, false, tag) }
    }

    private fun trigger(
        safetyOnly: Boolean = false,
        reconcile: Boolean = false,
        fetch: Boolean = false,
        provider: Boolean = false,
    ) {
        val atEpoch = r.retirementEpoch
        scope.launch {
            try {
                if (reconcile && pending && enabled) host.enqueue(false)
                if (!safetyOnly && (reconcile || provider || authTrigger.get() == AuthTrigger.EXPLICIT || unblock.get())) {
                    attempts = 0
                }
                slot.withLock {
                    runPasses(safetyOnly, fetch && atEpoch == r.retirementEpoch)
                    // Host gates can close without scheduling a new pass, even mid-await.
                    if (waiters.isNotEmpty()) when {
                        !state.durable -> settle(Identify.Deferred("storage"))
                        r.removing -> settle(Identify.Deferred("wipe_pending"))
                        !enabled || !collection -> settle(Identify.Deferred("collection_disabled"))
                        !safetyOnly && synchronizedState && authTrigger.get() == null -> settle(Identify.Deferred("retry"))
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Never forward serialization, Keystore or host exceptions: they may contain inputs.
                host.report("Push synchronization interrupted")
                settle(Identify.Deferred("retry"))
            }
        }
    }

    private fun commit(next: MobileRecord): Boolean {
        if (!scope.isActive) return false
        if (next == r && !storageError) return true
        if (!records.write(next)) {
            storageError = true
            host.report("Push record unavailable")
            settle(Identify.Deferred("credential_storage"))
            return false
        }
        storageError = false
        val before = synchronized(IntentStore.lock) {
            state.also {
                if (it.record.retirementEpoch != next.retirementEpoch) pendingToken = null
                state = MobileState(it.intent, next, it.durable, pendingToken?.hash)
            }
        }
        val previous = before.record.barrier
        val barrier = next.barrier
        // Replace once per new durable obligation, never for progress on an existing one.
        if (barrier != null && (previous?.kind != barrier.kind || previous.revision != barrier.revision) && enabled) {
            host.enqueue(true)
        }
        deletionChanged(before)
        if (state.inboxFence != null && state.inboxFence != before.inboxFence) host.fenceChanged()
        return true
    }

    private fun deletionChanged(before: MobileState) {
        val status = state.deletion
        if (before.deletion != status) host.post {
            if (scope.isActive) host.auth?.onDataDeletionStatusChanged(status)
        }
    }

    private fun settle(result: Identify) {
        while (true) {
            val (id, waiter) = waiters.poll() ?: return
            waiter.complete(if (state.session?.id == id) result else Identify.Superseded)
        }
    }

    private fun schedule(millis: Long, safetyOnly: Boolean) {
        timer?.cancel()
        timer = scope.launch {
            delay(millis.coerceAtLeast(1))
            trigger(safetyOnly = safetyOnly)
        }
    }

    private suspend fun runPasses(safetyOnly: Boolean, fetchRequested: Boolean) {
        if (!state.durable) mutate(stale = false) { it.intent }
        if (!state.durable) return
        if (handoffPending) {
            if (!records.write(r) || !index.completeHandoff()) {
                host.report("Push deletion handoff unavailable")
                settle(Identify.Deferred("storage"))
                schedule(5_000, safetyOnly)
                return
            }
            handoffPending = false
        }
        if (r.removing) {
            host.remove(r.deletion ?: "state_unreadable", state.wipe)
            return
        }
        if (needsResolution && !resolveCredential()) {
            ready.complete(Unit)
            settle(Identify.Deferred("credential_storage"))
            return
        }
        ready.complete(Unit)
        if (!safetyOnly && (fetchRequested || !initialFetchDone)) {
            initialFetchDone = true
            if (fetchRequested || launchEpoch == r.retirementEpoch) fetch()
        }
        while (scope.isActive) {
            val now = clock.now()
            var next = state.merge()
            if (unpark.getAndSet(false)) {
                if (next.barrier?.parked == true) next = next.copy(barrier = next.barrier.copy(parked = false))
            }
            if (unblock.getAndSet(false)) {
                next = next.copy(blocked = emptyMap(), conflicts = emptyMap())
            }
            val requested = reverify.get()
            if (requested != null && next.session?.id == requested && reverify.compareAndSet(requested, null)) {
                next = next.copy(linkedSession = null)
            }
            val token = pendingToken
            if (token != null && token.retirementEpoch == next.retirementEpoch && !next.wiping) {
                next = next.copy(observed = token)
            }
            if (launchProbe && next.phase == Phase.CONFIRMED) {
                launchProbe = false
                if (next.pendingSession != null || next.blocked.isNotEmpty()) next = next.copy(stateReadOwed = true)
            }
            next = next.copy(
                floors = next.floors.mapValues { it.value.rebase(now) }.filterValues { it.remaining(now) > 0 },
                configurationBlock = next.configurationBlock?.rebase(now)?.takeIf { it.remaining(now) > 0 },
            )
            if (!commit(next)) return
            if (!synchronizedState) return
            if (r.removing) {
                host.remove(r.deletion ?: "state_unreadable", state.wipe)
                return
            }
            if (!enabled) return settle(Identify.Deferred("collection_disabled"))
            if (!safetyOnly && !legacyCleanup()) return
            if (!safetyOnly && r.snapshot?.providerStatus?.let { it != "active" } == true && !requestedRotation) {
                requestedRotation = true
                fetch()
            }
            if (!safetyOnly && !regionUnsupported && r.configurationBlock == null && !readyForLink()) return
            val metadata = host.metadata()
            val action = MobileScheduler.next(r, now, enabled, collection, launchId, metadata,
                host.heartbeatMillis, safetyOnly || regionUnsupported, attempts >= RetryPolicy.MAX_ORDINARY_ATTEMPTS)
            when (action) {
                Action.FinishLogout -> if (!finishLogout()) return
                Action.FinishWipe -> if (!finishWipe("confirmed")) return
                Action.Reenroll -> if (!reenroll()) return
                is Action.Send -> if (!send(action, metadata)) return
                is Action.Probe -> if (!probe(action.attempt)) return
                is Action.Sleep -> {
                    schedule(action.millis, safetyOnly)
                    if (!safetyOnly) settleIdle()
                    return
                }
                Action.Idle -> {
                    if (!safetyOnly) settleIdle()
                    return
                }
            }
        }
    }

    private fun settleIdle() {
        val error = jwtError(r.authBlock)
        settle(when {
            state.wipe -> Identify.Deferred("wipe_pending")
            !collection -> Identify.Deferred("collection_disabled")
            state.logout -> Identify.Deferred("unlinking")
            r.phase != Phase.CONFIRMED -> Identify.RegistrationRequired
            state.linked -> Identify.Linked(r.snapshot!!.linkVerified)
            error != null -> Identify.AuthenticationFailed(error)
            r.evidence -> Identify.Deferred("evidence_pending")
            r.floors.isNotEmpty() -> Identify.Deferred("rate_limited")
            else -> Identify.Deferred("retry")
        })
    }

    private fun resolveCredential(): Boolean {
        val assessment = InstallationResolver.assess(r.credentialHealth, installations.read(), launchId, clock.now())
        val result = assessment.credential
        credentialStatus = when (result) {
            is CredentialResult.Inaccessible -> "inaccessible:${result.reason}"
            is CredentialResult.Lost -> "lost:${result.reason}"
            is CredentialResult.Found -> "found"
            CredentialResult.NotFound -> "not_found"
        }
        val source = when {
            corrupt -> ReadResult.Corrupt
            r.deviceId.isEmpty() && !r.retired -> ReadResult.Missing
            else -> ReadResult.Ok(r)
        }
        val resolution = InstallationResolver.resolve(source, result, state.wipe || state.leaving,
            Operation.REGISTER in r.attempts)
        if (resolution == Resolution.UNAVAILABLE) {
            val recorded = !corrupt && commit(state.merge().copy(credentialHealth = assessment.health))
            if (!recorded && pending && enabled) host.enqueue(false)
            return false
        }
        if (corrupt) records.preserveCorrupt()
        val base = state.merge().copy(credentialHealth = null)
        val found = (result as? CredentialResult.Found)?.credential
        val ok = when (resolution) {
            Resolution.UNAVAILABLE -> false
            Resolution.USE, Resolution.FINISH_MINT -> {
                credential = found
                commit(if (resolution == Resolution.USE) base else base.copy(phase = Phase.UNCONFIRMED))
            }
            Resolution.RECOVER -> {
                credential = requireNotNull(found)
                epoch.incrementAndGet()
                jwts.clear()
                commit(base.replaceInstallation(found.deviceId, found.generation, Phase.CONFIRMED).copy(
                    sessionFloor = base.appliedRevision, session = null,
                    barrier = Barrier(base.appliedRevision, Kind.RECOVERY, mustProbe = true),
                ))
            }
            Resolution.MINT -> mint(base)
            Resolution.REMINT -> mint(base, discardLostCredential = true)
            Resolution.CONTINUE_MINT, Resolution.DELETE_AND_CONTINUE_MINT -> mint(base, resume = true)
            Resolution.RETIRED -> installations.delete() && commit(base)
            // Never replace corrupt evidence with the default MINTING record, even briefly.
            // A crash must leave either the original evidence or a terminal session floor.
            Resolution.CONFIRM_WIPE -> retire("confirmed", null, base)
            Resolution.FAIL_WIPE -> retire("credential_lost", Reset.CREDENTIAL_LOST, base)
            Resolution.INVALIDATE -> retire(null, Reset.CREDENTIAL_LOST, base)
        }
        if (ok) {
            corrupt = false
            needsResolution = false
        }
        return ok
    }

    private fun mint(
        base: MobileRecord,
        resume: Boolean = false,
        collision: Boolean = false,
        discardLostCredential: Boolean = false,
    ): Boolean {
        needsResolution = true
        val mint = if (resume) base else base.replaceInstallation(
            UUID.randomUUID().toString(), UUID.randomUUID().toString(), Phase.MINTING,
        ).copy(observed = base.observed, deletion = null, replaces = base.deviceId.takeIf { collision })
        if (!commit(mint)) return false
        // A lost unconfirmed credential may still have a corrupt blob. Delete it only
        // after the replacement ID is durable; the Keystore writer is create-only.
        if ((collision || resume || discardLostCredential) && !installations.delete()) return false
        val value = InstallationCredential.mint(mint.deviceId, mint.generation, clock.now().wall)
        if (!installations.write(value)) return false
        if (!commit(mint.copy(phase = Phase.UNCONFIRMED))) return false
        credential = value
        credentialStatus = "found"
        needsResolution = false
        return true
    }

    private fun reenroll(): Boolean {
        val token = r.observed ?: return false
        val history = RetryPolicy.reenrollmentsAfter(r.reenrollments, clock.now(), r.phase == Phase.INVALIDATED,
            r.retiredHash != null && r.retiredHash != token.hash, token.explicit) ?: return false
        return mint(r.copy(reenrollments = history))
    }

    private fun finishLogout(): Boolean = commit(r.copy(
        barrier = null, logoutResolvedRevision = maxOf(r.logoutResolvedRevision, r.barrier!!.revision),
        outstanding = emptyMap(), authBlock = null,
        attempts = r.attempts - Operation.UNLINK - Operation.LINK - Operation.LINK_INTENT,
    ))

    private fun invalidate(reason: Reset = Reset.INVALID_CREDENTIAL): Boolean =
        retire(null, reason)

    private fun finishWipe(outcome: String): Boolean {
        val reset = if (outcome == "credential_lost" || r.barrier?.kind == Kind.RECOVERY) Reset.CREDENTIAL_LOST else null
        return retire(outcome, reset)
    }

    private fun retire(outcome: String?, reset: Reset?, old: MobileRecord = r): Boolean {
        val view = state
        val revoked = outcome != null && (view.wipe || view.leaving)
        val phase = if (revoked) Phase.REVOKED else Phase.INVALIDATED
        val floor = if (revoked) maxOf(old.sessionFloor, view.intent.wipeRevision) else old.appliedRevision
        val tombstone = old.replaceInstallation(old.deviceId, old.generation, phase).copy(
            retirementEpoch = old.retirementEpoch + 1,
            retiredHash = old.observed?.hash ?: old.ack?.hash,
            deletion = outcome.takeIf { revoked },
            barrier = null, sessionFloor = floor, session = view.intent.effectiveSession(floor),
            logoutResolvedRevision = maxOf(old.logoutResolvedRevision, view.intent.logoutRevision),
            // During removal the index owns the eventual host-wipe receipt. Preserve the
            // unresolved intent across a crash before that index entry has been written.
            wipeResolvedRevision = if (revoked && !view.leaving) view.intent.wipeRevision else old.wipeResolvedRevision,
            removing = view.leaving,
        )
        if (!commit(tombstone)) return false
        epoch.incrementAndGet()
        jwts.clear()
        credential = null
        if (reset != null && !view.leaving) host.post { if (scope.isActive) host.auth?.onInstallationReset(reset) }
        if (revoked && !legacyCleanup()) return false
        if (view.leaving) {
            host.remove(outcome ?: "credential_lost", view.wipe)
            return false
        }
        needsResolution = !installations.delete()
        return !needsResolution
    }

    private fun legacyCleanup(): Boolean {
        val migration = state.intent.migration ?: return true
        val old = r.legacyCleanup
        if (old.state == "done" || old.state == "unavailable") return true
        if (old.state == "emitted" && old.emittedLaunchId == launchId) return true
        val stopping = r.wiping || state.leaving || r.phase == Phase.REVOKED
        val confirmed = r.observed?.takeIf { it.hash == r.ack?.hash && r.ack?.tokenVersion == r.snapshot?.tokenVersion }
        if (confirmed == null && !stopping) return true
        val token = if (migration.legacyDeviceId != null) migration.legacyToken ?: confirmed?.token
            else confirmed?.token?.takeIf { migration.legacyToken != null }
        if (old.emissions >= 2) return commit(r.copy(legacyCleanup = old.copy(state = "done")))
        if (token == null || !enabled || !host.routeMatches(migration)) {
            return !stopping || commit(r.copy(legacyCleanup = old.copy(state = "unavailable")))
        }
        val emitted = LegacyCleanup("emitted", old.emissions + 1, launchId)
        if (!commit(r.copy(legacyCleanup = emitted))) return false
        if (enabled && host.routeMatches(migration)) host.cleanup(migration, token)
        if (!cleanupScheduled) {
            cleanupScheduled = true
            scope.launch {
                delay(5_000)
                slot.withLock {
                    if (r.legacyCleanup == emitted) commit(r.copy(legacyCleanup = emitted.copy(state = "done")))
                }
            }
        }
        return true
    }

    private fun jwtError(code: String?) = JwtError.entries.firstOrNull { it.code == code }

    private suspend fun readyForLink(): Boolean {
        val error = jwtError(r.authBlock) ?: return true
        if (r.barrier != null || !collection || state.session == null || r.evidence) return true
        val trigger = authTrigger.getAndSet(null) ?: return true
        val snapshot = consentSnapshot()
        if (snapshot.sessionId == null || !synchronizedState) return false
        val automatic = trigger == AuthTrigger.AUTOMATIC
        val auth = jwts.link(snapshot)
        val jwt = auth.initial(error, automatic)
        if (!synchronizedState || !enabled || !collection || !snapshot.sameSession(consentSnapshot())) return false
        auth.blockedError?.let { return rejectLink(null, it) }
        if (jwt == null && !(automatic && missingRetry && error == JwtError.MISSING)) {
            jwts.notifyLink(snapshot, error)
            return true
        }
        missingRetry = false
        return commit(r.copy(authBlock = null))
    }

    private suspend fun exchange(
        request: MobileRequest, safety: Boolean, allowCollectionOff: Boolean = safety,
    ): MobileResponse? {
        if (!enabled || !synchronizedState || !allowCollectionOff && !collection) return null
        val call = scope.async(start = CoroutineStart.LAZY) {
            if (!enabled || !synchronizedState || !allowCollectionOff && !collection) null else transport.send(request)
        }
        if (!safety) ordinary = call
        return try {
            call.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            MobileResponse(0)
        } catch (_: Exception) {
            MobileResponse(0)
        } finally {
            ordinary = null
        }
    }

    private suspend fun send(action: Action.Send, metadata: JsonObject): Boolean {
        val op = action.operation
        val safety = op == Operation.WIPE || op == Operation.UNLINK
        val secret = credential ?: return false
        val snapshot = consentSnapshot()
        if (!synchronizedState || op == Operation.LINK && snapshot.sessionId == null) return false
        val auth = if (op == Operation.LINK) jwts.link(snapshot) else null
        val trigger = if (auth != null) authTrigger.getAndSet(null) else null
        val jwt = auth?.initial(automatic = trigger != AuthTrigger.EXPLICIT, ask = trigger != null)
        if (auth != null) {
            if (!snapshot.sameSession(consentSnapshot())) return false
            auth.blockedError?.let { return rejectLink(null, it) }
            if (!auth.canSend(jwt)) return false
        }
        if (!synchronizedState || !enabled || !safety && !collection) return false
        val old = r.attempts[op]
        if (op == Operation.REGISTER && old?.replay == true && old.tokenHash != r.observed?.hash) {
            // A first registration with a different token may still have committed after the last probe.
            return commit(r.withAttempt(old.copy(uncertain = true, conflict = "changed_token")))
        }
        if (op == Operation.LINK_INTENT && r.outstanding.size >= 8 && old?.key !in r.outstanding) {
            return block(AttemptResolver.fingerprint(r, op, metadata), "intent_capacity")
        }
        val attempt = AttemptResolver.build(r, op, metadata, clock.now(), old?.conflict == "omit_metadata")
        var journal = r.withAttempt(attempt)
        if (op == Operation.LINK_INTENT) journal = journal.copy(
            outstanding = r.outstanding + (attempt.key to IntentKey(attempt.expected, attempt.sent)),
        )
        if (action.fastPath) journal = journal.copy(barrier = r.barrier!!.copy(fastPathUsed = true))
        if (!commit(journal)) return false
        if (jwt != null) jwts.markLinkTried(snapshot, jwt)
        if (op == Operation.LINK && jwt == null) missingRetry = false
        val request = AttemptResolver.request(r, attempt, secret, jwt)
        val response = exchange(request, safety) ?: return false
        if (!synchronizedState || !enabled || !safety && !collection) return false
        if (response.success) {
            failures.remove(pool(op))
            if (op == Operation.WIPE) return finishWipe("confirmed")
            if (!complete(response, attempt)) return false
            if (op == Operation.LINK) linked(snapshot, jwt, response)
            return true
        }
        if (safety) return safetyDecision(SafetyOutcomes.failure(r, response, clock.now()), response)
        val error = jwtError(response.code)
        if (error != null && auth != null && response.status != 503) {
            if (attempt.replay && attempt.rejected == null) {
                // Receipt lookup comes after JWT verification. Probe once more before reporting rejection.
                auth.rejected(jwt, error, ask = false)
                return commit(r.withAttempt(attempt.copy(rejected = error.code)))
            }
            // A callback may outlive the collection gate or the process. Do not let a
            // passive wake turn a definitive rejection into an unauthenticated send.
            if (!commit(r.withAttempt(attempt.copy(uncertain = false)).copy(authBlock = error.code))) {
                auth.rejected(jwt, error, ask = false)
                return false
            }
            return retryLink(snapshot, attempt, auth, jwt, error)
        }
        return failure(attempt, response)
    }

    private fun linked(snapshot: ConsentSnapshot, jwt: String?, response: MobileResponse) {
        if (!state.linked || !snapshot.sameSession(consentSnapshot())) return
        val warning = jwtError(response.warning)
        val verified = r.snapshot!!.linkVerified
        if (jwt != null && !verified && response.warning == null) jwts.markVerificationOff(snapshot)
        if (warning != null) jwts.notifyLink(snapshot, warning, warning = true)
        settle(Identify.Linked(verified, warning))
    }

    private suspend fun retryLink(
        snapshot: ConsentSnapshot, attempt: Attempt, auth: JwtAttempt, jwt: String?, error: JwtError,
    ): Boolean {
        val secret = credential ?: return false
        val retryJwt = auth.rejected(jwt, error)
        if (!synchronizedState || !enabled || !collection || !snapshot.sameSession(consentSnapshot())) return false
        if (retryJwt == null || !auth.canSend(retryJwt)) return rejectLink(attempt, auth.blockedError ?: error)
        val retry = attempt.copy(sent = clock.now(), uncertain = true, rejected = null)
        if (!commit(r.withAttempt(retry).copy(authBlock = null))) return false
        jwts.markLinkTried(snapshot, retryJwt)
        val retried = exchange(AttemptResolver.request(r, retry, secret, retryJwt), false) ?: return false
        if (!synchronizedState || !enabled || !collection) return false
        if (retried.success) {
            failures.remove(pool(retry.operation))
            if (!complete(retried, retry)) return false
            linked(snapshot, retryJwt, retried)
            return true
        }
        val rejection = jwtError(retried.code)
        if (rejection == null || retried.status == 503) return failure(retry, retried)
        auth.rejected(retryJwt, rejection, ask = false)
        return rejectLink(retry, rejection)
    }

    private fun rejectLink(attempt: Attempt?, error: JwtError): Boolean {
        val base = if (attempt == null) r else r.withAttempt(attempt.copy(uncertain = false, rejected = null))
        if (!commit(base.copy(authBlock = error.code))) return false
        if (!synchronizedState || !enabled || !collection) return false
        jwts.notifyLink(consentSnapshot(), error)
        settle(Identify.AuthenticationFailed(error))
        return true
    }

    private fun complete(response: MobileResponse, attempt: Attempt?): Boolean {
        val data = requireNotNull(response.data)
        var updated = AttemptResolver.applySnapshot(r, data).copy(stateReadOwed = false, unsubscribeProbeOwed = false)
        if (attempt != null) {
            updated = AttemptResolver.completeAttempt(updated, attempt, data, clock.now())
            if (attempt.conflict != null) updated = updated.copy(attempts = updated.attempts - attempt.operation)
            if (attempt.operation == Operation.LINK_INTENT && updated.pendingSession != null &&
                updated.barrier?.parked == true
            ) updated = updated.copy(barrier = null, logoutResolvedRevision = state.intent.logoutRevision)
        } else if (updated.snapshot != r.snapshot) {
            updated = updated.copy(blocked = emptyMap(), conflicts = emptyMap())
        }
        // If we die waiting for the rejection refresh, a new process must not send
        // the previously rejected operation without a fresh credential.
        if (attempt?.rejected != null && updated.attempts[Operation.LINK]?.key == attempt.key) {
            updated = updated.copy(authBlock = attempt.rejected)
        }
        return commit(updated)
    }

    private suspend fun probe(attempt: Attempt?): Boolean {
        val before = r
        val safety = before.barrier != null && before.barrier.parked.not()
        val request = AttemptResolver.probe(before, credential ?: return false, attempt?.key)
        val response = exchange(request, safety, safety || before.needsGuestUnsubscribeProbe) ?: return false
        if (!synchronizedState || !enabled) return false
        if (response.success) {
            failures.remove(Pool.STANDARD)
            if (!complete(response, attempt)) return false
            if (safety) return safetyDecision(SafetyOutcomes.afterProbe(before, r, clock.now()), response)
            val rejected = jwtError(attempt?.rejected)
            if (attempt != null && rejected != null && !state.linked &&
                r.attempts[Operation.LINK]?.key == attempt.key && state.session?.id == attempt.sessionId
            ) {
                val snapshot = consentSnapshot()
                if (!synchronizedState || !collection || snapshot.sessionId == null) return false
                return retryLink(snapshot, attempt, jwts.link(snapshot), null, rejected)
            }
            return true
        }
        if (response.code == "installation_invalid" || response.code == "device_occupied") {
            if (safety && before.wiping) return safetyDecision(SafetyOutcomes.failure(r, response, clock.now()), response)
            if (before.phase == Phase.CONFIRMED) return invalidate()
            if (attempt != null && attempt.operation == Operation.REGISTER) {
                return when (attempt.conflict) {
                    "changed_token" -> commit(r.copy(attempts = r.attempts - Operation.REGISTER))
                    "collision" -> if (r.replaces == null) mint(r, collision = true)
                        else block(attempt.fingerprint, "device_occupied", attempt.operation)
                    else -> commit(r.withAttempt(attempt.copy(uncertain = false, replay = true)))
                }
            }
        }
        if (safety && !response.ambiguous && response.status != 429 && response.status != 503) {
            return safetyDecision(SafetyOutcomes.failure(r, response, clock.now()), response)
        }
        var next = r
        if (!safety) {
            attempts++
            configurationFailure(r, response.code)?.let { return it }
            // A failed conflict probe consumes a cycle too. Preserve the retry floor
            // even on the last cycle, since it applies across inputs.
            if (attempt != null && attempt.conflict in setOf("stale_link", "stale_token", "idempotency_conflict")) {
                next = countConflict(attempt, requireNotNull(attempt.conflict))
            }
        }
        return backoff(next, Pool.STANDARD, response)
    }

    private fun safetyDecision(decision: SafetyDecision, response: MobileResponse): Boolean = when (decision) {
        SafetyDecision.Invalidate -> invalidate()
        is SafetyDecision.Finish -> finishWipe(decision.outcome)
        is SafetyDecision.Continue -> if (decision.backoff) {
            backoff(decision.record, Pool.SAFETY, response, decision.mobileNotEnabled)
        } else commit(decision.record)
    }

    private fun MobileRecord.withAttempt(attempt: Attempt) =
        copy(attempts = attempts + (attempt.operation to attempt))

    private fun pool(operation: Operation) = when (operation) {
        Operation.REGISTER -> Pool.REGISTRATION
        Operation.LINK_INTENT, Operation.WIPE, Operation.UNLINK -> Pool.SAFETY
        else -> Pool.STANDARD
    }

    private fun backoff(base: MobileRecord, pool: Pool, response: MobileResponse, disabled: Boolean = false): Boolean {
        val count = failures[pool] ?: 0
        failures[pool] = count + 1
        val now = clock.now()
        val millis = maxOf(base.floors[pool]?.remaining(now) ?: 0L,
            retry.delayMillis(count, pool, response.retryAfterSeconds, disabled))
        return commit(base.copy(floors = base.floors + (pool to Wait(now, millis))))
    }

    private fun blocked(fingerprint: String, code: String, op: Operation?): MobileRecord {
        host.report("Push operation blocked: $code")
        return r.copy(
            attempts = if (op == null) r.attempts else r.attempts - op,
            blocked = (r.blocked + (fingerprint to code)).toList().takeLast(32).toMap(),
        )
    }

    private fun block(fingerprint: String, code: String, op: Operation? = null) =
        commit(blocked(fingerprint, code, op))

    private fun countConflict(attempt: Attempt, code: String): MobileRecord {
        val count = (r.conflicts[attempt.fingerprint] ?: 0) + 1
        if (count >= if (code == "idempotency_conflict") 2 else RetryPolicy.MAX_CONFLICT_CYCLES) {
            return blocked(attempt.fingerprint, code, attempt.operation)
        }
        return r.copy(conflicts = (r.conflicts + (attempt.fingerprint to count)).toList().takeLast(32).toMap())
    }

    private fun configurationFailure(base: MobileRecord, code: String?): Boolean? = when (code) {
        "mobile_not_enabled" -> {
            if (!reportedDisabled) host.report("Push mobile API not enabled")
            reportedDisabled = true
            commit(base.copy(configurationBlock = Wait(clock.now(), 60_000)))
        }
        "unsupported_region" -> {
            if (!regionUnsupported) host.report("Push mobile region unsupported")
            regionUnsupported = true
            commit(base)
        }
        else -> null
    }

    private fun failure(attempt: Attempt, response: MobileResponse): Boolean {
        attempts++
        val op = attempt.operation
        val code = response.code
        val definitive = r.withAttempt(attempt.copy(uncertain = false))
        if (response.ambiguous || response.status == 429 || response.status == 503) {
            settle(Identify.Deferred(if (response.status == 429) "rate_limited" else "retry"))
            return backoff(if (response.ambiguous) r else definitive, pool(op), response)
        }
        configurationFailure(definitive, code)?.let { return it }
        return when {
            code == "installation_invalid" || code == "device_occupied" ->
                if (op == Operation.REGISTER) commit(r.withAttempt(attempt.copy(conflict = "collision")))
                else invalidate()
            response.status == 400 && (op == Operation.REGISTER || op == Operation.TOKEN) && !attempt.omittedMetadata ->
                commit(r.withAttempt(attempt.copy(uncertain = false, conflict = "omit_metadata")))
            code in setOf("stale_link", "stale_token", "idempotency_conflict", "token_occupied") -> {
                val next = countConflict(attempt, requireNotNull(code))
                if (op !in next.attempts) return commit(next)
                if (code == "token_occupied") {
                    if (next.conflicts[attempt.fingerprint] == 1) fetch()
                    backoff(next.copy(attempts = r.attempts - op), pool(op), response)
                } else commit(next.withAttempt(attempt.copy(conflict = code)))
            }
            else -> block(attempt.fingerprint, code ?: "invalid_request", op)
        }
    }

    override fun consentSnapshot(): ConsentSnapshot {
        val view = state
        val record = view.record
        val now = clock.now()
        return ConsentSnapshot(
            environment = view.intent.environment, engineGeneration = bindingEpoch, identityEpoch = epoch.get(),
            sessionId = view.session?.id, userId = view.session?.userId, installationGeneration = record.generation,
            credential = credential, guestLinkVersion = record.snapshot?.linkVersion?.takeIf {
                record.phase == Phase.CONFIRMED && record.snapshot.linkState == "guest" &&
                    record.outstanding.isEmpty() && record.pendingSession == null
            },
            enabled = enabled, collectionEnabled = collection,
            unavailable = when {
                view.leaving -> Reason.DELETION_PENDING
                !view.durable || storageError || corrupt || handoffPending -> Reason.CREDENTIAL_STORAGE
                else -> null
            },
            credentialReady = ready.isCompleted, credentialInaccessible = needsResolution,
            wipePending = view.wipe || record.wiping, logoutPending = view.logout,
            retired = record.retired, evidencePending = record.evidence || record.stateReadOwed,
            standardLimited = (record.floors[Pool.STANDARD]?.remaining(now) ?: 0L) > 0,
            safetyLimited = (record.floors[Pool.SAFETY]?.remaining(now) ?: 0L) > 0,
            linkPending = record.snapshot?.linkState == "link_pending",
        )
    }

    override suspend fun awaitConsentReady(guest: Boolean) {
        if (guest) ready.await()
    }

    override suspend fun sendConsent(
        request: MobileRequest, safety: Boolean, beforeSend: () -> Boolean,
    ): MobileResponse? = slot.withLock {
        // The coordinator owns this coroutine after handoff. Do not queue another async
        // child between binding the version and dispatch, or apply the lifecycle collection
        // gate to unsubscribe/prepare. Profile requests need no installation credential.
        if (!state.durable || corrupt || handoffPending) return@withLock null
        if (!synchronizedState && !commit(state.merge())) return@withLock null
        if (!enabled || !beforeSend()) return@withLock null
        val response = try {
            transport.send(request)
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            MobileResponse(0)
        } catch (_: Exception) {
            MobileResponse(0)
        }
        if (response.code == "installation_invalid" && request.credential != null) invalidate()
        if (response.code == "stale_link" && request.credential != null) {
            // The guest read also supplies the version needed to unsubscribe with collection off.
            val unsubscribe = safety || request.operation == Operation.GUEST_READ || r.unsubscribeProbeOwed
            if (commit(r.copy(stateReadOwed = true, unsubscribeProbeOwed = unsubscribe))) wake()
        }
        if (response.status == 429 || response.status == 503) {
            backoff(r, if (safety) Pool.SAFETY else Pool.STANDARD, response)
        }
        response
    }

    suspend fun consent(
        pkid: String?, topicId: String, prepare: Boolean, status: HightouchPushSubscriptionStatus?,
        version: HightouchPushConsentVersion?, jwt: String?,
    ): Subscription = when {
        pkid == null && status == null -> subscriptions.getGuestSubscription(topicId)
        pkid == null -> subscriptions.updateGuestSubscription(topicId, requireNotNull(status), version)
        prepare -> subscriptions.prepareSubscriptionUpdate(pkid, topicId, jwt)
        status == null -> subscriptions.getSubscription(pkid, topicId, jwt)
        else -> subscriptions.updateSubscription(pkid, topicId, status, version, jwt)
    }

    suspend fun confirmFence(fence: String): Boolean = scope.async {
        slot.withLock {
            if (handoffPending || regionUnsupported || (r.configurationBlock?.remaining(clock.now()) ?: 0L) > 0 ||
                state.inboxFence != fence || !collection || !enabled ||
                consentSnapshot().standardLimited
            ) false
            else probe(null) && state.inboxFence == fence
        }
    }.await()

    private companion object {
        val sequence = AtomicLong()
    }
}
