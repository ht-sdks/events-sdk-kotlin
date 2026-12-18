package com.hightouch.analytics.kotlin.push.internal

import android.content.Context
import androidx.core.app.NotificationManagerCompat

internal enum class OsNotificationPermission(val wireValue: String) {
    AUTHORIZED("authorized"),
    // On Android 13+, areNotificationsEnabled() also returns false before the first prompt.
    DENIED("denied");

    companion object {
        const val PROPERTY = "os_notification_permission"

        fun read(context: Context): OsNotificationPermission =
            if (NotificationManagerCompat.from(context).areNotificationsEnabled()) AUTHORIZED
            else DENIED
    }
}
