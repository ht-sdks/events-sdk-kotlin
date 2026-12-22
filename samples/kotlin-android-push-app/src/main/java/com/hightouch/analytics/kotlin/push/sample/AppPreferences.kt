package com.hightouch.analytics.kotlin.push.sample

import android.content.Context

/**
 * Stores runtime overrides for the SDK credentials. Mirrors the iOS app's UserDefaults-backed
 * overrides on `SettingsView`.
 */
class AppPreferences(context: Context) {

    private val prefs =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // An explicit empty override can turn off Mobile or the JWT endpoint even when
    // local.properties supplies defaults. Only the endpoint URL belongs here, never a JWT.
    val effectiveWriteKey get() = prefs.getString("writeKey", BuildConfig.HIGHTOUCH_WRITE_KEY).orEmpty()
    val effectiveAppId get() = prefs.getString("appId", BuildConfig.HIGHTOUCH_APP_ID).orEmpty()
    val effectiveApiHost get() = prefs.getString("apiHost", BuildConfig.HIGHTOUCH_API_HOST).orEmpty()
    val mobileRegion get() = prefs.getString("mobileRegion", BuildConfig.HIGHTOUCH_MOBILE_REGION).orEmpty()
    val mobileBaseUrl get() = prefs.getString("mobileBaseUrl", BuildConfig.HIGHTOUCH_MOBILE_BASE_URL).orEmpty()
    val messagesHost get() = prefs.getString("messagesHost", BuildConfig.HIGHTOUCH_MESSAGES_HOST).orEmpty()
    val jwtUrl get() = prefs.getString("jwtUrl", BuildConfig.HIGHTOUCH_JWT_URL).orEmpty()

    val mobileConfigured get() = mobileRegion.isNotBlank() || mobileBaseUrl.isNotBlank()

    fun save(
        writeKey: String,
        appId: String,
        apiHost: String,
        mobileRegion: String,
        mobileBaseUrl: String,
        messagesHost: String,
        jwtUrl: String,
    ) {
        prefs.edit()
            .putString("writeKey", writeKey)
            .putString("appId", appId)
            .putString("apiHost", apiHost)
            .putString("mobileRegion", mobileRegion)
            .putString("mobileBaseUrl", mobileBaseUrl)
            .putString("messagesHost", messagesHost)
            .putString("jwtUrl", jwtUrl)
            .apply()
    }

    fun resetOverrides() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val FILE = "hightouch_push_sample"
    }
}
