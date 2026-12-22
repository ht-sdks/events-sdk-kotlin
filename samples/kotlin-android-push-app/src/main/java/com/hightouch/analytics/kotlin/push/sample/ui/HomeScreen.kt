package com.hightouch.analytics.kotlin.push.sample.ui

import androidx.compose.material.Divider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.hightouch.analytics.kotlin.push.HightouchPush

@Composable
fun HomeScreen(
    mobile: Boolean,
    lastResult: String,
    onResult: (String) -> Unit,
    onLogin: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenConsent: () -> Unit,
    onOpenSilentPushLog: () -> Unit,
) {
    val state = rememberStatus(lastResult)
    val userId = state.userId
    var jwt by remember(userId) { mutableStateOf("") }
    var customToken by remember { mutableStateOf("") }

    SampleScreen("home", "Push QA") {
        Field("status.lastResult", "Last result", lastResult)
        Field("status.userId", "Requested user ID", userId ?: "None")
        Field("status.linkState", "Link state (verification at link time)", state.linkState)
        Field("status.dataDeletionStatus", "Data deletion status", state.deletionStatus)
        Action("home.settings", "Settings", onClick = onOpenSettings)
        Action("home.login", if (userId == null) "Log in" else "Switch user", onClick = onLogin)
        Action("home.logout", "Log out") {
            jwt = ""
            HightouchPush.logout()
            onResult("Logout requested")
        }
        if (mobile) {
            Action("home.consent", "Subscription consent", onClick = onOpenConsent)
        }
        if (mobile && userId != null) {
            Input("home.jwt", "JWT for current user", jwt, secret = true) { jwt = it }
            Action("home.setJwt", "Set JWT", enabled = jwt.isNotEmpty()) {
                HightouchPush.setJwt(userId, jwt)
                jwt = ""
                onResult("JWT submitted")
            }
        }

        Divider()
        Field("status.fcm", "FCM token", if (state.hasToken) "Available" else "Waiting for FCM")
        Action("home.refreshSame", "Refresh same", enabled = state.hasToken) {
            HightouchPush.fcmToken?.let {
                HightouchPush.register(it)
                onResult("Token refresh submitted")
            }
        }
        Input("home.customToken", "Custom FCM token", customToken, secret = true) { customToken = it }
        Action("home.register", "Register custom token", enabled = customToken.isNotBlank()) {
            HightouchPush.register(customToken)
            customToken = ""
            onResult("Registration submitted")
        }
        Action("home.silentLog", "Silent push log", onClick = onOpenSilentPushLog)
        Divider()
        StatusPanel(state, onResult) {
            jwt = ""
            customToken = ""
            HightouchPush.wipeData()
            onResult("Wipe requested")
        }
    }
}
