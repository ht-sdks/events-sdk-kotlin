package com.hightouch.instrumentation

import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.StrictMode
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.hightouch.analytics.kotlin.android.Analytics
import com.hightouch.analytics.kotlin.push.HightouchMobileRegion
import com.hightouch.analytics.kotlin.push.HightouchPush
import com.hightouch.analytics.kotlin.push.HightouchPushCallback
import com.hightouch.analytics.kotlin.push.HightouchPushConfig
import com.hightouch.analytics.kotlin.push.HightouchPushIdentifyResult
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus.SUBSCRIBED
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileIndexStore
import com.hightouch.analytics.kotlin.push.internal.mobile.MobilePlatform
import com.hightouch.analytics.kotlin.push.internal.mobile.resetMobileTestStorage
import com.hightouch.analytics.kotlin.push.internal.mobile.state.AndroidDurableFiles
import com.hightouch.analytics.kotlin.push.internal.mobile.state.ReadResult
import java.io.FileInputStream
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

// Deliberately outside the SDK package so a test frame alone isn't counted as an SDK violation.
@RunWith(AndroidJUnit4::class)
class MobileStrictModeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val topic = "676258f7-45ab-4586-869f-857a81b63349"
    private val profile = "strict-profile"
    private val sdkFrame = "com.hightouch.analytics.kotlin."

    @Test
    fun mainThreadSurfaceHasNoSdkViolations() {
        val context = instrumentation.targetContext
        resetMobileTestStorage(context)
        val analytics = Analytics("strict", context) {
            autoAddSegmentDestination = false
            dataCollectionEnabledByDefault = false
        }
        val config = HightouchPushConfig.Builder(
            "d76a8a65-fb33-41c7-bd0d-cfd434b9a3a1", HightouchMobileRegion.AWS_US_EAST_1,
        ).setDataCollectionEnabledByDefault(false).build()
        val violations = ConcurrentLinkedQueue<String>()
        val marker = UUID.randomUUID().toString()
        val callbacks = CountDownLatch(7)
        val policy = StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites().detectNetwork()
        if (Build.VERSION.SDK_INT >= 28) {
            Listener.install(policy, violations)
        } else {
            policy.penaltyLog()
            Log.i("HTStrictProbe", marker)
        }
        lateinit var old: StrictMode.ThreadPolicy
        instrumentation.runOnMainSync {
            old = StrictMode.getThreadPolicy()
            StrictMode.setThreadPolicy(policy.build())
        }
        try {
            // Positive control for both capture mechanisms, in its own looper turn. A broken
            // listener or a logcat filter that silently loses stack traces must fail the run.
            instrumentation.runOnMainSync { captureControl(context.applicationInfo.sourceDir) }
            runBlocking {
                withTimeout(45_000) {
                    withContext(Dispatchers.Main) {
                        HightouchPush.initialize(analytics, config)
                        if (Build.VERSION.SDK_INT >= 23) HightouchPush.register("first-launch")
                    }
                    if (Build.VERSION.SDK_INT >= 23) {
                        val root = requireNotNull(MobilePlatform(context).root())
                        val index = MobileIndexStore(AndroidDurableFiles(root)).read() as ReadResult.Ok
                        assertTrue(index.value.bootstrapped)
                        withContext(Dispatchers.Main) {
                            // A fresh preferences wrapper, but no first-bootstrap evidence read.
                            HightouchPush.initialize(analytics, config)
                            assertEquals("first-launch", HightouchPush.fcmToken)
                            HightouchPush.register("second-launch")
                            assertEquals("second-launch", HightouchPush.fcmToken)
                        }
                    }
                    withContext(Dispatchers.Main) { exerciseSurface(callbacks) }
                }
            }
            assertTrue(callbacks.await(15, TimeUnit.SECONDS))
            // StrictMode delivers some violations at the end of a main looper turn.
            instrumentation.waitForIdleSync()
        } finally {
            instrumentation.runOnMainSync {
                StrictMode.setThreadPolicy(old)
            }
            HightouchPush.resetForTesting()
            analytics.shutdown()
        }
        if (Build.VERSION.SDK_INT < 28) {
            val pipe = instrumentation.uiAutomation.executeShellCommand(
                "logcat -d -v threadtime -s StrictMode:D HTStrictProbe:I",
            )
            val log = ParcelFileDescriptor.AutoCloseInputStream(pipe).bufferedReader().use { it.readText() }
            assertTrue("Missing StrictMode log window", marker in log)
            val pid = Process.myPid()
            val main = Regex("""\s$pid\s+$pid\s+[A-Z]\s+StrictMode""")
            log.substringAfter(marker).lineSequence().filter(main::containsMatchIn).forEach(violations::add)
        }
        assertTrue("No StrictMode control trace", violations.any { "MobileStrictModeTest.captureControl" in it })
        val sdkViolations = violations.filter { sdkFrame in it }
        assertTrue(sdkViolations.joinToString("\n"), sdkViolations.isEmpty())
    }

    private fun captureControl(apk: String) {
        FileInputStream(apk).use { it.read() }
    }

    private suspend fun exerciseSurface(callbacks: CountDownLatch) = with(HightouchPush) {
        val traits = JsonObject(emptyMap())
        // Collection stays off so these calls exercise the actual facade without contacting a host.
        setDataCollectionEnabled(false)
        register("strict-token")
        refreshNotificationPermission()
        identify(profile)
        identify(profile, traits)
        setJwt(profile, "test.test.test")
        userId
        anonymousId
        fcmToken
        linkState
        dataDeletionStatus
        isDataCollectionEnabled
        getCustomData(Intent())
        identify(profile, jwt = null)
        identify(profile, traits, jwt = null)
        getSubscription(profile, topic)
        prepareSubscriptionUpdate(profile, topic)
        updateSubscription(profile, topic, SUBSCRIBED, null)
        getGuestSubscription(topic)
        updateGuestSubscription(topic, SUBSCRIBED, null)
        val identified = HightouchPushCallback<HightouchPushIdentifyResult> { callbacks.countDown() }
        val consent = HightouchPushCallback<HightouchPushSubscriptionResult> { callbacks.countDown() }
        identify(profile, null, identified)
        identify(profile, traits, null, identified)
        getSubscription(profile, topic, callback = consent)
        prepareSubscriptionUpdate(profile, topic, callback = consent)
        updateSubscription(profile, topic, SUBSCRIBED, null, callback = consent)
        getGuestSubscription(topic, consent)
        updateGuestSubscription(topic, SUBSCRIBED, null, consent)
        logout()
        wipeData()
    }

    @SdkSuppress(minSdkVersion = 28)
    private object Listener {
        fun install(builder: StrictMode.ThreadPolicy.Builder, violations: ConcurrentLinkedQueue<String>) {
            builder.penaltyListener(Runnable::run) { violations.add(Log.getStackTraceString(it)) }
        }
    }
}
