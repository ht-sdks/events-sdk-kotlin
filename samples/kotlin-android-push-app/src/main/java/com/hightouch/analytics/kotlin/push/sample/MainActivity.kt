package com.hightouch.analytics.kotlin.push.sample

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.hightouch.analytics.kotlin.push.sample.ui.ConsentScreen
import com.hightouch.analytics.kotlin.push.sample.ui.HomeScreen
import com.hightouch.analytics.kotlin.push.sample.ui.LoginScreen
import com.hightouch.analytics.kotlin.push.sample.ui.SettingsScreen
import com.hightouch.analytics.kotlin.push.sample.ui.SilentPushLogScreen

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier) {
                    AppRoot()
                }
            }
        }
    }
}

private enum class Screen { Settings, Login, Home, Consent, SilentPushLog }

@androidx.compose.runtime.Composable
private fun AppRoot() {
    val context = LocalContext.current
    val app = context.applicationContext as MainApplication

    // Guests need Home too: logout, token actions and consent are available before login.
    var screen by remember {
        mutableStateOf(if (app.sdkConfigured) Screen.Home else Screen.Settings)
    }
    var lastResult by remember { mutableStateOf("—") }
    val home = { screen = Screen.Home }
    BackHandler(enabled = app.sdkConfigured && screen != Screen.Home, onBack = home)

    // Android 13+ notification permission prompt. Fire-and-forget — the SDK is happy either way.
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { /* result not surfaced — the SDK silently no-ops without permission. */ },
    )
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    when (screen) {
        Screen.Settings -> SettingsScreen(
            prefs = app.prefs,
            canClose = app.sdkConfigured,
            onSaved = {
                if (app.reinitialize()) {
                    lastResult = "Settings applied"
                    home()
                }
            },
            onClose = home,
        )
        Screen.Login -> LoginScreen(
            mobile = app.prefs.mobileConfigured,
            onResult = {
                lastResult = it
                home()
            },
            onBack = home,
        )
        Screen.Home -> HomeScreen(
            mobile = app.prefs.mobileConfigured,
            lastResult = lastResult,
            onResult = { lastResult = it },
            onLogin = { screen = Screen.Login },
            onOpenSettings = { screen = Screen.Settings },
            onOpenConsent = { screen = Screen.Consent },
            onOpenSilentPushLog = { screen = Screen.SilentPushLog },
        )
        Screen.Consent -> ConsentScreen(
            onResult = { lastResult = it },
            onBack = home,
        )
        Screen.SilentPushLog -> SilentPushLogScreen(onBack = home)
    }
}
