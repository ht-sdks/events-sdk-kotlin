package com.hightouch.analytics.kotlin.push.internal.mobile

import android.content.Context
import com.hightouch.analytics.kotlin.push.internal.PushPreferences

// Connected runs can reuse the test APK's data, including a disabled collection
// setting or pending wipe left by the StrictMode test.
internal fun resetMobileTestStorage(context: Context) {
    MobilePlatform(context).root()?.let { root ->
        check(!root.exists() || root.deleteRecursively())
    }
    PushPreferences(context).clear()
}
