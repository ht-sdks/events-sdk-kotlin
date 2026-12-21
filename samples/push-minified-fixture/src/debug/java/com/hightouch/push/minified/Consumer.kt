package com.hightouch.push.minified

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.google.firebase.messaging.RemoteMessage
import com.hightouch.analytics.kotlin.android.Analytics
import com.hightouch.analytics.kotlin.push.HightouchMobileRegion
import com.hightouch.analytics.kotlin.push.HightouchPush
import com.hightouch.analytics.kotlin.push.HightouchPushConfig
import com.hightouch.analytics.kotlin.push.HightouchPushDataDeletionStatus
import com.hightouch.analytics.kotlin.push.HightouchPushIdentifyResult
import com.hightouch.analytics.kotlin.push.HightouchPushLinkState
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus.SUBSCRIBED
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason.UNSUPPORTED_PLATFORM
import com.hightouch.analytics.kotlin.push.fcm.HightouchFirebaseMessagingService
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject

/** All SDK references are in the shrunk APK, not the instrumentation APK. */
object Consumer {
    private const val APP = "d76a8a65-fb33-41c7-bd0d-cfd434b9a3a1"
    private const val TOPIC = "676258f7-45ab-4586-869f-857a81b63349"

    @JvmStatic
    fun constructWorker(context: Context, storedName: String) {
        val type = Class.forName(storedName).asSubclass(ListenableWorker::class.java)
        val worker = TestListenableWorkerBuilder.from(context, type).build()
        check(worker.javaClass.name == storedName)
    }

    @JvmStatic
    fun exercise(context: Context) {
        check(context.applicationInfo.processName == "${context.packageName}:custom")
        val analytics = Analytics("minified", context) { autoAddSegmentDestination = false }
        val config = HightouchPushConfig.Builder(APP, HightouchMobileRegion.AWS_US_EAST_1)
            .setSmallIconResId(android.R.drawable.ic_dialog_info)
            .build()
        HightouchPush.initialize(analytics, config)
        HightouchPush.initialize(analytics, config)
        if (Build.VERSION.SDK_INT >= 23) {
            // Failing closed as a secondary process must not pass this assertion.
            check(HightouchPush.linkState !is HightouchPushLinkState.Unavailable)
            val root = File(context.noBackupFilesDir, "hightouch/mobile")
            check(root.listFiles()?.any { File(it, "intent.json").isFile } == true)
            return
        }

        with(HightouchPush) {
            check(linkState == HightouchPushLinkState.Unavailable(UNSUPPORTED_PLATFORM))
            check(dataDeletionStatus == HightouchPushDataDeletionStatus.Unavailable(UNSUPPORTED_PLATFORM))
            register("fixture-token")
            refreshNotificationPermission()
            identify("fixture")
            setJwt("fixture", "test.test.test")
            check(anonymousId.isNotEmpty())
            check(getCustomData(Intent()) == null)
            val unavailable = HightouchPushIdentifyResult.Unavailable(UNSUPPORTED_PLATFORM)
            val unsupported = HightouchPushSubscriptionResult.Unavailable(UNSUPPORTED_PLATFORM)
            runBlocking {
                check(identify("fixture", jwt = null) == unavailable)
                check(identify("fixture", JsonObject(emptyMap()), jwt = null) == unavailable)
                check(getSubscription("fixture", TOPIC) == unsupported)
                check(prepareSubscriptionUpdate("fixture", TOPIC) == unsupported)
                check(updateSubscription("fixture", TOPIC, SUBSCRIBED, null) == unsupported)
                check(getGuestSubscription(TOPIC) == unsupported)
                check(updateGuestSubscription(TOPIC, SUBSCRIBED, null) == unsupported)
            }
            logout()
            setDataCollectionEnabled(false)
            check(!isDataCollectionEnabled)
            wipeData()
        }
        val message = RemoteMessage.Builder("fixture")
            .addData("hightouch", """{"messageId":"smoke","notificationTag":"ht-minified-smoke"}""")
            .addData("title", "Minified push")
            .addData("body", "API 22")
            .build()
        check(HightouchFirebaseMessagingService.handleMessageReceived(context, message))
    }
}
