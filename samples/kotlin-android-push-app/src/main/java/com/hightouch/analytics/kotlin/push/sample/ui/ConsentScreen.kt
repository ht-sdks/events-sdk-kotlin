package com.hightouch.analytics.kotlin.push.sample.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.hightouch.analytics.kotlin.push.HightouchPush
import com.hightouch.analytics.kotlin.push.HightouchPushConsentVersion
import com.hightouch.analytics.kotlin.push.HightouchPushSubscription
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult as Result
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus as StatusChoice
import kotlinx.coroutines.launch

// The version is opaque. Never extract its value or substitute a new read at write time.
private class Shown(val value: String, val version: HightouchPushConsentVersion)
private class Write(val choice: StatusChoice, val version: HightouchPushConsentVersion)

private fun HightouchPushSubscription.shown(): Shown {
    val pause = guestPaused?.let { ", guest paused: $it" }.orEmpty()
    return Shown("$status ($source)$pause", version)
}

@Composable
fun ConsentScreen(onResult: (String) -> Unit, onBack: () -> Unit) {
    var pkid by remember { mutableStateOf(HightouchPush.userId.orEmpty()) }
    var guest by remember { mutableStateOf(pkid.isEmpty()) }
    var topic by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    SampleScreen("consent", "Subscription consent", onBack) {
        Field("consent.subject", "Subject", if (guest) "Guest" else "Profile")
        Action("consent.switch", if (guest) "Use profile" else "Use guest", enabled = !busy) {
            guest = !guest
        }
        if (!guest) {
            Input("consent.pkid", "Profile ID (exact)", pkid, enabled = !busy) { pkid = it }
        }
        Input("consent.topic", "Topic ID (lowercase UUID)", topic, enabled = !busy) { topic = it }

        // Forget both versions whenever the subject or topic changes.
        key(guest, pkid, topic) {
            val scope = rememberCoroutineScope()
            var jwt by remember { mutableStateOf("") }
            var shown by remember { mutableStateOf<Shown?>(null) }
            var previous by remember { mutableStateOf<Write?>(null) }
            var message by remember { mutableStateOf("—") }
            val ready = !busy && topic.isNotEmpty() && (guest || pkid.isNotEmpty())

            fun submit(write: Write? = null, prepare: Boolean = false) {
                busy = true
                scope.launch {
                    val credential = jwt.ifEmpty { null }
                    jwt = ""
                    val result = when {
                        guest && write != null ->
                            HightouchPush.updateGuestSubscription(topic, write.choice, write.version)
                        guest -> HightouchPush.getGuestSubscription(topic)
                        write != null ->
                            HightouchPush.updateSubscription(pkid, topic, write.choice, write.version, credential)
                        prepare -> HightouchPush.prepareSubscriptionUpdate(pkid, topic, credential)
                        else -> HightouchPush.getSubscription(pkid, topic, credential)
                    }
                    if (write != null) previous = write
                    shown = when (result) {
                        is Result.Loaded -> result.subscription.shown()
                        is Result.Saved -> result.subscription.shown()
                        is Result.Prepared -> Shown("Prepared (current value not returned)", result.version)
                        is Result.Indeterminate -> result.current?.shown()
                        is Result.SavedUnverified, Result.StaleConsent, Result.NotGuest, Result.Superseded -> null
                        // Replaying a consumed version must not discard a newer displayed version.
                        is Result.NeedsVersion -> shown?.takeUnless { it.version === write?.version }
                        else -> shown
                    }
                    message = when (result) {
                        is Result.Rejected -> "Rejected(${result.code})"
                        is Result.Deferred -> "Deferred(${result.reason})"
                        else -> result.toString()
                    }
                    onResult("Consent: $message")
                    busy = false
                }
            }

            if (!guest) {
                Input("consent.jwt", "JWT for next call (optional)", jwt, enabled = !busy, secret = true) { jwt = it }
            }
            Action("consent.read", "Read", enabled = ready) { submit() }
            if (!guest) {
                Action("consent.prepare", "Prepare update", enabled = ready) { submit(prepare = true) }
            }
            Field("consent.value", "Subscription", shown?.value ?: "No current value")
            Field("consent.version", "Version", if (shown != null) "Ready" else "None")
            Field("consent.result", "Result", if (busy) "Working…" else message)
            Action("consent.subscribe", "Subscribe", enabled = ready && shown != null) {
                shown?.let { submit(Write(StatusChoice.SUBSCRIBED, it.version)) }
            }
            Action("consent.unsubscribe", "Unsubscribe", enabled = ready && shown != null) {
                shown?.let { submit(Write(StatusChoice.UNSUBSCRIBED, it.version)) }
            }
            Action("consent.replay", "Replay previous version", enabled = ready && previous != null) {
                previous?.let { submit(it) }
            }
        }
    }
}
