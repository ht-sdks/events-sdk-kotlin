package com.hightouch.analytics.kotlin.push.internal.mobile.api

import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationCredential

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

/**
 * [body] is the exact UTF-8 text frozen before the first send. DELETE uses [linkVersion]
 * instead of a body. Never persist the assembled request: it holds live credentials.
 */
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
