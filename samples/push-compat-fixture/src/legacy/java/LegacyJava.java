package com.hightouch.compat;

import android.content.Context;
import android.content.Intent;
import com.google.firebase.messaging.RemoteMessage;
import com.hightouch.analytics.kotlin.core.Analytics;
import com.hightouch.analytics.kotlin.push.HightouchPush;
import com.hightouch.analytics.kotlin.push.HightouchPushConfig;
import com.hightouch.analytics.kotlin.push.fcm.HightouchFirebaseMessagingService;
import com.hightouch.analytics.kotlin.push.messages.*;
import java.util.Collections;
import kotlin.Unit;
import kotlinx.serialization.json.JsonObject;

public final class LegacyJava {
    interface BuilderFactory { HightouchPushConfig.Builder create(String appId); }
    interface Identify { void call(String userId); }
    interface IdentifyWithTraits { void call(String userId, JsonObject traits); }

    public static void exercise(Context context, Analytics analytics, RemoteMessage message, JsonObject traits) {
        BuilderFactory builder = HightouchPushConfig.Builder::new;
        HightouchMessagesListener listener = change -> {};
        HightouchMessagesConfig messages = new HightouchMessagesConfig.Builder()
                .setListener(listener)
                .setMessagesHost(null)
                .setMessagesPath(HightouchMessagesConfig.DEFAULT_PATH)
                .setSyncOnForeground(false)
                .setSyncOnLaunch(false)
                .setForegroundSyncCooldown(HightouchMessagesConfig.MIN_COOLDOWN_MILLIS)
                .setMaxStoredMessages(10)
                .setRequestFactory(request -> request)
                .build();
        HightouchPushConfig config = builder.create("app")
                .setUrlHandler((url, ctx) -> false)
                .setCustomActionHandler((action, ctx) -> false)
                .setSilentPushListener(data -> {})
                .setAllowedProtocols(Collections.singletonList("app"))
                .setNotificationChannelId("channel")
                .setSmallIconResId(null)
                .setNotificationColorResId(null)
                .setAutoLaunchApp(false)
                .setTokenUploadInterval(HightouchPushConfig.DEFAULT_TOKEN_UPLOAD_INTERVAL_MILLIS)
                .setDataCollectionEnabledByDefault(false)
                .setMessages(messages)
                .build();
        HightouchPush.initialize(context, "compat-java",
                new HightouchPushConfig.Builder("app").setDataCollectionEnabledByDefault(false).build());
        HightouchPush.initialize(analytics, config);
        HightouchPush.setDataCollectionEnabled(HightouchPush.isDataCollectionEnabled());
        HightouchPush.register("token");
        HightouchFirebaseMessagingService.handleTokenRefresh("token");
        HightouchFirebaseMessagingService.handleMessageReceived(context, message);
        HightouchPush.getCustomData(new Intent().putExtra(HightouchPush.EXTRA_CUSTOM_DATA, "{}"));
        HightouchPush.getAnonymousId();
        HightouchPush.getFcmToken();
        HightouchPush.identify("user");
        HightouchPush.identify("user", traits);
        Identify identify = HightouchPush::identify;
        IdentifyWithTraits identifyWithTraits = HightouchPush::identify;
        identify.call("user");
        identifyWithTraits.call("user", traits);
        if (!"user".equals(HightouchPush.getUserId())) throw new AssertionError();

        HightouchMessage cached = new HightouchMessage("cached", null, null, null, null,
                HightouchMessagePriority.DEFAULT, null, null, null, null, null, null, traits);
        HightouchMessage updated = cached.copy("changed", null, null, null, null,
                HightouchMessagePriority.DEFAULT, null, null, null, null, null, null, traits);
        if (!"changed".equals(updated.getMessageId())) throw new AssertionError();
        HightouchMessageQuery query = new HightouchMessageQuery();
        HightouchMessages.isInitialized();
        HightouchMessages.addListener(listener);
        HightouchMessages.messages();
        HightouchMessages.messages("home");
        HightouchMessages.messages("home", "banner");
        HightouchMessages.messages("home", "banner", 1);
        HightouchMessages.messages(query);
        HightouchMessages.message("id");
        HightouchMessages.messageCount();
        HightouchMessages.messageCount(query);
        HightouchMessages.loadMessages(query, items -> Unit.INSTANCE);
        HightouchMessages.trackImpression("id");
        HightouchMessages.trackClick("id");
        HightouchMessages.trackClick("id", "button");
        HightouchMessages.trackDismissed("id");
        HightouchMessages.deleteMessage("id");
        HightouchMessages.deleteMessage("id", deleted -> Unit.INSTANCE);
        HightouchMessages.clearCachedMessages();
        HightouchMessages.clearCachedMessages(count -> Unit.INSTANCE);
        HightouchMessages.sync();
        HightouchMessages.sync(false);
        HightouchMessages.sync(false, outcome -> Unit.INSTANCE);
        HightouchMessages.removeListener(listener);
        HightouchPush.logout();
        HightouchPush.wipeData();
    }
}
