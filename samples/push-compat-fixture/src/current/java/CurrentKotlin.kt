@file:Suppress("UNUSED_VARIABLE")

package com.hightouch.compat

import com.hightouch.analytics.kotlin.push.*
import com.hightouch.analytics.kotlin.push.messages.HightouchMessages
import kotlinx.serialization.json.JsonObject

// Added after 0.2.0. Keep these out of the old binary client's compile classpath.
suspend fun currentCalls(appId: String, user: String, traits: JsonObject, topic: String, jwt: String) {
    HightouchPush.refreshNotificationPermission()
    HightouchMessages.trackImpression("id", "attribution")
    HightouchMessages.trackClick("id", "button", "attribution")
    HightouchMessages.trackDismissed("id", "attribution")
    HightouchMessages.trackConsumed("id")
    HightouchMessages.trackConsumed("id", "attribution")
    HightouchMessages.trackConsumed("id", "attribution") {}

    val handler = object : HightouchPushAuthHandler {
        override fun onJwtRequested(
            userId: String, reason: HightouchPushJwtRequestReason, callback: HightouchPushJwtCallback,
        ) = callback.onJwt(null)
    }
    val region = HightouchMobileRegion.fromRawValue(HightouchMobileRegion.AWS_US_EAST_2.rawValue)
    val config = HightouchPushConfig.Builder(appId = appId, mobileRegion = HightouchMobileRegion.AWS_US_EAST_1)
        .setMobileRegion(null).setMobileRegion(region = region)
        .setAuthHandler(null).setAuthHandler(handler = handler).build()
    val configuredRegion: HightouchMobileRegion? = config.mobileRegion
    val configuredHandler: HightouchPushAuthHandler? = config.authHandler
    val link: HightouchPushLinkState = HightouchPush.linkState
    val deletion: HightouchPushDataDeletionStatus = HightouchPush.dataDeletionStatus
    HightouchPush.setJwt(userId = user, jwt = jwt)

    val implicit: HightouchPushIdentifyResult = HightouchPush.identify(user, null)
    val explicit: HightouchPushIdentifyResult = HightouchPush.identify(user, jwt = null)
    val withTraits: HightouchPushIdentifyResult = HightouchPush.identify(user, traits, jwt = jwt)
    HightouchPush.identify(user, jwt) { _: HightouchPushIdentifyResult -> }
    HightouchPush.identify(user, traits, null) { _: HightouchPushIdentifyResult -> }

    val status = HightouchPushSubscriptionStatus.SUBSCRIBED
    val version = HightouchPushConsentVersion.fromExternal("version")
    val read: HightouchPushSubscriptionResult = HightouchPush.getSubscription(user, topic)
    val prepared: HightouchPushSubscriptionResult = HightouchPush.prepareSubscriptionUpdate(user, topic)
    val saved: HightouchPushSubscriptionResult = HightouchPush.updateSubscription(user, topic, status, null)
    val guest: HightouchPushSubscriptionResult = HightouchPush.getGuestSubscription(topic)
    val guestSaved: HightouchPushSubscriptionResult = HightouchPush.updateGuestSubscription(topic, status, null)
    HightouchPush.getSubscription(pkid = user, topicId = topic, jwt = jwt)
    HightouchPush.prepareSubscriptionUpdate(user, topic, jwt)
    HightouchPush.updateSubscription(user, topic, status, version, jwt)
    HightouchPush.getSubscription(user, topic) {}
    HightouchPush.getSubscription(user, topic, jwt) {}
    HightouchPush.prepareSubscriptionUpdate(user, topic) {}
    HightouchPush.prepareSubscriptionUpdate(user, topic, jwt) {}
    HightouchPush.updateSubscription(user, topic, status, version) {}
    HightouchPush.updateSubscription(user, topic, status, version, jwt) {}
    HightouchPush.getGuestSubscription(topic) {}
    HightouchPush.updateGuestSubscription(topic, status, null) {}
}
