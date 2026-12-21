package com.hightouch.analytics.kotlin.push.internal.mobile.api

import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal const val MAX_VERSION = 9_007_199_254_740_991L
private const val MAX_REQUEST_BYTES = 16 * 1024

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
    // Serialization exceptions can include the source text, including a token. Never propagate them.
    null
}

/** All builders return frozen request text. Replays validate the saved text but never re-encode it. */
internal object MobileBodies {
    fun register(deviceId: String, token: String, metadata: JsonObject? = null, startLinkIntent: Boolean = false) =
        freeze(Operation.REGISTER) {
            put("deviceId", deviceId)
            put("token", token)
            put("platform", "android")
            if (metadata != null) put("metadata", metadata)
            if (startLinkIntent) put("startLinkIntent", true)
        }

    fun token(deviceId: String, token: String, expectedTokenVersion: Long, metadata: JsonObject? = null) =
        freeze(Operation.TOKEN) {
            put("deviceId", deviceId)
            put("token", token)
            if (metadata != null) put("metadata", metadata)
            put("expectedTokenVersion", expectedTokenVersion)
        }

    fun state(deviceId: String, requestId: String? = null) = freeze(Operation.STATE) {
        put("deviceId", deviceId)
        if (requestId != null) put("requestId", requestId)
    }

    fun linkIntent(deviceId: String, expectedLinkVersion: Long) = freeze(Operation.LINK_INTENT) {
        session(deviceId, expectedLinkVersion)
    }

    fun link(deviceId: String, expectedLinkVersion: Long, intentRequestId: String, userId: String) =
        freeze(Operation.LINK) {
            session(deviceId, expectedLinkVersion)
            put("intentRequestId", intentRequestId)
            put("userId", userId)
        }

    fun guestRead(deviceId: String, expectedLinkVersion: Long, topicId: String) = freeze(Operation.GUEST_READ) {
        session(deviceId, expectedLinkVersion)
        put("topicId", topicId)
    }

    fun guestUpdate(
        deviceId: String,
        expectedLinkVersion: Long,
        topicId: String,
        expectedConsentVersion: String,
        consentStatus: String,
    ) = freeze(Operation.GUEST_UPDATE) {
        session(deviceId, expectedLinkVersion)
        put("topicId", topicId)
        choice(expectedConsentVersion, consentStatus)
    }

    fun profileRead(profileId: String, topicId: String, intentOnly: Boolean = false) = freeze(Operation.PROFILE_READ) {
        put("profileId", profileId)
        put("topicId", topicId)
        if (intentOnly) put("intentOnly", true)
    }

    fun profileUpdate(profileId: String, topicId: String, expectedConsentVersion: String, consentStatus: String) =
        freeze(Operation.PROFILE_UPDATE) {
            put("profileId", profileId)
            put("topicId", topicId)
            choice(expectedConsentVersion, consentStatus)
        }

    private fun JsonObjectBuilder.session(deviceId: String, version: Long) {
        put("deviceId", deviceId)
        put("expectedLinkVersion", version)
    }

    private fun JsonObjectBuilder.choice(version: String, status: String) {
        put("expectedConsentVersion", version)
        put("consentStatus", status)
    }

    private fun freeze(operation: Operation, build: JsonObjectBuilder.() -> Unit): String {
        val fields = buildJsonObject(build)
        validate(operation, fields)
        return fields.toString().also { require(it.toByteArray().size <= MAX_REQUEST_BYTES) }
    }

    fun parse(operation: Operation, body: String): JsonObject {
        require(body.length <= MAX_REQUEST_BYTES && body.toByteArray().size <= MAX_REQUEST_BYTES)
        return requireNotNull(body.jsonObjectOrNull()).also { validate(operation, it) }
    }

    private val metadataKeys = setOf(
        "os", "osVersion", "deviceModel", "locale", "timezone", "sdkVersion", "osNotificationPermission",
    )

    private fun validate(operation: Operation, fields: JsonObject) = with(fields) {
        if (operation.profile) require(MobileValidation.pkid(requireNotNull(text("profileId"))))
        else require(text("deviceId")?.isDeviceId() == true)

        when (operation) {
            Operation.REGISTER, Operation.TOKEN -> {
                require(MobileValidation.token(requireNotNull(text("token"))))
                if ("metadata" in this) {
                    val metadata = requireNotNull(get("metadata") as? JsonObject)
                    for (key in metadata.keys) {
                        require(key in metadataKeys && MobileValidation.metadata(requireNotNull(metadata.text(key))))
                    }
                    if ("osNotificationPermission" in metadata) {
                        require(metadata.text("osNotificationPermission") in setOf("authorized", "denied"))
                    }
                }
                if (operation == Operation.REGISTER) {
                    require(text("platform") == "android")
                    require("startLinkIntent" !in this || flag("startLinkIntent") != null)
                    requireOnly("deviceId", "token", "platform", "metadata", "startLinkIntent")
                } else {
                    require(version("expectedTokenVersion") != null)
                    requireOnly("deviceId", "token", "expectedTokenVersion", "metadata")
                }
            }
            Operation.STATE -> {
                if ("requestId" in this) require(MobileValidation.lowercaseUuid(requireNotNull(text("requestId"))))
                requireOnly("deviceId", "requestId")
            }
            Operation.LINK_INTENT, Operation.LINK -> {
                require(version("expectedLinkVersion") != null)
                if (operation == Operation.LINK) {
                    require(MobileValidation.lowercaseUuid(requireNotNull(text("intentRequestId"))))
                    require(MobileValidation.userId(requireNotNull(text("userId"))))
                    requireOnly("deviceId", "expectedLinkVersion", "intentRequestId", "userId")
                } else requireOnly("deviceId", "expectedLinkVersion")
            }
            Operation.GUEST_READ, Operation.GUEST_UPDATE, Operation.PROFILE_READ, Operation.PROFILE_UPDATE -> {
                require(MobileValidation.topicId(requireNotNull(text("topicId"))))
                if (!operation.profile) require(version("expectedLinkVersion") != null)
                if (operation == Operation.PROFILE_READ) {
                    require("intentOnly" !in this || flag("intentOnly") != null)
                    requireOnly("profileId", "topicId", "intentOnly")
                } else if (operation == Operation.GUEST_READ) {
                    requireOnly("deviceId", "expectedLinkVersion", "topicId")
                } else {
                    require(!text("expectedConsentVersion").isNullOrEmpty())
                    require(text("consentStatus") in setOf("subscribed", "unsubscribed"))
                    if (operation.profile) requireOnly("profileId", "topicId", "expectedConsentVersion", "consentStatus")
                    else requireOnly("deviceId", "expectedLinkVersion", "topicId", "expectedConsentVersion", "consentStatus")
                }
            }
            Operation.UNLINK, Operation.WIPE -> throw IllegalArgumentException("DELETE must not have a body")
        }
    }

    private fun JsonObject.requireOnly(vararg allowed: String) = require(keys.all { it in allowed })
}
