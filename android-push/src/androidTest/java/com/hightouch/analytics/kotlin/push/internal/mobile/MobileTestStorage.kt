package com.hightouch.analytics.kotlin.push.internal.mobile

import android.content.Context
import com.hightouch.analytics.kotlin.push.internal.PushPreferences

// Connected tests can reuse the test APK's data. The StrictMode test ends with a
// pending wipe and collection disabled, so a process restart alone is insufficient.
internal fun resetMobileTestStorage(context: Context) {
    MobilePlatform(context).root()?.let { root ->
        check(!root.exists() || root.deleteRecursively())
    }
    PushPreferences(context).clear()
}
