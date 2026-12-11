package com.hightouch.analytics.kotlin.push.fcm

import android.content.Context
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.hightouch.analytics.kotlin.push.HightouchPush
import com.hightouch.analytics.kotlin.push.messages.internal.HTMessageCommand
import com.hightouch.analytics.kotlin.push.messages.internal.HightouchMessagesTrigger
import com.hightouch.analytics.kotlin.push.notification.HightouchNotificationPresenter

/**
 * The SDK's default [FirebaseMessagingService] subclass.
 *
 * This service is registered automatically by the `android-push` module's manifest at
 * `priority="-1"` so that a host app's own [FirebaseMessagingService] (if any) wins. Two
 * integration patterns are supported:
 *
 *  - **No host-app FMS** — the host app does nothing. Our service receives FCM callbacks and
 *    forwards to [HightouchPush.register] / [HightouchNotificationPresenter.handle].
 *
 *  - **Host-app FMS** — the host app's service receives the callbacks first. The host calls
 *    [handleTokenRefresh] and [handleMessageReceived] to forward to us. [handleMessageReceived]
 *    returns `false` if the message is not a Hightouch push, so the host can continue handling
 *    it.
 */
class HightouchFirebaseMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        handleTokenRefresh(token)
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        handleMessageReceived(this, remoteMessage)
    }

    companion object {

        /**
         * Forward an FCM token refresh to the Hightouch SDK. Routed through the upload gate so a
         * redelivered unchanged token doesn't emit a duplicate "registered" event; a genuinely
         * new token always passes the gate. No-op if the SDK has not been initialized yet — the
         * token fetch in `initialize()` recovers the token in that case.
         */
        @JvmStatic
        fun handleTokenRefresh(token: String) {
            HightouchPush.registerIfDue(token)
        }

        /**
         * Forward an FCM message to the Hightouch SDK.
         *
         * A push carrying a `hightouch.command` (a message sync) is executed here and never displays
         * a notification; the server never sends `customData` with a command. It blocks FCM's
         * message thread for up to [HightouchMessagesTrigger.SELF_IMPOSED_DEADLINE_MILLIS] while the
         * command runs.
         *
         * Every Hightouch push also re-checks the OS notification permission and reports a change,
         * so a user who turned notifications off without reopening the app is corrected.
         *
         * @return `true` if the message was a Hightouch push (the SDK claimed it); `false` if
         *   not — in which case the calling [FirebaseMessagingService] is expected to keep
         *   handling the message itself (display its own notification, etc.).
         */
        @JvmStatic
        fun handleMessageReceived(context: Context, remoteMessage: RemoteMessage): Boolean {
            // Checked before the presenter, whose HTPushPayload guard drops a push with no messageId,
            // which a command-only push may omit. A push with an unrecognized verb falls through.
            val command = HTMessageCommand.parse(remoteMessage.data)
            if (command != null) {
                HightouchPush.onPushReceived()
                HightouchMessagesTrigger.handle(command)
                return true
            }
            val claimed = HightouchNotificationPresenter.handle(context, remoteMessage)
            if (claimed) HightouchPush.onPushReceived()
            return claimed
        }
    }
}
