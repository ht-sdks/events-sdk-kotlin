package com.hightouch.analytics.kotlin.push.sample.ui

import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.hightouch.analytics.kotlin.push.sample.AppPreferences
import com.hightouch.analytics.kotlin.push.sample.JwtEndpoint

@Composable
fun SettingsScreen(
    prefs: AppPreferences,
    canClose: Boolean,
    onSaved: () -> Unit,
    onClose: () -> Unit,
) {
    var writeKey by remember { mutableStateOf(prefs.effectiveWriteKey) }
    var appId by remember { mutableStateOf(prefs.effectiveAppId) }
    var apiHost by remember { mutableStateOf(prefs.effectiveApiHost) }
    var region by remember { mutableStateOf(prefs.mobileRegion) }
    var baseUrl by remember { mutableStateOf(prefs.mobileBaseUrl) }
    var messagesHost by remember { mutableStateOf(prefs.messagesHost) }
    var jwtUrl by remember { mutableStateOf(prefs.jwtUrl) }

    SampleScreen("settings", "Settings", if (canClose) onClose else null) {
        Input("settings.writeKey", "Write key", writeKey, secret = true) { writeKey = it }
        Input("settings.appId", "Android app ID", appId) { appId = it }
        Input("settings.apiHost", "Events API host (optional)", apiHost) { apiHost = it }
        Text(
            "For a mobile_api app, use aws-us-east-1 or aws-us-east-2. For a legacy app, " +
                "leave both Mobile fields blank. Changing environments requests deletion " +
                "of the previous Mobile installation in the background.",
            Modifier.testTag("settings.mobileHelp"),
        )
        Input("settings.mobileRegion", "Mobile region", region) { region = it }
        Input("settings.mobileBaseUrl", "Mobile override (https://host:port/v1/mobile)", baseUrl) { baseUrl = it }
        Input("settings.messagesHost", "Messages host (host:port)", messagesHost) { messagesHost = it }
        Input("settings.jwtUrl", "JWT endpoint URL (optional)", jwtUrl) { jwtUrl = it }
        val error = when {
            writeKey.isBlank() || appId.isBlank() -> "Enter a write key and Android app ID."
            baseUrl.isNotBlank() && region.isBlank() -> "Choose a region for the override."
            jwtUrl.isNotBlank() && JwtEndpoint.parse(jwtUrl) == null ->
                "Use an HTTPS endpoint or local HTTP URL without credentials, query or fragment."
            else -> null
        }
        if (error != null) Text(error, Modifier.testTag("settings.error"))
        Action("settings.save", "Save & connect", enabled = error == null) {
            prefs.save(writeKey, appId, apiHost, region, baseUrl, messagesHost, jwtUrl)
            onSaved()
        }
        Action("settings.reset", "Reset to local.properties") {
            prefs.resetOverrides()
            writeKey = prefs.effectiveWriteKey
            appId = prefs.effectiveAppId
            apiHost = prefs.effectiveApiHost
            region = prefs.mobileRegion
            baseUrl = prefs.mobileBaseUrl
            messagesHost = prefs.messagesHost
            jwtUrl = prefs.jwtUrl
            onSaved()
        }
    }
}
