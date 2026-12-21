package com.hightouch.analytics.kotlin.push.internal.mobile

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.hightouch.analytics.kotlin.push.HightouchPushLinkState
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileApiClient
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.DeviceMetadata
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.MobileSyncEngine
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.KeystoreInstallationStore
import com.hightouch.analytics.kotlin.push.internal.mobile.state.AndroidDurableFiles
import com.hightouch.analytics.kotlin.push.internal.mobile.state.IntentStore
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileIntent
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileRecord
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileRecordStore
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileState
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Phase
import com.hightouch.analytics.kotlin.push.internal.mobile.state.ReadResult
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 23)
class MobileEngineSmokeTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun registrationOverTlsPersistsTheAcknowledgedInstallation() {
        val hostname = "smoke.hightouch.dev"
        val loopback = InetAddress.getByName("127.0.0.1")
        val cert = HeldCertificate.Builder().addSubjectAlternativeName(hostname).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val client = MobileApiClient.buildClient(
            OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .dns(object : Dns {
                    override fun lookup(hostname: String) = listOf(loopback)
                })
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager),
        )
        val server = MockWebServer()
        server.protocols = listOf(Protocol.HTTP_1_1)
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory(), false)
        server.dispatcher = RegistrationDispatcher()
        server.start(loopback, 0)
        val env = MobileEnvironment(UUID.randomUUID().toString(), "https://$hostname:${server.port}/v1/mobile")
        val root = File(context.noBackupFilesDir, "engine-smoke-${env.key}").canonicalFile
        val files = AndroidDurableFiles(root)
        val store = KeystoreInstallationStore(files, env.key, MobilePlatform(context)::unlocked)
        try {
            assertTrue(files.mkdir(env.key))
            val intent = MobileIntent(env)
            assertTrue(IntentStore(files, env.key).write(intent))
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
                val engine = MobileSyncEngine(
                    host(), files, store, MobileApiClient(client), AndroidMobileClock(context),
                    dispatcher, UUID.randomUUID().toString(), 1, MobileState(intent, MobileRecord(env)),
                )
                try {
                    engine.start()
                    val request = requireNotNull(server.takeRequest(30, SECONDS))
                    assertEquals("POST", request.method)
                    assertEquals("/v1/mobile/devices", request.path)
                    assertEquals(env.appId, request.getHeader("X-Hightouch-App-Id"))
                    assertNotNull(request.getHeader("X-Hightouch-Device-Secret"))
                    val body = JSONObject(request.body.clone().readUtf8())
                    assertEquals("fixture-token", body.getString("token"))
                    runBlocking {
                        withTimeout(15_000) {
                            while (engine.state.linkState != HightouchPushLinkState.Guest) delay(25)
                        }
                    }
                    val persisted = (MobileRecordStore(files, env.key).read() as ReadResult.Ok).value
                    assertEquals(Phase.CONFIRMED, persisted.phase)
                    assertEquals(body.getString("deviceId"), persisted.deviceId)
                    assertEquals(1L, persisted.ack?.tokenVersion)
                } finally {
                    engine.close()
                }
            }
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
            server.shutdown()
            store.delete()
            root.deleteRecursively()
        }
    }

    private fun host() = MobileHost(
        enabled = { true }, collection = { true }, metadata = { DeviceMetadata.current(context) },
        heartbeatMillis = 86_400_000, auth = null, post = { it() }, report = {},
        saveToken = {}, fetch = { it("fixture-token") }, enqueue = {}, fenceChanged = {},
        routeMatches = { false }, cleanup = { _, _ -> }, remove = { _, _ -> false },
    )

    private class RegistrationDispatcher : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.path != "/v1/mobile/devices") return MockResponse().setResponseCode(404)
            val device = JSONObject(request.body.clone().readUtf8()).getString("deviceId")
            val key = request.getHeader("Idempotency-Key")
            return MockResponse().setBody(
                """{"requestId":"outer","outcome":"applied","data":{
                    "deviceId":"$device","linkState":"guest","providerStatus":"active",
                    "linkVersion":0,"tokenVersion":1,"stateSeq":1,"linkVerified":false,
                    "guestPaused":false,"requestId":"$key","outcome":"applied"}}""",
            )
        }
    }
}
