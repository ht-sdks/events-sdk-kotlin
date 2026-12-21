package com.hightouch.analytics.kotlin.push.internal.mobile.api

import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.push.internal.mobile.Base64Url
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileClock
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import com.hightouch.analytics.kotlin.push.internal.mobile.Stamp
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Separate from both analytics and inbox: no host request factory, cookies, cache or logging. */
internal class MobileApiClient(
    private val testClient: OkHttpClient? = null,
    private val clock: MobileClock = MobileClock { Stamp(System.currentTimeMillis(), 0L, null) },
) : MobileTransport {
    private val client: OkHttpClient get() = testClient ?: sharedClient()

    override suspend fun send(request: MobileRequest): MobileResponse {
        val wire = try {
            request.toWireRequest()
        } catch (_: IllegalArgumentException) {
            // Reject invalid journal input locally. Never include the exception (it may contain a header).
            return MobileResponse(400, "invalid_request")
        }
        return execute(wire, { MobileResponse(0) }) { response ->
            val body = response.readLimited()
            val retryAfter = wire.tag(Exchange::class.java)?.retryAfter ?: response.header("Retry-After")
            MobileResponse.decode(request, response.code, body, retryAfter, clock.now().wall)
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
    ): T = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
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
        .tag(Exchange::class.java, Exchange())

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
        val frozen = requireNotNull(body)
        val fields = MobileBodies.parse(operation, frozen)
        if (!operation.profile) require(fields.text("deviceId") == credential?.deviceId)
        return builder.method(operation.method, FrozenJson(frozen.toByteArray())).build()
    }

    companion object {
        private var shared: OkHttpClient? = null

        @Synchronized
        private fun sharedClient(): OkHttpClient = shared ?: buildClient(OkHttpClient.Builder()).also { shared = it }

        internal fun buildClient(builder: OkHttpClient.Builder): OkHttpClient = builder
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectionPool(ConnectionPool(5, 15, SECONDS))
            .connectTimeout(15, SECONDS)
            .readTimeout(20, SECONDS)
            .writeTimeout(20, SECONDS)
            .callTimeout(30, SECONDS)
            .addNetworkInterceptor(ExchangeGuard)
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

private class FrozenJson(private val bytes: ByteArray) : RequestBody() {
    override fun contentType() = "application/json".toMediaType()
    override fun contentLength(): Long = bytes.size.toLong()
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) {
        sink.write(bytes)
    }
}

// Follow-ups copy the request tag, so guard every exchange for this call.
private class Exchange {
    val started = AtomicBoolean()
    @Volatile var retryAfter: String? = null
}

private object ExchangeGuard : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val exchange = request.tag(Exchange::class.java) ?: throw IOException("Missing exchange tag")
        if (exchange.started.getAndSet(true)) throw IOException("Refused repeat Mobile API exchange")
        val response = chain.proceed(request)
        // Keep 503 Retry-After for our decoder only. OkHttp can replay a bodyless DELETE
        // on zero even with retries off, or throw on a delay that overflows an Int.
        if (response.code == 503) {
            exchange.retryAfter = response.header("Retry-After") ?: return response
            return response.newBuilder().removeHeader("Retry-After").build()
        }
        return response
    }
}

private const val MAX_RESPONSE_BYTES = 64 * 1024L

private fun Response.readLimited(): String {
    val source = body?.source() ?: return ""
    val buffer = Buffer()
    while (buffer.size <= MAX_RESPONSE_BYTES) {
        if (source.read(buffer, MAX_RESPONSE_BYTES + 1 - buffer.size) == -1L) {
            return try {
                buffer.readByteArray().decodeToString(throwOnInvalidSequence = true)
            } catch (_: CharacterCodingException) {
                "" // Malformed text is undecodable, but the status can still be definitive (e.g. 429).
            }
        }
    }
    throw IOException("Mobile API response too large")
}
