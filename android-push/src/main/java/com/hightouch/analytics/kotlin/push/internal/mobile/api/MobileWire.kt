package com.hightouch.analytics.kotlin.push.internal.mobile.api

import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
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
    val operation: Operation,
    val credential: InstallationCredential? = null,
    val body: String? = null,
    val jwt: String? = null,
    val cancelIntent: String? = null,
    val idempotencyKey: String? = null,
    val linkVersion: Long? = null,
) {
    override fun toString(): String = "MobileRequest($operation)"
}

internal const val MAX_VERSION = 9_007_199_254_740_991L
private const val MAX_REQUEST_BYTES = 16 * 1024
private val consentStatuses = setOf("subscribed", "unsubscribed")

internal fun JsonObject.text(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.flag(key: String): Boolean? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

internal fun JsonObject.version(key: String, min: Long = 0): Long? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it in min..MAX_VERSION }

internal fun String.isDeviceId(): Boolean = MobileValidation.lowercaseUuid(this) && this[14] == '4' && this[19] in "89ab"

internal fun String.jsonObjectOrNull(): JsonObject? = try {
    Json.parseToJsonElement(this) as? JsonObject
} catch (_: IllegalArgumentException) {
    null // Serialization errors can contain the original token.
}

/** Builders define the wire fields. The send boundary checks size and credential scope, not a second schema. */
internal object MobileBodies {
    fun register(deviceId: String, token: String, metadata: JsonObject? = null, startLinkIntent: Boolean = false) =
        device(deviceId) {
            require(MobileValidation.token(token))
            put("token", token)
            put("platform", "android")
            if (metadata != null) put("metadata", metadata)
            if (startLinkIntent) put("startLinkIntent", true)
        }

    fun token(deviceId: String, token: String, expectedTokenVersion: Long, metadata: JsonObject? = null) =
        device(deviceId) {
            require(MobileValidation.token(token) && expectedTokenVersion in 0..MAX_VERSION)
            put("token", token)
            if (metadata != null) put("metadata", metadata)
            put("expectedTokenVersion", expectedTokenVersion)
        }

    fun state(deviceId: String, requestId: String? = null) = device(deviceId) {
        if (requestId != null) {
            require(MobileValidation.lowercaseUuid(requestId))
            put("requestId", requestId)
        }
    }

    fun linkIntent(deviceId: String, expectedLinkVersion: Long) = device(deviceId, expectedLinkVersion) {}

    fun link(deviceId: String, expectedLinkVersion: Long, intentRequestId: String, userId: String) =
        device(deviceId, expectedLinkVersion) {
            require(MobileValidation.lowercaseUuid(intentRequestId) && MobileValidation.userId(userId))
            put("intentRequestId", intentRequestId)
            put("userId", userId)
        }

    fun guestRead(deviceId: String, expectedLinkVersion: Long, topicId: String) =
        device(deviceId, expectedLinkVersion) { topic(topicId) }

    fun guestUpdate(
        deviceId: String,
        expectedLinkVersion: Long,
        topicId: String,
        expectedConsentVersion: String,
        consentStatus: String,
    ) = device(deviceId, expectedLinkVersion) {
        topic(topicId)
        choice(expectedConsentVersion, consentStatus)
    }

    fun profileRead(profileId: String, topicId: String, intentOnly: Boolean = false) = profile(profileId, topicId) {
        if (intentOnly) put("intentOnly", true)
    }

    fun profileUpdate(profileId: String, topicId: String, expectedConsentVersion: String, consentStatus: String) =
        profile(profileId, topicId) { choice(expectedConsentVersion, consentStatus) }

    private fun device(id: String, version: Long? = null, fields: JsonObjectBuilder.() -> Unit) = buildJsonObject {
        require(id.isDeviceId())
        put("deviceId", id)
        if (version != null) {
            require(version in 0..MAX_VERSION)
            put("expectedLinkVersion", version)
        }
        fields()
    }.toString().checkedSize()

    private fun profile(id: String, topicId: String, fields: JsonObjectBuilder.() -> Unit) = buildJsonObject {
        require(MobileValidation.pkid(id))
        put("profileId", id)
        topic(topicId)
        fields()
    }.toString().checkedSize()

    private fun JsonObjectBuilder.topic(id: String) {
        require(MobileValidation.topicId(id))
        put("topicId", id)
    }

    private fun JsonObjectBuilder.choice(version: String, status: String) {
        require(version.isNotEmpty() && status in consentStatuses)
        put("expectedConsentVersion", version)
        put("consentStatus", status)
    }

    private fun String.checkedSize() = apply {
        require(length <= MAX_REQUEST_BYTES && toByteArray().size <= MAX_REQUEST_BYTES)
    }

    fun parse(operation: Operation, body: String): JsonObject {
        require(operation.method != "DELETE")
        val fields = requireNotNull(body.checkedSize().jsonObjectOrNull())
        if (operation.profile) require("deviceId" !in fields && fields.text("profileId") != null)
        else require("profileId" !in fields && fields.text("deviceId") != null)
        return fields
    }
}

/** Only validated successes expose data. A transport failure has status 0. */
internal class MobileResponse(
    val status: Int,
    code: String? = null,
    val data: JsonObject? = null,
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
                Operation.WIPE -> data.takeIf { outcome in setOf("applied", "duplicate") && it.flag("revoked") == true }
                Operation.GUEST_READ, Operation.GUEST_UPDATE, Operation.PROFILE_READ, Operation.PROFILE_UPDATE ->
                    consent(request, outcome, data)
                else -> data.takeIf { validSnapshot(request, outcome, it) }
            } ?: return invalid
            return MobileResponse(200, data = result, outcome = outcome, warning = warning)
        }

        private fun JsonObject.hasValue(key: String) = key in this && this[key] !is JsonNull

        private fun validSnapshot(request: MobileRequest, outcome: String, data: JsonObject): Boolean {
            if (outcome !in setOf("applied", "duplicate", "unchanged", "warning")) return false
            val credential = request.credential ?: return false
            if (data.text("deviceId") != credential.deviceId ||
                data.text("linkState") !in setOf("guest", "link_pending", "linked") ||
                data.text("providerStatus") !in setOf("active", "unregistered", "invalid") ||
                data.version("linkVersion") == null || data.version("tokenVersion", 1) == null ||
                data.version("stateSeq", 1) == null || data.flag("linkVerified") == null
            ) return false
            for (id in listOf("intentRequestId", "linkRequestId")) {
                if (data.hasValue(id) && !MobileValidation.lowercaseUuid(data.text(id) ?: return false)) return false
            }
            // Only the nested pair proves a mutation. The snapshot may already reflect later writes.
            val expected = if (request.operation == Operation.STATE) {
                if (!data.hasValue("requestId") && !data.hasValue("outcome")) return true
                request.body?.jsonObjectOrNull()?.text("requestId")
            } else request.idempotencyKey
            return expected != null && data.text("requestId") == expected && data.text("outcome") in setOf("applied", "noop")
        }

        private fun consent(request: MobileRequest, outcome: String, data: JsonObject): JsonObject? {
            val fields = request.body?.jsonObjectOrNull() ?: return null
            val prepare = request.operation == Operation.PROFILE_READ && fields.flag("intentOnly") == true
            if (outcome == "accepted") {
                // Blind profile writes never return a subscription. Ignore additive fields, not a mixed shape.
                if (data.hasValue("topicId") || data.hasValue("source") || data.hasValue("consentStatus")) return null
                if (request.operation == Operation.PROFILE_UPDATE && !data.hasValue("consentVersion")) return JsonObject(emptyMap())
                return data.takeIf { prepare && !it.text("consentVersion").isNullOrEmpty() }
            }
            val topic = fields.text("topicId") ?: return null
            return data.takeIf {
                !prepare && outcome in setOf("applied", "unchanged") && it.text("topicId") == topic &&
                    !it.text("consentVersion").isNullOrEmpty() && it.text("consentStatus") in consentStatuses &&
                    it.text("source") in setOf("default", "explicit")
            }
        }
    }
}

private const val MAX_RETRY_SECONDS = 86_400L

/** Round a date up to the next second: the retry floor must never be shortened. */
internal fun parseRetryAfter(header: String?, nowMillis: Long = System.currentTimeMillis()): Long? {
    val value = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (value.all { it in '0'..'9' }) {
        return value.toLongOrNull()?.coerceAtMost(MAX_RETRY_SECONDS) ?: MAX_RETRY_SECONDS
    }
    val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("GMT")
        isLenient = false
    }
    val position = ParsePosition(0)
    val date = format.parse(value, position) ?: return null
    if (position.index != value.length) return null
    val delay = (date.time - nowMillis).coerceIn(0, MAX_RETRY_SECONDS * 1000)
    return (delay + 999) / 1000
}
