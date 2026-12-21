package com.hightouch.analytics.kotlin.push.internal.mobile

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StrictMode
import androidx.annotation.RequiresApi
import com.google.firebase.messaging.FirebaseMessaging
import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.core.InternalHightouchApi
import com.hightouch.analytics.kotlin.core.reportInternalError
import com.hightouch.analytics.kotlin.push.*
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason as Reason
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileApiClient
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.DeviceMetadata
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.MobileSyncEngine
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.KeystoreInstallationStore
import com.hightouch.analytics.kotlin.push.internal.mobile.state.*
import com.hightouch.analytics.kotlin.push.messages.HightouchMessages
import com.hightouch.analytics.kotlin.push.messages.internal.MobileInboxScope
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Process and platform boundary. Only stage one and small, synchronous intent changes run on callers. */
@OptIn(InternalHightouchApi::class)
internal class MobileBinding private constructor(
    private val context: Context,
    private val analytics: Analytics,
    private val config: HightouchPushConfig,
    private val legacyId: () -> String?,
    private val cachedToken: () -> String?,
    private val saveToken: (String) -> Unit,
    private val resumeLegacy: () -> Unit,
    private val replacingPushBinding: Boolean,
) {
    val mobile = config.mobileRegion != null || config.mobileBaseUrl != null
    private val environment = MobileEnvironment.from(config)
    private val platform = MobilePlatform(context)
    private val clock = AndroidMobileClock(context)
    private val client = MobileApiClient(clock = clock)
    private val main = Handler(Looper.getMainLooper())
    private val reports = mutableSetOf<String>()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    @Volatile private var files: AndroidDurableFiles? = null
    private var unreadable: EnvironmentResolution.Unreadable? = null
    private var removal: Job? = null
    private var canMarkStale = false
    private var recovery = false
    @Volatile private var lastDecommission: LastDecommission? = null
    @Volatile private var accepted: Boolean? = null
    @Volatile private var active = true
    @Volatile private var engine: MobileSyncEngine? = null
    @Volatile private var unavailable: Reason? = null
    @Volatile private var fenceAt: Pair<String, Stamp>? = null
    @Volatile var holdLegacy = false
        private set
    val off get() = unavailable != null
    val userId get() = engine?.state?.session?.userId
    val deviceId: String? get() = engine?.state?.let {
        if (!mobile || it.leaving || it.record.retired || it.record.phase == Phase.MINTING ||
            it.intent.environment != environment || !platform.unlocked()
        ) null else it.record.deviceId.takeIf(String::isNotEmpty)
    }
    private val missingReason get() = unavailable ?: if (mobile) Reason.DELETION_PENDING else Reason.MOBILE_API_NOT_CONFIGURED
    val linkState get() = engine?.state?.linkState ?: HightouchPushLinkState.Unavailable(missingReason)
    val dataDeletionStatus get() = engine?.state?.deletion ?: HightouchPushDataDeletionStatus.Unavailable(missingReason)

    private fun post(action: () -> Unit) {
        main.post {
            try { action() } catch (_: Exception) { report("Push callback failed") }
        }
    }

    private fun report(message: String) {
        if (!synchronized(reports) { reports.add(message) }) return
        main.post { runCatching { analytics.reportInternalError(IllegalStateException(message)) } }
    }

    private fun disable(reason: Reason, hold: Boolean = true) {
        unavailable = reason
        holdLegacy = hold
        if (mobile || hold) report("Push unavailable: ${reason.name}")
    }

    private fun resolve(previous: MobileBinding? = null) {
        canMarkStale = false
        recovery = false
        unreadable = null
        if (!active) return
        try {
            resolveStorage(previous)
        } catch (_: Exception) {
            disable(Reason.CREDENTIAL_STORAGE)
        }
    }

    private fun resolveStorage(previous: MobileBinding?) {
        if (mobile && environment == null) return disable(Reason.INVALID_CONFIGURATION)
        if (Build.VERSION.SDK_INT < 23 || !platform.isMainProcess()) {
            if (mobile) disable(Reason.UNSUPPORTED_PLATFORM)
            return
        }
        val root = platform.root() ?: return disable(Reason.CREDENTIAL_STORAGE)
        val store = AndroidDurableFiles(root)
        if (!mobile) {
            // Do not create a lock file for a never-migrated legacy install. A successful
            // parent listing proves absence even when stat on a missing path is unavailable.
            // A failed listing, unlike File.exists() == false, must fail closed.
            when (store.list("")) {
                ReadResult.Missing -> return resumeWithoutEngine()
                ReadResult.Inaccessible -> {
                    val parent = requireNotNull(root.parentFile)
                    if (parent.parentFile?.list()?.contains(parent.name) == false ||
                        parent.list()?.contains(root.name) == false
                    ) return resumeWithoutEngine()
                    return disable(Reason.CREDENTIAL_STORAGE)
                }
                else -> Unit
            }
        }
        when (EngineLock.tryAcquire(root)) {
            EngineLock.Result.CONTENDED -> return disable(Reason.UNSUPPORTED_PLATFORM)
            EngineLock.Result.IO_ERROR -> return disable(Reason.CREDENTIAL_STORAGE)
            EngineLock.Result.ACQUIRED -> Unit
        }
        // Even a bootstrapped install must load preferences during the guarded startup read,
        // never lazily on the first getter or register() on the main thread.
        if (mobile) cachedToken()
        files = store
        val result = EnvironmentResolver(store).resolve(environment, analytics.dataCollectionEnabled) {
            BootstrapEvidence(legacyId(), cachedToken(), analytics.userId(), config.appId,
                analytics.configuration.writeKey, platform.freshInstall())
        }
        lastDecommission = (MobileIndexStore(store).read() as? ReadResult.Ok)?.value?.lastDecommission
        when (result) {
            EnvironmentResolution.Legacy -> resumeWithoutEngine()
            is EnvironmentResolution.Unavailable -> {
                canMarkStale = !result.futureVersion
                disable(if (result.invalidConfiguration) Reason.INVALID_CONFIGURATION else Reason.CREDENTIAL_STORAGE)
            }
            is EnvironmentResolution.Unreadable -> {
                unreadable = result
                recovery = result.key == environment?.key
                disable(Reason.DELETION_PENDING)
            }
            is EnvironmentResolution.Ready -> {
                holdLegacy = result.intent.decommission
                recovery = result.recovery
                if (result.collectionOff && analytics.dataCollectionEnabled) analytics.dataCollectionEnabled = false
                val key = result.intent.environment.key
                val same = previous?.engine?.takeIf {
                    !holdLegacy && !it.state.leaving && it.state.intent.environment.key == key
                }
                if (same != null) {
                    same.host = host(key)
                    engine = same
                    unavailable = null
                    return
                }
                val record = (result.record as? ReadResult.Ok)?.value ?: MobileRecord(result.intent.environment)
                val initial = if (result.handoff != null) record.copy(phase = Phase.REVOKED, deletion = result.handoff)
                    else record
                engine = MobileSyncEngine(
                    host(key), store, KeystoreInstallationStore(store, key, platform::unlocked), client,
                    clock, dispatcher, launchId, epochs.incrementAndGet(),
                    MobileState(result.intent, initial, result.durable), result.record == ReadResult.Corrupt,
                    handoffPending = result.handoff != null,
                )
                unavailable = null
            }
        }
    }

    private fun resumeWithoutEngine() {
        holdLegacy = false
        unavailable = null
    }

    private fun host(key: String) = MobileHost(
        enabled = { active && analytics.enabled && platform.unlocked() && platform.isMainProcess() },
        collection = { analytics.dataCollectionEnabled },
        metadata = { DeviceMetadata.current(context) },
        heartbeatMillis = config.tokenUploadIntervalMillis,
        auth = config.authHandler,
        post = ::post,
        report = ::report,
        saveToken = { if (active && platform.unlocked()) saveToken(it) },
        fetch = { callback ->
            try {
                FirebaseMessaging.getInstance().token.addOnSuccessListener { if (active && it != null) callback(it) }
            } catch (_: IllegalStateException) {
                // A host can forward tokens without initializing Firebase in this process.
            }
        },
        enqueue = { replace ->
            MobileSafetyWorker.enqueue(context, replace) {
                accepted = it
                if (!it) report("Push safety work unavailable")
            }
        },
        fenceChanged = {
            engine?.state?.inboxFence?.let { fenceAt = it to clock.now() }
            post { if (active) HightouchMessages.mobileFenceDidChange() }
        },
        routeMatches = { active && MobileHash.sha256(analytics.configuration.writeKey) == it.writeKeyHash },
        cleanup = { migration, token ->
            CepEventTracking.track(
                name = CepEventTracking.PUSH_TOKEN_EVENTS,
                properties = buildJsonObject {
                    put("provider_event_type", CepEventTracking.TOKEN_DELETED)
                    put("platform", "android")
                    put("token", token)
                },
                bypassDataCollection = true, analytics = analytics, appId = migration.appIdOriginal,
                deviceId = migration.legacyDeviceId?.let { DeviceIdOverride.Explicit(it) } ?: DeviceIdOverride.Omit,
            )
            analytics.flush()
        },
        remove = { outcome, wipe ->
            Build.VERSION.SDK_INT >= 23 && remove(key, outcome, wipe)
        },
    )

    @RequiresApi(23)
    private fun remove(key: String, outcome: String, wipe: Boolean): Boolean {
        val store = files ?: return false
        return MobileIndexStore(store).removeEnvironment(
            key, outcome, clock.now(), wipe,
            active = { active && platform.unlocked() },
            clearMessages = { HightouchMessages.clearLocalState(context) },
            deleteCredential = { KeystoreInstallationStore(store, key, platform::unlocked).delete() },
            pendingWipe = { engine?.state?.wipe == true || unreadable?.hostWipeRequested == true },
            finishRemoval = { deleteFiles ->
                synchronized(transition) {
                    if (!deleteFiles()) return@synchronized false
                    replaceRemoved(outcome)
                    true
                }
            },
        )
    }

    private fun replaceRemoved(outcome: String) {
        if (outcome !in setOf("confirmed", "no_server_record")) report("Push decommission failed")
        if (recovery || outcome == "credential_lost") post {
            if (active) config.authHandler?.onInstallationReset(HightouchPushInstallationResetReason.CREDENTIAL_LOST)
        }
        unavailable = Reason.DELETION_PENDING
        engine?.close()
        engine = null
        resolve()
        post {
            if (active) {
                start(null)
                if (!mobile && !holdLegacy) resumeLegacy()
            }
        }
    }

    private fun retryRemoval() {
        val broken = unreadable ?: return
        if (Build.VERSION.SDK_INT < 23 || removal?.isActive == true) return
        removal = scope.launch {
            remove(broken.key, "state_unreadable", broken.hostWipeRequested)
        }
    }

    private fun safetyState(): SafetyState = synchronized(transition) {
        val current = engine
        val pending = !active || unavailable == Reason.CREDENTIAL_STORAGE || unreadable != null || current?.pending == true
        val wait = if (unavailable == Reason.CREDENTIAL_STORAGE) Long.MAX_VALUE else current?.waitMillis ?: 0L
        SafetyState(analytics.enabled, pending, wait) {
            synchronized(transition) {
                if (active) {
                    recover(safetyOnly = true)
                    engine?.safetyWake()
                }
            }
        }
    }

    fun start(preInitToken: String?, safetyOnly: Boolean = false) {
        val current = synchronized(transition) {
            if (!active) return
            MobileSafetyWorker.state = ::safetyState
            retryRemoval()
            engine
        }
        val messages = config.messages
        when {
            holdLegacy || mobile && off -> HightouchMessages.tearDown()
            // A first legacy setup does not own an independently opened inbox. A rebind
            // with messages omitted must always retire the preceding push coordinator.
            messages == null -> if (mobile || replacingPushBinding) HightouchMessages.tearDown()
            !mobile -> HightouchMessages.initialize(analytics, context, messages)
            else -> HightouchMessages.initialize(analytics, context, messages, ::inboxScope) {
                active && engine?.confirmFence(it) == true
            }
        }
        if (current == null || !active || engine !== current) return
        current.state.inboxFence?.let { fenceAt = it to clock.now() }
        if (!safetyOnly) current.start(preInitToken?.takeIf { mobile && !holdLegacy })
    }

    private fun inboxScope(): MobileInboxScope {
        val view = engine?.state?.takeIf { active && !it.leaving } ?: return MobileInboxScope(null)
        val age = fenceAt?.takeIf { it.first == view.inboxFence }?.second?.age(clock.now())
        return MobileInboxScope(view.session?.userId, view.record.observed?.token, view.inboxFence, age)
    }

    private fun recover(wipe: Boolean? = null, safetyOnly: Boolean = false) {
        if (!active || !platform.unlocked()) return
        if (unavailable != Reason.CREDENTIAL_STORAGE) {
            retryRemoval()
            return
        }
        disk {
            resolve()
            if (engine == null && canMarkStale && wipe != null) {
                val store = files ?: return@disk
                val keys = (store.list("") as? ReadResult.Ok)?.value ?: return@disk
                for (key in keys.filter(environmentKeyPattern::matches)) IntentStore(store, key).markStale(wipe)
            }
        }
        if (!off || unreadable != null) post { start(null, safetyOnly) }
    }

    private inline fun <T> withEngine(wipe: Boolean? = null, action: (MobileSyncEngine?) -> T): T =
        synchronized(transition) {
            recover(wipe)
            action(engine.takeIf { active })
        }

    fun foreground() { withEngine { it?.foreground() } }
    fun wake() { withEngine { it?.wake() } }
    fun provider(token: String, explicit: Boolean) = withEngine {
        if (!holdLegacy && platform.unlocked()) it?.provider(token, explicit)
    }
    fun logout() = disk { withEngine(false) { it?.logout() } }
    fun wipe() = disk {
        withEngine(true) { current ->
            val broken = unreadable
            if (broken != null && !broken.hostWipeRequested) {
                unreadable = EnvironmentResolution.Unreadable(broken.key, true)
                files?.let { MobileIndexStore(it).recordDecommission(broken.key, "state_unreadable", clock.now(), true) }
            }
            current?.wipe()
        }
    }
    fun withLegacyWipeEvidence(emit: (String) -> Unit): Job? {
        if (Build.VERSION.SDK_INT >= 23 || environment == null) return null
        return scope.launch {
            if (!active || !analytics.enabled || !platform.isMainProcess()) return@launch
            try {
                // Restored preferences alone cannot prove that this device owns a legacy row.
                val id = legacyId() ?: return@launch
                if (active && analytics.enabled) emit(id)
            } catch (_: Exception) {
                report("Push legacy deletion unavailable")
            }
        }
    }
    fun collection(enabled: Boolean) = disk { withEngine { it?.collection(enabled) } }
    fun setJwt(userId: String, jwt: String) { withEngine { it?.setJwt(userId, jwt) } }
    fun identify(userId: String, jwt: String?): Deferred<HightouchPushIdentifyResult> = disk {
        withEngine(false) {
            it?.identify(userId, jwt) ?: CompletableDeferred(HightouchPushIdentifyResult.Unavailable(missingReason))
        }
    }

    suspend fun consent(
        pkid: String?, topicId: String, prepare: Boolean, status: HightouchPushSubscriptionStatus?,
        version: HightouchPushConsentVersion?, jwt: String?,
    ): HightouchPushSubscriptionResult {
        val current = withEngine { it }
        return current?.consent(pkid, topicId, prepare, status, version, jwt)
            ?: HightouchPushSubscriptionResult.Unavailable(
                if (!analytics.enabled) Reason.SDK_DISABLED else missingReason,
            )
    }

    suspend fun healthCheck(): String = environment?.takeIf { active && !off && analytics.enabled }
        ?.let { client.healthCheck(it) } ?: "Unavailable"

    val diagnostics get() = buildMap {
        put("apiLevel", Build.VERSION.SDK_INT.toString())
        put("mainProcess", platform.isMainProcess().toString())
        put("lastDecommission", lastDecommission?.outcome.orEmpty())
        put("safetyWorkAccepted", accepted.toString())
        val current = engine ?: return@buildMap
        put("slowestIntentWriteMillis", current.slowestWrite.toString())
        put("intentWritesOver200Millis", current.writesOver200Millis.toString())
        put("credential", current.credentialStatus)
        val view = current.state
        put("intentRevision", view.intent.revision.toString())
        put("intentDurable", view.durable.toString())
        put("intentStale", (!view.durable).toString())
        with(view.record) {
            put("environmentKey", environment.key)
            put("baseUrl", environment.baseUrl)
            put("deviceId", deviceId)
            put("generation", generation)
            put("phase", phase.name.lowercase())
            put("appliedRevision", appliedRevision.toString())
            put("credentialHealth", credentialHealth.toString())
            put("observedSuffix", observed?.token?.takeIf { it.length > 4 }?.takeLast(4).orEmpty())
            put("acknowledgedSuffix", ack?.suffix?.takeIf { observed?.token?.length ?: 0 > 4 }.orEmpty())
            put("barrier", barrier?.kind?.name.orEmpty())
            put("mustProbe", barrier?.mustProbe.toString())
            put("fastPathUsed", barrier?.fastPathUsed.toString())
            put("parked", barrier?.parked.toString())
            put("legacyCleanup", legacyCleanup.state)
            put("blocked", blocked.toString())
            put("retryFloors", floors.toString())
            snapshot?.let {
                put("stateSeq", it.stateSeq.toString())
                put("linkState", it.linkState)
                put("linkVersion", it.linkVersion.toString())
                put("tokenVersion", it.tokenVersion.toString())
                put("providerStatus", it.providerStatus)
                it.guestPaused?.let { paused -> put("guestPaused", paused.toString()) }
                put("linkVerified", it.linkVerified.toString())
            }
        }
    }

    private fun deactivate() {
        active = false
        if (mobile) analytics.setPushResumeListener(null)
        scope.cancel()
    }

    fun close() = synchronized(transition) {
        deactivate()
        engine?.close()
        MobileSafetyWorker.state = null
        EngineLock.resetForTesting()
        MobileApiClient.resetForTesting()
    }

    companion object {
        // Facade -> transition -> one store at a time. SQLite and Keystore cleanup
        // precede the final switch and do not block a host intent on this monitor.
        private val transition = Any()
        private val dispatcher by lazy {
            Executors.newSingleThreadExecutor { Thread(it, "hightouch-mobile-engine").apply { isDaemon = true } }
                .asCoroutineDispatcher()
        }
        private val epochs = AtomicLong()
        private val launchId = UUID.randomUUID().toString()

        fun open(
            context: Context, analytics: Analytics, config: HightouchPushConfig, previous: MobileBinding?,
            legacyId: () -> String?, cachedToken: () -> String?, saveToken: (String) -> Unit, resumeLegacy: () -> Unit,
        ): MobileBinding = disk {
            synchronized(transition) {
                val binding = MobileBinding(
                    context, analytics, config, legacyId, cachedToken, saveToken, resumeLegacy, previous != null,
                )
                previous?.deactivate()
                binding.resolve(previous)
                if (binding.mobile) {
                    // Logout and wipe can be journaled while the analytics kill switch is off.
                    analytics.setPushResumeListener {
                        binding.scope.launch { binding.wake() }
                    }
                }
                if (previous?.engine !== binding.engine) previous?.engine?.close()
                binding
            }
        }

        private inline fun <T> disk(block: () -> T): T {
            val old = StrictMode.allowThreadDiskWrites()
            return try { block() } finally { StrictMode.setThreadPolicy(old) }
        }
    }
}
