package com.hightouch.analytics.kotlin.push.internal.mobile

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal class SafetyState(
    val enabled: Boolean,
    val pending: Boolean,
    val waitMillis: Long,
    val wake: () -> Unit,
)

/**
 * A best-effort wake-up, not the owner of a request or of a durable obligation. WorkManager
 * persists this class name. Keep it stable across releases (see consumer-rules.pro).
 */
internal class MobileSafetyWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val initial = state?.invoke() ?: return uninitialized()
        if (!initial.enabled) return Result.success()
        if (initial.pending) {
            initial.wake()
            // Replacement cancels only our wait. The engine continues independently.
            withTimeoutOrNull(BUDGET_MILLIS) {
                var remaining = BUDGET_MILLIS
                while (remaining > 0) {
                    val current = state?.invoke() ?: break
                    if (!current.enabled || !current.pending || current.waitMillis > remaining) break
                    delay(POLL_MILLIS)
                    remaining -= POLL_MILLIS
                }
            }
        }
        // A new barrier may have arrived while the previous one was resolving.
        val latest = state?.invoke() ?: return uninitialized()
        return if (latest.enabled && latest.pending) Result.retry() else Result.success()
    }

    private fun uninitialized(): Result = if (runAttemptCount >= 6) Result.failure() else Result.retry()

    companion object {
        private const val NAME = "hightouch-mobile-safety"
        private const val BUDGET_MILLIS = 30_000L
        private const val POLL_MILLIS = 250L

        @Volatile
        var state: (() -> SafetyState)? = null

        fun request() = OneTimeWorkRequestBuilder<MobileSafetyWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        /**
         * Called on the engine thread. The binding records the outcome and reports failure once.
         * Never cancel by name when the barrier clears.
         */
        fun enqueue(context: Context, replace: Boolean, onResult: (Boolean) -> Unit) {
            try {
                val policy = if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
                val result = WorkManager.getInstance(context).enqueueUniqueWork(NAME, policy, request()).result
                result.addListener({
                    // Already complete; observe asynchronous failures without blocking the engine.
                    onResult(runCatching { result.get() }.isSuccess)
                }, Runnable::run)
            } catch (_: Exception) {
                // Hosts can remove the default WorkManager initializer.
                onResult(false)
            }
        }
    }
}
