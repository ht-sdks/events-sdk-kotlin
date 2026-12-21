@file:OptIn(com.hightouch.analytics.kotlin.core.InternalHightouchApi::class)

package com.hightouch.analytics.kotlin.push

import android.content.Context
import android.os.Looper
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.core.emptyJsonObject
import com.hightouch.analytics.kotlin.core.platform.plugins.DeviceToken
import com.hightouch.analytics.kotlin.push.HightouchPushDataDeletionStatus as Deletion
import com.hightouch.analytics.kotlin.push.HightouchPushIdentifyResult as Identify
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult as Subscription
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus.UNSUBSCRIBED
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason as Reason
import com.hightouch.analytics.kotlin.push.fcm.HightouchFirebaseMessagingService
import com.hightouch.analytics.kotlin.push.internal.DeviceIdStore
import com.hightouch.analytics.kotlin.push.internal.PushPreferences
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileIndexStore
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileSafetyWorker
import com.hightouch.analytics.kotlin.push.internal.mobile.Stamp
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileApiClient
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.CrashPoints
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.FakeMobileServer
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.FakeMobileServer.Companion.jwt
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.FakeInstallationStore
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.KeystoreInstallationStore
import com.hightouch.analytics.kotlin.push.internal.mobile.state.AndroidDurableFiles
import com.hightouch.analytics.kotlin.push.internal.mobile.state.IntentStore
import com.hightouch.analytics.kotlin.push.internal.mobile.state.ReadResult
import com.hightouch.analytics.kotlin.push.internal.mobile.state.WriteResult
import com.hightouch.analytics.kotlin.push.messages.awaitMain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowApplication

/** Keep the real binding, journals, engine thread and main poster; replace only platform I/O. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MobilePushEngineFacadeTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var context: Context
    private lateinit var analytics: Analytics
    private lateinit var files: AndroidDurableFiles
    private val store = FakeInstallationStore()
    private val writes = CopyOnWriteArrayList<Pair<String, Thread>>()
    private val sends = CopyOnWriteArrayList<Thread>()
    private val server = FakeMobileServer(CrashPoints(null), System::currentTimeMillis) { _, _ ->
        sends.add(Thread.currentThread())
    }
    private val key = MobileEnvironment.from(config())!!.key
    private val intent get() = (IntentStore(files, key).read() as ReadResult.Ok).value

    private fun config(handler: HightouchPushAuthHandler? = null) =
        HightouchPushConfig.Builder("aaaaaaaa-1111-4111-8111-111111111111", HightouchMobileRegion.AWS_US_EAST_1)
            .setAuthHandler(handler).build()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ShadowApplication.setProcessName(context.applicationInfo.processName ?: context.packageName)
        HightouchPush.resetForTesting()
        File(context.noBackupFilesDir, DeviceIdStore.FILE_NAME).delete()
        PushPreferences(context).clear()
        analytics = mockPushAnalytics(context)
        val configuration = analytics.configuration
        every { configuration.writeKey } returns "facade-test"

        // Robolectric has no Android Keystore and does not implement stat(ENOENT) or fsync(dir).
        files = AndroidDurableFiles(temp.root, File::exists, {})
        mockkConstructor(AndroidDurableFiles::class, KeystoreInstallationStore::class, MobileApiClient::class)
        every { anyConstructed<AndroidDurableFiles>().read(any()) } answers { files.read(firstArg()) }
        every { anyConstructed<AndroidDurableFiles>().list(any()) } answers { files.list(firstArg()) }
        every { anyConstructed<AndroidDurableFiles>().mkdir(any()) } answers { files.mkdir(firstArg()) }
        every { anyConstructed<AndroidDurableFiles>().delete(any()) } answers { files.delete(firstArg()) }
        every { anyConstructed<AndroidDurableFiles>().rename(any(), any()) } answers {
            files.rename(firstArg(), secondArg())
        }
        every { anyConstructed<AndroidDurableFiles>().replace(any(), any()) } answers {
            writes.add(firstArg<String>() to Thread.currentThread())
            files.replace(firstArg(), secondArg())
        }
        every { anyConstructed<KeystoreInstallationStore>().read() } answers { store.read() }
        every { anyConstructed<KeystoreInstallationStore>().write(any()) } answers { store.write(firstArg()) }
        every { anyConstructed<KeystoreInstallationStore>().delete() } answers { store.delete() }
        coEvery { anyConstructed<MobileApiClient>().send(any()) } coAnswers { server.send(firstArg()) }
    }

    @After
    fun tearDown() {
        HightouchPush.resetForTesting()
        PushPreferences(context).clear()
        unmockkConstructor(MobileApiClient::class, KeystoreInstallationStore::class, AndroidDurableFiles::class)
    }

    @Test
    fun `sign in during credential resolution is synchronous but cancelling its waiter leaves the engine running`() {
        val release = CountDownLatch(1)
        val reading = CountDownLatch(1)
        store.before = {
            reading.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        HightouchFirebaseMessagingService.handleTokenRefresh("older")
        HightouchFirebaseMessagingService.handleTokenRefresh("latest")
        try {
            assertNull(PushPreferences(context).token)
            HightouchPush.initialize(analytics, config())
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            writes.clear()
            runBlocking {
                val waiter = async(start = CoroutineStart.UNDISPATCHED) { HightouchPush.identify("A", jwt("A")) }
                assertEquals("A", intent.session?.userId)
                assertEquals("A", HightouchPush.userId)
                assertFalse(waiter.isCompleted)
                waiter.cancel()
                try {
                    waiter.await()
                    fail("The cancelled caller must not receive a result")
                } catch (_: CancellationException) {
                    // The engine's own deferred is not a child of the caller.
                }
            }
            assertEquals(listOf("$key/intent.json" to Thread.currentThread()), writes.toList())
        } finally {
            release.countDown()
        }
        assertTrue(awaitMain { HightouchPush.linkState == HightouchPushLinkState.Linked("A", true) })
        assertEquals("latest", HightouchPush.fcmToken)
        assertEquals("latest", server.device(HightouchPush.cepDeviceId!!).token)
        val events = mutableListOf<JsonObject>()
        every { analytics.track(allAny<String>()) } answers { events.add(secondArg()) }
        CepEventTracking.track(CepEventTracking.ENGAGEMENT_EVENTS)
        assertEquals(JsonPrimitive(HightouchPush.cepDeviceId), events.single()["device_id"])
        assertTrue(store.calls.isNotEmpty())
        assertTrue(store.calls.none { it.second === Thread.currentThread() })
        assertTrue(sends.isNotEmpty() && sends.none { it === Thread.currentThread() })
        HightouchPush.identify("A")
        HightouchPush.logout()
        HightouchPush.wipeData()
        assertTrue(awaitMain { HightouchPush.dataDeletionStatus == Deletion.Confirmed })
        val callerWrites = writes.filter { it.second === Thread.currentThread() }.map { it.first }
        assertEquals(List(3) { "$key/intent.json" }, callerWrites)
        assertTrue(writes.any { it.first.endsWith("/record.json") })
        assertNull(HightouchPush.userId)
        assertFalse(HightouchPush.isDataCollectionEnabled)
    }

    @Test
    fun `every suspend API resumes on its caller and every callback runs on main`() {
        HightouchPush.initialize(analytics, config())
        HightouchPush.register("guest-token")
        assertTrue(awaitMain { HightouchPush.linkState == HightouchPushLinkState.Guest })
        val who = "profile"
        val jwt = jwt(who)
        runBlocking {
            withTimeout(10_000) {
                val caller = Thread.currentThread()
                val guest = HightouchPush.getGuestSubscription(TOPIC) as Subscription.Loaded
                assertSame(caller, Thread.currentThread())
                val saved = HightouchPush.updateGuestSubscription(TOPIC, UNSUBSCRIBED, guest.subscription.version)
                assertSame(caller, Thread.currentThread())
                assertTrue(saved is Subscription.Saved)
                assertTrue(HightouchPush.getSubscription(who, TOPIC, jwt) is Subscription.Loaded)
                assertSame(caller, Thread.currentThread())
                val prepared = HightouchPush.prepareSubscriptionUpdate(who, TOPIC, jwt) as Subscription.Prepared
                assertSame(caller, Thread.currentThread())
                val updated = HightouchPush.updateSubscription(who, TOPIC, UNSUBSCRIBED, prepared.version, jwt)
                assertSame(caller, Thread.currentThread())
                assertTrue(updated is Subscription.Saved)
                assertEquals(Identify.Linked(true), HightouchPush.identify(who, jwt))
                assertSame(caller, Thread.currentThread())
                assertEquals(Identify.Linked(true), HightouchPush.identify(who, emptyJsonObject, null))
                assertSame(caller, Thread.currentThread())
            }
        }
        val results = mutableListOf<Any>()
        fun receive(value: Any) {
            assertSame(Looper.getMainLooper(), Looper.myLooper())
            assertFalse(Thread.holdsLock(HightouchPush))
            results += value
        }
        runBlocking(Dispatchers.Default) {
            HightouchPush.identify(who, jwt, ::receive)
            HightouchPush.identify(who, emptyJsonObject, null, ::receive)
            HightouchPush.getSubscription(who, TOPIC) { receive(it) }
            HightouchPush.prepareSubscriptionUpdate(who, TOPIC, jwt, ::receive)
            HightouchPush.updateSubscription(who, TOPIC, UNSUBSCRIBED, null) { receive(it) }
            HightouchPush.getGuestSubscription(TOPIC, ::receive)
            HightouchPush.updateGuestSubscription(TOPIC, UNSUBSCRIBED, null, ::receive)
        }
        assertTrue(awaitMain { results.size == 7 })
        assertEquals(2, results.count { it == Identify.Linked(true) })
        assertEquals(2, results.count { it === Subscription.NotGuest })
        assertTrue(results.any { it is Subscription.Prepared })
        assertTrue(results.any { it is Subscription.Loaded })
        assertTrue(results.any { it is Subscription.NeedsVersion })
        verify(exactly = 0) { analytics.find(DeviceToken::class) }
    }

    @Test
    fun `cached wakes do not register and a legacy hold suppresses registration and disable`() {
        PushPreferences(context).token = "cached"
        HightouchPush.initialize(analytics, config())
        HightouchPush.refreshNotificationPermission()
        HightouchPush.setDataCollectionEnabled(false)
        HightouchPush.identify("A")
        HightouchPush.setDataCollectionEnabled(true)
        val result = runBlocking { withTimeout(5_000) { HightouchPush.identify("A", jwt("A")) } }
        assertEquals(Identify.RegistrationRequired, result)
        assertTrue(sends.isEmpty())
        HightouchFirebaseMessagingService.handleTokenRefresh("cached")
        assertTrue(awaitMain { HightouchPush.linkState == HightouchPushLinkState.Linked("A", true) })
        HightouchPush.register("rotated")
        assertTrue(awaitMain { HightouchPush.mobileBinding?.diagnostics?.get("tokenVersion") == "2" })
        every { analytics.enabled } returns false
        HightouchPush.initialize(analytics, HightouchPushConfig.Builder("legacy").build())
        assertTrue(HightouchPush.mobileBinding!!.holdLegacy)
        HightouchPush.register("another")
        HightouchPush.identify("B")
        HightouchPush.logout()
        HightouchPush.wipeData()
        verify(exactly = 0) { analytics.track(allAny<String>()) }
    }

    @Test
    fun `rebound auth handler on main receives the pending failure and deletion transitions`() {
        val events = mutableListOf<Any>()
        val handler = object : HightouchPushAuthHandler {
            private fun receive(value: Any) {
                assertSame(Looper.getMainLooper(), Looper.myLooper())
                assertFalse(Thread.holdsLock(HightouchPush))
                events.add(value)
            }

            override fun onJwtRequested(
                userId: String, reason: HightouchPushJwtRequestReason, callback: HightouchPushJwtCallback,
            ) {
                receive(userId)
                throw IllegalStateException("host failure")
            }
            override fun onAuthenticationFailed(failure: HightouchPushAuthFailure) = receive(failure.error)
            override fun onDataDeletionStatusChanged(status: Deletion) = receive(status)
            override fun onInstallationReset(reason: HightouchPushInstallationResetReason) = receive(reason)
        }
        HightouchPush.initialize(analytics, config())
        HightouchPush.register("token")
        assertTrue(awaitMain { HightouchPush.linkState == HightouchPushLinkState.Guest })
        HightouchPush.initialize(analytics, config(handler))
        HightouchPush.identify("A")
        assertTrue(awaitMain { HightouchPushJwtError.MISSING in events })
        assertTrue("A" in events)
        HightouchPush.setJwt("B", jwt("B"))
        HightouchPush.setJwt(jwt("A"), "A")
        HightouchPush.setJwt("A", jwt("A"))
        assertTrue(awaitMain { HightouchPush.linkState == HightouchPushLinkState.Linked("A", true) })
        HightouchPush.identify("B")
        HightouchPush.identify("A")
        assertTrue(awaitMain { events.count { it == HightouchPushJwtError.MISSING } >= 2 })
        HightouchPush.setJwt("A", jwt("A"))
        assertTrue(awaitMain { HightouchPush.linkState == HightouchPushLinkState.Linked("A", true) })
        server.reject(Operation.TOKEN, 401, "installation_invalid")
        HightouchPush.register("rotation")
        assertTrue(awaitMain { HightouchPushInstallationResetReason.INVALID_CREDENTIAL in events })
        HightouchPush.wipeData()
        assertTrue(awaitMain { Deletion.Pending in events })
    }

    @Test
    fun `default handler declines and a cancelled consent waiter does not depend on a host answer`() {
        val defaults = object : HightouchPushAuthHandler {}
        var declined = false
        defaults.onJwtRequested("A", HightouchPushJwtRequestReason.Initial) { declined = it == null }
        assertTrue(declined)
        defaults.onInstallationReset(HightouchPushInstallationResetReason.INVALID_CREDENTIAL)
        defaults.onDataDeletionStatusChanged(Deletion.NotRequested)
        defaults.onAuthenticationFailed(HightouchPushAuthFailure(
            "A", HightouchPushJwtError.MISSING, HightouchPushAuthFailure.Operation.LINK,
            HightouchPushAuthFailure.Disposition.REJECTED, true,
        ))

        var requested = false
        val silent = object : HightouchPushAuthHandler {
            override fun onJwtRequested(
                userId: String, reason: HightouchPushJwtRequestReason, callback: HightouchPushJwtCallback,
            ) {
                assertSame(Looper.getMainLooper(), Looper.myLooper())
                requested = true
            }
        }
        HightouchPush.initialize(analytics, config(silent))
        HightouchPush.register("guest-token")
        assertTrue(awaitMain { HightouchPush.linkState == HightouchPushLinkState.Guest })
        runBlocking {
            val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                HightouchPush.getSubscription("A", TOPIC)
            }
            assertTrue(awaitMain { requested })
            waiter.cancel()
            try {
                waiter.await()
                fail("Cancellation must propagate through the facade")
            } catch (_: CancellationException) {
                assertTrue(waiter.isCancelled)
            }
        }
        assertTrue(server.calls(Operation.PROFILE_READ).isEmpty())
    }

    @Test
    fun `re-enabling analytics drains logout and wipe without foregrounding the app`() {
        var resume: (() -> Unit)? = null
        every { analytics.setPushResumeListener(any()) } answers { resume = firstArg() }
        HightouchPush.initialize(analytics, config())
        HightouchPush.register("token")
        assertTrue(awaitMain { HightouchPush.linkState == HightouchPushLinkState.Guest })

        for (op in listOf(Operation.UNLINK, Operation.WIPE)) {
            HightouchPush.identify("A")
            HightouchPush.setJwt("A", jwt("A"))
            assertTrue(awaitMain { HightouchPush.linkState == HightouchPushLinkState.Linked("A", true) })
            every { analytics.enabled } returns false
            if (op == Operation.WIPE) HightouchPush.wipeData() else HightouchPush.logout()
            assertTrue(server.calls(op).isEmpty())
            every { analytics.enabled } returns true
            checkNotNull(resume).invoke()
            assertTrue(awaitMain {
                if (op == Operation.WIPE) HightouchPush.dataDeletionStatus == Deletion.Confirmed
                else HightouchPush.linkState == HightouchPushLinkState.Guest
            })
            assertEquals(1, server.calls(op).size)
        }
        HightouchPush.resetForTesting()
        assertNull(resume)
    }

    @Test
    fun `worker keeps unknown boot state pending and resolves the durable wipe after unlock`() {
        HightouchPush.initialize(analytics, config())
        HightouchPush.register("token")
        assertTrue(awaitMain { HightouchPush.linkState == HightouchPushLinkState.Guest })
        every { analytics.enabled } returns false
        HightouchPush.wipeData()
        val user = shadowOf(context.getSystemService(Context.USER_SERVICE) as UserManager)
        user.setUserUnlocked(false)
        every { analytics.enabled } returns true
        HightouchPush.initialize(analytics, config())
        val safety = checkNotNull(MobileSafetyWorker.state)
        safety().wake()
        assertTrue(safety().pending)
        assertTrue(server.calls(Operation.WIPE).isEmpty())
        user.setUserUnlocked(true)
        safety().wake()
        assertTrue(awaitMain { !safety().pending && HightouchPush.dataDeletionStatus == Deletion.Confirmed })
        assertEquals(1, server.calls(Operation.WIPE).size)
    }

    @Test
    fun `unreadable removal preserves a concurrent wipe and emits a single reset`() {
        files.mkdir(key)
        files.replace("$key/intent.json", "corrupt".encodeToByteArray())
        files.replace("$key/credential.bin", byteArrayOf(1))
        every { anyConstructed<KeystoreInstallationStore>().delete() } answers {
            store.delete() && files.delete("$key/credential.bin")
        }
        val deleting = CountDownLatch(1)
        val release = CountDownLatch(1)
        store.before = {
            if (it == FakeInstallationStore.Step.DELETE_BLOB) {
                deleting.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
        }
        val resets = mutableListOf<HightouchPushInstallationResetReason>()
        val handler = object : HightouchPushAuthHandler {
            override fun onInstallationReset(reason: HightouchPushInstallationResetReason) { resets += reason }
        }
        try {
            HightouchPush.initialize(analytics, config(handler))
            assertTrue(deleting.await(5, TimeUnit.SECONDS))
            assertTrue(MobileSafetyWorker.state!!.invoke().pending)
            HightouchPush.wipeData()
        } finally {
            release.countDown()
        }
        assertTrue(awaitMain {
            resets.isNotEmpty() && !MobileSafetyWorker.state!!.invoke().pending &&
                HightouchPush.dataDeletionStatus == Deletion.Failed("state_unreadable")
        })
        assertEquals(listOf(HightouchPushInstallationResetReason.CREDENTIAL_LOST), resets)
        assertTrue(intent.collectionOffRevision > 0)
        assertFalse(HightouchPush.isDataCollectionEnabled)
        assertTrue(sends.isEmpty())
    }

    @Test
    fun `storage retries serialize with worker wake and a failed handoff blocks installation work`() {
        val index = MobileIndexStore(files)
        assertTrue(index.recordDecommission(key, "confirmed", Stamp(1, 1, 1), true))
        every { anyConstructed<AndroidDurableFiles>().read("index.json") } returns ReadResult.Inaccessible
        HightouchPush.initialize(analytics, config())
        val safety = checkNotNull(MobileSafetyWorker.state)
        assertTrue(safety().pending)
        every { anyConstructed<AndroidDurableFiles>().read("index.json") } answers { files.read("index.json") }
        val failed = CountDownLatch(1)
        every { anyConstructed<AndroidDurableFiles>().replace("$key/record.json", any()) } answers {
            failed.countDown()
            WriteResult.Failed
        }
        val binding = checkNotNull(HightouchPush.mobileBinding)
        runBlocking {
            val worker = async(Dispatchers.Default) { safety().wake() }
            binding.foreground()
            worker.await()
        }
        assertTrue(failed.await(5, TimeUnit.SECONDS))
        assertTrue(safety().pending)
        assertTrue(store.calls.isEmpty())
        assertTrue((index.read() as ReadResult.Ok).value.lastDecommission!!.hostWipeRequested)
        every { anyConstructed<AndroidDurableFiles>().replace("$key/record.json", any()) } answers {
            files.replace(firstArg(), secondArg())
        }
        binding.wake()
        assertTrue(awaitMain { !safety().pending && binding.diagnostics["credential"] == "not_found" })
        assertFalse((index.read() as ReadResult.Ok).value.lastDecommission!!.hostWipeRequested)
        assertEquals(Deletion.Confirmed, HightouchPush.dataDeletionStatus)
        assertEquals(1, store.calls.count { it.first == FakeInstallationStore.Step.READ })
    }

    @Test
    fun `unreadable and future journals still allow local identity changes and reset`() {
        files.mkdir(key)
        for (path in listOf("intent.json", "record.json")) {
            for (failure in listOf(ReadResult.Inaccessible, ReadResult.FutureVersion)) {
                every { anyConstructed<AndroidDurableFiles>().read("$key/$path") } returns failure
                HightouchPush.initialize(analytics, config())
                val result = runBlocking { HightouchPush.identify("A", null) }
                assertEquals(Identify.Unavailable(Reason.CREDENTIAL_STORAGE), result)
                assertEquals("A", HightouchPush.userId)
                HightouchPush.logout()
                assertNull(HightouchPush.userId)
                HightouchPush.identify("B")
                HightouchPush.wipeData()
                assertNull(HightouchPush.userId)
                assertFalse(HightouchPush.isDataCollectionEnabled)
                every { anyConstructed<AndroidDurableFiles>().read("$key/$path") } returns ReadResult.Missing
            }
        }
        assertTrue(store.calls.isEmpty())
        assertTrue(sends.isEmpty())
    }

    private companion object {
        const val TOPIC = "dddddddd-2222-4222-8222-222222222222"
    }
}
