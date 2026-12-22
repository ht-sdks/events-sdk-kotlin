package com.hightouch.compat

import com.hightouch.analytics.kotlin.push.HightouchPush
import com.hightouch.analytics.kotlin.push.HightouchPushConfig

// Negative source fixture only. Expect overload ambiguity; see the typed forms in LegacyKotlin.
val identify = HightouchPush::identify
val builder = HightouchPushConfig::Builder
