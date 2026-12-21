package com.hightouch.analytics.kotlin.push.sample.ui

import androidx.compose.material.Divider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import com.hightouch.analytics.kotlin.core.InternalHightouchApi
import com.hightouch.analytics.kotlin.push.HightouchPush
import com.hightouch.analytics.kotlin.push.mobileDiagnostics
import com.hightouch.analytics.kotlin.push.mobileHealthCheck
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class Status(
    val userId: String?,
    val linkState: String,
    val deletionStatus: String,
    val dataCollectionEnabled: Boolean,
    val anonymousId: String,
    val hasToken: Boolean,
    val notificationsEnabled: Boolean,
    val diagnostics: Map<String, String>,
)

@OptIn(InternalHightouchApi::class)
@Composable
internal fun rememberStatus(lastResult: String): Status {
    val context = LocalContext.current
    fun read() = Status(
        userId = HightouchPush.userId,
        linkState = HightouchPush.linkState.toString(),
        deletionStatus = HightouchPush.dataDeletionStatus.toString(),
        dataCollectionEnabled = HightouchPush.isDataCollectionEnabled,
        anonymousId = HightouchPush.anonymousId,
        hasToken = !HightouchPush.fcmToken.isNullOrEmpty(),
        notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled(),
        diagnostics = HightouchPush.mobileDiagnostics,
    )

    // Re-read after an action and poll for asynchronous changes (FCM, link, deletion).
    val initial = remember { read() }
    return produceState(initial, lastResult) {
        while (true) {
            value = read()
            delay(1_000)
        }
    }.value
}

@OptIn(InternalHightouchApi::class)
@Composable
internal fun StatusPanel(state: Status, onResult: (String) -> Unit, onWipe: () -> Unit) {
    val scope = rememberCoroutineScope()
    var gateway by remember { mutableStateOf("Not checked") }
    Action("status.checkGateway", "Check gateway", enabled = gateway != "Checking…") {
        gateway = "Checking…"
        scope.launch {
            gateway = HightouchPush.mobileHealthCheck()
            onResult("Gateway: $gateway")
        }
    }
    Field("status.gateway", "Gateway /healthz", gateway)
    Field("status.anonymousId", "Anonymous ID", state.anonymousId)
    Field("status.notifications", "Notifications enabled", state.notificationsEnabled.toString())
    Field("status.collection", "Data collection enabled", state.dataCollectionEnabled.toString())
    Action("status.stop", "Stop data collection") {
        HightouchPush.setDataCollectionEnabled(false)
        onResult("Collection stopped")
    }
    Action("status.start", "Start data collection") {
        HightouchPush.setDataCollectionEnabled(true)
        onResult("Collection started")
    }
    Action("status.wipe", "Wipe data", onClick = onWipe)
    Divider()
    // The SDK exposes only redacted diagnostics, including installation ID and token suffixes.
    state.diagnostics.toSortedMap().forEach { (key, value) ->
        Field("status.diagnostic.$key", key, value)
    }
}
