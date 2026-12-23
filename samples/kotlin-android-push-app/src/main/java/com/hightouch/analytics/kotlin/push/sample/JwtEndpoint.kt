package com.hightouch.analytics.kotlin.push.sample

import com.hightouch.analytics.kotlin.push.HightouchPushAuthHandler
import com.hightouch.analytics.kotlin.push.HightouchPushJwtCallback
import com.hightouch.analytics.kotlin.push.HightouchPushJwtRequestReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.coroutines.resume

/** Companion to PushTestApp's test-token-server.mjs. Signing keys stay on the QA machine. */
internal class JwtEndpoint(private val url: HttpUrl, private val appId: String) {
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

    // Include time queued in OkHttp's dispatcher in the budget for the SDK's 10-second callback.
    suspend fun fetch(userId: String): Answer? = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
        val body = JSONObject().put("appId", appId.lowercase()).put("userId", userId)
        val request = Request.Builder()
            .url(url)
            .header("Cache-Control", "no-store")
            .post(body.toString().toByteArray().toRequestBody("application/json".toMediaType()))
            .build()
        execute(request)
    }

    private suspend fun execute(request: Request): Answer? = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        if (!continuation.isActive) return@suspendCancellableCoroutine
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resume(null)

            override fun onResponse(call: Call, response: Response) {
                val answer = try {
                    response.use { it.readAnswer() }
                } catch (_: IOException) {
                    null
                } catch (_: JSONException) {
                    // Parse errors can contain the JWT. Don't expose them to logs or UI.
                    null
                }
                continuation.resume(answer)
            }
        })
    }

    private fun Response.readAnswer(): Answer? {
        if (code != 200) return null
        val source = body?.source() ?: return null
        if (source.request(MAX_RESPONSE_BYTES + 1)) return null
        val response = JSONObject(source.readUtf8())
        val pkid = response.opt("pkid") as? String ?: return null
        val jwt = response.opt("jwt") as? String ?: return null
        if (pkid.isBlank() || jwt.isBlank()) return null
        return Answer(pkid, jwt)
    }

    companion object {
        private const val FETCH_TIMEOUT_MS = 8_000L
        private const val MAX_RESPONSE_BYTES = 16 * 1024L
        private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val client by lazy {
            OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(4, SECONDS)
                .readTimeout(4, SECONDS)
                .callTimeout(FETCH_TIMEOUT_MS, MILLISECONDS)
                .build()
        }

        fun parse(value: String): HttpUrl? {
            val uri = try {
                URI(value)
            } catch (_: URISyntaxException) {
                return null
            }
            if (uri.host.isNullOrBlank() || uri.userInfo != null || uri.query != null || uri.fragment != null) return null
            val localHttp = uri.scheme == "http" && uri.host in listOf("localhost", "10.0.2.2")
            if (uri.scheme != "https" && !localHttp) return null
            return value.toHttpUrlOrNull()
        }
    }
}
