package com.hightouch.analytics.kotlin.push.messages.internal

import android.util.Log
import androidx.annotation.VisibleForTesting
import com.hightouch.analytics.kotlin.core.reportInternalError
import com.hightouch.analytics.kotlin.push.HightouchPush
import com.hightouch.analytics.kotlin.push.messages.HightouchMessages
import com.hightouch.analytics.kotlin.push.messages.HightouchSyncOutcome
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * A ghost-push command arrived, but `HightouchPushConfig.messages` isn't set. The server only sends
 * commands for in-app campaigns linked to this app, so this is a configuration mismatch.
 */
internal class MessagesNotEnabledError(val verb: String) : Exception(
    "'$verb' command received, but embedded messages are not enabled. Set " +
        "HightouchPushConfig.Builder.setMessages(...) before initialize().",
)

/**
 * Executes a ghost-push command inside FCM's `onMessageReceived` budget.
 *
 * Android has no `UIBackgroundFetchResult` and no background-task API to extend the budget, so
 * [handle] blocks the calling thread (FCM's message-handling thread, never the main thread)
 * until the command finishes or [SELF_IMPOSED_DEADLINE_MILLIS] passes, whichever comes first.
 * That matches how silent pushes already run (`HightouchSilentPushListener` is called inline on
 * the same thread) and keeps the process alive for the whole command, which a fire-and-forget
 * sync would not: FCM may freeze the app once `onMessageReceived` returns. WorkManager is not
 * used because it would only add a scheduling delay to a command that is meant to be prompt, and
 * the sync is a single short request.
 */
internal object HightouchMessagesTrigger {

    private const val TAG = "HightouchPush"

    /**
     * FCM allows `onMessageReceived` about 20 seconds before the process may be stopped (iOS allows
     * ~30s and the Swift SDK stops at 20). Half of FCM's budget leaves room for other work
     * the host does in the same callback.
     */
    const val SELF_IMPOSED_DEADLINE_MILLIS = 10_000L

    /**
     * The outcome of a command, mirroring iOS's `UIBackgroundFetchResult`. Android has no OS-level
     * counterpart, so only tests observe it, through `completion`.
     */
    enum class Result { NEW_DATA, NO_DATA, FAILED }

    fun handle(command: HTMessageCommand) {
        handle(
            command,
            completion = {},
            isInitialized = { HightouchPush.isInitialized },
            messagesEnabled = { HightouchMessages.isInitialized },
            deadlineMillis = SELF_IMPOSED_DEADLINE_MILLIS,
            sync = ::defaultSync,
        )
    }

    /**
     * [handle] with its collaborators injected. Calls [completion] exactly once, on the calling
     * thread. [sync] calls back on any thread.
     */
    @VisibleForTesting
    fun handle(
        command: HTMessageCommand,
        completion: (Result) -> Unit,
        isInitialized: () -> Boolean,
        messagesEnabled: () -> Boolean,
        deadlineMillis: Long,
        sync: (HTMessageCommand, (HightouchSyncOutcome) -> Unit) -> Unit,
    ) {
        val verb = command.verb.wireValue

        // FCM can deliver a push into a background-started process before the host calls initialize.
        if (!isInitialized()) {
            Log.w(
                TAG,
                "Ignoring '$verb' command: HightouchPush.initialize() has not run. Call it in " +
                    "Application.onCreate - FCM can deliver a message to a freshly started process.",
            )
            completion(Result.NO_DATA)
            return
        }

        if (!messagesEnabled()) {
            HightouchPush.cepAnalytics?.reportInternalError(MessagesNotEnabledError(verb))
            completion(Result.NO_DATA)
            return
        }

        val outcome = AtomicReference<Result>()
        val finished = CountDownLatch(1)
        execute(command, sync) { result ->
            outcome.set(result)
            finished.countDown()
        }

        // NO_DATA, not FAILED: running out of time isn't a failed sync. The command keeps going;
        // its result is just not reported.
        val inTime = try {
            if (deadlineMillis > 0) finished.await(deadlineMillis, TimeUnit.MILLISECONDS) else {
                finished.await()
                true
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (inTime) {
            completion(outcome.get())
        } else {
            Log.w(TAG, "'$verb' command did not finish within ${deadlineMillis}ms; reporting no data.")
            completion(Result.NO_DATA)
        }
    }

    private fun defaultSync(command: HTMessageCommand, callback: (HightouchSyncOutcome) -> Unit) {
        HightouchMessages.sync(force = true, completion = callback)
    }

    private fun execute(
        command: HTMessageCommand,
        sync: (HTMessageCommand, (HightouchSyncOutcome) -> Unit) -> Unit,
        onResult: (Result) -> Unit,
    ) {
        when (command.verb) {
            HTMessageCommand.Verb.SYNC_MESSAGES -> sync(command) { outcome ->
                when (outcome) {
                    is HightouchSyncOutcome.Changed -> onResult(Result.NEW_DATA)
                    HightouchSyncOutcome.Unchanged -> onResult(Result.NO_DATA)
                    is HightouchSyncOutcome.Failed -> onResult(Result.FAILED)
                }
            }
        }
    }
}
