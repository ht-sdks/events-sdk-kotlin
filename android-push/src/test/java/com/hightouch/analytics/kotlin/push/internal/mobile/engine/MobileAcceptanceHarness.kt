package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.*
import com.hightouch.analytics.kotlin.push.HightouchPushIdentifyResult as Identify
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult as Subscription
import com.hightouch.analytics.kotlin.push.internal.mobile.*
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileRequest
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation.*
import com.hightouch.analytics.kotlin.push.internal.mobile.api.flag
import com.hightouch.analytics.kotlin.push.internal.mobile.api.text
import com.hightouch.analytics.kotlin.push.internal.mobile.api.version
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.FakeMobileServer.Companion.DAY
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.FakeMobileServer.Companion.jwt
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.CredentialResult
import com.hightouch.analytics.kotlin.push.internal.mobile.state.*
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * One virtual handset. Disk, server, monotonic time and host configuration survive; a launch
 * gets its own dispatch queue, main poster, engine, handler continuations and launch ID.
 * Never call close() on a killed process: that would execute cleanup and settle waiters.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class MobileAcceptanceHarness(target: Int? = null) {
    val cuts = CrashPoints(target)
    val files = AcceptanceFiles(cuts)
    val env = MobileEnvironment("aaaaaaaa-1111-4111-8111-111111111111", "https://api.us-east-1.hightouch.com/v1/mobile")
    val installations = AcceptanceInstallations(files, env.key)
    val intents = IntentStore(files, env.key)
    val records = MobileRecordStore(files, env.key)
    var evidence = BootstrapEvidence(null, null, null, env.appId.uppercase(), "write-key", false)
    private var scheduler = TestCoroutineScheduler()
    private var dispatcher = StandardTestDispatcher(scheduler)
    private var base = 0L
    private var killedAt: Long? = null
    val time get() = base + scheduler.currentTime
    var wallOffset = 1_800_000_000_000L
    var boot: Int? = 10
    private val clock = MobileClock { Stamp(wallOffset + time, time, boot) }
    var launch = 0L
        private set
    private val launchId get() = "launch-$launch"
    lateinit var engine: MobileSyncEngine
        private set
    val state get() = engine.state
    val record get() = state.record
    val device get() = server.device(record.deviceId)
    val server = FakeMobileServer(cuts, { time }, ::beforeSend)
    val calls get() = server.calls
    var enabled = true
    var collecting = true
    var providerToken: String? = ORIGINAL
    var answer: (String) -> String? = ::jwt
    var holdAuth = false
    val authRequests = mutableListOf<String>()
    val callbacks = mutableListOf<HightouchPushJwtCallback>()
    val failures = mutableListOf<HightouchPushAuthFailure>()
    val resets = mutableListOf<HightouchPushInstallationResetReason>()
    val deletions = mutableListOf<HightouchPushDataDeletionStatus>()
    val reports = mutableListOf<String>()
    val fetches = mutableListOf<(String) -> Unit>()
    val cleanups = mutableListOf<Pair<Migration, String>>()
    val fences = mutableListOf<String>()
    val enqueues = mutableListOf<Boolean>()
    val removals = mutableListOf<String>()
    private var posted = 0
    private val deliveries = mutableListOf<Deferred<*>>()
    private val notices = mutableSetOf<List<Any?>>()
    private var previous: MobileRecord? = null
    private val highestSeq = mutableMapOf<String, Long>()
    private val sent = mutableMapOf<String, Attempt>()
    private val loggedOut = mutableSetOf<String>()
    private val wiped = mutableSetOf<String>()
    private var requireOff = false
    private var firstCleanup: Pair<Long, Long>? = null

    init {
        files.onRecord = ::checkRecord
        // advanceTimeBy can keep consuming timers in the abandoned scheduler. The next
        // process starts at the cut, not at the requested end of that time interval.
        cuts.onDeath = { killedAt = time }
    }

    private val auth = object : HightouchPushAuthHandler {
        override fun onJwtRequested(
            userId: String,
            reason: HightouchPushJwtRequestReason,
            callback: HightouchPushJwtCallback,
        ) {
            authRequests += userId
            if (holdAuth) callbacks += callback else callback.onJwt(answer(userId))
        }

        override fun onAuthenticationFailed(failure: HightouchPushAuthFailure) {
            val key = listOf(launch, state.session?.id, record.generation, failure.userId,
                failure.operation, failure.error, failure.disposition)
            check(notices.add(key)) { "Duplicate authentication failure" }
            failures += failure
        }
        override fun onInstallationReset(reason: HightouchPushInstallationResetReason) { resets += reason }
        override fun onDataDeletionStatusChanged(status: HightouchPushDataDeletionStatus) { deletions += status }
    }

    private fun host() = MobileHost(
        enabled = { enabled },
        collection = { collecting },
        metadata = { buildJsonObject { put("os", "Android") } },
        heartbeatMillis = DAY,
        auth = auth,
        post = { task ->
            val owner = launch
            cuts.step("post callback") {
                posted++
                dispatcher.dispatch(EmptyCoroutineContext) {
                    if (cuts.dead) return@dispatch
                    posted--
                    check(owner == launch) { "Callback crossed a launch boundary" }
                    task()
                }
            }
        },
        report = { message ->
            files.assertRedacted(message)
            check(ORIGINAL !in message && ROTATED !in message)
            reports += message
        },
        saveToken = {},
        fetch = { callback ->
            fetches += callback
            providerToken?.let(callback)
        },
        enqueue = { enqueues += it },
        fenceChanged = { fences += checkNotNull(state.inboxFence) },
        routeMatches = { it.writeKeyHash == MobileHash.sha256(evidence.writeKey) },
        cleanup = { migration, token ->
            cuts.step("legacy deletion") {
                val first = firstCleanup
                if (first != null) check(launch != first.first && time - first.second <= 5_000)
                else firstCleanup = launch to time
                check(cleanups.size < 2 && enabled)
                cleanups += migration to token
            }
        },
        // Directory removal and replacement of a binding are facade responsibilities.
        remove = { outcome, _ -> removals += outcome; true },
    )

    private fun boot(leaving: Boolean = false, safetyOnly: Boolean = false) {
        base = killedAt ?: time
        killedAt = null
        scheduler = TestCoroutineScheduler()
        dispatcher = StandardTestDispatcher(scheduler)
        launch++
        posted = 0
        callbacks.clear()
        fetches.clear()
        deliveries.clear()
        val resolved = EnvironmentResolver(files).resolve(if (leaving) null else env, collecting) { evidence }
        check(resolved is EnvironmentResolution.Ready && resolved.durable)
        val intent = (intents.read() as ReadResult.Ok).value
        check(intent == resolved.intent)
        if (requireOff) check(intent.collectionOffRevision != 0L) { "Lost durable collection switch" }
        if (resolved.collectionOff) collecting = false
        val restored = records.read()
        check(restored != ReadResult.Inaccessible && restored != ReadResult.FutureVersion)
        val initial = MobileState(intent, (restored as? ReadResult.Ok)?.value ?: MobileRecord(env))
        engine = MobileSyncEngine(
            host(), files, installations, server, clock, dispatcher, launchId, launch, initial,
            corrupt = restored == ReadResult.Corrupt, retry = RetryPolicy { 1.0 },
        )
        if (safetyOnly) engine.safetyWake() else engine.start()
    }

    fun start(drain: Boolean = true, leaving: Boolean = false, safetyOnly: Boolean = false) {
        try {
            boot(leaving, safetyOnly)
            if (drain) drain()
        } catch (_: CrashPoints.Death) {
            recover(leaving, safetyOnly)
        }
    }

    /** Drain only runnable work. Delays, including backoff and JWT timeout, require a tick. */
    fun drain() {
        scheduler.runCurrent()
        cuts.checkAlive()
        check("Push synchronization interrupted" !in reports) { "Engine swallowed an exception" }
        check("Push authentication failure handler threw" !in reports) { "Duplicate authentication failure" }
        state.inboxFence?.let {
            check(state.linked && record.snapshot?.providerStatus == "active")
            check(record.observed?.hash == record.ack?.hash && record.snapshot?.tokenVersion == record.ack?.tokenVersion)
        }
    }

    private fun recover(leaving: Boolean = false, safetyOnly: Boolean = false) {
        val inFlight = calls.filter { it.answer == null }
        cuts.reboot()
        boot(leaving, safetyOnly)
        drain()
        // The old process can't consume these responses. Its writes can still race a new
        // probe, replay or cancel. Tests with explicit holds also exercise the other ordering.
        // Explicitly held calls belong to the script (e.g. a POST arriving just before
        // a wipe recheck). A process death must not move their commit earlier.
        inFlight.filterNot { it.held }.forEach(server::complete)
        drain()
    }

    /** Replay remaining host actions, never a completed one. An interrupted synchronous
     * intent call is retried only when it did not publish its revision. */
    fun turn(action: () -> Unit = {}) {
        val revision = state.intent.revision
        var returned = false
        try {
            action()
            returned = true
            drain()
        } catch (_: CrashPoints.Death) {
            recover()
            if (!returned && state.intent.revision == revision) action()
            drain()
        }
    }

    fun advance(ms: Long) {
        val until = time + ms
        try {
            scheduler.advanceTimeBy(ms)
            drain()
        } catch (_: CrashPoints.Death) {
            recover()
            scheduler.advanceTimeBy(until - time)
            drain()
        }
    }

    fun identify(user: String, token: String? = jwt(user)): Deferred<Identify> {
        val result = engine.identify(user, token)
        deliveries += result
        engine.wake()
        return result
    }

    fun logout() {
        val oldSession = state.session
        engine.logout()
        oldSession?.let { loggedOut += it.id }
        engine.wake()
    }

    fun wipe() {
        collecting = false
        engine.wipe()
        requireOff = true
        wiped += record.generation
        engine.wake()
    }

    fun collection(on: Boolean) {
        collecting = on
        if (on) requireOff = false
        engine.collection(on)
        requireOff = !on
        engine.wake()
    }

    fun rotate(token: String = ROTATED) {
        providerToken = token
        engine.provider(token)
    }

    fun consent(
        profile: String? = null,
        prepare: Boolean = false,
        status: HightouchPushSubscriptionStatus? = null,
        version: HightouchPushConsentVersion? = null,
        token: String? = profile?.let(::jwt),
    ): Deferred<Subscription> = CoroutineScope(dispatcher).async {
        engine.consent(profile, TOPIC, prepare, status, version, token)
    }.also { deliveries += it }

    fun <T> result(value: Deferred<T>): T {
        drain()
        check(value.isCompleted) { "No result in launch $launch: $calls" }
        return value.getCompleted()
    }

    fun finish() {
        cuts.checkAlive()
        check(deliveries.all { it.isCompleted && !it.isCancelled }) { "Unsettled call in live process" }
        check(posted == 0)
        check(calls.none { it.answer == null }) { "In-flight calls at end of scenario" }
        if (requireOff) check((intents.read() as ReadResult.Ok).value.collectionOffRevision > 0)
        engine.close()
    }

    /** Independent of the in-memory engine: every dispatch is checked against decoded bytes. */
    private fun beforeSend(request: MobileRequest, fields: JsonObject) {
        val op = request.operation
        val intent = (intents.read() as ReadResult.Ok).value
        val disk = (records.read() as ReadResult.Ok).value
        check(enabled && request.environment == env && disk.appliedRevision == intent.revision)
        check(files.denied.none { it.endsWith("/record.json") || it.endsWith("/intent.json") })
        val unsubscribe = fields.text("consentStatus") == "unsubscribed"
        val pool = when {
            op == REGISTER -> Pool.REGISTRATION
            op == LINK_INTENT || op == UNLINK || op == WIPE || unsubscribe -> Pool.SAFETY
            else -> Pool.STANDARD
        }
        check((disk.floors[pool]?.remaining(clock.now()) ?: 0L) == 0L) { "Early $op in $pool" }
        if (!collecting || intent.collectionOffRevision != 0L) {
            check(op in setOf(STATE, UNLINK, WIPE, GUEST_READ) || unsubscribe ||
                (op == PROFILE_READ && fields.flag("intentOnly") == true)) { "Collection off: $op" }
        }
        if (disk.generation in wiped || disk.wiping || intent.decommission) {
            check(op == STATE || op == WIPE) { "Ordinary work after wipe: $op" }
        }
        request.credential?.let {
            check(it.deviceId == disk.deviceId && it.generation == disk.generation)
            check((installations.read() as CredentialResult.Found).credential.matches(it))
        }
        if (!op.requiresKey) return
        val attempt = disk.attempts.getValue(op)
        check(attempt.uncertain && attempt.key == request.idempotencyKey && attempt.body == request.body)
        check(attempt.generation == disk.generation && attempt.cancel == request.cancelIntent)
        request.linkVersion?.let { check(it == attempt.expected) }
        sent[attempt.key]?.let {
            check(it.body == attempt.body && it.cancel == attempt.cancel && it.expected == attempt.expected)
        }
        sent[attempt.key] = attempt
        if (op == LINK_INTENT || op == LINK) {
            val session = checkNotNull(intent.effectiveSession(disk.sessionFloor))
            check(attempt.sessionId == session.id && session.id !in loggedOut)
            if (op == LINK) check(fields.text("userId") == session.userId)
            else check(attempt.key in disk.outstanding)
        }
        if (op == TOKEN || op == REGISTER) {
            val token = checkNotNull(disk.observed)
            check(token.retirementEpoch == disk.retirementEpoch && token.token == fields.text("token"))
            if (op == REGISTER || token.hash != disk.ack?.hash || disk.ack.tokenVersion != disk.snapshot?.tokenVersion) {
                check(token.provider && token.launchId == launchId && token.bindingEpoch == launch)
            }
        }
    }

    private fun checkRecord() {
        val disk = (records.read() as ReadResult.Ok).value
        val old = previous
        previous = disk
        if (old != null && old.deviceId.isNotEmpty() && disk.deviceId != old.deviceId && !old.retired) {
            val collision = disk.replaces == old.deviceId && old.replaces == null &&
                calls.any { it.deviceId == old.deviceId && it.op == REGISTER &&
                    it.delivered?.code in setOf("installation_invalid", "device_occupied") }
            val lostBeforeConfirmation = old.phase == Phase.UNCONFIRMED && disk.phase == Phase.MINTING &&
                disk.replaces == null && installations.read().let {
                    it is CredentialResult.Lost || it == CredentialResult.NotFound
                }
            val corruptRetirement = disk.retired && disk.deviceId.isEmpty() &&
                files.read("${env.key}/record.corrupt") is ReadResult.Ok
            check(collision || lostBeforeConfirmation || corruptRetirement)
        }
        val snapshot = disk.snapshot ?: return
        check(snapshot.stateSeq >= (highestSeq[disk.generation] ?: 0L))
        highestSeq[disk.generation] = snapshot.stateSeq
        disk.linkedSession?.let { id ->
            val attempt = sent.getValue(checkNotNull(snapshot.linkRequestId))
            check(snapshot.linkState == "linked" && attempt.operation == LINK && attempt.sessionId == id)
            check(attempt.generation == disk.generation)
        }
        val ack = disk.ack ?: return
        if (ack == old?.ack) return
        check(ack.tokenVersion == snapshot.tokenVersion)
        check(calls.any { call ->
            val data = call.delivered?.data ?: return@any false
            val attempt = sent[data.text("requestId")] ?: return@any false
            attempt.generation == disk.generation && attempt.operation in setOf(REGISTER, TOKEN) &&
                attempt.tokenHash == ack.hash && attempt.resulting == ack.tokenVersion &&
                data.version("tokenVersion") == ack.tokenVersion && data.text("outcome") == "applied"
        }) { "Token acknowledgement without a matching receipt at the produced version" }
    }

    companion object {
        const val ORIGINAL = "provider-token-original"
        const val ROTATED = "provider-token-rotated"
        const val TOPIC = "dddddddd-2222-4222-8222-222222222222"
    }
}
