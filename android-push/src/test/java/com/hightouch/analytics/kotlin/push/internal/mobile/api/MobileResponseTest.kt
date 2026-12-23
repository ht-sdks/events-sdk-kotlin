package com.hightouch.analytics.kotlin.push.internal.mobile.api

import com.hightouch.analytics.kotlin.push.HightouchPushSubscription.Source
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus as Status
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.CrashPoints
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.FakeMobileServer
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationCredential
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale

internal class MobileResponseTest {
    private val device = "11111111-1111-4111-8111-111111111111"
    private val key = "22222222-2222-4222-8222-222222222222"
    private val topic = "33333333-3333-4333-8333-333333333333"
    private val env = MobileEnvironment(topic, "https://mobile.hightouch.dev/v1/mobile")
    private val credential = InstallationCredential(device, ByteArray(32), "generation", 0)
    private val write = MobileRequest(env, MobilePayload.token(device, "token", 1), credential, idempotencyKey = key)
    private val probe = MobileRequest(env, MobilePayload.state(device, key), credential)
    private val MobileResponse.current get() = (data as MobileSuccess.Device).snapshot
    private val snapshot = """"deviceId":"$device","linkState":"guest","linkVersion":0,"tokenVersion":4,"stateSeq":4294967297,"providerStatus":"active","linkVerified":false"""
    private val receipt = """"requestId":"$key","outcome":"applied""""

    private fun decode(request: MobileRequest, fields: String, outcome: String = "applied", warning: String? = null) =
        MobileResponse.decode(
            request, 200,
            """{"requestId":"$key","outcome":"$outcome","data":{$fields}${warning?.let { ""","warning":"$it"""" } ?: ""}}""",
        )

    @Test
    fun `registration owns a cancellable intent at version zero and a replay returns current state`() = runBlocking {
        val server = FakeMobileServer(CrashPoints(null), { 0L }) { _, _ -> }
        fun register(start: Boolean) = MobileRequest(
            env, MobilePayload.register(device, "token", startLinkIntent = start), credential,
            idempotencyKey = key,
        )
        fun cancel(intent: String) = MobileRequest(
            env, MobilePayload.unlink(0, intent), credential, idempotencyKey = topic,
        )
        val pending = server.send(register(true)).current
        assertEquals(LinkStatus.LINK_PENDING, pending.linkState)
        assertEquals(0L, pending.linkVersion)
        assertEquals(key, pending.intentRequestId)
        assertEquals("idempotency_conflict", server.send(register(false)).code)
        val read = MobileRequest(env, MobilePayload.guestRead(device, 0, topic), credential)
        assertEquals("stale_link", server.send(read).code)
        assertEquals("stale_link", server.send(cancel(device)).code)
        assertTrue(server.send(cancel(key)).success)
        val replay = server.send(register(true))
        assertEquals("duplicate", replay.outcome)
        val guest = replay.current
        assertEquals(LinkStatus.GUEST, guest.linkState)
        assertEquals(1L, guest.linkVersion)
        assertNull(guest.intentRequestId)
        val current = MobileRequest(env, MobilePayload.guestRead(device, 1, topic), credential)
        assertEquals(Source.DEFAULT, (server.send(current).data as MobileSuccess.Subscription).source)
    }

    @Test
    fun `reinstall inherits provider rejection but starts a fresh guest session`() = runBlocking {
        val server = FakeMobileServer(CrashPoints(null), { 0L }) { _, _ -> }
        val body = MobilePayload.register(device, "token", startLinkIntent = true)
        server.send(MobileRequest(env, body, credential, idempotencyKey = key))
        server.device(device).provider = "invalid"
        val replacement = InstallationCredential(topic, ByteArray(32) { 1 }, "replacement", 1L)
        val guest = MobilePayload.register(topic, "token")
        fun register(json: MobilePayload) = MobileRequest(env, json, replacement, idempotencyKey = device)
        val data = server.send(register(guest)).current
        assertTrue(server.device(device).revoked)
        assertEquals(ProviderStatus.INVALID, data.providerStatus)
        assertEquals(LinkStatus.GUEST, data.linkState)
        assertNull(data.intentRequestId)
        val explicit = MobilePayload.register(topic, "token", startLinkIntent = false)
        assertEquals("duplicate", server.send(register(explicit)).outcome)
        val fields = guest.body!!.jsonObjectOrNull()!!
        val withFalse = (guest.body.dropLast(1) + ""","startLinkIntent":false}""").jsonObjectOrNull()!!
        assertEquals(
            FakeMobileServer.Call(register(guest), fields, 0).digest,
            FakeMobileServer.Call(register(guest), withFalse, 0).digest,
        )
    }

    @Test
    fun `only a complete nested receipt proves a write even when outer ID matches`() {
        for (payload in listOf(
            MobilePayload.register(device, "token"), write.payload, MobilePayload.linkIntent(device, 1),
            MobilePayload.link(device, 1, topic, "U"), MobilePayload.unlink(1),
        )) {
            val request = MobileRequest(env, payload, credential, idempotencyKey = key)
            assertTrue(decode(request, "$snapshot,$receipt").success)
            assertTrue(decode(request, snapshot).ambiguous)
        }
        for (bad in listOf(
            """"outcome":"applied"""", """"requestId":"$key"""",
            receipt.replace(key, topic), receipt.replace("applied", "unknown"),
        )) {
            for (request in listOf(write, probe)) {
                assertTrue(decode(request, "$snapshot,$bad").ambiguous)
            }
        }
        val duplicate = decode(write, "$snapshot,$receipt", "duplicate", "jwt_expired")
        assertEquals("duplicate", duplicate.outcome)
        assertEquals("jwt_expired", duplicate.warning)
        assertEquals(4L, duplicate.current.tokenVersion)
        assertEquals(4294967297L, duplicate.current.stateSeq)
        assertTrue(decode(probe, snapshot, "unchanged").success)
        assertTrue(decode(probe, "$snapshot,${receipt.replace("applied", "noop")}", "unchanged").success)
        val noKey = MobileRequest(env, MobilePayload.state(device), credential)
        assertTrue(decode(noKey, "$snapshot,$receipt").ambiguous)
        assertTrue(decode(noKey, snapshot).success)
    }

    @Test
    fun `unknown fields and null optional values are ignored`() {
        val fields = """$snapshot,$receipt,"intentRequestId":null,"linkRequestId":null"""
        assertTrue(decode(probe, """$snapshot,"requestId":null,"outcome":null,"extra":{}""").success)
        fun response(outcome: String, warning: String) = MobileResponse.decode(
            write, 200, """{"requestId":"$key","outcome":"$outcome","warning":$warning,"data":{$fields}}""",
        )
        val applied = response("applied", "null")
        assertTrue(applied.success)
        assertNull(applied.warning)
        assertNull(applied.current.intentRequestId)
        assertNull(applied.current.linkRequestId)
        assertTrue(response("warning", "null").ambiguous)
        assertTrue(response("applied", "false").ambiguous)
        assertTrue(decode(write, """$snapshot,"requestId":null,"outcome":"applied"""").ambiguous)
    }

    @Test
    fun `invalid 200 never exposes data or a code`() {
        for (body in listOf(
            "", "<html>", "[]", "{}", """{"code":"installation_invalid"}""",
            """{"outcome":"applied","data":{$snapshot}}""",
            """{"requestId":1,"outcome":"applied","data":{$snapshot}}""",
            """{"requestId":"id","outcome":"applied","data":null}""",
        )) {
            val response = MobileResponse.decode(probe, 200, body)
            assertTrue(response.ambiguous)
            assertFalse(response.success)
            assertNull(response.code)
            assertNull(response.data)
        }
        for ((from, to) in listOf(
            device to topic, "guest\"" to "unknown\"", "active" to "bad",
            ":0," to ":-1,", ":4," to ":0,", ":4," to ":4.5,", ":4," to ":\"4\",",
            ":4294967297" to ":0", ":4294967297" to ":9007199254740992",
            ":false" to ":\"false\"", ":false" to ":null",
        )) {
            assertTrue(decode(probe, snapshot.replace(from, to)).ambiguous, "$from -> $to")
        }
        assertTrue(decode(probe, """$snapshot,"intentRequestId":1""").ambiguous)
        assertTrue(decode(probe, """$snapshot,"linkRequestId":"not-a-uuid"""").ambiguous)
        assertTrue(decode(probe, snapshot, "accepted").ambiguous)
        assertTrue(decode(probe, snapshot, "unknown").ambiguous)
        assertTrue(decode(probe, snapshot, "warning").ambiguous)
        assertTrue(decode(probe, snapshot, "warning", "unknown").ambiguous)
        assertTrue(decode(probe, snapshot, "warning", "jwt_missing").success)
    }

    @Test
    fun `wipe has a boolean revocation instead of a snapshot`() {
        val wipe = MobileRequest(env, MobilePayload.wipe(0), credential, idempotencyKey = key)
        assertTrue(decode(wipe, """"revoked":true""").success)
        assertTrue(decode(wipe, """"revoked":true""", "duplicate").success)
        assertTrue(decode(wipe, """"revoked":true""", "unchanged").ambiguous)
        assertTrue(decode(wipe, """"revoked":"true"""").ambiguous)
        assertTrue(decode(wipe, """"revoked":false""").ambiguous)
        assertTrue(decode(wipe, "$snapshot,$receipt").ambiguous)
    }

    @Test
    fun `full subscriptions bind to the requested topic and ignore additive fields`() {
        val data = """"topicId":"$topic","consentStatus":"subscribed","source":"explicit","consentVersion":"opaque""""
        for (payload in listOf(
            MobilePayload.guestRead(device, 0, topic), MobilePayload.guestUpdate(device, 0, topic, "v", Status.SUBSCRIBED),
            MobilePayload.profileRead("P", topic), MobilePayload.profileUpdate("P", topic, "v", Status.SUBSCRIBED),
        )) {
            val request = MobileRequest(env, payload, credential.takeUnless { payload.operation.profile })
            assertTrue(decode(request, data).success)
            assertTrue(decode(request, """$data,"extra":[]""", "unchanged").success)
            assertTrue(decode(request, data, "accepted").ambiguous)
            assertTrue(decode(request, data.replace(topic, key)).ambiguous)
            assertTrue(decode(request, data.replace("subscribed", "unknown")).ambiguous)
            assertTrue(decode(request, data.replace("explicit", "unknown")).ambiguous)
            assertTrue(decode(request, data.replace("opaque", "")).ambiguous)
        }
    }

    @Test
    fun `profile accepted responses are specific to preparation or unverified update`() {
        val update = MobileRequest(env, MobilePayload.profileUpdate("P", topic, "v", Status.SUBSCRIBED))
        val prepare = MobileRequest(env, MobilePayload.profileRead("P", topic, true))
        val full = MobileRequest(env, MobilePayload.profileRead("P", topic))
        val version = """"consentVersion":"opaque""""
        assertTrue(decode(prepare, version, "accepted").success)
        assertTrue(decode(prepare, """$version,"extra":1""", "accepted").success)
        assertEquals(MobileSuccess.Accepted, decode(update, """"extra":1""", "accepted").data)
        assertTrue(decode(prepare, "", "accepted").ambiguous)
        assertTrue(decode(full, version, "accepted").ambiguous)
        assertTrue(decode(update, version, "accepted").ambiguous)
        val unverified = decode(update, "", "accepted", "jwt_subject_mismatch")
        assertTrue(unverified.success)
        assertEquals("jwt_subject_mismatch", unverified.warning)
    }

    @Test
    fun `all definitive errors require their own status and unknown codes are sanitized`() {
        val codes = mapOf(
            400 to "invalid_request parent_model_unmapped unsupported_region",
            401 to "jwt_missing jwt_invalid jwt_expired installation_invalid",
            403 to "jwt_subject_mismatch forbidden mobile_not_enabled",
            409 to "stale_link stale_token stale_consent token_occupied device_occupied idempotency_conflict " +
                "guest_unavailable workspace_misconfigured link_pending registration_required",
            413 to "payload_too_large",
            415 to "unsupported_media_type",
            422 to "invalid_topic_channel unknown_topic",
            503 to "policy_unavailable verification_unavailable",
        )
        for ((status, names) in codes) {
            for (code in names.split(' ')) {
                val body = """{"code":"$code"}"""
                val result = MobileResponse.decode(write, status, body)
                assertEquals(code, result.code)
                assertFalse(result.ambiguous)
                assertFalse(result.success)
                val wrong = if (status == 400) 401 else 400
                assertEquals("http_$wrong", MobileResponse.decode(write, wrong, body).code)
                assertTrue(MobileResponse.decode(write, 502, body).ambiguous)
            }
        }
        for (status in listOf(0, 201, 204, 301, 307, 308, 408, 425, 500, 503, 599)) {
            for (body in listOf("", """{"code":"installation_invalid"}""", """{"code":"dependency_unavailable"}""")) {
                assertTrue(MobileResponse.decode(write, status, body).ambiguous)
            }
        }
        for (status in listOf(400, 401, 409, 410, 418, 499)) {
            for (body in listOf("plain", """{"code":"mobile_import_disabled"}""", """{"code":"sensitive"}""")) {
                val result = MobileResponse.decode(write, status, body)
                assertEquals("http_$status", result.code)
                assertFalse(result.toString().contains("sensitive"))
            }
        }
        for (body in listOf("WAF", "", """{"code":"installation_invalid"}""")) {
            assertEquals("mobile_not_enabled", MobileResponse.decode(write, 404, body).code)
            val limited = MobileResponse.decode(write, 429, body, "7200")
            assertEquals("rate_limited", limited.code)
            assertEquals(7200L, limited.retryAfterSeconds)
        }
    }

    @Test
    fun `retry after is nonnegative capped and locale independent`() {
        val original = Locale.getDefault()
        try {
            for (locale in listOf("ar-EG", "tr-TR")) {
                Locale.setDefault(Locale.forLanguageTag(locale))
                val date = "Thu, 01 Jan 1970 02:00:00 GMT"
                assertEquals(7200L, parseRetryAfter(date, 1))
                assertEquals(0L, parseRetryAfter(date, 7_200_001))
                assertEquals(86400L, parseRetryAfter("Sat, 03 Jan 1970 00:00:00 GMT", 0))
                assertEquals(86400L, parseRetryAfter("999999999999999999999999999"))
                assertEquals(7200L, parseRetryAfter(" 7200 "))
                assertEquals(0L, parseRetryAfter("0"))
                for (invalid in listOf(null, "", "-2", "+1", "0.5", "$date!", "Thu, 32 Jan 1970 00:00:00 GMT")) {
                    assertNull(parseRetryAfter(invalid, 0))
                }
            }
        } finally {
            Locale.setDefault(original)
        }
    }
}
