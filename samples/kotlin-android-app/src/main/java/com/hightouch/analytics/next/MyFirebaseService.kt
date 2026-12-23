package com.hightouch.analytics.next

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class MyFirebaseService : FirebaseMessagingService() {

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        Log.d("SegmentSample", "push notification received")
        super.onMessageReceived(remoteMessage)
        val data = remoteMessage.data
        val title = data["title"]
        val body = data["content"]

        MainApplication.analytics?.track("Push Notification Received", buildJsonObject {
            val campaign = buildJsonObject {
                put("medium", "Push")
                put("source", "FCM")
                put("name", title)
                put("content", body)
            }
            put("campaign", campaign)
        })

        val intent = Intent(applicationContext, MainActivity::class.java).apply {
            putExtra("push_notification", true)
        }
        val pi = PendingIntent.getActivity(applicationContext, 101, intent, PendingIntent.FLAG_IMMUTABLE)
        val nm = applicationContext.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        nm.createNotificationChannel(NotificationChannel("222", "my_channel", NotificationManager.IMPORTANCE_HIGH))
        val builder = NotificationCompat.Builder(applicationContext, "222")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(body)
            .setAutoCancel(true)
            .setContentText(title)
            .setContentIntent(pi)
            .setDeleteIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_HIGH)

        nm.notify(123456789, builder.build())
    }
}