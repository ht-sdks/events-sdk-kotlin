package com.hightouch.analytics.kotlin.push

import com.hightouch.analytics.kotlin.core.InternalHightouchApi

/** QA only. Does not expose bearer tokens or installation secrets. */
@InternalHightouchApi
@get:JvmSynthetic
val HightouchPush.mobileDiagnostics: Map<String, String>
    get() = mobileBinding?.diagnostics.orEmpty()

/** Test TLS and routing from the app process, without sending credentials. */
@InternalHightouchApi
@JvmSynthetic
suspend fun HightouchPush.mobileHealthCheck(): String = mobileBinding?.healthCheck() ?: "Unavailable"
