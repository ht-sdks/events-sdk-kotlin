package com.hightouch.compat

import android.content.Context
import android.content.Intent
import com.google.firebase.messaging.RemoteMessage
import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.push.HightouchPush
import com.hightouch.analytics.kotlin.push.HightouchPushConfig
import com.hightouch.analytics.kotlin.push.fcm.HightouchFirebaseMessagingService
import com.hightouch.analytics.kotlin.push.messages.*
import kotlinx.serialization.json.JsonObject

// No opt-ins or friend access. This entire file must also compile against 0.2.0.
object LegacyKotlin {
    suspend fun exercise(context: Context, analytics: Analytics, message: RemoteMessage, traits: JsonObject) {
        val builder: (String) -> HightouchPushConfig.Builder = HightouchPushConfig::Builder
        val listener = HightouchMessagesListener {}
        val messages = HightouchMessagesConfig.Builder()
            .setListener(listener)
            .setMessagesHost(null)
            .setMessagesPath(HightouchMessagesConfig.DEFAULT_PATH)
            .setSyncOnForeground(false)
            .setSyncOnLaunch(false)
            .setForegroundSyncCooldown(HightouchMessagesConfig.MIN_COOLDOWN_MILLIS)
            .setMaxStoredMessages(10)
            .setRequestFactory { it }
            .build()
        val config = builder("app")
            .setUrlHandler { _, _ -> false }
            .setCustomActionHandler { _, _ -> false }
            .setSilentPushListener {}
            .setAllowedProtocols(listOf("app"))
            .setNotificationChannelId("channel")
            .setSmallIconResId(null)
            .setNotificationColorResId(null)
            .setAutoLaunchApp(false)
            .setTokenUploadInterval(HightouchPushConfig.MIN_TOKEN_UPLOAD_INTERVAL_MILLIS)
            .setDataCollectionEnabledByDefault(false)
            .setMessages(messages)
            .build()
        val initial = listOf("app").map(HightouchPushConfig::Builder).single()
            .setDataCollectionEnabledByDefault(false).build()
        HightouchPush.initialize(context = context, writeKey = "compat-kotlin", config = initial)
        HightouchPush.initialize(analytics = analytics, config = config)
        HightouchPush.setDataCollectionEnabled(HightouchPush.isDataCollectionEnabled)
        HightouchPush.register(token = "token")
        HightouchFirebaseMessagingService.handleTokenRefresh("token")
        HightouchFirebaseMessagingService.handleMessageReceived(context, message)
        HightouchPush.getCustomData(Intent().putExtra(HightouchPush.EXTRA_CUSTOM_DATA, "{}"))
        HightouchPush.anonymousId
        HightouchPush.fcmToken

        // This call must still compile to identify$default, even in a coroutine.
        val synchronous: Unit = HightouchPush.identify("user")
        HightouchPush.identify(userId = "user", traits = traits)
        val identify: (String, JsonObject) -> Unit = HightouchPush::identify
        identify("user", traits)
        check(HightouchPush.userId == "user")

        val cached = HightouchMessage("cached")
        check(cached.copy(messageId = "changed").messageId == "changed")
        val query = HightouchMessageQuery()
        HightouchMessages.isInitialized
        HightouchMessages.addListener(listener)
        HightouchMessages.messages()
        HightouchMessages.messages("home")
        HightouchMessages.messages("home", "banner")
        HightouchMessages.messages("home", "banner", 1)
        HightouchMessages.messages(query)
        HightouchMessages.message("id")
        HightouchMessages.messageCount()
        HightouchMessages.messageCount(query)
        HightouchMessages.loadMessages(query) {}
        HightouchMessages.loadMessages(query)
        HightouchMessages.trackImpression("id")
        HightouchMessages.trackClick("id", "button")
        HightouchMessages.trackDismissed("id")
        HightouchMessages.deleteMessage("id")
        HightouchMessages.deleteMessage("id") {}
        HightouchMessages.clearCachedMessages()
        HightouchMessages.clearCachedMessages {}
        HightouchMessages.sync()
        HightouchMessages.sync(false)
        HightouchMessages.sync(false) {}
        HightouchMessages.removeListener(listener)
        HightouchPush.logout()
        HightouchPush.wipeData()
        HightouchMessages.trackClick("id")
    }
}
