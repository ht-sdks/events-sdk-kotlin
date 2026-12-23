package com.hightouch.analytics.kotlin.push.internal.mobile.api

import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.push.internal.mobile.MAX_VERSION
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus as Status
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationCredential
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.net.InetAddress
import java.net.Proxy
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

internal class MobileApiClientTest {
    private val app = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val device = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    private val key = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
    private val intent = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
    private val topic = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"
    private val token = "AbC:abc_X-z9"
    private val jwt = "aaa.bbb.ccc"
    private val version = 4294967297L
    private val credential = InstallationCredential(device, ByteArray(32) { it.toByte() }, 0)
    private val metadata = buildJsonObject { put("os", "Android") }
    private val server = MockWebServer()
    private val cancelled = CountDownLatch(1)
    private val released = AtomicInteger()
    private lateinit var environment: MobileEnvironment
    private lateinit var client: OkHttpClient
    private lateinit var api: MobileApiClient

    companion object {
        private const val HOST = "mobile.hightouch.dev"
        private val certificate = HeldCertificate.Builder().addSubjectAlternativeName(HOST).build()
        private val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        private val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
    }

    private fun builder() = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        // Supply multiple routes: connection recovery can replay a dropped request on a second address.
        .dns(object : Dns {
            override fun lookup(hostname: String) = List(2) { InetAddress.getByName("127.0.0.1") }
        })
        .eventListener(object : EventListener() {
            override fun canceled(call: Call) = cancelled.countDown()
            override fun connectionReleased(call: Call, connection: Connection) {
                released.incrementAndGet()
            }
        })

    @BeforeEach
    fun start() {
        server.protocols = listOf(Protocol.HTTP_1_1)
        server.useHttps(serverTls.sslSocketFactory(), false)
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        environment = MobileEnvironment(app.uppercase(), "https://$HOST:${server.port}/v1/mobile")
        client = MobileApiClient.buildClient(builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager))
        api = MobileApiClient(client)
    }

    @AfterEach
    fun close() {
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
        server.shutdown()
    }

    private fun request(operation: Operation, env: MobileEnvironment = environment): MobileRequest {
        val body = when (operation) {
            Operation.REGISTER -> MobilePayload.register(device, token, metadata, startLinkIntent = true)
            Operation.TOKEN -> MobilePayload.token(device, token, version, metadata)
            Operation.STATE -> MobilePayload.state(device, key)
            Operation.LINK_INTENT -> MobilePayload.linkIntent(device, version)
            Operation.LINK -> MobilePayload.link(device, version, intent, " É\" ")
            Operation.UNLINK -> MobilePayload.unlink(version, intent)
            Operation.WIPE -> MobilePayload.wipe(version)
            Operation.GUEST_READ -> MobilePayload.guestRead(device, version, topic)
            Operation.GUEST_UPDATE -> MobilePayload.guestUpdate(device, version, topic, "v1", Status.SUBSCRIBED)
            Operation.PROFILE_READ -> MobilePayload.profileRead("P", topic, true)
            Operation.PROFILE_UPDATE -> MobilePayload.profileUpdate("P", topic, "opaque", Status.UNSUBSCRIBED)
        }
        return MobileRequest(env, body, credential, jwt, idempotencyKey = key)
    }

    private fun take(): RecordedRequest = checkNotNull(server.takeRequest(5, SECONDS))

    @Test
    fun `exact UTF-8 requests and scoped credentials on all 11 routes`() = runBlocking {
        val session = """"deviceId":"$device","expectedLinkVersion":4294967297"""
        val golden = mapOf(
            Operation.REGISTER to ("POST /devices" to
                """{"deviceId":"$device","token":"$token","platform":"android","metadata":{"os":"Android"},"startLinkIntent":true}"""),
            Operation.TOKEN to ("PUT /devices/token" to
                """{"deviceId":"$device","token":"$token","metadata":{"os":"Android"},"expectedTokenVersion":4294967297}"""),
            Operation.STATE to ("POST /devices/state" to """{"deviceId":"$device","requestId":"$key"}"""),
            Operation.LINK_INTENT to ("PUT /devices/link-intent" to """{$session}"""),
            Operation.LINK to ("PUT /devices/link" to """{$session,"intentRequestId":"$intent","userId":" É\" "}"""),
            Operation.UNLINK to ("DELETE /devices/link" to ""),
            Operation.WIPE to ("DELETE /devices" to ""),
            Operation.GUEST_READ to ("POST /devices/subscriptions/read" to """{$session,"topicId":"$topic"}"""),
            Operation.GUEST_UPDATE to ("PUT /devices/subscriptions" to
                """{$session,"topicId":"$topic","expectedConsentVersion":"v1","consentStatus":"subscribed"}"""),
            Operation.PROFILE_READ to ("POST /subscriptions/read" to """{"profileId":"P","topicId":"$topic","intentOnly":true}"""),
            Operation.PROFILE_UPDATE to ("PUT /subscriptions" to
                """{"profileId":"P","topicId":"$topic","expectedConsentVersion":"opaque","consentStatus":"unsubscribed"}"""),
        )
        assertEquals(Operation.entries.toSet(), golden.keys)
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            for ((operation, expected) in golden) {
                server.enqueue(MockResponse().setResponseCode(429).addHeader("Set-Cookie: user=secret").setBody("WAF"))
                val request = request(operation)
                assertEquals("MobileRequest($operation)", request.toString())
                assertEquals("rate_limited", api.send(request).code)
                val wire = take()
                val (route, json) = expected
                assertNotNull(wire.handshake)
                assertEquals(route.substringBefore(" "), wire.method)
                assertEquals("/v1/mobile${route.substringAfter(" ")}", wire.path)
                assertEquals(json, wire.body.readUtf8())
                assertEquals(json.toByteArray().size.toLong(), wire.bodySize)
                val profile = operation in setOf(Operation.PROFILE_READ, Operation.PROFILE_UPDATE)
                val write = !profile && operation !in setOf(Operation.STATE, Operation.GUEST_READ, Operation.GUEST_UPDATE)
                val headers = mutableMapOf(
                    "X-Hightouch-App-Id" to app, "Accept" to "application/json",
                    "User-Agent" to "events-sdk-kotlin/${Analytics.version()}",
                )
                if (!profile) headers["X-Hightouch-Device-Secret"] = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
                if (write) headers["Idempotency-Key"] = key
                if (operation == Operation.LINK || profile) headers["Authorization"] = "Bearer $jwt"
                if (operation == Operation.UNLINK) headers["X-Hightouch-Cancel-Intent"] = intent
                if (json.isEmpty()) {
                    headers["X-Hightouch-Device-Id"] = device
                    headers["X-Hightouch-Link-Version"] = "4294967297"
                } else {
                    headers["Content-Type"] = "application/json"
                    headers["Content-Length"] = json.toByteArray().size.toString()
                }
                for ((name, value) in headers) assertEquals(listOf(value), wire.headers.values(name))
                assertEquals(headers.keys, wire.headers.names() - setOf("Host", "Connection", "Accept-Encoding"))
                assertNull(wire.getHeader("Transfer-Encoding"))
                assertNull(wire.getHeader("Content-Encoding"))
            }
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun `optional fields are omitted and key and body survive connection recovery`() = runBlocking {
        assertEquals("""{"deviceId":"$device","token":"$token","platform":"android"}""", MobilePayload.register(device, token).body)
        assertEquals("""{"deviceId":"$device"}""", MobilePayload.state(device).body)
        assertEquals("""{"profileId":"P","topicId":"$topic"}""", MobilePayload.profileRead("P", topic).body)
        val update = request(Operation.TOKEN)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"code":"stale_token"}"""))
        assertEquals("stale_token", api.send(update).code)
        repeat(2) {
            val wire = take()
            assertEquals(update.body, wire.body.readUtf8())
            assertEquals(key, wire.getHeader("Idempotency-Key"))
        }
    }

    @Test
    fun `identifier budgets use the actual escaped link and profile schemas`() {
        for (build in listOf<(String) -> MobilePayload>(
            { MobilePayload.link(device, MAX_VERSION, intent, it) },
            { MobilePayload.profileRead(it, topic) },
        )) {
            val escaped = "é\""
            val exact = escaped + "x".repeat(16384 - build(escaped).body!!.toByteArray().size)
            assertEquals(16384, build(exact).body!!.toByteArray().size)
            assertThrows(IllegalArgumentException::class.java) { build(exact + "x") }
        }
    }

    @Test
    fun `16 KiB counts encoded bytes and invalid requests never reach transport`() = runBlocking {
        fun body(value: String) = MobilePayload.profileUpdate("P", topic, value, Status.SUBSCRIBED)
        val size = 16 * 1024
        val version = "é" + "x".repeat(size - body("é").body!!.toByteArray().size)
        val exact = body(version)
        assertEquals(size, exact.body!!.toByteArray().size)
        assertThrows(IllegalArgumentException::class.java) { body(version + "x") }
        assertThrows(IllegalArgumentException::class.java) { MobilePayload.register(device, "a b") }
        assertThrows(IllegalArgumentException::class.java) { MobilePayload.state(device.uppercase()) }
        assertThrows(IllegalArgumentException::class.java) { MobilePayload.linkIntent(device, MAX_VERSION + 1) }
        assertThrows(IllegalArgumentException::class.java) { MobilePayload.guestRead(device, -1, topic) }
        for (invalid in listOf(
            MobileRequest(environment, MobilePayload.state(device)),
            MobileRequest(environment, MobilePayload.profileRead("P", topic), jwt = "bad"),
            MobileRequest(environment, MobilePayload.state(topic), credential),
            MobileRequest(environment, MobilePayload.token(device, token, 1), credential),
            MobileRequest(environment, MobilePayload.wipe(-1), credential, idempotencyKey = key),
            MobileRequest(environment, MobilePayload.unlink(0, "bad"), credential, idempotencyKey = key),
            request(Operation.TOKEN, MobileEnvironment(app, environment.baseUrl + "?query")),
            request(Operation.TOKEN, MobileEnvironment(app, environment.baseUrl.replace("https:", "http:"))),
        )) assertEquals("invalid_request", api.send(invalid).code)
        assertEquals(0, server.requestCount)
        server.enqueue(MockResponse().setResponseCode(429))
        assertEquals(429, api.send(MobileRequest(environment, exact)).status)
        assertEquals(size.toLong(), take().bodySize)
    }

    @ParameterizedTest
    @EnumSource(Operation::class, names = ["GUEST_UPDATE", "PROFILE_UPDATE"])
    fun `consent writes never reuse idle connections but reads still do`(operation: Operation) = runBlocking {
        val read = if (operation == Operation.GUEST_UPDATE) Operation.GUEST_READ else Operation.PROFILE_READ
        // A sequence number of zero means the first request on that HTTP/1.1 connection.
        val sequences = listOf(read, operation, operation, read).map { op ->
            server.enqueue(MockResponse().setResponseCode(429))
            assertEquals(429, api.send(request(op)).status)
            take().sequenceNumber
        }
        assertEquals(listOf(0, 0, 0, 1), sequences)
    }

    @ParameterizedTest
    @EnumSource(Operation::class, names = ["GUEST_UPDATE", "PROFILE_UPDATE"])
    fun `HTTP2 consent writes keep the socket open through the response and then close it`(operation: Operation) = runBlocking {
        server.protocols = listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
        var releasedConnection: Connection? = null
        var openAtRelease = false
        val listener = object : EventListener() {
            override fun connectionReleased(call: Call, connection: Connection) {
                // OkHttp releases a fixed-length body at the last byte, potentially before
                // the stream ends. Check the socket here without racing the final frame.
                releasedConnection = connection
                openAtRelease = !connection.socket().isClosed
            }
        }
        val transport = MobileApiClient(client.newBuilder().eventListener(listener).build())
        val status = if (operation == Operation.GUEST_UPDATE) "subscribed" else "unsubscribed"
        server.enqueue(MockResponse().setBody("""
            {"requestId":"$key","outcome":"applied","data":{
              "topicId":"$topic","source":"explicit","consentStatus":"$status","consentVersion":"v2"
            }}
        """.trimIndent()))

        val result = transport.send(request(operation))

        val connection = checkNotNull(releasedConnection)
        assertEquals(Protocol.HTTP_2, connection.protocol())
        assertTrue(openAtRelease, "Closed the socket before the response finished")
        assertTrue(result.success)
        assertTrue(connection.socket().isClosed, "A later write must not reuse this connection")
        assertEquals(1, server.requestCount)
    }

    @ParameterizedTest
    @EnumSource(Operation::class, names = ["GUEST_UPDATE", "PROFILE_UPDATE"])
    fun `503 with immediate retry never resends a consent write`(operation: Operation) = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).addHeader("Retry-After: 0").setBody("""{"code":"policy_unavailable"}"""))
        server.enqueue(MockResponse().setResponseCode(409))
        val result = api.send(request(operation))
        assertEquals(503, result.status)
        assertEquals(0L, result.retryAfterSeconds)
        assertEquals("policy_unavailable", result.code)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `HTTP-date retry after uses the injected wall clock`() = runBlocking {
        val timed = MobileApiClient(client, clock = { 58_500L })
        for (status in listOf(429, 503)) {
            server.enqueue(MockResponse().setResponseCode(status).addHeader("Retry-After: Thu, 01 Jan 1970 00:01:00 GMT"))
            assertEquals(2L, timed.send(request(Operation.WIPE)).retryAfterSeconds)
        }
    }

    @Test
    fun `runtime failure reading a response resumes the caller and releases the connection`() {
        val broken = MobileApiClient(client, clock = { error("clock failed") })
        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After: Thu, 01 Jan 1970 00:01:00 GMT"))
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking { withTimeout(5_000) { broken.send(request(Operation.TOKEN)) } }
        }
        assertEquals("clock failed", failure.message)
        assertEquals(1, released.get())
    }

    @Test
    fun `503 delay beyond integer range is capped without overflowing OkHttp`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(503).addHeader("Retry-After: 999999999999999999999")
                .setBody("""{"code":"policy_unavailable"}"""),
        )
        val response = api.send(request(Operation.TOKEN))
        assertEquals("policy_unavailable", response.code)
        assertEquals(86400L, response.retryAfterSeconds)
        assertEquals(1, server.requestCount)
    }

    @ParameterizedTest
    @EnumSource(Operation::class, names = ["LINK", "WIPE", "PROFILE_UPDATE"])
    fun `redirects are never followed`(operation: Operation) = runBlocking {
        for (status in listOf(301, 302, 307, 308)) {
            server.enqueue(MockResponse().setResponseCode(status).addHeader("Location: /target"))
        }
        server.enqueue(MockResponse().setResponseCode(401))
        for (status in listOf(301, 302, 307, 308)) {
            val response = api.send(request(operation))
            assertEquals(status, response.status)
            assertTrue(response.ambiguous)
            assertFalse(take().path!!.contains("target"))
        }
        assertEquals(4, server.requestCount)
    }

    @ParameterizedTest
    @EnumSource(Operation::class, names = ["GUEST_UPDATE", "PROFILE_UPDATE"])
    fun `connection dropped after consent write is ambiguous with no automatic replay`(operation: Operation) = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse().setResponseCode(409))
        val result = api.send(request(operation))
        assertTrue(result.ambiguous)
        assertEquals(0, result.status)
        assertEquals(1, server.requestCount)
    }

    @ParameterizedTest
    @EnumSource(Operation::class, names = ["TOKEN", "WIPE"])
    fun `coroutine cancellation cancels the underlying call`(operation: Operation) = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val result = async(start = CoroutineStart.UNDISPATCHED) { api.send(request(operation)) }
        take()
        result.cancelAndJoin()
        assertTrue(result.isCancelled)
        assertTrue(cancelled.await(5, SECONDS))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `response size cap applies after decompression and all paths release the connection`() = runBlocking {
        val exact = """{"requestId":"id","outcome":"applied","data":{"revoked":true}}""".padEnd(64 * 1024)
        val compressed = Buffer()
        GzipSink(compressed).buffer().use { it.writeUtf8("$exact ") }
        server.enqueue(MockResponse().setBody(exact))
        server.enqueue(MockResponse().setChunkedBody("$exact ", 4096))
        server.enqueue(MockResponse().setResponseCode(429).setBody("$exact "))
        server.enqueue(MockResponse().setBody(compressed).addHeader("Content-Encoding: gzip"))
        server.enqueue(MockResponse().setBody("not-json"))
        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After: 7200").setBody("WAF"))
        val wipe = request(Operation.WIPE)
        assertTrue(api.send(wipe).success)
        repeat(4) { assertTrue(api.send(wipe).ambiguous) }
        val limited = api.send(wipe)
        assertEquals("rate_limited", limited.code)
        assertEquals(7200L, limited.retryAfterSeconds)
        assertEquals(6, released.get())
    }

    @Test
    fun `TLS checks both the certificate chain and the host name`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        val wrongHost = MobileEnvironment(app, environment.baseUrl.replace(HOST, "other.hightouch.dev"))
        assertEquals(0, api.send(request(Operation.TOKEN, wrongHost)).status)
        val untrusted = MobileApiClient.buildClient(builder())
        try {
            assertEquals(0, MobileApiClient(untrusted).send(request(Operation.LINK)).status)
        } finally {
            untrusted.connectionPool.evictAll()
            untrusted.dispatcher.executorService.shutdown()
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `health probe goes to the origin without credentials or identifiers`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        assertEquals("204", api.healthCheck(MobileEnvironment(app, environment.baseUrl)))
        val wire = take()
        assertEquals("GET", wire.method)
        assertEquals("/healthz", wire.path)
        assertFalse(wire.headers.names().any { it.startsWith("X-Hightouch") })
        assertNull(wire.getHeader("Authorization"))
        assertNull(wire.getHeader("Idempotency-Key"))
    }
}
