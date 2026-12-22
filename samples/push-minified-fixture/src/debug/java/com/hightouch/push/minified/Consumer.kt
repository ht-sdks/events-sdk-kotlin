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
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason.DATA_COLLECTION_DISABLED
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason.UNSUPPORTED_PLATFORM
import com.hightouch.analytics.kotlin.push.fcm.HightouchFirebaseMessagingService
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.json.JSONObject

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
        val analytics = Analytics("minified", context) {
            autoAddSegmentDestination = false
            dataCollectionEnabledByDefault = Build.VERSION.SDK_INT < 23
        }
        val config = HightouchPushConfig.Builder(APP, HightouchMobileRegion.AWS_US_EAST_1)
            .setSmallIconResId(android.R.drawable.ic_dialog_info)
            .build()
        if (Build.VERSION.SDK_INT >= 23) {
            val state = seedState(context)
            HightouchPush.initialize(analytics, config)
            runBlocking {
                withTimeout(30_000) {
                    exerciseMobile(state)
                    // Re-open the SDK-written state before clearing it.
                    HightouchPush.initialize(analytics, config)
                    check(HightouchPush.linkState == HightouchPushLinkState.RegistrationRequired)
                    check(HightouchPush.userId == "fixture")
                    HightouchPush.wipeData()
                    while (HightouchPush.dataDeletionStatus == HightouchPushDataDeletionStatus.Pending) delay(50)
                    check(HightouchPush.dataDeletionStatus == HightouchPushDataDeletionStatus.Confirmed)
                    check(state.json().getString("deletion") == "confirmed")
                    check(state.json().isNull("user"))
                }
            }
            return
        }

        HightouchPush.initialize(analytics, config)
        HightouchPush.initialize(analytics, config)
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

    // Use literal field names: a minified build must read state from an unminified build.
    private fun seedState(context: Context): File {
        val url = "https://api.us-east-1.hightouch.com/v1/mobile"
        val environment = """{"appId":"$APP","baseUrl":"$url"}"""
        val key = sha256("$APP\n$url").take(32)
        val directory = File(context.noBackupFilesDir, "hightouch/mobile/$key")
        check(directory.mkdirs() || directory.isDirectory)
        return File(directory, "state.json").apply {
            writeText("""{"env":$environment,"userSeq":7,"collectionOff":true,"retryAt":{"REGISTRATION":1}}""")
        }
    }

    private suspend fun exerciseMobile(file: File) = with(HightouchPush) {
        check(!isDataCollectionEnabled)
        check(linkState == HightouchPushLinkState.RegistrationRequired)
        check(identify("fixture", jwt = null) == HightouchPushIdentifyResult.Deferred("collection_disabled"))
        check(getGuestSubscription(TOPIC) == HightouchPushSubscriptionResult.NotGuest)
        check(getSubscription("fixture", TOPIC) == HightouchPushSubscriptionResult.Unavailable(DATA_COLLECTION_DISABLED))

        val record = file.json()
        check(record.getLong("userSeq") == 8L)
        check(record.getString("user") == "fixture")
        check(record.getJSONObject("retryAt").getLong("REGISTRATION") == 1L)
        check(!File(file.parentFile, "credential.bin").exists())
    }

    private fun File.json() = JSONObject(readText())

    private fun sha256(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.encodeToByteArray()).toHexString()
}
