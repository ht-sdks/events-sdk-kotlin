package com.hightouch.analytics.kotlin.push.internal

import android.content.Context
import androidx.core.app.NotificationManagerCompat

/**
 * The OS notification permission reported on `"CEP Push Token Events"` (`registered` and
 * `disabled`) under [PROPERTY]. This file is the only place that maps the OS state to a wire
 * value; the backend and the iOS SDK share the same vocabulary.
 *
 * Android has a single on/off signal, [NotificationManagerCompat.areNotificationsEnabled], so it
 * reports only [AUTHORIZED] or [DENIED]. [DENIED] is reported whenever notifications are off,
 * including on Android 13+ before the app has shown the `POST_NOTIFICATIONS` prompt, because the
 * OS gives no way to tell "never asked" from "said no" when the host app owns the prompt.
 */
internal enum class OsNotificationPermission(val wireValue: String) {
    AUTHORIZED("authorized"),
    DENIED("denied");

    companion object {
        const val PROPERTY = "os_notification_permission"

        fun read(context: Context): OsNotificationPermission =
            if (NotificationManagerCompat.from(context).areNotificationsEnabled()) AUTHORIZED
            else DENIED
    }
}
