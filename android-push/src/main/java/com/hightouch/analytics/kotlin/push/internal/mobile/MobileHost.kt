package com.hightouch.analytics.kotlin.push.internal.mobile

import com.hightouch.analytics.kotlin.push.HightouchPushAuthHandler
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Migration
import kotlinx.serialization.json.JsonObject

/** Side effects supplied by the current facade binding. Tests drive the engine without Android. */
internal class MobileHost(
    val enabled: () -> Boolean,
    val collection: () -> Boolean,
    val metadata: () -> JsonObject,
    val heartbeatMillis: Long,
    val auth: HightouchPushAuthHandler?,
    val post: (() -> Unit) -> Unit,
    val report: (String) -> Unit,
    val saveToken: (String) -> Unit,
    val fetch: ((String) -> Unit) -> Unit,
    val enqueue: (Boolean) -> Unit,
    val fenceChanged: () -> Unit,
    val routeMatches: (Migration) -> Boolean,
    val cleanup: (Migration, String) -> Unit,
    val remove: (String, Boolean) -> Boolean,
)
