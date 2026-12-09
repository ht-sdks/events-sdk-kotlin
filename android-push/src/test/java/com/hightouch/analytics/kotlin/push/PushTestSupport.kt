@file:OptIn(InternalHightouchApi::class)

package com.hightouch.analytics.kotlin.push

import android.content.Context
import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.core.Configuration
import com.hightouch.analytics.kotlin.core.InternalHightouchApi
import com.hightouch.analytics.kotlin.core.platform.plugins.DeviceToken
import io.mockk.every
import io.mockk.mockk

/** A relaxed [Analytics] mock that [HightouchPush.initialize] accepts, with collection on. */
internal fun mockPushAnalytics(
    appContext: Context,
    userId: String? = null,
    anonymousId: String = "anon-123",
): Analytics {
    val configuration = mockk<Configuration>(relaxed = true)
    every { configuration.application } returns appContext

    return mockk<Analytics>(relaxed = true).also {
        every { it.configuration } returns configuration
        every { it.userId() } returns userId
        every { it.anonymousId() } returns anonymousId
        // A relaxed mock returns false for Booleans; register() gates the heartbeat stamp
        // on enabled, so mirror the real default.
        every { it.enabled } returns true
        stubDataCollectionSwitch(it, initiallyEnabled = true)
        // setDeviceToken does `find(DeviceToken::class) as DeviceToken`. With a relaxed mock,
        // find() returns a generic Plugin mock from MockK's classloader; the cast then fails
        // with ClassCastException under Robolectric's separate classloader. Force null so
        // setDeviceToken takes the create-and-add branch instead.
        every { it.find(DeviceToken::class) } returns null
    }
}

/** Makes the mock's switch behave like the real property: a write is seen by later reads. */
internal fun stubDataCollectionSwitch(analytics: Analytics, initiallyEnabled: Boolean) {
    var enabled = initiallyEnabled
    every { analytics.dataCollectionEnabled } answers { enabled }
    every { analytics.dataCollectionEnabled = any() } answers { enabled = firstArg() }
}
