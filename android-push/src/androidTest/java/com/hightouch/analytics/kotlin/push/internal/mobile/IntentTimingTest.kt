package com.hightouch.analytics.kotlin.push.internal.mobile

import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hightouch.analytics.kotlin.push.internal.mobile.state.AndroidDurableFiles
import com.hightouch.analytics.kotlin.push.internal.mobile.state.IntentStore
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileIntent
import java.io.File
import java.util.UUID
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IntentTimingTest {
    @Test
    fun intentWrite_p95Recorded() {
        // Exercise the production write path even on API 22, where activation is gated off.
        val base = InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir
        val root = File(base, "intent-timing-${UUID.randomUUID()}").canonicalFile
        val environment = MobileEnvironment(
            "d76a8a65-fb33-41c7-bd0d-cfd434b9a3a1", "https://api.us-east-1.hightouch.com/v1/mobile",
        )
        try {
            val files = AndroidDurableFiles(root)
            assertTrue(files.mkdir(environment.key))
            val store = IntentStore(files, environment.key)
            var intent = MobileIntent(environment)
            val samples = LongArray(200) {
                intent = intent.identify("profile-$it")
                val start = SystemClock.elapsedRealtimeNanos()
                val success = store.write(intent)
                val elapsed = SystemClock.elapsedRealtimeNanos() - start
                assertTrue(success)
                elapsed
            }.sorted()
            val median = (samples[99] + samples[100]) / 2_000_000.0
            val p95 = samples[189] / 1_000_000.0
            Log.i("HTIntentTiming", "API ${Build.VERSION.SDK_INT} ${Build.MODEL}: 200 intent writes, " +
                "median=${median}ms p95=${p95}ms over200ms=${samples.count { it > 200_000_000 }}")
        } finally {
            root.deleteRecursively()
        }
    }
}
