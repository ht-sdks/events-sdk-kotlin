package com.hightouch.analytics.kotlin.push.sample

import android.content.Context

internal data class AppSettings(
    val writeKey: String,
    val appId: String,
    val apiHost: String,
    val mobileRegion: String,
    val mobileBaseUrl: String,
    val messagesHost: String,
    val jwtUrl: String,
) {
    override fun toString() = "AppSettings(redacted)"
}

/**
 * Stores runtime overrides for the SDK credentials. Mirrors the iOS app's UserDefaults-backed
 * overrides on `SettingsView`.
 */
class AppPreferences(context: Context) {

    private val prefs =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private val mobileRegion get() = prefs.getString("mobileRegion", BuildConfig.HIGHTOUCH_MOBILE_REGION).orEmpty()
    private val mobileBaseUrl get() = prefs.getString("mobileBaseUrl", BuildConfig.HIGHTOUCH_MOBILE_BASE_URL).orEmpty()

    val mobileConfigured get() = mobileRegion.isNotBlank() || mobileBaseUrl.isNotBlank()

    // An explicit empty override can turn off Mobile or the JWT endpoint even when
    // local.properties supplies defaults. Only the endpoint URL belongs here, never a JWT.
    internal fun load() = AppSettings(
        writeKey = prefs.getString("writeKey", BuildConfig.HIGHTOUCH_WRITE_KEY).orEmpty(),
        appId = prefs.getString("appId", BuildConfig.HIGHTOUCH_APP_ID).orEmpty(),
        apiHost = prefs.getString("apiHost", BuildConfig.HIGHTOUCH_API_HOST).orEmpty(),
        mobileRegion = mobileRegion,
        mobileBaseUrl = mobileBaseUrl,
        messagesHost = prefs.getString("messagesHost", BuildConfig.HIGHTOUCH_MESSAGES_HOST).orEmpty(),
        jwtUrl = prefs.getString("jwtUrl", BuildConfig.HIGHTOUCH_JWT_URL).orEmpty(),
    )

    internal fun save(settings: AppSettings) {
        prefs.edit()
            .putString("writeKey", settings.writeKey)
            .putString("appId", settings.appId)
            .putString("apiHost", settings.apiHost)
            .putString("mobileRegion", settings.mobileRegion)
            .putString("mobileBaseUrl", settings.mobileBaseUrl)
            .putString("messagesHost", settings.messagesHost)
            .putString("jwtUrl", settings.jwtUrl)
            .apply()
    }

    fun resetOverrides() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val FILE = "hightouch_push_sample"
    }
}
