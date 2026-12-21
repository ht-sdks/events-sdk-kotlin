package com.hightouch.analytics.kotlin.push.sample

import com.hightouch.analytics.kotlin.push.HightouchPushAuthHandler
import com.hightouch.analytics.kotlin.push.HightouchPushJwtCallback
import com.hightouch.analytics.kotlin.push.HightouchPushJwtRequestReason
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Companion to PushTestApp's test-token-server.mjs. Signing keys stay on the QA machine. */
internal class JwtEndpoint(private val url: URL, private val appId: String) {
    // No generated toString containing a credential.
    class Answer(val pkid: String, val jwt: String)

    // Capture one configuration, not an Activity or mutable settings from another installation.
    val authHandler = object : HightouchPushAuthHandler {
        override fun onJwtRequested(
            userId: String,
            reason: HightouchPushJwtRequestReason,
            callback: HightouchPushJwtCallback,
        ) {
            appScope.launch {
                callback.onJwt(fetch(userId)?.takeIf { it.pkid == userId }?.jwt)
            }
        }
    }

    suspend fun fetch(userId: String): Answer? = withContext(Dispatchers.IO) {
        // Never surface the response body or a parse exception (which can include the JWT).
        runCatching { request(userId) }.getOrNull()
    }

    private fun request(userId: String): Answer? {
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.apply {
                requestMethod = "POST"
                instanceFollowRedirects = false
                useCaches = false
                connectTimeout = 4_000
                readTimeout = 4_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Cache-Control", "no-store")
            }
            val body = JSONObject().put("appId", appId.lowercase()).put("userId", userId)
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val response = connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            val pkid = response.opt("pkid") as? String ?: return null
            val jwt = response.opt("jwt") as? String ?: return null
            if (pkid.isBlank() || jwt.isBlank()) return null
            return Answer(pkid, jwt)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun parse(value: String): URL? = runCatching {
            val uri = URI(value)
            require(!uri.host.isNullOrBlank() && uri.userInfo == null && uri.query == null && uri.fragment == null)
            require(uri.scheme == "https" || (uri.scheme == "http" && uri.host in listOf("localhost", "10.0.2.2")))
            uri.toURL()
        }.getOrNull()
    }
}
