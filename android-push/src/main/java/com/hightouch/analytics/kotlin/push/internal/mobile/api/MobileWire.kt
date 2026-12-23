package com.hightouch.analytics.kotlin.push.internal.mobile.api

import com.hightouch.analytics.kotlin.push.HightouchPushSubscription.Source
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus as Status
import com.hightouch.analytics.kotlin.push.internal.mobile.LinkPayload
import com.hightouch.analytics.kotlin.push.internal.mobile.MAX_REQUEST_BYTES
import com.hightouch.analytics.kotlin.push.internal.mobile.MAX_VERSION
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.ProfileReadPayload
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationCredential
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

internal fun interface MobileTransport {
    suspend fun send(request: MobileRequest): MobileResponse
}

internal enum class Operation(val method: String, val path: String, val requiresKey: Boolean = false) {
    REGISTER("POST", "/devices", true),
    TOKEN("PUT", "/devices/token", true),
    STATE("POST", "/devices/state"),
    LINK_INTENT("PUT", "/devices/link-intent", true),
    LINK("PUT", "/devices/link", true),
    UNLINK("DELETE", "/devices/link", true),
    WIPE("DELETE", "/devices", true),
    GUEST_READ("POST", "/devices/subscriptions/read"),
    GUEST_UPDATE("PUT", "/devices/subscriptions"),
    PROFILE_READ("POST", "/subscriptions/read"),
    PROFILE_UPDATE("PUT", "/subscriptions");

    val profile: Boolean get() = this == PROFILE_READ || this == PROFILE_UPDATE
}

/** Never persist the assembled request: it holds live credentials. */
internal class MobileRequest(
    val environment: MobileEnvironment,
    val payload: MobilePayload,
    val credential: InstallationCredential? = null,
    val jwt: String? = null,
    val idempotencyKey: String? = null,
) {
    val operation get() = payload.operation
    val body get() = payload.body
    val linkVersion get() = payload.linkVersion
    val cancelIntent get() = payload.cancelIntent
    override fun toString(): String = "MobileRequest($operation)"
}

internal fun JsonObject.text(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.flag(key: String): Boolean? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

internal fun JsonObject.version(key: String, min: Long = 0): Long? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it in min..MAX_VERSION }

internal fun String.jsonObjectOrNull(): JsonObject? = try {
    Json.parseToJsonElement(this) as? JsonObject
} catch (_: IllegalArgumentException) {
    null // Serialization errors can contain the original token.
}

/** Only the route factories can pair a body with its operation and response checks. */
internal class MobilePayload private constructor(
    val operation: Operation,
    val body: String? = null,
    val deviceId: String? = null,
    val probeId: String? = null,
    val topicId: String? = null,
    val intentOnly: Boolean = false,
    val linkVersion: Long? = null,
    val cancelIntent: String? = null,
) {
    init {
        if (body != null) require(body.length <= MAX_REQUEST_BYTES && body.toByteArray().size <= MAX_REQUEST_BYTES)
    }

    companion object {
        fun unlink(version: Long, cancelIntent: String? = null) =
            MobilePayload(Operation.UNLINK, linkVersion = version, cancelIntent = cancelIntent)

        fun wipe(version: Long) = MobilePayload(Operation.WIPE, linkVersion = version)

        fun register(deviceId: String, token: String, metadata: JsonObject? = null, startLinkIntent: Boolean = false) =
            device(Operation.REGISTER, deviceId) {
                require(MobileValidation.token(token))
                put("token", token)
                put("platform", "android")
                if (metadata != null) put("metadata", metadata)
                if (startLinkIntent) put("startLinkIntent", true)
            }

        fun token(deviceId: String, token: String, expectedTokenVersion: Long, metadata: JsonObject? = null) =
            device(Operation.TOKEN, deviceId) {
                require(MobileValidation.token(token) && expectedTokenVersion in 0..MAX_VERSION)
                put("token", token)
                if (metadata != null) put("metadata", metadata)
                put("expectedTokenVersion", expectedTokenVersion)
            }

        fun state(deviceId: String, requestId: String? = null) = device(Operation.STATE, deviceId, probeId = requestId) {
            if (requestId != null) {
                require(MobileValidation.lowercaseUuid(requestId))
                put("requestId", requestId)
            }
        }

        fun linkIntent(deviceId: String, expectedLinkVersion: Long) = device(Operation.LINK_INTENT, deviceId, expectedLinkVersion) {}

        fun link(deviceId: String, expectedLinkVersion: Long, intentRequestId: String, userId: String): MobilePayload {
            require(MobileValidation.deviceId(deviceId) && expectedLinkVersion in 0..MAX_VERSION)
            require(MobileValidation.lowercaseUuid(intentRequestId) && MobileValidation.userId(userId))
            val body = Json.encodeToString(LinkPayload(deviceId, expectedLinkVersion, intentRequestId, userId))
            return MobilePayload(Operation.LINK, body, deviceId)
        }

        fun guestRead(deviceId: String, expectedLinkVersion: Long, topicId: String) =
            device(Operation.GUEST_READ, deviceId, expectedLinkVersion, topicId) { topic(topicId) }

        fun guestUpdate(
            deviceId: String,
            expectedLinkVersion: Long,
            topicId: String,
            expectedConsentVersion: String,
            consentStatus: Status,
        ) = device(Operation.GUEST_UPDATE, deviceId, expectedLinkVersion, topicId) {
            topic(topicId)
            choice(expectedConsentVersion, consentStatus)
        }

        fun profileRead(profileId: String, topicId: String, intentOnly: Boolean = false): MobilePayload {
            require(MobileValidation.pkid(profileId) && MobileValidation.topicId(topicId))
            val body = Json.encodeToString(ProfileReadPayload(profileId, topicId, intentOnly))
            return MobilePayload(Operation.PROFILE_READ, body, topicId = topicId, intentOnly = intentOnly)
        }

        fun profileUpdate(profileId: String, topicId: String, expectedConsentVersion: String, consentStatus: Status): MobilePayload {
            val body = buildJsonObject {
                require(MobileValidation.pkid(profileId))
                put("profileId", profileId)
                topic(topicId)
                choice(expectedConsentVersion, consentStatus)
            }
            return MobilePayload(Operation.PROFILE_UPDATE, body.toString(), topicId = topicId)
        }

        private fun device(
            op: Operation, id: String, version: Long? = null, topicId: String? = null,
            probeId: String? = null, fields: JsonObjectBuilder.() -> Unit,
        ) = MobilePayload(op, buildJsonObject {
            require(MobileValidation.deviceId(id))
            put("deviceId", id)
            if (version != null) {
                require(version in 0..MAX_VERSION)
                put("expectedLinkVersion", version)
            }
            fields()
        }.toString(), id, probeId, topicId)

        private fun JsonObjectBuilder.topic(id: String) {
            require(MobileValidation.topicId(id))
            put("topicId", id)
        }

        private fun JsonObjectBuilder.choice(version: String, status: Status) {
            require(version.isNotEmpty())
            put("expectedConsentVersion", version)
            put("consentStatus", when (status) {
                Status.SUBSCRIBED -> "subscribed"
                Status.UNSUBSCRIBED -> "unsubscribed"
            })
        }
    }
}

/** Only validated successes expose data. A transport failure has status 0. */
internal class MobileResponse(
    val status: Int,
    code: String? = null,
    val data: MobileSuccess? = null,
    val retryAfterSeconds: Long? = null,
    val outcome: String? = null,
    val warning: String? = null,
) {
    // Never let a proxy error page invalidate a credential or leak arbitrary strings to diagnostics.
    val code: String? = when (status) {
        408, 425 -> null
        429 -> "rate_limited"
        404 -> "mobile_not_enabled"
        in 400..499 -> code?.takeIf { definitive[status]?.contains(it) == true } ?: "http_$status"
        503 -> code?.takeIf { it in definitive.getValue(503) }
        else -> null
    }
    val success: Boolean get() = status == 200 && data != null
    val ambiguous: Boolean get() = !success && code == null
    override fun toString(): String = "MobileResponse(status=$status, code=$code)"

    companion object {
        private val definitive = mapOf(
            400 to setOf("invalid_request", "parent_model_unmapped", "unsupported_region"),
            401 to setOf("jwt_missing", "jwt_invalid", "jwt_expired", "installation_invalid"),
            403 to setOf("jwt_subject_mismatch", "forbidden", "mobile_not_enabled"),
            409 to setOf(
                "stale_link", "stale_token", "stale_consent", "token_occupied", "device_occupied",
                "idempotency_conflict", "guest_unavailable", "workspace_misconfigured", "link_pending",
                "registration_required",
            ),
            413 to setOf("payload_too_large"),
            415 to setOf("unsupported_media_type"),
            422 to setOf("invalid_topic_channel", "unknown_topic"),
            503 to setOf("policy_unavailable", "verification_unavailable"),
        )
        private val warnings = setOf("jwt_missing", "jwt_invalid", "jwt_expired", "jwt_subject_mismatch")

        fun decode(
            request: MobileRequest,
            status: Int,
            body: String,
            retryAfter: String? = null,
            nowMillis: Long = System.currentTimeMillis(),
        ): MobileResponse {
            if (status != 200) {
                val code = if (status in definitive) body.jsonObjectOrNull()?.text("code") else null
                return MobileResponse(status, code, retryAfterSeconds = parseRetryAfter(retryAfter, nowMillis))
            }
            val invalid = MobileResponse(200)
            val envelope = body.jsonObjectOrNull() ?: return invalid
            if (envelope.text("requestId").isNullOrEmpty()) return invalid
            val outcome = envelope.text("outcome") ?: return invalid
            val data = envelope["data"] as? JsonObject ?: return invalid
            val warning = envelope.text("warning")
            if ((envelope.hasValue("warning") || outcome == "warning") && warning !in warnings) return invalid

            val result = when (request.operation) {
                Operation.WIPE -> MobileSuccess.Revoked.takeIf {
                    outcome in setOf("applied", "duplicate") && data.flag("revoked") == true
                }
                Operation.GUEST_READ, Operation.GUEST_UPDATE, Operation.PROFILE_READ, Operation.PROFILE_UPDATE ->
                    consent(request, outcome, data)
                else -> snapshot(request, outcome, data)
            } ?: return invalid
            return MobileResponse(200, data = result, outcome = outcome, warning = warning)
        }

        private fun JsonObject.hasValue(key: String) = key in this && this[key] !is JsonNull

        private fun snapshot(request: MobileRequest, outcome: String, data: JsonObject): MobileSuccess.Device? {
            if (outcome !in setOf("applied", "duplicate", "unchanged", "warning")) return null
            val id = request.credential?.deviceId ?: return null
            if (data.text("deviceId") != id) return null
            for (key in listOf("intentRequestId", "linkRequestId")) {
                if (data.hasValue(key) && !MobileValidation.lowercaseUuid(data.text(key) ?: return null)) return null
            }
            val snapshot = Snapshot(
                LinkStatus.entries.firstOrNull { it.wire == data.text("linkState") } ?: return null,
                data.version("linkVersion") ?: return null,
                data.version("tokenVersion", 1) ?: return null,
                data.version("stateSeq", 1) ?: return null,
                ProviderStatus.entries.firstOrNull { it.wire == data.text("providerStatus") } ?: return null,
                data.flag("linkVerified") ?: return null,
                data.text("intentRequestId"), data.text("linkRequestId"),
            )
            // Only the nested pair proves a mutation. The snapshot may already reflect later writes.
            val probe = request.operation == Operation.STATE
            if (probe && !data.hasValue("requestId") && !data.hasValue("outcome")) {
                return MobileSuccess.Device(id, snapshot)
            }
            val expected = (if (probe) request.payload.probeId else request.idempotencyKey) ?: return null
            if (data.text("requestId") != expected) return null
            val applied = when (data.text("outcome")) {
                "applied" -> true
                "noop" -> false
                else -> return null
            }
            return MobileSuccess.Device(id, snapshot, Receipt(expected, applied))
        }

        private fun consent(request: MobileRequest, outcome: String, data: JsonObject): MobileSuccess? {
            val prepare = request.payload.intentOnly
            val version = data.text("consentVersion")?.takeIf { it.isNotEmpty() }
            if (outcome == "accepted") {
                // Blind profile writes never return a subscription. Ignore additive fields, not a mixed shape.
                if (data.hasValue("topicId") || data.hasValue("source") || data.hasValue("consentStatus")) return null
                if (request.operation == Operation.PROFILE_UPDATE && !data.hasValue("consentVersion")) {
                    return MobileSuccess.Accepted
                }
                return if (prepare && version != null) MobileSuccess.Prepared(version) else null
            }
            if (prepare || version == null || outcome !in setOf("applied", "unchanged")) return null
            val topic = data.text("topicId") ?: return null
            if (topic != request.payload.topicId) return null
            val status = when (data.text("consentStatus")) {
                "subscribed" -> Status.SUBSCRIBED
                "unsubscribed" -> Status.UNSUBSCRIBED
                else -> return null
            }
            val source = when (data.text("source")) {
                "default" -> Source.DEFAULT
                "explicit" -> Source.EXPLICIT
                else -> return null
            }
            return MobileSuccess.Subscription(topic, status, source, version)
        }
    }
}

private val retryDate by lazy {
    SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("GMT")
        isLenient = false
    }
}

private const val MAX_RETRY_SECONDS = 86_400L

/** Round a date up to the next second: the retry floor must never be shortened. */
internal fun parseRetryAfter(header: String?, nowMillis: Long = System.currentTimeMillis()): Long? {
    val value = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (value.all { it in '0'..'9' }) {
        return value.toLongOrNull()?.coerceAtMost(MAX_RETRY_SECONDS) ?: MAX_RETRY_SECONDS
    }
    val position = ParsePosition(0)
    val date = synchronized(retryDate) { retryDate.parse(value, position) } ?: return null
    if (position.index != value.length) return null
    val delay = (date.time - nowMillis).coerceIn(0, MAX_RETRY_SECONDS * 1000)
    return (delay + 999) / 1000
}
