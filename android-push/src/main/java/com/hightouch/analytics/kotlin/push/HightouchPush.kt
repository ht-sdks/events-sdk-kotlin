package com.hightouch.analytics.kotlin.push

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.google.firebase.messaging.FirebaseMessaging
import com.hightouch.analytics.kotlin.push.internal.CustomDataJson
import com.hightouch.analytics.kotlin.push.internal.DeviceIdPlugin
import com.hightouch.analytics.kotlin.push.internal.DeviceIdStore
import com.hightouch.analytics.kotlin.push.internal.OsNotificationPermission
import com.hightouch.analytics.kotlin.push.internal.PushPreferences
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileBinding
import com.hightouch.analytics.kotlin.push.internal.mobile.MobilePlatform
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import com.hightouch.analytics.kotlin.push.messages.HightouchMessages
import com.hightouch.analytics.kotlin.android.Analytics as AndroidAnalytics
import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.core.InternalHightouchApi
import com.hightouch.analytics.kotlin.core.emptyJsonObject
import com.hightouch.analytics.kotlin.core.platform.plugins.setDeviceToken
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Main entry point for the Hightouch push SDK.
 *
 * Call [initialize] at startup, [identify] on sign-in and [logout] on sign-out. With a
 * [HightouchPushConfig.mobileRegion] these calls update the Mobile installation independently
 * of analytics. Without a region the SDK retains the legacy analytics token events.
 */
@OptIn(InternalHightouchApi::class)
object HightouchPush {

    private const val TAG = "HightouchPush"

    private val notConfigured = HightouchPushUnavailableReason.MOBILE_API_NOT_CONFIGURED
    private val callbacks = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Writers serialize intent and analytics changes on this object. Getters never wait for
    // an intent write, and a missing Mobile ID must never fall back to a legacy ID.
    private data class Snapshot(
        val context: Context,
        val config: HightouchPushConfig,
        val route: CepRoute,
        val binding: MobileBinding,
        val preferences: Lazy<PushPreferences>,
        val localUserId: String?,
    ) {
        val analytics get() = route.analytics
        val prefs get() = preferences.value
        override fun toString() = "PushSnapshot"
    }

    // Both initialize overloads reduce the host context to applicationContext before publication.
    @SuppressLint("StaticFieldLeak")
    @Volatile private var snapshot: Snapshot? = null
    private var preInitToken: String? = null
    private var warnedLegacy = false
    private var warnedSecondaryIdentity = false
    private var legacyStore: DeviceIdStore? = null
    @Volatile private var _lifecycleObserver: DefaultLifecycleObserver? = null
    @Volatile private var _activityResumeCallbacks: Application.ActivityLifecycleCallbacks? = null
    private var _activityResumeApplication: Application? = null

    /** The desired user. Use [linkState] for the server-confirmed state. */
    @JvmStatic
    val userId: String?
        get() = snapshot?.let {
            if (it.binding.mobile && !it.binding.off) it.binding.userId else it.localUserId
        }

    /** The stable anonymous id from the underlying analytics instance. */
    @JvmStatic
    val anonymousId: String
        get() = requireSnapshot().analytics.anonymousId()

    /**
     * The most recently registered FCM token, or null if none has been delivered. Useful for
     * sample / debug apps that want to display the token so a developer can send a test push.
     */
    @JvmStatic
    val fcmToken: String?
        get() = snapshot?.let {
            // Mobile warms preferences during resolution. Never open them from this getter.
            if (it.binding.mobile && (it.binding.off || !it.preferences.isInitialized())) null else it.prefs.token
        }

    /** Current Mobile registration and link state. */
    @JvmStatic
    val linkState: HightouchPushLinkState
        get() = mobileBinding?.linkState ?: HightouchPushLinkState.Unavailable(notConfigured)

    /** Progress and outcome of the last Mobile [wipeData] request. */
    @JvmStatic
    val dataDeletionStatus: HightouchPushDataDeletionStatus
        get() = mobileBinding?.dataDeletionStatus ?: HightouchPushDataDeletionStatus.Unavailable(notConfigured)

    /**
     * Intent extra (a JSON object string) carrying the push payload's `customData`, attached to
     * the launcher intent when a tap opens the host app. Read it with [getCustomData].
     */
    const val EXTRA_CUSTOM_DATA: String = "com.hightouch.analytics.kotlin.push.customData"

    /**
     * Returns the marketer-defined `customData` from a launch intent the SDK started in response
     * to a notification tap (open-app behavior), or null if the intent carries none. Call from
     * the launched activity (e.g. `getCustomData(intent)` in `onCreate`/`onNewIntent`) to route
     * based on campaign data. Mirrors iOS exposing `customData`.
     */
    @JvmStatic
    fun getCustomData(intent: Intent): Map<String, String>? =
        CustomDataJson.decode(intent.getStringExtra(EXTRA_CUSTOM_DATA))

    /**
     * Initialize with a write key. The SDK creates an internal [Analytics] instance.
     * Use this if the host app is not already using Hightouch Analytics.
     */
    @JvmStatic
    fun initialize(context: Context, writeKey: String, config: HightouchPushConfig) {
        val appContext = context.applicationContext
        val analytics = AndroidAnalytics(writeKey, appContext) {
            dataCollectionEnabledByDefault = config.dataCollectionEnabledByDefault
        }
        initInternal(analytics, config, appContext)
    }

    /**
     * Initialize with an existing [Analytics] instance. Use this if the host app already uses
     * Hightouch Analytics — all push events go through the provided instance, no second
     * pipeline is created.
     *
     * Host apps using Analytics+Push should always go through [HightouchPush.identify]
     * (not `analytics.identify`) so token re-registration on login is not skipped.
     *
     * The provided instance already exists, so a data-collection default of false must be set on
     * its `Configuration`; otherwise events it tracked before this call would have been collected.
     *
     * @throws IllegalArgumentException if [config] turns data collection off by default but the
     *   [analytics] configuration does not.
     */
    @JvmStatic
    fun initialize(analytics: Analytics, config: HightouchPushConfig) {
        val appContext = (analytics.configuration.application as? Context)?.applicationContext
            ?: error(
                "[HightouchPush] Provided Analytics has no application context configured."
            )
        require(
            config.dataCollectionEnabledByDefault ||
                !analytics.configuration.dataCollectionEnabledByDefault
        ) {
            "[HightouchPush] HightouchPushConfig turns data collection off by default, but the " +
                "provided Analytics was created with it on, so it may already have collected " +
                "events. Set Configuration.dataCollectionEnabledByDefault = false when creating " +
                "the Analytics instance."
        }
        initInternal(analytics, config, appContext)
    }

    private fun initInternal(analytics: Analytics, config: HightouchPushConfig, appContext: Context) {
        // Do not open credential-encrypted preferences or the legacy file just to decide
        // whether this process can participate. Bind the callbacks to this initialization.
        val prefs = lazy { PushPreferences(appContext) }
        val binding: MobileBinding
        val pending: String?
        synchronized(this) {
            binding = MobileBinding.open(
                context = appContext,
                analytics = analytics,
                config = config,
                previous = mobileBinding,
                legacyId = { DeviceIdStore(appContext).readExisting() },
                cachedToken = { prefs.value.token },
                saveToken = { prefs.value.token = it },
                resumeLegacy = { fetchCurrentFcmToken() },
            )
            val id: () -> String? = if (binding.mobile) {
                { binding.deviceId }
            } else {
                if (!warnedLegacy) {
                    warnedLegacy = true
                    Log.w(TAG, "Push on current Hightouch backends requires mobileRegion.")
                }
                val store = legacyStore ?: DeviceIdStore(appContext).also { legacyStore = it }
                store.getOrCreate()
                store::getOrCreate
            }
            val route = CepRoute(analytics, config.appId, id)
            snapshot = Snapshot(appContext, config, route, binding, prefs, analytics.userId())
            val plugin = analytics.find(DeviceIdPlugin::class)
            if (plugin == null) analytics.add(DeviceIdPlugin(binding.mobile, id))
            else plugin.rebind(binding.mobile, id)
            if (!binding.mobile) prefs.value.token?.let { analytics.setDeviceToken(it) }
            pending = if (binding.mobile) preInitToken else null
            preInitToken = null
            registerForegroundHeartbeat()
            registerActivityResumeCheck(appContext)
        }
        // start also rebinds messages. Never enter the messages coordinator under our monitor.
        if (binding !== mobileBinding) return
        binding.start(pending)
        if (!binding.mobile && !binding.holdLegacy) fetchCurrentFcmToken(binding)
    }

    // The Android 13+ permission dialog pauses the activity without triggering a new process onStart.
    private fun registerActivityResumeCheck(appContext: Context) {
        if (_activityResumeCallbacks != null) return
        val application = appContext as? Application ?: run {
            Log.w(
                TAG,
                "Application context unavailable; notification permission changes are reported " +
                    "on push receipt and refreshNotificationPermission() only.",
            )
            return
        }
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                refreshNotificationPermission()
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        application.registerActivityLifecycleCallbacks(callbacks)
        _activityResumeCallbacks = callbacks
        _activityResumeApplication = application
    }

    /**
     * Observe app foreground transitions so the token-upload heartbeat also fires when a
     * long-lived process is brought back to the foreground past the TTL — not only on cold start.
     * Only legacy uploads go through [shouldUploadToken].
     *
     * Idempotent — only the first call registers. Registration is posted to the main thread
     * because [ProcessLifecycleOwner] requires it, regardless of which thread called [initialize].
     */
    private fun registerForegroundHeartbeat() {
        if (_lifecycleObserver != null) return
        val observer = object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                val binding = mobileBinding ?: return
                binding.foreground()
                if (!binding.mobile && !binding.holdLegacy) fetchCurrentFcmToken(binding)
            }
        }
        _lifecycleObserver = observer
        Handler(Looper.getMainLooper()).post {
            if (_lifecycleObserver === observer) ProcessLifecycleOwner.get().lifecycle.addObserver(observer)
        }
    }

    /** Legacy only. Mobile fetches carry engine-specific observation and retirement epochs. */
    private fun fetchCurrentFcmToken(binding: MobileBinding? = mobileBinding) {
        val current = snapshot ?: return
        if (current.binding !== binding || current.binding.mobile || current.binding.holdLegacy) return
        val messaging = try {
            FirebaseMessaging.getInstance()
        } catch (_: IllegalStateException) {
            // The default FirebaseApp isn't initialized — e.g. no google-services config, or
            // credentials are supplied at runtime and FirebaseApp.initializeApp hasn't run yet.
            // Don't crash the host app; onNewToken will deliver the token once Firebase is up.
            Log.w(TAG, "FirebaseApp not initialized; skipping FCM token fetch")
            return
        }
        val tokenAtFetchStart = current.prefs.token
        messaging.token
            .addOnSuccessListener { token ->
                if (!token.isNullOrBlank()) registerFetchedTokenIfDue(token, tokenAtFetchStart, binding)
            }
            .addOnFailureListener {
                Log.w(TAG, "Failed to fetch FCM token on init")
            }
    }

    /**
     * Gate for tokens delivered by an async token fetch. The fetched value is a snapshot: if a
     * different token was registered while the fetch was in flight (an `onNewToken` rotation),
     * the snapshot may be *older* than what we already hold, and the direction-blind inequality
     * in [shouldUploadToken] would re-register the dead token. Drop the snapshot instead — the
     * next fetch (foreground/cold start) re-syncs if anything was missed.
     */
    @VisibleForTesting
    @JvmSynthetic
    internal fun registerFetchedTokenIfDue(
        token: String,
        tokenAtFetchStart: String?,
        binding: MobileBinding? = mobileBinding,
    ) {
        observeToken(token, TokenSource.LEGACY_FETCH, binding, tokenAtFetchStart)
    }

    @VisibleForTesting
    internal fun registerIfDue(token: String): Boolean = observeToken(token, TokenSource.CACHE)

    /** Register an FCM token just obtained from Firebase. Do not pass a cached token here. */
    @JvmStatic
    fun register(token: String) {
        onProviderToken(token, explicit = true)
    }

    @JvmSynthetic
    internal fun onProviderToken(token: String, explicit: Boolean = false) {
        observeToken(token, if (explicit) TokenSource.HOST else TokenSource.FCM)
    }

    private enum class TokenSource { HOST, FCM, CACHE, LEGACY_FETCH }

    private fun observeToken(
        token: String,
        source: TokenSource,
        fetchBinding: MobileBinding? = null,
        tokenAtFetchStart: String? = null,
    ): Boolean {
        val current: Snapshot
        synchronized(this) {
            current = snapshot ?: run {
                check(source != TokenSource.HOST) { "[HightouchPush] Call initialize() before register()." }
                if (source == TokenSource.FCM && MobileValidation.token(token)) preInitToken = token
                return false
            }
            val binding = current.binding
            if (binding.mobile) {
                when (source) {
                    TokenSource.FCM, TokenSource.HOST -> binding.provider(token, source == TokenSource.HOST)
                    TokenSource.CACHE -> binding.wake()
                    TokenSource.LEGACY_FETCH -> Unit
                }
                return false
            }
            if (source == TokenSource.LEGACY_FETCH &&
                (binding !== fetchBinding || current.prefs.token != tokenAtFetchStart)
            ) return false
            val changed = token != current.prefs.token
            if (!current.registerLegacy(token, force = source == TokenSource.HOST)) return false
            if (!changed || current.localUserId == null ||
                !current.analytics.enabled || !current.analytics.dataCollectionEnabled
            ) return true
        }
        // A launch sync that ran before this token arrived needs to be retried.
        if (snapshot === current && HightouchMessages.isInitialized) {
            current.analytics.flush()
            HightouchMessages.deviceTokenDidChange()
        }
        return true
    }

    // A backwards clock change must not suppress the heartbeat until the clock catches up.
    @VisibleForTesting
    internal fun shouldUploadToken(
        incomingToken: String,
        lastUploadedToken: String?,
        lastUploadedAtMillis: Long,
        nowMillis: Long,
        intervalMillis: Long,
        permissionChanged: Boolean,
    ): Boolean =
        incomingToken != lastUploadedToken ||
            permissionChanged ||
            nowMillis < lastUploadedAtMillis ||
            (nowMillis - lastUploadedAtMillis) >= intervalMillis

    /** Called under the facade monitor; never promotes a cached token to provider evidence. */
    private fun Snapshot.registerLegacy(token: String, force: Boolean): Boolean {
        if (binding.mobile) return false
        if (!force && (!analytics.enabled || !analytics.dataCollectionEnabled) && token == prefs.token) {
            return false
        }
        val permission = OsNotificationPermission.read(context)
        if (!force && !shouldUploadToken(
                incomingToken = token,
                lastUploadedToken = prefs.token,
                lastUploadedAtMillis = prefs.lastUploadedAtMillis,
                nowMillis = System.currentTimeMillis(),
                intervalMillis = config.tokenUploadIntervalMillis,
                permissionChanged = permission.wireValue != prefs.lastReportedNotificationPermission,
            )
        ) return false
        prefs.token = token
        analytics.setDeviceToken(token)
        if (binding.holdLegacy) {
            // Resume through the normal fetch gate after decommission, even for the same token.
            prefs.lastUploadedAtMillis = 0L
            prefs.lastReportedNotificationPermission = null
            return false
        }
        // User info is applied to events asynchronously; stamp the userId captured now so a
        // concurrent identify/reset can't attribute this event to the wrong user.
        val capturedUserId = localUserId
        CepEventTracking.track(
            name = CepEventTracking.PUSH_TOKEN_EVENTS,
            properties = buildJsonObject {
                put("provider_event_type", CepEventTracking.TOKEN_REGISTERED)
                put("token", token)
                put("platform", "android")
                permission.let { put(OsNotificationPermission.PROPERTY, it.wireValue) }
            },
            enrichment = { event ->
                event?.also { e -> e.userId = capturedUserId.orEmpty() }
            },
        )
        if (analytics.enabled && analytics.dataCollectionEnabled) {
            prefs.lastUploadedAtMillis = System.currentTimeMillis()
            prefs.lastReportedNotificationPermission = permission.wireValue
        } else {
            // Retry on the next heartbeat because analytics dropped the event.
            prefs.lastUploadedAtMillis = 0L
            prefs.lastReportedNotificationPermission = null
        }
        return true
    }

    /** Sign in locally and request the push link without waiting for confirmation. */
    @JvmStatic
    @JvmOverloads
    fun identify(userId: String, traits: JsonObject = emptyJsonObject) {
        val next = synchronized(this) {
            val current = requireSnapshot()
            if (current.binding.mobile) {
                current.identifyMobile(userId, traits, null)
                return
            }
            val changed = current.localUserId != userId
            if (changed) current.logoutLegacy()
            val updated = current.copy(localUserId = userId)
            snapshot = updated
            updated.analytics.identify(userId, traits)
            val uploaded = updated.prefs.token?.let { updated.registerLegacy(it, force = changed) } == true
            if (uploaded && updated.analytics.enabled && updated.analytics.dataCollectionEnabled) {
                updated.analytics.flush()
            }
            updated
        }
        if (snapshot === next) HightouchMessages.identityDidChange()
    }

    /** Called under the facade monitor. Only an unavailable binding can be in another process. */
    private fun Snapshot.warnIfSecondaryProcess() {
        if (!warnedSecondaryIdentity && binding.off && !MobilePlatform(context).isMainProcess()) {
            warnedSecondaryIdentity = true
            Log.w(TAG, "Call push identify, logout and wipeData in the main process.")
        }
    }

    /** Caller holds the monitor. Validate both inputs before changing either identity. */
    private fun Snapshot.identifyMobile(
        userId: String,
        traits: JsonObject,
        jwt: String?,
    ): Deferred<HightouchPushIdentifyResult> {
        warnIfSecondaryProcess()
        if (!MobileValidation.userId(userId)) {
            return CompletableDeferred(HightouchPushIdentifyResult.Unavailable(HightouchPushUnavailableReason.INVALID_USER_ID))
        }
        if (jwt != null && !MobileValidation.jwt(jwt)) {
            return CompletableDeferred(HightouchPushIdentifyResult.AuthenticationFailed(HightouchPushJwtError.INVALID))
        }
        val previous = binding.userId
        val result = binding.identify(userId, jwt)
        // A new link-intent replaces the previous link. Public logout would cancel this session.
        if ((previous != null && previous != userId) || (localUserId != null && localUserId != userId)) {
            analytics.reset()
        }
        analytics.identify(userId, traits)
        snapshot = copy(localUserId = userId)
        binding.wake()
        return result
    }

    /** Supply a JWT for the current push session. The JWT is kept in memory only. */
    @JvmStatic
    fun setJwt(userId: String, jwt: String): Unit = synchronized(this) {
        val binding = mobileBinding ?: return
        if (binding.mobile) binding.setJwt(userId, jwt)
    }

    /** Sign in and wait for the first Mobile link result. Pass null to use the auth handler. */
    @JvmSynthetic
    suspend fun identify(userId: String, jwt: String?): HightouchPushIdentifyResult =
        identify(userId, emptyJsonObject, jwt)

    /** Cancelling the wait does not undo the sign-in or cancel the engine's work. */
    @JvmSynthetic
    suspend fun identify(userId: String, traits: JsonObject, jwt: String?): HightouchPushIdentifyResult {
        currentCoroutineContext().ensureActive()
        val result = synchronized(this) {
            val current = snapshot
            if (current == null || !current.binding.mobile) {
                return HightouchPushIdentifyResult.Unavailable(notConfigured)
            }
            current.identifyMobile(userId, traits, jwt)
        }
        return result.await()
    }

    @JvmStatic
    fun identify(
        userId: String,
        jwt: String?,
        callback: HightouchPushCallback<HightouchPushIdentifyResult>,
    ) = identify(userId, emptyJsonObject, jwt, callback)

    @JvmStatic
    fun identify(
        userId: String,
        traits: JsonObject,
        jwt: String?,
        callback: HightouchPushCallback<HightouchPushIdentifyResult>,
    ) = deliver(callback) { identify(userId, traits, jwt) }

    /** Reset local identity and request an unlink, including while collection is paused. */
    @JvmStatic
    fun logout(): Unit = synchronized(this) {
        val current = snapshot ?: return
        if (!current.binding.mobile) return current.logoutLegacy()
        current.warnIfSecondaryProcess()
        val reset = current.binding.userId != null || current.localUserId != null || current.analytics.userId() != null
        current.binding.logout()
        if (reset) current.clearLocalUser()
        current.binding.wake()
    }

    private fun Snapshot.logoutLegacy() {
        val outgoingUserId = localUserId ?: return
        // Capture identity before reset(): reset swaps in a new anonymousId immediately, while
        // the event is attributed asynchronously — without the explicit stamp below, the
        // "disabled" event usually lands under the post-reset anonymous user.
        val outgoingAnonymousId = analytics.anonymousId()
        if (!binding.holdLegacy) prefs.token?.let { token ->
            CepEventTracking.track(
                name = CepEventTracking.PUSH_TOKEN_EVENTS,
                properties = buildJsonObject {
                    put("provider_event_type", CepEventTracking.TOKEN_DISABLED)
                    put("token", token)
                    put("userId", outgoingUserId)
                    OsNotificationPermission.read(context).let {
                        put(OsNotificationPermission.PROPERTY, it.wireValue)
                    }
                },
                enrichment = { event ->
                    event?.also {
                        it.userId = outgoingUserId
                        it.anonymousId = outgoingAnonymousId
                    }
                },
            )
        }
        clearLocalUser()
    }

    private fun Snapshot.clearLocalUser() {
        snapshot = copy(localUserId = null)
        analytics.reset()
    }

    /**
     * Turn data collection off, ask Hightouch to delete this device's record, and log the user
     * out locally. Use it when the user asks for their data to be removed; use
     * [setDataCollectionEnabled] with `false` to only pause collection and keep the user.
     *
     * In Mobile mode the obligation survives restarts; see [dataDeletionStatus]. Re-enrollment
     * requires collection to be enabled again and a fresh provider token. Legacy mode keeps the
     * device ID and uses the legacy deleted event.
     */
    @JvmStatic
    fun wipeData(): Unit = synchronized(this) {
        val current = requireSnapshot()
        val binding = current.binding
        if (binding.mobile) current.warnIfSecondaryProcess()
        if (binding.mobile || binding.holdLegacy) binding.wipe()
        current.analytics.dataCollectionEnabled = false
        if (!binding.mobile) {
            current.deleteLegacy(current.route.deviceId())
            current.prefs.lastUploadedAtMillis = 0L
            current.prefs.lastReportedNotificationPermission = null
        } else if (Build.VERSION.SDK_INT < 23 && current.analytics.enabled) {
            // Capture identity before the reset; the legacy proof and cached token are read off-thread.
            val outgoingAnonymousId = current.analytics.anonymousId()
            binding.withLegacyWipeEvidence { id -> current.deleteLegacy(id, outgoingAnonymousId) }
        }
        current.clearLocalUser()
        if (binding.mobile || binding.holdLegacy) binding.wake()
    }

    private fun Snapshot.deleteLegacy(deviceId: String?, outgoingAnonymousId: String = analytics.anonymousId()) {
        val outgoingUserId = localUserId
        val token = prefs.token
        if (analytics.enabled && (deviceId != null || token != null)) {
            CepEventTracking.track(
                name = CepEventTracking.PUSH_TOKEN_EVENTS,
                properties = buildJsonObject {
                    put("provider_event_type", CepEventTracking.TOKEN_DELETED)
                    put("platform", "android")
                    token?.let { put("token", it) }
                    outgoingUserId?.let { put("userId", it) }
                },
                enrichment = { event ->
                    event?.also {
                        it.userId = outgoingUserId.orEmpty()
                        it.anonymousId = outgoingAnonymousId
                    }
                },
                bypassDataCollection = true,
                analytics = analytics,
                appId = config.appId,
                deviceId = deviceId?.let { DeviceIdOverride.Explicit(it) } ?: DeviceIdOverride.Omit,
            )
            analytics.flush()
        }
    }

    /**
     * Queues a registration if permission changed or the heartbeat is due.
     * Does nothing before [initialize] or without an FCM token.
     */
    @JvmStatic
    fun refreshNotificationPermission(): Unit = synchronized(this) {
        val current = snapshot ?: return
        if (current.binding.mobile) current.binding.wake()
        else current.prefs.token?.let { current.registerLegacy(it, force = false) }
    }

    /**
     * Whether the SDK collects data. See [setDataCollectionEnabled].
     *
     * @throws IllegalStateException if called before [initialize].
     */
    @JvmStatic
    val isDataCollectionEnabled: Boolean
        get() = requireSnapshot().analytics.dataCollectionEnabled

    /**
     * Turn data collection on or off, typically from a consent prompt. The choice is stored on the
     * device and wins over [HightouchPushConfig.dataCollectionEnabledByDefault] on every later
     * launch. Calling it again with the same value does nothing, so it is safe to call on every
     * launch with the current consent answer.
     *
     * While off, new analytics events and embedded message fetches stop. Events queued earlier
     * still upload. Mobile logout, deletion and unsubscribe work may still run.
     *
     * Turning it on registers the FCM token again, for the current user if one is identified.
     *
     * Turning it off does not remove the push registration Hightouch already holds for this device;
     * [wipeData] asks Hightouch to delete it.
     */
    @JvmStatic
    fun setDataCollectionEnabled(enabled: Boolean) {
        val current = synchronized(this) {
            val state = requireSnapshot()
            val analytics = state.analytics
            val binding = state.binding
            val changed = enabled != analytics.dataCollectionEnabled
            if (changed && (binding.mobile || binding.holdLegacy)) binding.collection(enabled)
            analytics.dataCollectionEnabled = enabled
            if (binding.mobile || binding.holdLegacy) binding.wake()
            if (!enabled || !changed) return
            if (!binding.mobile) state.prefs.token?.let { token ->
                if (state.registerLegacy(token, force = true)) analytics.flush()
            }
            state
        }
        if (snapshot === current) HightouchMessages.dataCollectionDidEnable()
    }

    /** Read a profile's subscription and the version to present with an update. */
    @JvmSynthetic
    suspend fun getSubscription(
        pkid: String,
        topicId: String,
        jwt: String? = null,
    ): HightouchPushSubscriptionResult = consent(pkid, topicId, jwt = jwt)

    @JvmStatic
    @JvmOverloads
    fun getSubscription(
        pkid: String,
        topicId: String,
        jwt: String? = null,
        callback: HightouchPushCallback<HightouchPushSubscriptionResult>,
    ) = deliver(callback) { getSubscription(pkid, topicId, jwt) }

    /** Obtain a version for a profile update without reading the current choice. */
    @JvmSynthetic
    suspend fun prepareSubscriptionUpdate(
        pkid: String,
        topicId: String,
        jwt: String? = null,
    ): HightouchPushSubscriptionResult = consent(pkid, topicId, prepare = true, jwt = jwt)

    @JvmStatic
    @JvmOverloads
    fun prepareSubscriptionUpdate(
        pkid: String,
        topicId: String,
        jwt: String? = null,
        callback: HightouchPushCallback<HightouchPushSubscriptionResult>,
    ) = deliver(callback) { prepareSubscriptionUpdate(pkid, topicId, jwt) }

    /** Apply the choice made against [version]. The SDK never substitutes a newer version. */
    @JvmSynthetic
    suspend fun updateSubscription(
        pkid: String,
        topicId: String,
        status: HightouchPushSubscriptionStatus,
        version: HightouchPushConsentVersion?,
        jwt: String? = null,
    ): HightouchPushSubscriptionResult = consent(pkid, topicId, status = status, version = version, jwt = jwt)

    @JvmStatic
    @JvmOverloads
    fun updateSubscription(
        pkid: String,
        topicId: String,
        status: HightouchPushSubscriptionStatus,
        version: HightouchPushConsentVersion?,
        jwt: String? = null,
        callback: HightouchPushCallback<HightouchPushSubscriptionResult>,
    ) = deliver(callback) { updateSubscription(pkid, topicId, status, version, jwt) }

    /** Read a guest subscription for this installation. */
    @JvmSynthetic
    suspend fun getGuestSubscription(topicId: String): HightouchPushSubscriptionResult =
        consent(null, topicId)

    @JvmStatic
    fun getGuestSubscription(
        topicId: String,
        callback: HightouchPushCallback<HightouchPushSubscriptionResult>,
    ) = deliver(callback) { getGuestSubscription(topicId) }

    /** Change a guest subscription using the version from [getGuestSubscription]. */
    @JvmSynthetic
    suspend fun updateGuestSubscription(
        topicId: String,
        status: HightouchPushSubscriptionStatus,
        version: HightouchPushConsentVersion?,
    ): HightouchPushSubscriptionResult = consent(null, topicId, status = status, version = version)

    @JvmStatic
    fun updateGuestSubscription(
        topicId: String,
        status: HightouchPushSubscriptionStatus,
        version: HightouchPushConsentVersion?,
        callback: HightouchPushCallback<HightouchPushSubscriptionResult>,
    ) = deliver(callback) { updateGuestSubscription(topicId, status, version) }

    private suspend fun consent(
        pkid: String?,
        topicId: String,
        prepare: Boolean = false,
        status: HightouchPushSubscriptionStatus? = null,
        version: HightouchPushConsentVersion? = null,
        jwt: String? = null,
    ): HightouchPushSubscriptionResult {
        currentCoroutineContext().ensureActive()
        val binding = mobileBinding
        if (binding == null || !binding.mobile) return HightouchPushSubscriptionResult.Unavailable(notConfigured)
        return binding.consent(pkid, topicId, prepare, status, version, jwt)
    }

    private fun <T> deliver(callback: HightouchPushCallback<T>, operation: suspend () -> T) {
        // In particular, a callback identify must write its intent *before* returning. Post
        // even immediate answers so host code never runs inline under a facade/store lock.
        callbacks.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = operation()
            Handler(Looper.getMainLooper()).post { callback.onResult(result) }
        }
    }

    internal val isInitialized: Boolean get() = snapshot != null

    @get:JvmSynthetic
    internal val mobileBinding: MobileBinding? get() = snapshot?.binding

    @get:JvmSynthetic
    internal val cepRoute: CepRoute? get() = snapshot?.route

    /** Internal accessor for [CepEventTracking] to fetch the active analytics instance. */
    internal val cepAnalytics: Analytics? get() = cepRoute?.analytics

    /** Internal accessor for [CepEventTracking] to read the configured app id. */
    internal val cepAppId: String get() = cepRoute?.appId.orEmpty()

    /**
     * Internal accessor for [CepEventTracking] to read this install's device id, or `null` while
     * the stored file cannot be read. Unlike the user and the token, it is unaffected by
     * [identify] and [logout].
     */
    internal val cepDeviceId: String? get() = cepRoute?.deviceId?.invoke()

    /** Internal accessor for silent-push delivery to read the configured listener. */
    internal val cepSilentPushListener: HightouchSilentPushListener?
        get() = configForRouting?.silentPushListener

    /** Internal accessor for notification rendering to read the configured channel id. */
    internal val cepChannelId: String? get() = configForRouting?.notificationChannelId

    /** Internal accessor for notification rendering to read the configured small icon. */
    internal val cepSmallIconResId: Int? get() = configForRouting?.smallIconResId

    /** Internal accessor for notification rendering to read the configured accent color. */
    internal val cepColorResId: Int? get() = configForRouting?.notificationColorResId

    /**
     * Internal accessor for the action router. Defaults to true when no config is set so a tap
     * arriving before (re)initialization still opens the app.
     */
    internal val cepAutoLaunchApp: Boolean get() = configForRouting?.autoLaunchApp ?: true

    /** Internal accessor exposing the full config to the action router. */
    internal val configForRouting: HightouchPushConfig? get() = snapshot?.config

    private fun requireSnapshot(): Snapshot =
        snapshot ?: error("[HightouchPush] Call initialize() before using the SDK.")

    /** True once the process-foreground heartbeat observer has been registered. */
    @VisibleForTesting
    internal val hasForegroundHeartbeatObserver: Boolean
        get() = _lifecycleObserver != null

    @VisibleForTesting
    @get:JvmSynthetic
    internal val hasActivityResumeCheck: Boolean
        get() = _activityResumeCallbacks != null

    @VisibleForTesting
    internal fun resetForTesting() {
        val previous = synchronized(this) {
            val current = snapshot
            snapshot = null
            preInitToken = null
            warnedLegacy = false
            warnedSecondaryIdentity = false
            legacyStore = null
            current?.analytics?.let { a -> a.find(DeviceIdPlugin::class)?.let(a::remove) }
            _activityResumeCallbacks?.let { _activityResumeApplication?.unregisterActivityLifecycleCallbacks(it) }
            _activityResumeCallbacks = null
            _activityResumeApplication = null
            _lifecycleObserver?.let { observer ->
                try {
                    ProcessLifecycleOwner.get().lifecycle.removeObserver(observer)
                } catch (_: Throwable) {
                    // ProcessLifecycleOwner may be uninitialized in a bare test env; ignore.
                }
            }
            _lifecycleObserver = null
            current?.binding
        }
        previous?.close()
    }
}
