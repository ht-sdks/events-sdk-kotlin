package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.*
import com.hightouch.analytics.kotlin.push.HightouchPushIdentifyResult as Identify
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult as Subscription
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileHost
import com.hightouch.analytics.kotlin.push.internal.mobile.api.LinkStatus
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileRequest
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation.*
import com.hightouch.analytics.kotlin.push.internal.mobile.api.flag
import com.hightouch.analytics.kotlin.push.internal.mobile.api.text
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.FakeMobileServer.Companion.jwt
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.CredentialResult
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

/** One handset. Relaunch discards the whole queue, including callbacks and timers, without
 * running close(). Disk, provider, wall time and requests already at the server survive. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class MobileAcceptanceHarness {
    val cuts = CrashPoints(null)
    val files = AcceptanceFiles(cuts)
    val env = MobileEnvironment("aaaaaaaa-1111-4111-8111-111111111111", "https://api.us-east-1.hightouch.com/v1/mobile")
    val installations = AcceptanceInstallations(files, env.key)
    private var scheduler = TestCoroutineScheduler()
    private var dispatcher = StandardTestDispatcher(scheduler)
    private var base = 1_800_000_000_000L
    val time get() = base + scheduler.currentTime
    lateinit var engine: MobileSyncEngine
        private set
    val state get() = engine.state
    val disk get() = State.read(files, env)
    val server = FakeMobileServer(cuts, { time }, ::beforeSend)
    val calls get() = server.calls
    val device get() = server.device(checkNotNull(state.deviceId))
    var enabled = true
    var collecting = true
    var providerToken: String? = ORIGINAL
    var timezone: String? = null
    var fenceChanges = 0
        private set
    var answer: (String) -> String? = ::jwt
    var holdAuth = false
    val authRequests = mutableListOf<String>()
    val callbacks = mutableListOf<HightouchPushJwtCallback>()
    val failures = mutableListOf<HightouchPushAuthFailure>()
    val resets = mutableListOf<HightouchPushInstallationResetReason>()
    val deletions = mutableListOf<HightouchPushDataDeletionStatus>()
    val fetches = mutableListOf<(String) -> Unit>()
    private val deliveries = mutableListOf<Deferred<*>>()
    private val highestSeq = mutableMapOf<String, Long>()
    private val links = mutableMapOf<String, Pair<String, Long>>()
    private var wanted: String? = null
    private var interrupted = false

    init {
        files.secrets += listOf(ORIGINAL, ROTATED)
        files.onState = { checkIdentity(disk) }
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

        override fun onAuthenticationFailed(failure: HightouchPushAuthFailure) { failures += failure }
        override fun onInstallationReset(reason: HightouchPushInstallationResetReason) { resets += reason }
        override fun onDataDeletionStatusChanged(status: HightouchPushDataDeletionStatus) { deletions += status }
    }

    val enqueued = mutableListOf<Boolean>()
    private fun host() = MobileHost(
        enabled = { enabled },
        collection = { collecting },
        metadata = { buildJsonObject { put("os", "Android"); timezone?.let { put("timezone", it) } } },
        heartbeatMillis = DAY,
        auth = auth,
        post = { task -> dispatcher.dispatch(EmptyCoroutineContext) { if (!cuts.dead) task() } },
        report = {
            files.assertRedacted(it)
            if (it == "Push synchronization interrupted") interrupted = true
        },
        saveToken = {},
        fetch = { callback ->
            fetches += callback
            providerToken?.let(callback)
        },
        enqueue = { enqueued += it },
        fenceChanged = { fenceChanges++ },
    )

    fun start() {
        base = time
        scheduler = TestCoroutineScheduler()
        dispatcher = StandardTestDispatcher(scheduler)
        callbacks.clear()
        fetches.clear()
        deliveries.clear()
        check(files.mkdir(env.key))
        val initial = disk
        if (initial.collectionOff) collecting = false
        engine = MobileSyncEngine(host(), files, installations, server, { time }, dispatcher, initial)
        engine.start()
        drain()
    }

    fun drain() {
        scheduler.runCurrent()
        cuts.checkAlive()
        check(!interrupted) { "Engine swallowed an exception: $calls" }
        checkIdentity(state)
    }

    fun turn(action: () -> Unit) {
        action()
        drain()
    }

    fun advance(ms: Long) {
        scheduler.advanceTimeBy(ms)
        drain()
    }

    fun identify(user: String, token: String? = jwt(user)): Deferred<Identify> {
        wanted = user
        val result = engine.identify(user, token)
        deliveries += result
        engine.wake()
        return result
    }

    fun logout() {
        wanted = null
        engine.logout()
        engine.wake()
    }

    fun wipe() {
        wanted = null
        collecting = false
        engine.wipe()
        engine.wake()
    }

    fun collection(on: Boolean) {
        collecting = on
        engine.collection(on)
        engine.wake()
    }

    fun rotate(token: String = ROTATED) {
        providerToken = token
        files.secrets += token
        engine.provider(token, explicit = true)
    }

    fun consent(
        profile: String? = null,
        prepare: Boolean = false,
        status: HightouchPushSubscriptionStatus? = null,
        version: HightouchPushConsentVersion? = null,
        token: String? = profile?.let(::jwt),
    ): Deferred<Subscription> = CoroutineScope(dispatcher).async {
        with(engine.subscriptions) {
            when {
                profile == null && status == null -> getGuestSubscription(TOPIC)
                profile == null -> updateGuestSubscription(TOPIC, requireNotNull(status), version)
                prepare -> prepareSubscriptionUpdate(profile, TOPIC, token)
                status == null -> getSubscription(profile, TOPIC, token)
                else -> updateSubscription(profile, TOPIC, status, version, token)
            }
        }
    }.also { deliveries += it }

    fun <T> result(value: Deferred<T>): T {
        drain()
        check(value.isCompleted) { "No result: $calls" }
        return value.getCompleted()
    }

    fun finish() {
        drain()
        check(deliveries.all { it.isCompleted && !it.isCancelled }) { "Unsettled call: $calls" }
        check(calls.none { it.answer == null }) { "Unreleased request: $calls" }
        engine.close()
    }

    // A cancelled request may still commit remotely. A local Linked claim, even an
    // intermediate one on disk, must refer to a LINK sent for this exact host session.
    private fun checkIdentity(value: State) {
        val snapshot = value.server ?: return
        val id = checkNotNull(value.deviceId)
        check(snapshot.stateSeq >= (highestSeq[id] ?: 0L)) { "Snapshot regressed" }
        highestSeq[id] = snapshot.stateSeq
        if (value.linked) {
            check(value.user == wanted && wanted != null) { "Published an unwanted identity" }
            check(links[snapshot.linkRequestId] == (wanted to value.userSeq)) { "Adopted another session's link" }
        }
    }

    private fun beforeSend(request: MobileRequest, fields: JsonObject) {
        val op = request.operation
        val saved = disk
        check(enabled && request.environment == env)
        if (!collecting || saved.collectionOff) {
            check(op in setOf(STATE, UNLINK, WIPE, GUEST_READ) || fields.text("consentStatus") == "unsubscribed" ||
                (op == PROFILE_READ && fields.flag("intentOnly") == true)) { "Collection off: $op" }
        }
        if (saved.wipe) check(op == STATE || op == WIPE)
        request.credential?.let {
            check(it.deviceId == saved.deviceId)
            check((installations.read() as CredentialResult.Found).credential.matches(it))
        }
        if (!op.requiresKey) return
        val key = checkNotNull(request.idempotencyKey)
        val write = checkNotNull(saved.inFlight)
        check(write.op == op && write.key == key) { "Undurable $op" }
        if (op == TOKEN && saved.server?.linkState == LinkStatus.LINKED) check(saved.linked && saved.user == wanted)
        if (op == LINK_INTENT || op == LINK) check(saved.user != null && saved.user == wanted)
        if (op == LINK) {
            val subject = checkNotNull(fields.text("userId"))
            check(subject == wanted && write.userSeq == saved.userSeq)
            val owner = subject to saved.userSeq
            check(links.getOrPut(key) { owner } == owner)
        }
    }

    companion object {
        const val ORIGINAL = "provider-token-original"
        const val ROTATED = "provider-token-rotated"
        const val TOPIC = "dddddddd-2222-4222-8222-222222222222"
    }
}
