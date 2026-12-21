package com.hightouch.analytics.kotlin.push.internal.mobile

import android.annotation.SuppressLint
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.BackoffPolicy
import androidx.work.Data
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.Operation
import androidx.work.WorkManager
import androidx.work.impl.OperationImpl
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
@OptIn(ExperimentalCoroutinesApi::class)
@SuppressLint("RestrictedApi") // WorkInfo in 2.7 doesn't expose constraints, input or backoff.
class MobileSafetyWorkerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "hightouch-mobile-safety"

    @After
    fun cleanup() {
        MobileSafetyWorker.state = null
    }

    private fun worker(attempt: Int = 0) =
        TestListenableWorkerBuilder<MobileSafetyWorker>(context, runAttemptCount = attempt).build()

    private fun enqueue(replace: Boolean) {
        val accepted = CountDownLatch(1)
        MobileSafetyWorker.enqueue(context, replace) { if (it) accepted.countDown() }
        assertTrue(accepted.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun safetyWork_hasNoInputDataOrIdentifyingTags() {
        val request = MobileSafetyWorker.request()
        assertEquals(setOf(MobileSafetyWorker::class.java.name), request.tags)
        val spec = request.workSpec
        assertEquals(Data.EMPTY, spec.input)
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        assertEquals(BackoffPolicy.EXPONENTIAL, spec.backoffPolicy)
        assertEquals(30_000L, spec.backoffDelayDuration)
    }

    @Test
    fun newBarrierWhileWorkerRuns_replaceRearms_reconciliationKeepsBackoff() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val manager = WorkManager.getInstance(context)
        fun active() = manager.getWorkInfosForUniqueWork(name).get().single { !it.state.isFinished }.id
        val woke = CountDownLatch(1)
        MobileSafetyWorker.state = { SafetyState(true, true, 0) { woke.countDown() } }
        enqueue(replace = true)
        val initial = active()
        enqueue(replace = false)
        assertEquals(initial, active())
        requireNotNull(WorkManagerTestInitHelper.getTestDriver(context)).setAllConstraintsMet(initial)
        assertTrue(woke.await(5, TimeUnit.SECONDS))
        enqueue(replace = true)
        assertNotEquals(initial, active())
    }

    @Test
    fun missingInitializerAndAsynchronousFailureAreReported() {
        val reported = mutableListOf<Boolean>()
        mockkStatic(WorkManager::class)
        try {
            every { WorkManager.getInstance(context) } throws IllegalStateException()
            MobileSafetyWorker.enqueue(context, true) { reported.add(it) }
            assertEquals(listOf(false), reported)

            val manager = mockk<WorkManager>()
            val operation = OperationImpl()
            every { WorkManager.getInstance(context) } returns manager
            every { manager.enqueueUniqueWork(name, any(), any<OneTimeWorkRequest>()) } returns operation
            MobileSafetyWorker.enqueue(context, false) { reported.add(it) }
            assertEquals(1, reported.size)
            operation.setState(Operation.State.FAILURE(IllegalStateException()))
            assertEquals(listOf(false, false), reported)
        } finally {
            unmockkStatic(WorkManager::class)
        }
    }

    @Test
    fun missingInitializationRetriesOnlyThroughAttemptFive() = runTest {
        assertEquals(Result.retry(), worker(5).doWork())
        assertEquals(Result.failure(), worker(6).doWork())
    }

    @Test
    fun disabledAndLeftoverWorkDoNotWakeTheEngine() = runTest {
        MobileSafetyWorker.state = { SafetyState(false, true, 0) { error("disabled") } }
        assertEquals(Result.success(), worker().doWork())
        MobileSafetyWorker.state = { SafetyState(true, false, 0) { error("nothing pending") } }
        assertEquals(Result.success(), worker().doWork())
    }

    @Test
    fun workerReturnsRetryWhenFloorFarAway() = runTest {
        var wakes = 0
        MobileSafetyWorker.state = { SafetyState(true, true, 30_001) { wakes++ } }
        assertEquals(Result.retry(), worker(8).doWork())
        assertEquals(1, wakes)
        assertEquals(0L, currentTime)
    }

    @Test
    fun pendingWorkIsBoundedByThirtySeconds() = runTest {
        MobileSafetyWorker.state = { SafetyState(true, true, 0) {} }
        assertEquals(Result.retry(), worker().doWork())
        assertEquals(30_000L, currentTime)
    }

    @Test
    fun workerRechecksBeforeSuccess() = runTest {
        var pending = true
        MobileSafetyWorker.state = { SafetyState(true, pending, 0) {} }
        val run = async { worker().doWork() }
        runCurrent()
        assertFalse(run.isCompleted)
        // The first post-wait read sees completion; the final read sees a new barrier.
        pending = false
        MobileSafetyWorker.state = { SafetyState(true, pending, 0) {}.also { pending = true } }
        assertEquals(Result.retry(), run.await())
        assertTrue(currentTime < 30_000L)
    }

    @Test
    fun completedBarrierSucceedsWithoutWaitingOutTheBudget() = runTest {
        var pending = true
        MobileSafetyWorker.state = { SafetyState(true, pending, 0) { pending = false } }
        assertEquals(Result.success(), worker().doWork())
        assertEquals(0L, currentTime)
    }
}
