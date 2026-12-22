package com.hightouch.analytics.kotlin.push.internal.mobile.api

import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.push.internal.mobile.Base64Url
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Separate from both analytics and inbox: no host request factory, cookies, cache or logging. */
internal class MobileApiClient(
    private val testClient: OkHttpClient? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : MobileTransport {
    private val client: OkHttpClient get() = testClient ?: sharedClient()

    override suspend fun send(request: MobileRequest): MobileResponse {
        val wire = try {
            request.toWireRequest()
        } catch (_: IllegalArgumentException) {
            // Never include the exception (it may contain a header).
            return MobileResponse(400, "invalid_request")
        }
        return execute(wire, { MobileResponse(0) }) { response ->
            MobileResponse.decode(request, response.code, response.readLimited(), response.header("Retry-After"), clock())
        }
    }

    suspend fun healthCheck(environment: MobileEnvironment): String {
        require(environment.valid())
        val url = environment.baseUrl.removeSuffix("/v1/mobile") + "/healthz"
        return execute(requestBuilder(url).build(), { it.javaClass.simpleName }) { it.code.toString() }
    }

    private suspend fun <T> execute(
        request: Request,
        failure: (IOException) -> T,
        read: (Response) -> T,
    ): T {
        if (request.body?.isOneShot() != true) return client.perform(request, failure, read)
        // A consent PUT must not inherit an idle socket. With HTTP/2 a zero-idle
        // pool can close the connection after Content-Length bytes but before
        // END_STREAM. Keep this call isolated until we finish reading the reply.
        val pool = ConnectionPool(1, 60, SECONDS)
        return try {
            client.newBuilder().connectionPool(pool).build().perform(request, failure, read)
        } finally {
            pool.evictAll()
        }
    }

    private suspend fun <T> OkHttpClient.perform(
        request: Request,
        failure: (IOException) -> T,
        read: (Response) -> T,
    ): T = suspendCancellableCoroutine { continuation ->
        val call = newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        if (!continuation.isActive) return@suspendCancellableCoroutine
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resume(failure(e))

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use(read)
                } catch (e: IOException) {
                    failure(e)
                } catch (e: Throwable) {
                    continuation.resumeWithException(e)
                    if (e is Error) throw e
                    return
                }
                continuation.resume(result)
            }
        })
    }

    private fun requestBuilder(url: String) = Request.Builder()
        .url(url)
        .header("User-Agent", "events-sdk-kotlin/${Analytics.version()}")
        .header("Accept", "application/json")

    private fun MobileRequest.toWireRequest(): Request {
        val appId = environment.appId.lowercase()
        require(MobileEnvironment(appId, environment.baseUrl).valid())
        val builder = requestBuilder(environment.baseUrl + operation.path)
            .header("X-Hightouch-App-Id", appId)
        if (!operation.profile) {
            val installation = requireNotNull(credential)
            require(installation.deviceId.isDeviceId() && installation.secret.size == 32)
            builder.header("X-Hightouch-Device-Secret", Base64Url.encode(installation.secret))
        }
        if (operation.requiresKey) {
            val key = requireNotNull(idempotencyKey)
            require(MobileValidation.lowercaseUuid(key))
            builder.header("Idempotency-Key", key)
        }
        if (jwt != null && (operation == Operation.LINK || operation.profile)) {
            require(MobileValidation.jwt(jwt))
            builder.header("Authorization", "Bearer $jwt")
        }
        require(cancelIntent == null || operation == Operation.UNLINK)
        if (operation.method == "DELETE") {
            require(body == null && linkVersion != null && linkVersion in 0..MAX_VERSION)
            builder.header("X-Hightouch-Device-Id", requireNotNull(credential).deviceId)
            builder.header("X-Hightouch-Link-Version", linkVersion.toString())
            if (cancelIntent != null) {
                require(MobileValidation.lowercaseUuid(cancelIntent))
                builder.header("X-Hightouch-Cancel-Intent", cancelIntent)
            }
            // OkHttp's no-argument delete() adds an empty body.
            return builder.method("DELETE", null).build()
        }
        val fields = MobileBodies.parse(operation, requireNotNull(body))
        if (!operation.profile) require(fields.text("deviceId") == credential?.deviceId)
        // All other writes carry idempotency keys. A lost consent reply must stay indeterminate.
        val oneShot = operation == Operation.GUEST_UPDATE || operation == Operation.PROFILE_UPDATE
        return builder.method(operation.method, JsonBody(body.toByteArray(), oneShot)).build()
    }

    companion object {
        private var shared: OkHttpClient? = null

        @Synchronized
        private fun sharedClient(): OkHttpClient = shared ?: buildClient(OkHttpClient.Builder()).also { shared = it }

        internal fun buildClient(builder: OkHttpClient.Builder): OkHttpClient = builder
            .retryOnConnectionFailure(true)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectionPool(ConnectionPool(5, 15, SECONDS))
            .connectTimeout(15, SECONDS)
            .readTimeout(20, SECONDS)
            .writeTimeout(20, SECONDS)
            .callTimeout(30, SECONDS)
            .addNetworkInterceptor { chain ->
                // OkHttp 4 parses numeric Retry-After as an Int before returning these responses.
                val response = chain.proceed(chain.request())
                val delay = response.header("Retry-After")
                if ((response.code == 503 || response.code == 408) && delay != null &&
                    delay.length >= 10 && delay.all { it in '0'..'9' }
                ) response.newBuilder().header("Retry-After", parseRetryAfter(delay).toString()).build()
                else response
            }
            .build()

        @Synchronized
        fun resetForTesting() {
            shared?.let {
                it.dispatcher.cancelAll()
                it.connectionPool.evictAll()
                it.dispatcher.executorService.shutdown()
            }
            shared = null
        }
    }
}

private class JsonBody(private val bytes: ByteArray, private val oneShot: Boolean) : RequestBody() {
    override fun contentType() = "application/json".toMediaType()
    override fun contentLength(): Long = bytes.size.toLong()
    override fun isOneShot() = oneShot
    override fun writeTo(sink: BufferedSink) {
        sink.write(bytes)
    }
}

private const val MAX_RESPONSE_BYTES = 64 * 1024L

private fun Response.readLimited(): String {
    val source = body?.source() ?: return ""
    if (source.request(MAX_RESPONSE_BYTES + 1)) throw IOException("Mobile API response too large")
    return try {
        source.readByteArray().decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        "" // Malformed text is undecodable, but the status can still be definitive (e.g. 429).
    }
}
