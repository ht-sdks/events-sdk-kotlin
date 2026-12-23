package com.hightouch.analytics.next

import android.app.Application
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.hightouch.analytics.kotlin.android.Analytics
import com.hightouch.analytics.kotlin.core.*
import com.hightouch.analytics.next.plugins.AndroidRecordScreenPlugin
import com.hightouch.analytics.next.plugins.PushNotificationTracking
import com.hightouch.analytics.kotlin.core.platform.Plugin
import com.hightouch.analytics.kotlin.core.platform.policies.CountBasedFlushPolicy
import com.hightouch.analytics.kotlin.core.utilities.*
import java.net.HttpURLConnection

class MainApplication : Application() {
    companion object {
        var analytics: Analytics? = null
            private set
    }

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.SEGMENT_WRITE_KEY.isBlank()) return

        // Replace it with your key to the encrypted storage
        val secretKey = ByteArray(32) { 1 }

        val client = Analytics(BuildConfig.SEGMENT_WRITE_KEY, applicationContext) {
            this.collectDeviceId = true
            this.trackApplicationLifecycleEvents = true
            this.trackDeepLinks = true
            this.flushPolicies = listOf(
                CountBasedFlushPolicy(100), // Flush after 3 events
//                FrequencyFlushPolicy(60000), // Flush after 5 secs
//                UnmeteredFlushPolicy(applicationContext) // Flush if network is not metered
            )
            this.requestFactory = object : RequestFactory() {
                override fun upload(apiHost: String): HttpURLConnection {
                    val connection: HttpURLConnection = openConnection("https://$apiHost/b")
                    connection.setRequestProperty("Content-Type", "text/plain")
                    connection.doOutput = true
                    connection.setChunkedStreamingMode(0)
                    return connection
                }
            }
            this.storageProvider = EncryptedStorageProvider(secretKey)
        }
        client.add(AndroidRecordScreenPlugin())
        client.add(object : Plugin {
            override val type: Plugin.Type = Plugin.Type.Enrichment
            override lateinit var analytics: Analytics

            override fun execute(event: BaseEvent): BaseEvent? {
                event.enableIntegration("AppsFlyer")
                event.disableIntegration("AppBoy")
                event.putInContext("foo", "bar")
                event.putInContextUnderKey("device", "android", true)
                event.removeFromContext("locale")
                return event
            }

        })
        client.add(PushNotificationTracking)
        analytics = client

        if (FirebaseApp.getApps(this).isNotEmpty()) {
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                if (!task.isSuccessful) Log.w("SegmentSample", "Fetching FCM registration token failed")
            }
        }
    }
}