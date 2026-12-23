package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.*
import com.hightouch.analytics.kotlin.push.HightouchPushIdentifyResult as Identify
import com.hightouch.analytics.kotlin.push.HightouchPushInstallationResetReason as Reset
import com.hightouch.analytics.kotlin.push.HightouchPushJwtError as JwtError
import com.hightouch.analytics.kotlin.push.internal.mobile.*
import com.hightouch.analytics.kotlin.push.internal.mobile.api.*
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation.*
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.*
import com.hightouch.analytics.kotlin.push.internal.mobile.state.DurableFiles
import com.hightouch.analytics.kotlin.push.messages.internal.MobileInboxScope
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

/**
 * Host calls synchronously publish one desired state under this monitor. Never wait for
 * Keystore, a handler or the network there. One coroutine drains conflated wakes; the
 * suspendable send slot also serializes explicit consent with installation changes.
 */
internal class MobileSyncEngine(
    private val host: MobileHost,
    private val files: DurableFiles,
    private val installations: InstallationStore,
    private val transport: MobileTransport,
    private val clock: () -> Long,
    dispatcher: CoroutineDispatcher,
    initial: State,
) : ConsentHost {
    @Volatile var state = initial
        private set
    @Volatile var token: String? = null
        private set
    @Volatile private var credential: InstallationCredential? = null
    @Volatile private var durable = true
    @Volatile private var resolved = false
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val wakes = Channel<Unit>(Channel.CONFLATED)
    private val slot = Mutex()
    private val ready = CompletableDeferred<Unit>()
    private val jwts = JwtCache(this, clock, scope, host.post, { host.auth }, host.report)
    // Session-local only. In Off mode the server may accept every JWT without verifying it.
    private val triedLinkJwtHashes = mutableSetOf<String>()
    val subscriptions = ConsentCoordinator(this, scope, jwts)
    private val waiters = mutableListOf<CompletableDeferred<Identify>>()
    private val failures = mutableMapOf<Pool, Int>()
    private var timer: Job? = null
    @Volatile private var ordinary: Job? = null
    private var fetchTag = Any()
    @Volatile private var lastProbe: Long? = null
    private var started = false
    @Volatile private var rejected = 0
    private val enabled get() = scope.isActive && host.enabled()
    private val collect get() = host.collection() && !state.collectionOff
    val pending get() = state.let { it.wipe || it.requiresLogout(host.collection()) }
    val waitMillis get() = state.wait(Pool.SAFETY, clock())
    val credentialStatus get() = if (!resolved) "unavailable" else if (credential == null) "not_found" else "found"
    private val inboxFence get() = state.run {
        mine?.takeIf { linked && server?.providerStatus == ProviderStatus.ACTIVE && !wipe && durable &&
            token?.let(MobileHash::sha256) == ack?.tokenHash && ack != null && MobileValidation.headerExact(user!!) }
    }

    @Synchronized
    fun inboxScope() = MobileInboxScope(state.user, token, inboxFence)

    @Synchronized
    private fun update(change: (State) -> State): Boolean {
        if (!scope.isActive) return false
        val before = state
        val next = change(before)
        if (durable && before == next) return true
        val previousFence = inboxFence
        durable = next.write(files)
        state = next
        if (!durable) {
            // A stale identity is worse than losing the cached snapshot: recovery defaults to guest.
            if (before.userSeq != next.userSeq || next.wipe) files.delete("${next.env.key}/state.json")
            host.report("Push state unavailable")
        }
        if (before.deletionStatus != next.deletionStatus) host.post {
            if (scope.isActive) host.auth?.onDataDeletionStatusChanged(next.deletionStatus)
        }
        if (previousFence != inboxFence) host.fenceChanged()
        return durable
    }

    @Synchronized
    private fun listen() {
        if (started) return
        started = true
        scope.launch {
            for (wake in wakes) {
                try {
                    slot.withLock { reconcile() }
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                } catch (_: Exception) {
                    host.report("Push synchronization interrupted")
                } finally {
                    ready.complete(Unit)
                    // Do not answer a new session's waiter from the pass it superseded.
                    synchronized(this@MobileSyncEngine) {
                        if (wakes.tryReceive().isSuccess) wake() else settle()
                    }
                }
            }
        }
    }

    @Synchronized
    fun start(preInitToken: String? = null) {
        listen()
        if (token == null && preInitToken != null) provider(preInitToken, false)
        foreground()
    }

    fun wake() { wakes.trySend(Unit) }
    fun safetyWake() {
        if (pending) {
            listen()
            wake()
        }
    }

    @Synchronized
    fun foreground() {
        if (!enabled) return wake()
        rejected = 0
        if (pending) scope.launch { host.enqueue(false) }
        // A late hold can arrive even after a version-preserving guest logout. Foregrounds
        // periodically compare with the server, rather than retaining a set of old intent IDs.
        val last = lastProbe
        if (!pending && state.server != null && collect && (last == null || clock() - last >= 900_000)) {
            scope.launch { update { it.copy(probe = true) }; wake() }
        }
        if (collect && !state.wipe) {
            val tag = fetchTag
            scope.launch {
                host.fetch { value ->
                    synchronized(this@MobileSyncEngine) { if (tag === fetchTag) provider(value, false) }
                }
            }
        }
        wake()
    }

    @Synchronized
    fun provider(value: String, explicit: Boolean) {
        if (!scope.isActive || state.wipe || !MobileValidation.token(value)) return
        if (explicit || value != token) rejected = 0
        fetchTag = Any()
        val previousFence = inboxFence
        token = value
        host.saveToken(value)
        if (previousFence == null && inboxFence != null) host.fenceChanged()
        wake()
    }

    @Synchronized
    private fun identity(id: String?, wipe: Boolean = false, disableCollection: Boolean = false) {
        if (state.user == id && !wipe) return
        ordinary?.cancel()
        clearAuth()
        settle(Identify.Superseded)
        rejected = 0
        if (wipe) {
            token = null
            fetchTag = Any()
        }
        update {
            if (wipe) it.copy(user = null, userSeq = it.userSeq + 1, mine = null, authBlock = null,
                wipe = true, collectionOff = it.collectionOff || disableCollection) else it.want(id)
        }
        if (pending && enabled) scope.launch { host.enqueue(true) }
    }

    fun logout() = identity(null)
    fun wipe(disableCollection: Boolean = true) = identity(null, wipe = true, disableCollection = disableCollection)
    fun collection(enabled: Boolean) {
        update { it.copy(collectionOff = !enabled) }
        if (!enabled && pending && this.enabled) scope.launch { host.enqueue(true) }
        if (enabled) foreground() else wake()
    }

    @Synchronized
    fun identify(userId: String, jwt: String?): Deferred<Identify> {
        if (state.wipe) return CompletableDeferred(Identify.Deferred("wipe_pending"))
        identity(userId)
        resumeLink(jwt?.takeIf { jwts.setJwt(userId, it) })
        if (state.linked) return CompletableDeferred(Identify.ReusedLink)
        return CompletableDeferred<Identify>().also { waiters.add(it); wake() }
    }

    @Synchronized
    fun setJwt(userId: String, jwt: String) {
        if (jwts.setJwt(userId, jwt)) {
            resumeLink(jwt)
            wake()
        }
    }

    private fun resumeLink(jwt: String?) {
        rejected = 0
        update {
            val upgrade = it.linked && it.server?.linkVerified == false &&
                jwt != null && MobileHash.sha256(jwt) !in triedLinkJwtHashes
            it.copy(mine = if (upgrade) null else it.mine, authBlock = null)
        }
    }

    private fun clearAuth() {
        jwts.clear()
        triedLinkJwtHashes.clear()
    }

    @Synchronized
    private fun settle(result: Identify? = null) {
        if (waiters.isEmpty()) return
        val answer = result ?: with(state) {
            when {
                !durable || !resolved -> Identify.Deferred("credential_storage")
                !enabled || !collect -> Identify.Deferred("collection_disabled")
                linked -> Identify.Linked(server!!.linkVerified)
                authBlock != null -> Identify.AuthenticationFailed(authBlock)
                server == null && inFlight == null -> Identify.RegistrationRequired
                else -> Identify.Deferred("retry")
            }
        }
        waiters.toList().also { waiters.clear() }.forEach { it.complete(answer) }
    }

    @Synchronized
    fun close() {
        scope.cancel()
        ready.complete(Unit)
        clearAuth()
        settle(Identify.Superseded)
    }

    private fun resolve(): Boolean {
        if (resolved) return true
        when (val result = installations.read()) {
            CredentialResult.Inaccessible -> return false
            CredentialResult.Lost -> return retire("credential_lost", Reset.CREDENTIAL_LOST)
            CredentialResult.NotFound -> if (state.deviceId != null) return retire("credential_lost", Reset.CREDENTIAL_LOST)
            is CredentialResult.Found -> {
                val found = result.credential
                if (state.deviceId == null && state.deletion != null) {
                    if (!installations.delete()) return false
                } else {
                    credential = found
                    if (state.deviceId != found.deviceId) {
                        // Missing or corrupt state can never be evidence of a signed-in session.
                        // Keep a new host identify made during this lookup, not an old link.
                        update { it.copy(deviceId = found.deviceId, probe = true, server = null, mine = null,
                            inFlight = null, ack = null, authBlock = null) }
                    }
                }
            }
        }
        resolved = true
        return durable
    }

    private fun retire(outcome: String, reset: Reset? = null): Boolean {
        synchronized(this) {
            if (!scope.isActive) return false
            token = null
            fetchTag = Any()
            clearAuth()
            credential = null
            resolved = false
            if (!update { State(it.env, userSeq = it.userSeq + 1, collectionOff = it.collectionOff,
                    deletion = if (it.wipe) outcome else null) }) return false
        }
        resolved = installations.delete()
        if (reset != null) host.post { if (scope.isActive) host.auth?.onInstallationReset(reset) }
        return false
    }

    private suspend fun reconcile() {
        timer?.cancel()
        // Retry-After is capped at a day. A later deadline means the wall clock moved back.
        val latest = clock() + DAY
        val retryAuth = !ready.isCompleted && host.auth != null
        val prepared = update {
            it.copy(
                retryAt = it.retryAt.filterValues { deadline -> deadline <= latest },
                authBlock = if (retryAuth) null else it.authBlock,
            )
        }
        if (!prepared || !resolve()) return
        ready.complete(Unit)
        val currentMetadata = host.metadata()
        val metadataHash = MobileHash.sha256(currentMetadata.toString())
        while (enabled && durable) {
            val s = state
            val value = token
            val now = clock()
            if (s.wipe && s.deviceId == null) { retire("confirmed"); return }
            val metadata = currentMetadata.takeUnless { metadataHash == s.rejectedMetadata }
            val address = value?.let { Address.fromProvider(it, metadata) }
            val op = s.next(address, now, host.heartbeatMillis, host.collection())
            if (op == null || !pending && rejected >= 8 && op != STATE) {
                val wait = s.retryAt.keys.map { s.wait(it, now) }.filter { it > 0 }.minOrNull()
                if (wait != null) timer = scope.launch { delay(wait); wake() }
                return
            }
            if (op == REGISTER && credential == null) {
                val fresh = InstallationCredential.mint(now)
                if (!installations.write(fresh)) { resolved = false; return }
                credential = fresh
            }
            if (!send(s, op, value, metadata)) return
        }
    }

    private suspend fun send(s: State, op: Operation, value: String?, metadata: JsonObject?,
                             replay: InFlight? = null): Boolean {
        val secret = credential ?: return false
        val id = secret.deviceId
        val version = s.server?.linkVersion ?: 0
        val snapshot = consentSnapshot()
        if (snapshot.identityEpoch != s.userSeq) return false
        val auth = if (op == LINK) jwts.link(snapshot) else null
        var jwt = auth?.initial()
        val address = if (op == REGISTER || op == TOKEN) Address.fromProvider(requireNotNull(value), metadata) else null
        val write = if (op == STATE) null else replay ?: s.inFlight?.takeIf { it.op == WIPE }
            ?: InFlight(op, UUID.randomUUID().toString(), clock(), s.user?.let { s.userSeq }, address)
        val payload = when (op) {
            REGISTER -> MobilePayload.register(id, value!!, metadata, startLinkIntent = write!!.userSeq != null)
            TOKEN -> MobilePayload.token(id, value!!, s.server!!.tokenVersion, metadata)
            LINK_INTENT -> MobilePayload.linkIntent(id, version)
            LINK -> MobilePayload.link(id, version, s.server!!.intentRequestId!!, s.user!!)
            STATE -> MobilePayload.state(id, s.inFlight?.key)
            UNLINK -> MobilePayload.unlink(version, s.server?.intentRequestId)
            WIPE -> MobilePayload.wipe(version)
            else -> error("Consent requests use the subscriptions coordinator")
        }
        if (state !== s || value != token || !enabled) return false
        if (write != null && !update { if (it === s) it.copy(deviceId = id, inFlight = write) else it }) return false
        repeat(2) { attempt ->
            val request = MobileRequest(s.env, payload, secret, jwt, write?.key)
            val response = exchange(request, s) ?: return false
            if (response.success) {
                failures.remove(op.pool)
                if (op == LINK) failures.remove(Pool.VERIFICATION)
                if (op != STATE) rejected = 0
                lastProbe = clock()
                val device = when (val result = response.data) {
                    MobileSuccess.Revoked -> return retire("confirmed")
                    is MobileSuccess.Device -> result
                    else -> error("Unexpected result for device request")
                }
                if (!update { it.accept(device, clock()) }) return false
                if (s.unlinkRejected && !state.unlinkRejected) failures.remove(Pool.SAFETY)
                if (op == LINK) synchronized(this) {
                    if (!state.linked || state.userSeq != s.userSeq) return true
                    // A replay can carry an older warning alongside a newer verified snapshot.
                    val verified = state.server!!.linkVerified
                    val warning = JwtError.entries.find { !verified && it.code == response.warning }
                    if (warning != null) jwts.notifyLink(snapshot, warning, warning = true)
                    settle(Identify.Linked(verified, warning))
                }
                return true
            }
            val error = JwtError.values().find { it.code == response.code }
            if (auth == null || error == null || response.status == 503) {
                if (op == STATE && response.code == "installation_invalid" && s.inFlight?.op == REGISTER)
                    return resolveRegistration(s, value, metadata, response)
                // Refusal of a replay is not proof that the original POST never landed.
                if (replay != null && response.status != 409) return defer(Pool.STANDARD, response)
                // The gateway's timezone database can differ from Android's. A new body
                // needs a fresh key, and the rejected metadata must not trigger a heartbeat.
                if (address != null && metadata != null && response.code == "invalid_request") {
                    return update { it.copy(inFlight = null, rejectedMetadata = address.metadataHash) }
                }
                return failure(op, response)
            }
            if (!update { if (it.userSeq == s.userSeq) it.copy(inFlight = null, authBlock = error) else it }) return false
            val fresh = if (attempt == 0) auth.refresh(error, jwt) else null
            if (fresh == null || !enabled || !collect || !snapshot.sameSession(consentSnapshot())) {
                if (enabled && collect && snapshot.sameSession(consentSnapshot())) jwts.notifyLink(snapshot, error)
                return true
            }
            jwt = fresh
            if (!update { if (it.userSeq == s.userSeq) it.copy(inFlight = write, authBlock = null) else it }) return false
        }
        return false
    }

    /** A state read can beat the first POST. Replay the original sign-in flag and key even
     * after logout. Without the original inputs (or on a wipe), allow late commits to drain. */
    private suspend fun resolveRegistration(s: State, value: String?, metadata: JsonObject?, response: MobileResponse): Boolean {
        val write = requireNotNull(s.inFlight)
        val age = clock() - write.at
        if (!s.wipe && collect && value != null && write.address == Address.fromProvider(value, metadata) &&
            s.wait(Pool.REGISTRATION, clock()) == 0L && age in 0 until DAY
        ) return send(s, REGISTER, value, metadata, write)
        if (age in 0 until 600_000L) return defer(Pool.STANDARD, response)
        if (s.wipe) return retire("no_server_record")
        return update { it.copy(inFlight = null, deviceId = null, probe = false) }
    }

    private suspend fun exchange(request: MobileRequest, before: State): MobileResponse? {
        val op = request.operation
        val safety = op == WIPE || op == UNLINK || op == STATE
        val job = synchronized(this) {
            if (!enabled || !safety && !collect || state.userSeq != before.userSeq || state.wipe != before.wipe ||
                state.inFlight?.key != (request.idempotencyKey ?: before.inFlight?.key)) return null
            if (op == LINK && request.jwt != null) triedLinkJwtHashes.add(MobileHash.sha256(request.jwt))
            scope.async(start = CoroutineStart.LAZY) { transmit(request) }.also { if (!safety) ordinary = it }
        }
        return try {
            job.await()
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            null // host changed its mind; the next pass will resolve the journaled write
        } finally {
            ordinary = null
        }
    }

    private suspend fun transmit(request: MobileRequest) = try {
        transport.send(request)
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        MobileResponse(0)
    }

    private fun failure(op: Operation, response: MobileResponse): Boolean {
        // Only definitive refusals consume the budget. Outages and throttling back off per pool.
        if (!response.ambiguous && response.status != 429 && response.status != 503) rejected++
        if (response.code == "installation_invalid") {
            return if (state.wipe) retire("no_server_record") else retire("invalid", Reset.INVALID_CREDENTIAL)
        }
        if (response.status == 409 && op != STATE) {
            if (!update { it.copy(inFlight = null, conflict = true) }) return false
            return rejected == 1 || defer(op.pool, response, op)
        }
        // Keep the minted ID on a refused POST. A restart must retry registration, not
        // probe an unregistered credential and consequently discard the host's sign-in.
        if (!response.ambiguous && op != STATE) update { it.copy(inFlight = null) }
        val pool = when {
            response.ambiguous && op != WIPE -> Pool.STANDARD // back off the state read, not an unrelated write
            op == LINK && response.code == "verification_unavailable" -> Pool.VERIFICATION
            else -> op.pool
        }
        return defer(pool, response, op)
    }

    private fun defer(pool: Pool, response: MobileResponse, op: Operation? = null): Boolean {
        val count = failures[pool] ?: 0
        failures[pool] = count + 1
        val backoff = minOf(300_000L, 1_000L shl count.coerceAtMost(9)) * Random.nextDouble(0.5, 1.0)
        val delay = maxOf(backoff.toLong(), (response.retryAfterSeconds ?: 0L).coerceIn(0, 86_400) * 1000)
        return update {
            val rejectedUnlink = op == UNLINK && response.status in 400..499 &&
                response.status != 429 && response.retryAfterSeconds == null
            it.copy(retryAt = it.retryAt + (pool to clock() + delay),
                unlinkRejected = if (pool == Pool.SAFETY) rejectedUnlink else it.unlinkRejected)
        }
    }

    override fun consentSnapshot(): ConsentSnapshot = with(state) {
        val collection = host.collection()
        ConsentSnapshot(env, engineGeneration = 0, identityEpoch = userSeq,
            sessionId = user?.let { userSeq.toString() }, userId = user,
            deviceId = deviceId, credential = credential,
            guestLinkVersion = server?.linkVersion?.takeIf { user == null && !unlinking && !wipe },
            enabled = enabled, collectionEnabled = collection && !collectionOff, credentialReady = ready.isCompleted,
            credentialInaccessible = !resolved || !durable, wipePending = wipe, logoutPending = requiresLogout(collection),
            evidencePending = inFlight != null, linkPending = server?.linkState == LinkStatus.LINK_PENDING,
            standardLimited = wait(Pool.STANDARD, clock()) > 0, safetyLimited = wait(Pool.SAFETY, clock()) > 0)
    }

    override suspend fun awaitConsentReady(guest: Boolean) { if (guest) ready.await() }

    override suspend fun sendConsent(request: MobileRequest, safety: Boolean, beforeSend: () -> Boolean) =
        slot.withLock {
            if (!enabled || !beforeSend()) return@withLock null
            val response = transmit(request)
            when {
                response.code == "installation_invalid" && request.credential != null -> retire("invalid", Reset.INVALID_CREDENTIAL)
                response.code == "stale_link" && request.credential != null -> { update { it.copy(probe = true) }; wake() }
                response.status == 429 -> defer(if (safety) Pool.SAFETY else Pool.STANDARD, response)
            }
            response
        }
}
