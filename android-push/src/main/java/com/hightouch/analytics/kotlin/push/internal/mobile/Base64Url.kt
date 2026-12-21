package com.hightouch.analytics.kotlin.push.internal.mobile

import kotlin.io.encoding.Base64

/** RFC 4648 URL alphabet with no padding. Reject noncanonical encodings, including stray bits. */
internal object Base64Url {
    private val codec = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    fun encode(bytes: ByteArray): String = codec.encode(bytes)

    fun decode(value: String): ByteArray? = try {
        codec.decode(value).takeIf { encode(it) == value }
    } catch (_: IllegalArgumentException) {
        null
    }
}
