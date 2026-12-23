package com.hightouch.analytics.kotlin.push.sample

import android.content.Context
import android.net.Uri
import android.util.Log
import com.hightouch.analytics.kotlin.android.Analytics
import com.hightouch.analytics.kotlin.core.InternalHightouchApi
import com.hightouch.analytics.kotlin.push.HightouchAction
import com.hightouch.analytics.kotlin.push.HightouchActionContext
import com.hightouch.analytics.kotlin.push.HightouchCustomActionHandler
import com.hightouch.analytics.kotlin.push.HightouchMobileRegion
import com.hightouch.analytics.kotlin.push.HightouchPush
import com.hightouch.analytics.kotlin.push.HightouchPushConfig
import com.hightouch.analytics.kotlin.push.HightouchUrlHandler
import com.hightouch.analytics.kotlin.push.messages.HightouchMessages
import com.hightouch.analytics.kotlin.push.messages.HightouchMessagesChange
import com.hightouch.analytics.kotlin.push.messages.HightouchMessagesConfig
import com.hightouch.analytics.kotlin.push.messages.HightouchMessagesListener
import com.hightouch.analytics.kotlin.push.setMobileBaseUrlOverride

/**
 * Single place that decides how to call [HightouchPush.initialize]. Called from
 * [MainApplication.onCreate] on launch and from [ui.SettingsScreen] when the developer enters
 * fresh credentials.
 */
internal object SdkInitializer {

    private const val TAG = "HightouchPushSample"

    var jwtEndpoint: JwtEndpoint? = null
        private set

    /**
     * @return true if the SDK was (re-)initialized; false if credentials are missing.
     */
    @OptIn(InternalHightouchApi::class)
    fun initialize(context: Context, prefs: AppPreferences): Boolean {
        val settings = prefs.load()
        val writeKey = settings.writeKey
        val appId = settings.appId
        val apiHost = settings.apiHost.takeIf { it.isNotBlank() }

        if (writeKey.isBlank() || appId.isBlank()) {
            Log.w(TAG, "writeKey and appId required; falling back to placeholder screen.")
            return false
        }

        val appContext = context.applicationContext
        val region = settings.mobileRegion.takeIf { it.isNotBlank() }?.let { HightouchMobileRegion.fromRawValue(it) }
        jwtEndpoint = if (region == null) null else JwtEndpoint.parse(settings.jwtUrl)?.let { JwtEndpoint(it, appId) }
        val messages = HightouchMessagesConfig.Builder()
            .setListener(SampleMessagesListener)
            .setMessagesHost(settings.messagesHost.takeIf { it.isNotBlank() })
            .build()
        val config = HightouchPushConfig.Builder(appId)
            .setMobileRegion(region)
            .setMobileBaseUrlOverride(settings.mobileBaseUrl.takeIf { it.isNotBlank() })
            .setAuthHandler(jwtEndpoint?.authHandler)
            .setUrlHandler(SampleUrlHandler)
            .setCustomActionHandler(SampleCustomActionHandler)
            // Registered here — SdkInitializer runs from Application.onCreate — so the listener
            // exists even when FCM cold-starts the process in the background for a silent push.
            .setSilentPushListener { customData ->
                SilentPushStore.append(appContext, customData)
            }
            .setAllowedProtocols(listOf("hightouchsample"))
            .setMessages(messages)
            // Small icon is declared in AndroidManifest.xml via the meta-data
            // `com.hightouch.push.default_notification_icon`. That's the recommended pattern;
            // setSmallIconResId(...) on the Builder is available as a programmatic alternative.
            .build()

        if (apiHost != null) {
            // Override the apiHost on the underlying Analytics instance.
            val analytics = Analytics(writeKey, appContext) {
                this.apiHost = apiHost
            }
            HightouchPush.initialize(analytics, config)
        } else {
            HightouchPush.initialize(
                context = appContext,
                writeKey = writeKey,
                config = config,
            )
        }
        Log.i(TAG, "SDK initialized (apiHostOverride=${apiHost != null})")
        return true
    }

    /** Held by this object because the SDK keeps only a weak reference to its listener. */
    private object SampleMessagesListener : HightouchMessagesListener {
        override fun onMessagesChanged(change: HightouchMessagesChange) {
            Log.i(
                TAG,
                "messages changed: inserted=${change.insertedIds} updated=${change.updatedIds} " +
                    "removed=${change.removedIds}",
            )
            Log.i(TAG, "cached messages now: ${HightouchMessages.messageCount()}")
        }
    }

    private object SampleUrlHandler : HightouchUrlHandler {
        override fun handleUrl(url: Uri, context: HightouchActionContext): Boolean {
            Log.i(TAG, "urlHandler: source=${context.source}")
            return false // let the SDK do default Intent.ACTION_VIEW
        }
    }

    private object SampleCustomActionHandler : HightouchCustomActionHandler {
        override fun handleAction(action: HightouchAction, context: HightouchActionContext): Boolean {
            Log.i(TAG, "customActionHandler: source=${context.source}")
            return true
        }
    }
}
