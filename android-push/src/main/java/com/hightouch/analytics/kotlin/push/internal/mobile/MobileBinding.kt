package com.hightouch.analytics.kotlin.push.internal.mobile

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StrictMode
import com.google.firebase.messaging.FirebaseMessaging
import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.core.InternalHightouchApi
import com.hightouch.analytics.kotlin.core.reportInternalError
import com.hightouch.analytics.kotlin.push.*
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason as Reason
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileApiClient
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.ConsentCoordinator
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.MobileSyncEngine
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.State
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.KeystoreInstallationStore
import com.hightouch.analytics.kotlin.push.internal.mobile.state.AndroidDurableFiles
import com.hightouch.analytics.kotlin.push.internal.mobile.state.ReadResult
import com.hightouch.analytics.kotlin.push.messages.HightouchMessages
import com.hightouch.analytics.kotlin.push.messages.internal.MobileInboxScope
import java.util.concurrent.Executors
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject

/** A binding owns all work for one initialization. Old environments reconcile to deletion
 * independently; they never consume the active environment's identity, JWT or FCM token. */
@OptIn(InternalHightouchApi::class)
internal class MobileBinding private constructor(
    private val context: Context,
    private val analytics: Analytics,
    private val config: HightouchPushConfig,
    private val cachedToken: () -> String?,
    private val saveToken: (String) -> Unit,
    private val replacing: Boolean,
) {
    val mobile = config.mobileRegion != null || config.mobileBaseUrl != null
    private val environment = MobileEnvironment.from(config)
    private val platform = MobilePlatform(context)
    private val client = MobileApiClient()
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    @Volatile private var engine: MobileSyncEngine? = null
    @Volatile private var leaving = emptyList<MobileSyncEngine>()
    @Volatile private var unavailable: Reason? = null
    @Volatile private var accepted: Boolean? = null
    private val reason get() = unavailable ?: Reason.MOBILE_API_NOT_CONFIGURED
    val off get() = unavailable != null
    val userId get() = engine?.state?.user
    val deviceId get() = engine?.state?.deviceId
    val linkState get() = engine?.state?.linkState ?: HightouchPushLinkState.Unavailable(reason)
    val dataDeletionStatus get() = engine?.state?.deletionStatus ?: HightouchPushDataDeletionStatus.Unavailable(reason)

    private fun report(message: String) {
        main.post { runCatching { analytics.reportInternalError(IllegalStateException(message)) } }
    }

    private fun host(active: Boolean) = MobileHost(
        enabled = { scope.isActive && analytics.enabled && platform.unlocked() },
        collection = { active && analytics.dataCollectionEnabled },
        metadata = { DeviceMetadata.current(context) },
        heartbeatMillis = config.tokenUploadIntervalMillis,
        auth = config.authHandler.takeIf { active },
        post = { task -> main.post { if (scope.isActive) runCatching { task() }.onFailure { report("Push callback failed") } } },
        report = ::report,
        saveToken = { if (active && scope.isActive && platform.unlocked()) saveToken(it) },
        fetch = { callback ->
            try {
                FirebaseMessaging.getInstance().token.addOnSuccessListener { if (scope.isActive && it != null) callback(it) }
            } catch (_: IllegalStateException) {
                // Apps without a default FirebaseApp can still forward onNewToken.
            }
        },
        enqueue = { replace ->
            MobileSafetyWorker.enqueue(context, replace) {
                accepted = it
                if (!it) report("Push safety work unavailable")
            }
        },
        fenceChanged = { if (active) main.post { if (scope.isActive) HightouchMessages.mobileFenceDidChange() } },
    )

    @Synchronized
    private fun resolve() {
        if (!scope.isActive) return
        if (mobile && environment == null) { unavailable = Reason.INVALID_CONFIGURATION; return }
        if (Build.VERSION.SDK_INT < 23 || !platform.isMainProcess()) {
            if (mobile) unavailable = Reason.UNSUPPORTED_PLATFORM
            return
        }
        unavailable = Reason.CREDENTIAL_STORAGE
        val files = AndroidDurableFiles(platform.root() ?: return)
        fun build(initial: State, active: Boolean) = MobileSyncEngine(
            host(active), files, KeystoreInstallationStore(files, initial.env.key, platform::unlocked),
            client, System::currentTimeMillis, dispatcher, initial,
        )
        try {
            if (environment != null) {
                cachedToken() // open preferences under the same StrictMode allowance as the state file
                if (!files.mkdir(environment.key)) return
                val state = State.read(files, environment)
                if (state.collectionOff) analytics.dataCollectionEnabled = false
                engine = build(state, true)
            }
            val directories = (files.list("") as? ReadResult.Ok)?.value.orEmpty()
            leaving = directories.mapNotNull { key ->
                if (key == environment?.key || !key.matches(Regex("[0-9a-f]{32}"))) return@mapNotNull null
                val old = (State.load(files, key) as? ReadResult.Ok)?.value ?: return@mapNotNull null
                if (old.deviceId == null && !old.wipe) return@mapNotNull null
                // Leaving a region isn't a host opt-out if the app later returns to it.
                build(old, false).also { if (!old.wipe) it.wipe(disableCollection = false) }
            }
            unavailable = null
        } catch (_: Exception) {
            report("Push storage unavailable")
        }
    }

    fun start(preInitToken: String?) {
        if (!scope.isActive) return
        MobileSafetyWorker.state = ::safetyState
        val messages = config.messages
        when {
            mobile && off -> HightouchMessages.tearDown()
            messages == null -> if (mobile || replacing) HightouchMessages.tearDown()
            !mobile -> HightouchMessages.initialize(analytics, context, messages)
            else -> HightouchMessages.initialize(analytics, context, messages) {
                engine?.takeIf { scope.isActive }?.inboxScope() ?: MobileInboxScope(null)
            }
        }
        leaving.forEach { it.start() }
        engine?.start(preInitToken)
    }

    @Synchronized
    private fun current(): MobileSyncEngine? {
        if (!scope.isActive) return null
        if (unavailable == Reason.CREDENTIAL_STORAGE && platform.unlocked()) {
            disk { resolve() }
            if (!off) main.post { start(null) }
        }
        return engine
    }

    private fun safetyState(): SafetyState {
        val pending = (leaving + listOfNotNull(engine)).filter { it.pending }
        val unavailable = unavailable == Reason.CREDENTIAL_STORAGE || !platform.unlocked()
        return SafetyState(analytics.enabled, unavailable || pending.isNotEmpty(),
            if (unavailable) Long.MAX_VALUE else pending.minOfOrNull { it.waitMillis } ?: 0L) {
            current()?.safetyWake()
            leaving.forEach { it.safetyWake() }
        }
    }

    fun foreground() {
        current()?.foreground()
        leaving.forEach { it.foreground() }
    }
    fun wake() { current()?.wake() }
    fun provider(token: String, explicit: Boolean) { current()?.provider(token, explicit) }
    fun logout() = disk { current()?.logout() }
    fun wipe() = disk { current()?.wipe() }
    fun collection(enabled: Boolean) = disk { current()?.collection(enabled) }
    fun setJwt(userId: String, jwt: String) = disk { current()?.setJwt(userId, jwt) }
    fun identify(userId: String, jwt: String?): Deferred<HightouchPushIdentifyResult> = disk {
        current()?.identify(userId, jwt) ?: CompletableDeferred(HightouchPushIdentifyResult.Unavailable(reason))
    }

    suspend fun consent(
        operation: suspend (ConsentCoordinator) -> HightouchPushSubscriptionResult,
    ) = current()?.let { operation(it.subscriptions) }
        ?: HightouchPushSubscriptionResult.Unavailable(if (!analytics.enabled) Reason.SDK_DISABLED else reason)

    suspend fun healthCheck(): String = environment?.takeIf { scope.isActive && !off && analytics.enabled }
        ?.let { client.healthCheck(it) } ?: "Unavailable"

    val diagnostics get() = buildMap {
        put("apiLevel", Build.VERSION.SDK_INT.toString())
        put("mainProcess", platform.isMainProcess().toString())
        put("safetyWorkAccepted", accepted.toString())
        val current = engine ?: return@buildMap
        put("credential", current.credentialStatus)
        with(current.state) {
            put("environmentKey", env.key)
            put("baseUrl", env.baseUrl)
            put("deviceId", deviceId.orEmpty())
            put("phase", if (server != null) "confirmed" else "unconfirmed")
            val suffix = current.token?.takeIf { it.length > 4 }?.takeLast(4).orEmpty()
            put("observedSuffix", suffix)
            if (current.token?.let(MobileHash::sha256) == ack?.tokenHash) put("acknowledgedSuffix", suffix)
            put("inFlight", inFlight?.op?.name.orEmpty())
            put("retryFloors", retryAt.toString())
            server?.let {
                put("stateSeq", it.stateSeq.toString())
                put("linkState", it.linkState.wire)
                put("linkVersion", it.linkVersion.toString())
                put("tokenVersion", it.tokenVersion.toString())
                put("providerStatus", it.providerStatus.wire)
                put("linkVerified", it.linkVerified.toString())
            }
        }
    }

    @Synchronized
    private fun deactivate() {
        analytics.setPushResumeListener(null)
        scope.cancel()
        engine?.close()
        leaving.forEach { it.close() }
    }

    fun close() {
        deactivate()
        MobileSafetyWorker.state = null
        MobileApiClient.resetForTesting()
    }

    companion object {
        private val dispatcher by lazy {
            Executors.newSingleThreadExecutor { Thread(it, "hightouch-mobile-engine").apply { isDaemon = true } }
                .asCoroutineDispatcher()
        }

        fun open(
            context: Context, analytics: Analytics, config: HightouchPushConfig, previous: MobileBinding?,
            cachedToken: () -> String?, saveToken: (String) -> Unit,
        ): MobileBinding = disk {
            previous?.deactivate()
            val binding = MobileBinding(context, analytics, config, cachedToken, saveToken, previous != null)
            binding.resolve()
            if (binding.mobile || binding.leaving.isNotEmpty()) analytics.setPushResumeListener {
                binding.scope.launch { binding.foreground() }
            }
            binding
        }

        private inline fun <T> disk(block: () -> T): T {
            val old = StrictMode.allowThreadDiskWrites()
            return try { block() } finally { StrictMode.setThreadPolicy(old) }
        }
    }
}

/** Side effects supplied by the current facade binding. Tests drive the engine without Android. */
internal class MobileHost(
    val enabled: () -> Boolean,
    val collection: () -> Boolean,
    val metadata: () -> JsonObject,
    val heartbeatMillis: Long,
    val auth: HightouchPushAuthHandler?,
    val post: (() -> Unit) -> Unit,
    val report: (String) -> Unit,
    val saveToken: (String) -> Unit,
    val fetch: ((String) -> Unit) -> Unit,
    val enqueue: (Boolean) -> Unit,
    val fenceChanged: () -> Unit,
)
