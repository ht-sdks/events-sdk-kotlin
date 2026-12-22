package com.hightouch.compat

import com.google.firebase.messaging.RemoteMessage
import com.hightouch.analytics.kotlin.android.Analytics
import com.hightouch.analytics.kotlin.push.HightouchPush
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class BinaryCompatibilityTest {
    @Test
    fun oldClientsLinkAgainstCurrentPush() {
        // Fail if an old SDK on the classpath shadows the implementation under test.
        HightouchPush::class.java.getMethod("getLinkState")
        val context = RuntimeEnvironment.getApplication()
        val analytics = Analytics("compat", context) {
            autoAddSegmentDestination = false
            dataCollectionEnabledByDefault = false
        }
        analytics.enabled = false
        try {
            val message = RemoteMessage.Builder("compat").build()
            val traits = JsonObject(emptyMap())
            LegacyJava.exercise(context, analytics, message, traits)
            runBlocking { LegacyKotlin.exercise(context, analytics, message, traits) }
        } finally {
            analytics.shutdown()
        }
    }
}
