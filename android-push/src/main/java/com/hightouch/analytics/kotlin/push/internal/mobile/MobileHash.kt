package com.hightouch.analytics.kotlin.push.internal.mobile

import java.security.MessageDigest

internal object MobileHash {
    fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).toHexString()
}
