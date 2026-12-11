package com.hightouch.analytics.kotlin.push

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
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
import com.hightouch.analytics.kotlin.push.internal.DeviceIdStore
import com.hightouch.analytics.kotlin.push.internal.OsNotificationPermission
import com.hightouch.analytics.kotlin.push.internal.PushPreferences
import com.hightouch.analytics.kotlin.push.messages.HightouchMessages
import com.hightouch.analytics.kotlin.android.Analytics as AndroidAnalytics
import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.core.InternalHightouchApi
import com.hightouch.analytics.kotlin.core.emptyJsonObject
import com.hightouch.analytics.kotlin.core.platform.EnrichmentClosure
import com.hightouch.analytics.kotlin.core.platform.plugins.setDeviceToken
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Main entry point for the Hightouch push SDK.
 *
 * Lifecycle (matches the iOS counterpart `HightouchPush.swift`):
 *   1. Host app calls [initialize] once at startup.
 *   2. FCM delivers a token (PR 5 wires this via [HightouchFirebaseMessagingService]). The SDK
 *      forwards it through the upload gate to [register], which persists the token and fires a
 *      `"CEP Push Token Events"` event with `provider_event_type = "registered"`.
 *   3. On login, host app calls [identify] with the user's id. This re-fires the registration
 *      event so the token can be associated with the new user.
 *   4. On logout, host app calls [logout]. The SDK fires `"CEP Push Token Events"` with
 *      `provider_event_type = "disabled"` and resets analytics state.
 *
 * Both token events carry the OS notification permission. A change in it is re-reported as a
 * `"registered"` event on activity resume, on a received Hightouch push, and on
 * [refreshNotificationPermission].
 *
 * Thread safety: state mutations are synchronized at the entry-point boundary. Identify does a
 * compound read-check-write on the current user id; the synchronization covers that sequence.
 */
@OptIn(InternalHightouchApi::class)
object HightouchPush {

    private const val TAG = "HightouchPush"

    private var _analytics: Analytics? = null
    private var _config: HightouchPushConfig? = null
    private var _prefs: PushPreferences? = null
    private var _currentUserId: String? = null
    private var _deviceIdStore: DeviceIdStore? = null
    private var _lifecycleObserver: DefaultLifecycleObserver? = null
    private var _appContext: Context? = null
    private var _activityResumeCallbacks: Application.ActivityLifecycleCallbacks? = null
    private var _activityResumeApplication: Application? = null

    /** The currently identified user id, or null if none. */
    @JvmStatic
    val userId: String?
        @Synchronized get() = _currentUserId

    /** The stable anonymous id from the underlying analytics instance. */
    @JvmStatic
    val anonymousId: String
        @Synchronized get() = analyticsOrError().anonymousId()

    /**
     * The most recently registered FCM token, or null if none has been delivered. Useful for
     * sample / debug apps that want to display the token so a developer can send a test push.
     */
    @JvmStatic
    val fcmToken: String?
        @Synchronized get() = _prefs?.token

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
    @Synchronized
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
    @Synchronized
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
        _analytics = analytics
        _config = config
        _appContext = appContext
        _prefs = PushPreferences(appContext)
        _currentUserId = analytics.userId()
        if (_deviceIdStore == null) {
            _deviceIdStore = DeviceIdStore(appContext)
        }
        _deviceIdStore?.getOrCreate()
        // If we have a cached token from a prior process, make it visible on every event.
        _prefs?.token?.let { analytics.setDeviceToken(it) }
        // Proactively pull the current FCM token. `onNewToken` only fires on first-mint/rotation,
        // and that can happen before initialize() runs (FirebaseInitProvider starts FCM before
        // Application.onCreate; credentials may also be supplied at runtime). In those cases
        // handleTokenRefresh() already dropped the token and FCM won't call again until the next
        // rotation. getToken() recovers the already-minted token regardless of timing. This is the
        // process-start (incl. background-start) leg of the upload heartbeat.
        fetchCurrentFcmToken()
        registerForegroundHeartbeat()
        registerActivityResumeCheck(appContext)
        config.messages?.let { HightouchMessages.initialize(analytics, appContext, it) }
    }

    /**
     * Re-check the notification permission on every activity resume. The Android 13+ permission
     * dialog pauses and resumes the activity without stopping it, so the [ProcessLifecycleOwner]
     * `onStart` heartbeat does not fire when the user answers it; resume does. The check only
     * uploads when the permission changed or the heartbeat is due.
     *
     * Idempotent, like [registerForegroundHeartbeat]. A context that is not an [Application]
     * (only possible with a custom [Analytics] configuration) skips the hook; the other re-check
     * paths still run.
     */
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

    private fun currentNotificationPermission(): OsNotificationPermission? =
        _appContext?.let(OsNotificationPermission::read)

    /**
     * Observe app foreground transitions so the token-upload heartbeat also fires when a
     * long-lived process is brought back to the foreground past the TTL — not only on cold start.
     * The re-upload stays gated by [shouldUploadToken] (via [fetchCurrentFcmToken]), so foregrounds
     * within the interval are no-ops.
     *
     * Idempotent — only the first call registers. Registration is posted to the main thread
     * because [ProcessLifecycleOwner] requires it, regardless of which thread called [initialize].
     */
    private fun registerForegroundHeartbeat() {
        if (_lifecycleObserver != null) return
        val observer = object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                fetchCurrentFcmToken()
            }
        }
        _lifecycleObserver = observer
        Handler(Looper.getMainLooper()).post {
            ProcessLifecycleOwner.get().lifecycle.addObserver(observer)
        }
    }

    /**
     * Fetch the current FCM token and [register] it when the token has changed or the re-upload
     * heartbeat has elapsed (see [shouldUploadToken]). Complements
     * [HightouchFirebaseMessagingService.onNewToken], which only covers first-mint/rotation; this
     * covers the steady state and late initialization.
     */
    private fun fetchCurrentFcmToken() {
        val messaging = try {
            FirebaseMessaging.getInstance()
        } catch (e: IllegalStateException) {
            // The default FirebaseApp isn't initialized — e.g. no google-services config, or
            // credentials are supplied at runtime and FirebaseApp.initializeApp hasn't run yet.
            // Don't crash the host app; onNewToken will deliver the token once Firebase is up.
            Log.w(TAG, "FirebaseApp not initialized; skipping FCM token fetch", e)
            return
        }
        val tokenAtFetchStart = _prefs?.token
        messaging.token
            .addOnSuccessListener { token ->
                if (!token.isNullOrBlank()) registerFetchedTokenIfDue(token, tokenAtFetchStart)
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "Failed to fetch FCM token on init", e)
            }
    }

    /**
     * Gate for tokens delivered by an async token fetch. The fetched value is a snapshot: if a
     * different token was registered while the fetch was in flight (an `onNewToken` rotation),
     * the snapshot may be *older* than what we already hold, and the direction-blind inequality
     * in [shouldUploadToken] would re-register the dead token. Drop the snapshot instead — the
     * next fetch (foreground/cold start) re-syncs if anything was missed.
     */
    @Synchronized
    @VisibleForTesting
    internal fun registerFetchedTokenIfDue(token: String, tokenAtFetchStart: String?) {
        if (_prefs?.token != tokenAtFetchStart) return
        registerIfDue(token)
    }

    /**
     * Atomically decide (via [shouldUploadToken]) and, if due, [register] the token.
     *
     * Synchronized so the check-and-upload is a single critical section. [initialize]'s direct
     * fetch, the foreground observer and the activity resume check can all run on the same launch;
     * without atomicity they could observe a stale state and upload, firing a duplicate
     * "registered".
     *
     * While analytics is disabled or data collection is off, an unchanged token is skipped: the
     * event would be dropped, and these checks run on every activity resume. A rotated token is
     * still registered so it is stored locally. Turning collection back on registers it again.
     *
     * @param flush upload the event as soon as it is processed (see [onPushReceived]).
     * @return whether the token was registered.
     */
    @Synchronized
    internal fun registerIfDue(token: String, flush: Boolean = false): Boolean {
        val prefs = _prefs ?: return false
        val analytics = _analytics ?: return false
        if ((!analytics.enabled || !analytics.dataCollectionEnabled) && token == prefs.token) {
            return false
        }
        val intervalMillis = _config?.tokenUploadIntervalMillis
            ?: HightouchPushConfig.DEFAULT_TOKEN_UPLOAD_INTERVAL_MILLIS
        if (shouldUploadToken(
                incomingToken = token,
                lastUploadedToken = prefs.token,
                lastUploadedAtMillis = prefs.lastUploadedAtMillis,
                nowMillis = System.currentTimeMillis(),
                intervalMillis = intervalMillis,
                permissionChanged = currentNotificationPermission()?.wireValue !=
                    prefs.lastReportedNotificationPermission,
            )
        ) {
            registerToken(token, flush)
            return true
        }
        return false
    }

    /**
     * Whether a cold-start token fetch should re-upload (fire a "registered" event). True when the
     * token changed since the last upload, when the OS notification permission differs from the
     * last reported one (including when none was reported yet), or when the heartbeat interval has
     * elapsed since the last upload.
     * A [lastUploadedAtMillis] of `0` (never uploaded) always uploads. A stamp in the future
     * (wall clock moved backwards since it was written) also uploads — otherwise the heartbeat
     * would stay suppressed until real time caught up to the bad stamp.
     */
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

    /**
     * Register an FCM token. Called by [HightouchFirebaseMessagingService] when FCM delivers
     * a token via `onNewToken`, and by [identify] on user switch.
     *
     * Persists the token, attaches it to all subsequent events via `context.device.token`, and
     * fires the `"CEP Push Token Events"` event with `provider_event_type = "registered"` and the
     * current OS notification permission. A new token for an identified user also flushes that
     * event and syncs messages, as [identify] does.
     */
    @JvmStatic
    @Synchronized
    fun register(token: String) {
        registerToken(token, flush = false)
    }

    @Synchronized
    private fun registerToken(token: String, flush: Boolean) {
        val prefs = _prefs ?: error("[HightouchPush] Call initialize() before register().")
        val analytics = analyticsOrError()
        val permission = currentNotificationPermission()
        val previousToken = prefs.token
        prefs.token = token
        analytics.setDeviceToken(token)
        // User info is applied to events asynchronously; stamp the userId captured now so a
        // concurrent identify/reset can't attribute this event to the wrong user.
        val capturedUserId = _currentUserId
        CepEventTracking.track(
            name = CepEventTracking.PUSH_TOKEN_EVENTS,
            properties = buildJsonObject {
                put("provider_event_type", CepEventTracking.TOKEN_REGISTERED)
                put("token", token)
                put("platform", "android")
                permission?.let { put(OsNotificationPermission.PROPERTY, it.wireValue) }
            },
            enrichment = { event ->
                event?.also { e -> e.userId = capturedUserId.orEmpty() }
            },
            flush = flush,
        )
        if (analytics.enabled && analytics.dataCollectionEnabled) {
            prefs.lastUploadedAtMillis = System.currentTimeMillis()
            prefs.lastReportedNotificationPermission = permission?.wireValue
        } else {
            // process() silently drops events while analytics is disabled or data collection is
            // off. Clear the stamps so the next heartbeat retries the upload instead of treating
            // the drop as a success.
            prefs.lastUploadedAtMillis = 0L
            prefs.lastReportedNotificationPermission = null
        }
        // A sync that ran before this token arrived (e.g. the launch sync on a fresh install,
        // racing the token fetch) skipped the fetch for want of one, and nothing else retries it
        // while foreground sync is off. [identify] re-registers an unchanged token and syncs
        // itself, so it doesn't land here; an anonymous user's inbox is always empty.
        if (
            token != previousToken &&
            capturedUserId != null &&
            analytics.enabled &&
            analytics.dataCollectionEnabled &&
            HightouchMessages.isInitialized
        ) {
            analytics.flush()
            HightouchMessages.deviceTokenDidChange()
        }
    }

    /**
     * Identify the current user, optionally recording [traits] about them.
     *
     * Beyond `analytics.identify(userId, traits)`, this:
     *  1. Re-fires the `"registered"` token event (if a token has already been delivered) so the
     *     token can be associated with the new user.
     *  2. Detects user-switch — if a different user was previously identified, calls [logout]
     *     first to cleanly disassociate the old user's token. This also resets analytics
     *     state (which generates a new anonymous id).
     *  3. After that re-association, flushes it and syncs messages for the new user, whose inbox
     *     the gateway can't serve until the token is linked. See [HightouchMessages].
     */
    @JvmStatic
    @JvmOverloads
    @Synchronized
    fun identify(userId: String, traits: JsonObject = emptyJsonObject) {
        val current = _currentUserId
        if (current != null && current != userId) {
            logout()
        }
        _currentUserId = userId
        val analytics = analyticsOrError()
        analytics.identify(userId, traits)
        // Re-fire the token event so the new user shows up on the registration. When the user is
        // unchanged (e.g. an app that identifies on every launch), go through the heartbeat gate
        // instead so repeat identifies don't emit duplicate "registered" events.
        val uploaded = _prefs?.token?.let { if (current != userId) { register(it); true } else registerIfDue(it) } ?: false
        // The messages sync needs the gateway to have linked the token to this user, so it starts
        // only after the re-registration is tracked and flushed. It doesn't wait for the upload
        // itself, which has no completion signal, and a logout (above) never syncs: the new
        // anonymous id's inbox is always empty.
        if (uploaded && analytics.enabled && analytics.dataCollectionEnabled) analytics.flush()
        HightouchMessages.identityDidChange()
    }

    /**
     * Log out the current user.
     *
     * Fires `"CEP Push Token Events"` with `provider_event_type = "disabled"` so this token is
     * disassociated from the user, then resets analytics state. A no-op when no user
     * is identified.
     */
    @JvmStatic
    @Synchronized
    fun logout() {
        val outgoingUserId = _currentUserId ?: return
        val analytics = analyticsOrError()
        // Capture identity before reset(): reset swaps in a new anonymousId immediately, while
        // the event is attributed asynchronously — without the explicit stamp below, the
        // "disabled" event usually lands under the post-reset anonymous user.
        val outgoingAnonymousId = analytics.anonymousId()
        _prefs?.token?.let { token ->
            CepEventTracking.track(
                name = CepEventTracking.PUSH_TOKEN_EVENTS,
                properties = buildJsonObject {
                    put("provider_event_type", CepEventTracking.TOKEN_DISABLED)
                    put("token", token)
                    put("userId", outgoingUserId)
                    currentNotificationPermission()?.let {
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
        clearLocalUser(analytics)
    }

    private fun clearLocalUser(analytics: Analytics) {
        _currentUserId = null
        analytics.reset()
    }

    /**
     * Turn data collection off, ask Hightouch to delete this device's record, and log the user
     * out locally. Use it when the user asks for their data to be removed; use
     * [setDataCollectionEnabled] with `false` to only pause collection and keep the user.
     *
     * Fires `"CEP Push Token Events"` with `provider_event_type = "deleted"` (bypassing the data
     * collection gate) when a device id or FCM token is available, then resets analytics state as
     * [logout] does. Unlike [logout] it also runs when no user is identified.
     *
     * The device id and the stored FCM token are kept. To resume, call [setDataCollectionEnabled]
     * with `true` and then [identify].
     */
    @JvmStatic
    @Synchronized
    fun wipeData() {
        val analytics = analyticsOrError()
        val prefs = _prefs ?: error("[HightouchPush] Call initialize() before wipeData().")
        analytics.dataCollectionEnabled = false
        // Capture identity before the reset below: it swaps in a new anonymousId immediately,
        // while the event is attributed asynchronously.
        val outgoingUserId = _currentUserId
        val outgoingAnonymousId = analytics.anonymousId()
        val token = prefs.token
        val deviceId = cepDeviceId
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
            )
            analytics.flush()
        }
        clearLocalUser(analytics)
        prefs.lastUploadedAtMillis = 0L
        prefs.lastReportedNotificationPermission = null
    }

    /**
     * Report the OS notification permission now if it changed since the last report. Call it
     * right after your app's own `POST_NOTIFICATIONS` request returns, so Hightouch learns the
     * answer without waiting for the next activity resume.
     *
     * Sends a `"registered"` token event only when the permission changed or the re-upload
     * heartbeat is due. Does nothing before [initialize] or before an FCM token is stored.
     */
    @JvmStatic
    @Synchronized
    fun refreshNotificationPermission() {
        val token = _prefs?.token ?: return
        registerIfDue(token)
    }

    /**
     * Receive-time re-check, called by [HightouchFirebaseMessagingService] for every Hightouch
     * push. A user who turned notifications off in Settings and never reopens the app is corrected
     * here, after one push. An upload is flushed as soon as the event is processed, since a
     * process started for the push may not live long; if it dies before the request completes,
     * an event already written to storage goes out on the next launch. Does nothing when the SDK
     * is not initialized, e.g. in a cold-started process whose host app initializes it later.
     */
    @Synchronized
    internal fun onPushReceived() {
        val token = _prefs?.token ?: return
        registerIfDue(token, flush = true)
    }

    /**
     * Whether the SDK collects data. See [setDataCollectionEnabled].
     *
     * @throws IllegalStateException if called before [initialize].
     */
    @JvmStatic
    val isDataCollectionEnabled: Boolean
        @Synchronized get() = analyticsOrError().dataCollectionEnabled

    /**
     * Turn data collection on or off, typically from a consent prompt. The choice is stored on the
     * device and wins over [HightouchPushConfig.dataCollectionEnabledByDefault] on every later
     * launch. Calling it again with the same value does nothing, so it is safe to call on every
     * launch with the current consent answer.
     *
     * While off, no event leaves the device and embedded messages are not fetched. Events tracked
     * before the switch still upload. [identify], [logout] and the FCM token are still recorded
     * locally, and the user and anonymous id are kept.
     *
     * Turning it on registers the FCM token again, for the current user if one is identified.
     *
     * Turning it off does not remove the push registration Hightouch already holds for this device;
     * [wipeData] asks Hightouch to delete it.
     */
    @JvmStatic
    @Synchronized
    fun setDataCollectionEnabled(enabled: Boolean) {
        val analytics = analyticsOrError()
        val wasEnabled = analytics.dataCollectionEnabled
        analytics.dataCollectionEnabled = enabled
        if (!enabled || wasEnabled) return
        // Registrations, identifies and logouts made while off were dropped, so send the current
        // state rather than waiting for the heartbeat.
        _prefs?.token?.let { token ->
            register(token)
            analytics.flush()
        }
        HightouchMessages.dataCollectionDidEnable()
    }

    /** Lets entry points bail out instead of hitting the `analyticsOrError()` failure before [initialize]. */
    internal val isInitialized: Boolean @Synchronized get() = _analytics != null

    /** Internal accessor for [CepEventTracking] to fetch the active analytics instance. */
    internal val cepAnalytics: Analytics? @Synchronized get() = _analytics

    /** Internal accessor for [CepEventTracking] to read the configured app id. */
    internal val cepAppId: String @Synchronized get() = _config?.appId.orEmpty()

    /**
     * Internal accessor for [CepEventTracking] to read this install's device id, or `null` while
     * the stored file cannot be read. Unlike the user and the token, it is unaffected by
     * [identify] and [logout].
     */
    internal val cepDeviceId: String? @Synchronized get() = _deviceIdStore?.getOrCreate()

    /** Internal accessor for silent-push delivery to read the configured listener. */
    internal val cepSilentPushListener: HightouchSilentPushListener?
        @Synchronized get() = _config?.silentPushListener

    /** Internal accessor for notification rendering to read the configured channel id. */
    internal val cepChannelId: String? @Synchronized get() = _config?.notificationChannelId

    /** Internal accessor for notification rendering to read the configured small icon. */
    internal val cepSmallIconResId: Int? @Synchronized get() = _config?.smallIconResId

    /** Internal accessor for notification rendering to read the configured accent color. */
    internal val cepColorResId: Int? @Synchronized get() = _config?.notificationColorResId

    /**
     * Internal accessor for the action router. Defaults to true when no config is set so a tap
     * arriving before (re)initialization still opens the app.
     */
    internal val cepAutoLaunchApp: Boolean @Synchronized get() = _config?.autoLaunchApp ?: true

    /** Internal accessor exposing the full config to the action router. */
    internal val configForRouting: HightouchPushConfig? @Synchronized get() = _config

    private fun analyticsOrError(): Analytics =
        _analytics ?: error("[HightouchPush] Call initialize() before using the SDK.")

    /** True once the process-foreground heartbeat observer has been registered. */
    @VisibleForTesting
    internal val hasForegroundHeartbeatObserver: Boolean
        @Synchronized get() = _lifecycleObserver != null

    /** True once the activity resume permission check has been registered. */
    @VisibleForTesting
    internal val hasActivityResumeCheck: Boolean
        @Synchronized get() = _activityResumeCallbacks != null

    @VisibleForTesting
    @Synchronized
    internal fun resetForTesting() {
        _analytics = null
        _config = null
        _prefs = null
        _currentUserId = null
        _deviceIdStore = null
        _appContext = null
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
    }
}
