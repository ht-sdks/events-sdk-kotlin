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
import java.util.UUID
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
            val deviceId = UUID.randomUUID().toString()
            val directory = seedJournals(context, deviceId)
            HightouchPush.initialize(analytics, config)
            runBlocking {
                withTimeout(30_000) {
                    exerciseMobile(directory, deviceId)
                    // Re-open the SDK-written journals, including HOST session and migration.
                    HightouchPush.initialize(analytics, config)
                    check(HightouchPush.linkState == HightouchPushLinkState.RegistrationRequired)
                    HightouchPush.wipeData()
                    while (
                        HightouchPush.dataDeletionStatus == HightouchPushDataDeletionStatus.Pending ||
                        File(directory, "credential.bin").exists()
                    ) delay(50)
                    check(HightouchPush.dataDeletionStatus == HightouchPushDataDeletionStatus.Confirmed)
                    check(File(directory, "record.json").json().getString("phase") == "REVOKED")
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

    // Use v1 wire names, not SDK serializers or reflection: R8 must preserve the ability to
    // read an older APK's files. Resume a mint with no credential and no registration attempt.
    private fun seedJournals(context: Context, deviceId: String): File {
        val url = "https://api.us-east-1.hightouch.com/v1/mobile"
        val environment = """{"appId":"$APP","baseUrl":"$url"}"""
        val key = sha256("$APP\n$url").take(32)
        val directory = File(context.noBackupFilesDir, "hightouch/mobile/$key")
        check(directory.mkdirs() || directory.isDirectory)
        File(directory, "intent.json").writeText(
            """{
                "v":1,"environment":$environment,"collectionOffRevision":1,"logoutRevision":1,
                "migration":{"legacyDeviceId":null,"legacyToken":null,"appIdOriginal":"$APP",
                    "writeKeyHash":"${sha256("minified")}","seed":"NO_EVIDENCE","looksRestored":false}
            }""",
        )
        val stamp = """{"wall":${System.currentTimeMillis()},"elapsed":0,"boot":null}"""
        File(directory, "record.json").writeText(
            """{
                "v":1,"environment":$environment,"phase":"MINTING","deviceId":"$deviceId",
                "generation":"fixture","barrier":{"revision":1,"kind":"LOGOUT"},
                "floors":{"REGISTRATION":{"setAt":$stamp,"duration":600000}},
                "attempts":{"TOKEN":{"operation":"TOKEN","key":"fixture","body":null,"expected":0,
                    "resulting":1,"cancel":null,"sessionId":null,"generation":"fixture",
                    "fingerprint":"fixture","created":$stamp,"uncertain":false}}
            }""",
        )
        return directory
    }

    private suspend fun exerciseMobile(directory: File, deviceId: String) = with(HightouchPush) {
        check(!isDataCollectionEnabled)
        // Let the startup pass resolve the seeded logout before racing it with a new session.
        while (linkState == HightouchPushLinkState.Unlinking) delay(50)
        check(linkState == HightouchPushLinkState.RegistrationRequired)
        check(identify("fixture", jwt = null) == HightouchPushIdentifyResult.Deferred("collection_disabled"))
        check(getGuestSubscription(TOPIC) == HightouchPushSubscriptionResult.NotGuest)
        check(getSubscription("fixture", TOPIC) == HightouchPushSubscriptionResult.Unavailable(DATA_COLLECTION_DISABLED))

        // UNCONFIRMED is committed only after the Keystore write and verified read-back.
        val file = File(directory, "record.json")
        while (file.json().isNull("session")) delay(50)
        val record = file.json()
        check(record.getString("deviceId") == deviceId)
        check(record.getString("phase") == "UNCONFIRMED")
        check(File(directory, "credential.bin").length() > 0)
        check(record.getLong("logoutResolvedRevision") == 1L)
        check(record.getJSONObject("floors").has("REGISTRATION"))
        check(record.getJSONObject("attempts").getJSONObject("TOKEN").getString("operation") == "TOKEN")
        check(record.getJSONObject("session").getString("origin") == "HOST")
        check(File(directory, "intent.json").json().getJSONObject("migration").getString("seed") == "NO_EVIDENCE")
    }

    private fun File.json() = JSONObject(readText())

    private fun sha256(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.encodeToByteArray()).toHexString()
}
