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
    private val client = MobileApiClient()
    private val main = Handler(Looper.getMainLooper())
    private val reports = mutableSetOf<String>()
    private var files: AndroidDurableFiles? = null
    private var unreadable: EnvironmentResolution.Unreadable? = null
    private var canMarkStale = false
    private var handoff: String? = null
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
    val linkState get() = engine?.state?.linkState ?: HightouchPushLinkState.Unavailable(
        unavailable ?: Reason.MOBILE_API_NOT_CONFIGURED,
    )
    val dataDeletionStatus get() = engine?.state?.deletion ?: HightouchPushDataDeletionStatus.Unavailable(
        unavailable ?: Reason.MOBILE_API_NOT_CONFIGURED,
    )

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
                ReadResult.Missing -> return
                ReadResult.Inaccessible -> {
                    val parent = requireNotNull(root.parentFile)
                    if (parent.parentFile?.list()?.contains(parent.name) == false ||
                        parent.list()?.contains(root.name) == false
                    ) return
                    return disable(Reason.CREDENTIAL_STORAGE)
                }
                else -> Unit
            }
        }
        if (!EngineLock.acquire(root)) return disable(Reason.UNSUPPORTED_PLATFORM)
        files = store
        val result = EnvironmentResolver(store).resolve(environment, analytics.dataCollectionEnabled) {
            BootstrapEvidence(legacyId(), cachedToken(), analytics.userId(), config.appId,
                analytics.configuration.writeKey, platform.freshInstall())
        }
        lastDecommission = (MobileIndexStore(store).read() as? ReadResult.Ok)?.value?.lastDecommission
        when (result) {
            EnvironmentResolution.Legacy -> {
                holdLegacy = false
                unavailable = null
            }
            is EnvironmentResolution.Unavailable -> {
                canMarkStale = !result.futureVersion
                disable(if (result.invalidConfiguration) Reason.INVALID_CONFIGURATION else Reason.CREDENTIAL_STORAGE)
            }
            is EnvironmentResolution.Unreadable -> {
                unreadable = result
                disable(Reason.DELETION_PENDING)
            }
            is EnvironmentResolution.Ready -> {
                unavailable = null
                holdLegacy = result.intent.decommission
                handoff = result.handoff
                recovery = result.recovery
                if (result.collectionOff && analytics.dataCollectionEnabled) analytics.dataCollectionEnabled = false
                val key = result.intent.environment.key
                val same = previous?.engine?.takeIf {
                    !holdLegacy && !it.state.leaving && it.state.intent.environment.key == key
                }
                if (same != null) {
                    same.host = host(key)
                    engine = same
                    return
                }
                val record = (result.record as? ReadResult.Ok)?.value ?: MobileRecord(result.intent.environment)
                val initial = if (result.handoff != null) record.copy(phase = Phase.REVOKED, deletion = result.handoff)
                    else record
                engine = MobileSyncEngine(
                    host(key), store, KeystoreInstallationStore(store, key, platform::unlocked), client,
                    clock, dispatcher, launchId, epochs.incrementAndGet(),
                    MobileState(result.intent, initial, result.durable), result.record == ReadResult.Corrupt,
                )
            }
        }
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
        val removed = MobileIndexStore(store).removeEnvironment(
            key, outcome, clock.now(), wipe,
            active = { active && platform.unlocked() },
            clearMessages = { HightouchMessages.clearLocalState(context) },
            deleteCredential = { KeystoreInstallationStore(store, key, platform::unlocked).delete() },
            pendingWipe = { engine?.state?.wipe == true },
        )
        if (!removed) return false
        if (outcome !in setOf("confirmed", "no_server_record")) report("Push decommission failed")
        if (recovery) post { config.authHandler?.onInstallationReset(HightouchPushInstallationResetReason.CREDENTIAL_LOST) }
        unreadable = null
        engine?.close()
        engine = null
        if (active) {
            resolve()
            post {
                if (active) {
                    start(null)
                    if (!mobile && !holdLegacy) resumeLegacy()
                }
            }
        }
        return true
    }

    fun start(preInitToken: String?) {
        if (!active) return
        val current = engine
        MobileSafetyWorker.state = {
            val value = engine
            SafetyState(analytics.enabled, value?.pending == true, value?.waitMillis ?: 0L) { value?.safetyWake() }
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
        val broken = unreadable
        if (broken != null && Build.VERSION.SDK_INT >= 23) {
            CoroutineScope(dispatcher).launch { remove(broken.key, "state_unreadable", broken.hostWipeRequested) }
        }
        if (current == null) return
        if (current.state.inboxFence != null) fenceAt = current.state.inboxFence!! to clock.now()
        if (handoff != null) {
            CoroutineScope(dispatcher).launch {
                val store = files ?: return@launch
                if (!active || !MobileRecordStore(store, current.state.intent.environment.key).write(current.state.record) ||
                    !MobileIndexStore(store).completeHandoff()
                ) return@launch
                handoff = null
                current.start()
            }
        } else current.start(preInitToken?.takeIf { mobile && !holdLegacy })
    }

    private fun inboxScope(): MobileInboxScope {
        val view = engine?.state?.takeIf { active && !it.leaving } ?: return MobileInboxScope(null)
        val age = fenceAt?.takeIf { it.first == view.inboxFence }?.second?.age(clock.now())
        return MobileInboxScope(view.session?.userId, view.record.observed?.token, view.inboxFence, age)
    }

    private fun recover(wipe: Boolean? = null) {
        if (!active || unavailable != Reason.CREDENTIAL_STORAGE || !platform.unlocked()) return
        disk {
            resolve()
            if (engine == null && canMarkStale && wipe != null) {
                val store = files ?: return@disk
                val keys = (store.list("") as? ReadResult.Ok)?.value ?: return@disk
                for (key in keys.filter(environmentKeyPattern::matches)) IntentStore(store, key).markStale(wipe)
            }
        }
        if (!off) post { start(null) }
    }

    fun foreground() { recover(); engine?.foreground() }
    fun wake() { recover(); engine?.wake() }
    fun provider(token: String, explicit: Boolean) {
        recover()
        if (active && !holdLegacy && platform.unlocked()) engine?.provider(token, explicit)
    }
    fun logout() = disk { recover(false); engine?.logout() }
    fun wipe() = disk { recover(true); engine?.wipe() }
    fun withLegacyWipeEvidence(emit: (String) -> Unit): Job? {
        if (Build.VERSION.SDK_INT >= 23 || environment == null) return null
        return CoroutineScope(dispatcher).launch {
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
    fun collection(enabled: Boolean) = disk { recover(); engine?.collection(enabled) }
    fun setJwt(userId: String, jwt: String) { recover(); engine?.setJwt(userId, jwt) }
    fun identify(userId: String, jwt: String?): Deferred<HightouchPushIdentifyResult> = disk {
        recover(false)
        engine?.identify(userId, jwt) ?: CompletableDeferred(
            HightouchPushIdentifyResult.Unavailable(unavailable ?: Reason.MOBILE_API_NOT_CONFIGURED),
        )
    }

    suspend fun consent(
        pkid: String?, topicId: String, prepare: Boolean, status: HightouchPushSubscriptionStatus?,
        version: HightouchPushConsentVersion?, jwt: String?,
    ): HightouchPushSubscriptionResult {
        recover()
        return engine?.consent(pkid, topicId, prepare, status, version, jwt)
            ?: HightouchPushSubscriptionResult.Unavailable(
                if (!analytics.enabled) Reason.SDK_DISABLED else unavailable ?: Reason.MOBILE_API_NOT_CONFIGURED,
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
                put("guestPaused", it.guestPaused.toString())
                put("linkVerified", it.linkVerified.toString())
            }
        }
    }

    fun close() {
        active = false
        engine?.close()
        MobileSafetyWorker.state = null
        EngineLock.resetForTesting()
        MobileApiClient.resetForTesting()
    }

    companion object {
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
            val binding = MobileBinding(
                context, analytics, config, legacyId, cachedToken, saveToken, resumeLegacy, previous != null,
            )
            previous?.active = false
            try {
                binding.resolve(previous)
            } catch (_: Exception) {
                binding.disable(Reason.CREDENTIAL_STORAGE)
            }
            if (previous?.engine !== binding.engine) previous?.engine?.close()
            binding
        }

        private inline fun <T> disk(block: () -> T): T {
            val old = StrictMode.allowThreadDiskWrites()
            return try { block() } finally { StrictMode.setThreadPolicy(old) }
        }
    }
}
