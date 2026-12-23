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
    var draft by remember(prefs) { mutableStateOf(prefs.load()) }

    SampleScreen("settings", "Settings", if (canClose) onClose else null) {
        Input("settings.writeKey", "Write key", draft.writeKey, secret = true) {
            draft = draft.copy(writeKey = it)
        }
        Input("settings.appId", "Android app ID", draft.appId) { draft = draft.copy(appId = it) }
        Input("settings.apiHost", "Events API host (optional)", draft.apiHost) {
            draft = draft.copy(apiHost = it)
        }
        Text(
            "For a mobile_api app, use aws-us-east-1 or aws-us-east-2. For a legacy app, " +
                "leave both Mobile fields blank. Changing environments requests deletion " +
                "of the previous Mobile installation in the background.",
            Modifier.testTag("settings.mobileHelp"),
        )
        Input("settings.mobileRegion", "Mobile region", draft.mobileRegion) {
            draft = draft.copy(mobileRegion = it)
        }
        Input("settings.mobileBaseUrl", "Mobile override (https://host:port/v1/mobile)", draft.mobileBaseUrl) {
            draft = draft.copy(mobileBaseUrl = it)
        }
        Input("settings.messagesHost", "Messages host (host:port)", draft.messagesHost) {
            draft = draft.copy(messagesHost = it)
        }
        Input("settings.jwtUrl", "JWT endpoint URL (optional)", draft.jwtUrl) {
            draft = draft.copy(jwtUrl = it)
        }
        val error = when {
            draft.writeKey.isBlank() || draft.appId.isBlank() -> "Enter a write key and Android app ID."
            draft.mobileBaseUrl.isNotBlank() && draft.mobileRegion.isBlank() -> "Choose a region for the override."
            draft.jwtUrl.isNotBlank() && JwtEndpoint.parse(draft.jwtUrl) == null ->
                "Use an HTTPS endpoint or local HTTP URL without credentials, query or fragment."
            else -> null
        }
        if (error != null) Text(error, Modifier.testTag("settings.error"))
        Action("settings.save", "Save & connect", enabled = error == null) {
            prefs.save(draft)
            onSaved()
        }
        Action("settings.reset", "Reset to local.properties") {
            prefs.resetOverrides()
            draft = prefs.load()
            onSaved()
        }
    }
}
