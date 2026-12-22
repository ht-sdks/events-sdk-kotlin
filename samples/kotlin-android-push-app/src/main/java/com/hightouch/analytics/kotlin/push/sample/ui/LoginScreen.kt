package com.hightouch.analytics.kotlin.push.sample.ui

import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.hightouch.analytics.kotlin.push.HightouchPush
import com.hightouch.analytics.kotlin.push.HightouchPushIdentifyResult
import com.hightouch.analytics.kotlin.push.sample.SdkInitializer
import kotlinx.coroutines.launch

@Composable
fun LoginScreen(mobile: Boolean, onResult: (String) -> Unit, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val endpoint = SdkInitializer.jwtEndpoint
    var userId by remember { mutableStateOf("") }
    var jwt by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    SampleScreen("login", if (HightouchPush.userId == null) "Log in" else "Switch user", onBack) {
        Input("login.userId", "User ID (exact)", userId, enabled = !busy) {
            userId = it
            jwt = ""
            message = ""
        }
        if (mobile) {
            Input("login.jwt", "JWT (optional)", jwt, enabled = !busy, secret = true) { jwt = it }
            if (endpoint != null) {
                Action("login.fetchJwt", "Fetch JWT", enabled = !busy && userId.isNotEmpty()) {
                    busy = true
                    jwt = ""
                    scope.launch {
                        val answer = endpoint.fetch(userId)
                        if (answer != null) {
                            userId = answer.pkid
                            jwt = answer.jwt
                            message = "JWT loaded"
                        } else {
                            message = "JWT request failed"
                        }
                        busy = false
                    }
                }
                Text(
                    "With an empty JWT field the SDK can still request one. Clear the endpoint " +
                        "in Settings to test without the handler.",
                    Modifier.testTag("login.handlerHelp"),
                )
            }
            Action("login.clearJwt", "Clear JWT", enabled = !busy && jwt.isNotEmpty()) {
                jwt = ""
                message = ""
            }
        }
        Text(if (busy) "Working…" else message, Modifier.testTag("login.message"))
        Action("login.identify", "Identify", enabled = !busy && userId.isNotEmpty()) {
            // Direct account switch: do not logout or normalize the subject before identifying.
            if (mobile) {
                busy = true
                scope.launch {
                    val credential = jwt.ifEmpty { null }
                    jwt = ""
                    val result = HightouchPush.identify(userId, jwt = credential)
                    val detail = when (result) {
                        HightouchPushIdentifyResult.ReusedLink -> "ReusedLink (no new JWT verification)"
                        is HightouchPushIdentifyResult.Deferred -> "Deferred(${result.reason})"
                        else -> result.toString()
                    }
                    onResult("Identify: $detail")
                }
            } else {
                HightouchPush.identify(userId)
                onResult("Legacy identify submitted")
            }
        }
    }
}
