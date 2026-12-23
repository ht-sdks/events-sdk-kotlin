package com.hightouch.compat;

import com.hightouch.analytics.kotlin.push.*;
import com.hightouch.analytics.kotlin.push.messages.HightouchMessages;
import kotlin.Unit;
import kotlinx.serialization.json.JsonObject;

public final class CurrentJava {
    public static void currentCalls(String appId, String user, JsonObject traits, String topic, String jwt) {
        HightouchPush.refreshNotificationPermission();
        HightouchMessages.trackImpression("id", "attribution");
        HightouchMessages.trackClick("id", "button", "attribution");
        HightouchMessages.trackDismissed("id", "attribution");
        HightouchMessages.trackConsumed("id");
        HightouchMessages.trackConsumed("id", "attribution");
        HightouchMessages.trackConsumed("id", "attribution", consumed -> Unit.INSTANCE);

        HightouchPushAuthHandler handler = new HightouchPushAuthHandler() {
            @Override public void onJwtRequested(String userId, HightouchPushJwtRequestReason reason,
                                                 HightouchPushJwtCallback callback) {
                callback.onJwt(null);
            }
        };
        HightouchMobileRegion region = HightouchMobileRegion.fromRawValue(
                HightouchMobileRegion.AWS_US_EAST_2.getRawValue());
        HightouchPushConfig config = new HightouchPushConfig.Builder(appId, HightouchMobileRegion.AWS_US_EAST_1)
                .setMobileRegion(null).setMobileRegion(region)
                .setAuthHandler(null).setAuthHandler(handler).build();
        HightouchMobileRegion configuredRegion = config.getMobileRegion();
        HightouchPushAuthHandler configuredHandler = config.getAuthHandler();
        HightouchPushLinkState link = HightouchPush.getLinkState();
        HightouchPushDataDeletionStatus deletion = HightouchPush.getDataDeletionStatus();
        HightouchPush.setJwt(user, jwt);

        HightouchPushCallback<HightouchPushIdentifyResult> identified = result -> {};
        HightouchPush.identify(user, jwt, identified);
        HightouchPush.identify(user, traits, null, identified);
        HightouchPushCallback<HightouchPushSubscriptionResult> callback = result -> {};
        HightouchPushSubscriptionStatus status = HightouchPushSubscriptionStatus.UNSUBSCRIBED;
        HightouchPushConsentVersion version = HightouchPushConsentVersion.fromExternal("version");
        HightouchPush.getSubscription(user, topic, callback);
        HightouchPush.getSubscription(user, topic, jwt, callback);
        HightouchPush.prepareSubscriptionUpdate(user, topic, callback);
        HightouchPush.prepareSubscriptionUpdate(user, topic, jwt, callback);
        HightouchPush.updateSubscription(user, topic, status, version, callback);
        HightouchPush.updateSubscription(user, topic, status, null, jwt, callback);
        HightouchPush.getGuestSubscription(topic, callback);
        HightouchPush.updateGuestSubscription(topic, status, null, callback);
    }
}
