package com.hightouch.compat

import com.hightouch.analytics.kotlin.push.*

// Negative consumer: each call must require InternalHightouchApi, even from Kotlin.
suspend fun qaReferences(builder: HightouchPushConfig.Builder) {
    builder.setMobileBaseUrlOverride(null)
    HightouchPush.mobileDiagnostics
    HightouchPush.mobileHealthCheck()
}
