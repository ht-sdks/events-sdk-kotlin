@file:OptIn(InternalHightouchApi::class)

package com.hightouch.analytics.kotlin.push

import android.annotation.SuppressLint
import android.content.Context
import androidx.work.WorkManager
import androidx.work.impl.WorkManagerImpl
import androidx.work.testing.WorkManagerTestInitHelper
import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.core.Configuration
import com.hightouch.analytics.kotlin.core.InternalHightouchApi
import com.hightouch.analytics.kotlin.core.platform.plugins.DeviceToken
import com.hightouch.analytics.kotlin.push.internal.DeviceIdPlugin
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.TimeUnit

@SuppressLint("RestrictedApi") // WorkManager 2.7 predates WorkManagerTestInitHelper.closeWorkDatabase().
internal fun withTestWorkManager(context: Context, test: (WorkManager) -> Unit) {
    WorkManagerTestInitHelper.initializeTestWorkManager(context)
    val manager = WorkManagerImpl.getInstance(context)
    try {
        test(manager)
    } finally {
        try {
            manager.cancelAllWork().result.get(5, TimeUnit.SECONDS)
        } finally {
            WorkManagerImpl.setDelegate(null)
            manager.workDatabase.close()
        }
    }
}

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
        every { it.enabled } returns true
        stubDataCollectionSwitch(it, initiallyEnabled = true)
        // Robolectric can't cast MockK's default Plugin mock to DeviceToken.
        every { it.find(DeviceToken::class) } returns null
        every { it.find(DeviceIdPlugin::class) } returns null
    }
}

internal fun stubDataCollectionSwitch(analytics: Analytics, initiallyEnabled: Boolean) {
    var enabled = initiallyEnabled
    every { analytics.dataCollectionEnabled } answers { enabled }
    every { analytics.dataCollectionEnabled = any() } answers { enabled = firstArg() }
}
