package com.hightouch.analytics.kotlin.push.internal.mobile.api

import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Only validated successes expose data. A transport failure, including a refused follow-up, has status 0. */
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
        503 -> if (code == "dependency_unavailable") null else code?.takeIf { it in definitive503 }
        in 400..499 -> code?.takeIf { definitive4xx[status]?.contains(it) == true } ?: "http_$status"
        else -> null
    }
    val success: Boolean get() = status == 200 && data != null
    val ambiguous: Boolean get() = !success && code == null

    override fun toString(): String = "MobileResponse(status=$status, code=$code)"

    companion object {
        private val definitive4xx = mapOf(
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
        )
        private val definitive503 = setOf("operation_paused", "policy_unavailable", "verification_unavailable")
        private val warnings = setOf("jwt_missing", "jwt_invalid", "jwt_expired", "jwt_subject_mismatch")

        fun decode(
            request: MobileRequest,
            status: Int,
            body: String,
            retryAfter: String? = null,
            nowMillis: Long = System.currentTimeMillis(),
        ): MobileResponse {
            if (status != 200) {
                val code = when (status) {
                    in definitive4xx, 503 -> body.jsonObjectOrNull()?.text("code")
                    else -> null
                }
                return MobileResponse(status, code, retryAfterSeconds = parseRetryAfter(retryAfter, nowMillis))
            }

            val invalid = MobileResponse(200)
            val envelope = body.jsonObjectOrNull() ?: return invalid
            if (envelope.text("requestId").isNullOrEmpty()) return invalid
            val outcome = envelope.text("outcome") ?: return invalid
            val data = envelope["data"] as? JsonObject ?: return invalid
            val warning = envelope.text("warning")
            if (envelope.hasValue("warning") && warning !in warnings) return invalid
            if (outcome == "warning" && warning == null) return invalid

            val valid = when (request.operation) {
                Operation.WIPE -> outcome in setOf("applied", "duplicate") && data.flag("revoked") == true
                Operation.GUEST_READ, Operation.GUEST_UPDATE, Operation.PROFILE_READ, Operation.PROFILE_UPDATE ->
                    validConsent(request, outcome, data)
                else -> validSnapshot(request, outcome, data)
            }
            if (!valid) return invalid
            return MobileResponse(200, data = data, outcome = outcome, warning = warning)
        }

        private fun JsonObject.hasValue(key: String) = key in this && this[key] !is JsonNull

        // Older gateways included a pause flag on both device and guest responses.
        private fun JsonObject.validGuestPause() = "guestPaused" !in this || flag("guestPaused") != null

        private fun validSnapshot(request: MobileRequest, outcome: String, data: JsonObject): Boolean {
            if (outcome !in setOf("applied", "duplicate", "unchanged", "warning")) return false
            val credential = request.credential ?: return false
            if (data.text("deviceId") != credential.deviceId ||
                data.text("linkState") !in setOf("guest", "link_pending", "linked") ||
                data.text("providerStatus") !in setOf("active", "unregistered", "invalid") ||
                data.version("linkVersion") == null || data.version("tokenVersion", 1) == null ||
                data.version("stateSeq", 1) == null || !data.validGuestPause() ||
                data.flag("linkVerified") == null
            ) return false
            for (id in listOf("intentRequestId", "linkRequestId")) {
                if (data.hasValue(id) && !MobileValidation.lowercaseUuid(data.text(id) ?: return false)) return false
            }

            // Receipts are paired with the *current* snapshot, which can already reflect later writes.
            // Only the nested pair proves a mutation; the outer requestId can just echo our header.
            val expected = if (request.operation == Operation.STATE) {
                if ("requestId" !in data && "outcome" !in data) return true
                request.body?.jsonObjectOrNull()?.text("requestId")
            } else request.idempotencyKey
            return expected != null && data.text("requestId") == expected && data.text("outcome") in setOf("applied", "noop")
        }

        private fun validConsent(request: MobileRequest, outcome: String, data: JsonObject): Boolean {
            if (request.operation == Operation.PROFILE_UPDATE && outcome == "accepted") return data.isEmpty()
            if (data.text("consentVersion").isNullOrEmpty()) return false
            val fields = request.body?.jsonObjectOrNull() ?: return false
            if (request.operation == Operation.PROFILE_READ && fields.flag("intentOnly") == true) {
                return outcome == "accepted" && data.size == 1
            }
            val topic = fields.text("topicId") ?: return false
            return outcome in setOf("applied", "unchanged") && data.text("topicId") == topic &&
                data.text("consentStatus") in setOf("subscribed", "unsubscribed") &&
                data.text("source") in setOf("default", "explicit") &&
                (request.operation.profile || data.validGuestPause())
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
