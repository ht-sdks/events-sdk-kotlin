package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushAuthFailure as Failure
import com.hightouch.analytics.kotlin.push.HightouchPushAuthHandler
import com.hightouch.analytics.kotlin.push.HightouchPushJwtError as JwtError
import com.hightouch.analytics.kotlin.push.HightouchPushJwtRequestReason as Reason
import com.hightouch.analytics.kotlin.push.internal.mobile.Base64Url
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import com.hightouch.analytics.kotlin.push.internal.mobile.api.jsonObjectOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

internal interface JwtAttempt {
    suspend fun initial(askIfMissing: Boolean = true): String?
    suspend fun refresh(error: JwtError, rejected: String?): String?
}

/** Only the signed-in subject shares a token between calls. Other profiles get a call-local slot. */
internal class JwtCache(
    private val host: ConsentHost,
    private val clock: () -> Long,
    private val scope: CoroutineScope,
    private val postMain: (() -> Unit) -> Unit,
    private val handler: () -> HightouchPushAuthHandler?,
    private val report: (String) -> Unit,
) {
    private class Prompt(val answer: CompletableDeferred<String?>, val work: Deferred<Unit>)

    private class Slot(val owner: SessionKey? = null) {
        @Volatile var token: String? = null
        var pending: Prompt? = null

        // Change the token and detach its prompt together. Resume callers outside the lock.
        fun replace(value: String?, rejecting: String? = null) {
            val previous = synchronized(this) {
                if (rejecting != null && token != rejecting) return
                token = value
                pending.also { pending = null }
            }
            previous?.answer?.complete(null)
        }
    }

    @Volatile private var session: Slot? = null

    @Synchronized
    fun clear() {
        val previous = session
        session = null
        previous?.replace(null)
    }

    @Synchronized
    private fun slot(snapshot: ConsentSnapshot, subject: String): Slot {
        if (snapshot.userId != subject || snapshot.sessionId == null || !snapshot.sameSession(host.consentSnapshot())) {
            return Slot()
        }
        session?.let { if (it.owner == snapshot.session) return it }
        clear()
        return Slot(snapshot.session).also { session = it }
    }

    fun setJwt(userId: String, jwt: String): Boolean {
        if (!MobileValidation.jwt(jwt)) {
            report(if (MobileValidation.jwt(userId)) "setJwt arguments appear swapped" else "Invalid push JWT")
            return false
        }
        val snapshot = host.consentSnapshot()
        val entry = slot(snapshot, userId)
        if (entry.owner == null) return false
        entry.replace(jwt)
        return entry === session
    }

    fun link(snapshot: ConsentSnapshot): JwtAttempt = Attempt(snapshot, snapshot.userId.orEmpty(), null)

    fun profile(snapshot: ConsentSnapshot, pkid: String, jwt: String?): JwtAttempt = Attempt(snapshot, pkid, jwt)

    private inner class Attempt(
        snapshot: ConsentSnapshot,
        val subject: String,
        val supplied: String?,
    ) : JwtAttempt {
        private val key = snapshot.session
        private val entry = slot(snapshot, subject)
        private var refreshed = false

        private fun current() = subject.isNotEmpty() && (entry.owner == null || entry === session) &&
            key == host.consentSnapshot().session

        override suspend fun initial(askIfMissing: Boolean): String? {
            if (!current()) return null
            if (supplied != null) {
                if (!MobileValidation.jwt(supplied)) return null
                if (entry.token != supplied) entry.replace(supplied)
            }
            val token = entry.token
            return when {
                token == null -> if (askIfMissing) request(Reason.Initial, null) else null
                expiring(token) -> request(Reason.Expiring, token)
                else -> token
            }
        }

        private suspend fun request(reason: Reason, previous: String?, rejected: String? = null): String? {
            if (handler() == null) return previous
            if (entry.owner == null) {
                // Other profiles have a call-local token and follow the caller's cancellation.
                val answer = CompletableDeferred<String?>(scope.coroutineContext[Job])
                val value = ask(reason, answer, rejected)
                if (!current()) return null
                if (value != null) entry.replace(value)
                return entry.token
            }

            val work = synchronized(entry) {
                if (!current()) return null
                if (entry.token !== previous) return entry.token
                entry.pending?.work ?: startRequest(reason, rejected)
            }
            work.await()
            return if (current()) entry.token else null
        }

        // Publish the engine-owned request under the lock. The first await starts it outside the lock.
        private fun startRequest(reason: Reason, rejected: String?): Deferred<Unit> {
            val answer = CompletableDeferred<String?>()
            val work = scope.async(start = CoroutineStart.LAZY) {
                val value = ask(reason, answer, rejected)
                synchronized(entry) {
                    if (entry.pending?.answer === answer) {
                        entry.pending = null
                        if (value != null && current()) entry.token = value
                    }
                }
            }
            entry.pending = Prompt(answer, work)
            work.invokeOnCompletion {
                synchronized(entry) {
                    if (entry.pending?.work === work) entry.pending = null
                }
            }
            return work
        }

        override suspend fun refresh(error: JwtError, rejected: String?): String? {
            if (!current()) return null
            if (rejected != null) entry.replace(null, rejecting = rejected)
            if (refreshed) return null
            refreshed = true
            // A setter may already have replaced the rejected JWT while the request was in flight.
            val replacement = entry.token ?: request(Reason.Rejected(error), null, rejected)
            return replacement?.takeUnless { it == rejected }
        }

        private suspend fun ask(reason: Reason, answer: CompletableDeferred<String?>, rejected: String?): String? {
            val value = try {
                withTimeoutOrNull(10_000) {
                    postMain {
                        val target = handler()
                        if (!answer.isActive || target == null || !current()) {
                            answer.complete(null)
                        } else try {
                            target.onJwtRequested(subject, reason) { answer.complete(it) }
                        } catch (_: Exception) {
                            answer.complete(null)
                            report("Push JWT handler threw")
                        }
                    }
                    answer.await()
                }
            } finally {
                answer.cancel()
            }
            return value?.takeIf { it != rejected && MobileValidation.jwt(it) }
        }
    }

    // exp is only a hint for prompting the app. The server verifies the token.
    private fun expiring(jwt: String): Boolean {
        val bytes = Base64Url.decode(jwt.substringAfter('.').substringBefore('.')) ?: return false
        val payload = bytes.decodeToString().jsonObjectOrNull() ?: return false
        val exp = payload["exp"] as? JsonPrimitive ?: return false
        val seconds = exp.takeUnless { it.isString }?.doubleOrNull ?: return false
        return seconds.isFinite() && seconds <= clock() / 1000.0 + 60
    }

    fun notifyLink(snapshot: ConsentSnapshot, error: JwtError, warning: Boolean = false) {
        notify(snapshot, snapshot.userId ?: return, error, Failure.Operation.LINK, warning)
    }

    fun notify(
        snapshot: ConsentSnapshot,
        userId: String,
        error: JwtError,
        operation: Failure.Operation,
        warning: Boolean,
    ) {
        val disposition = if (warning) Failure.Disposition.ACCEPTED_WITH_WARNING else Failure.Disposition.REJECTED
        postMain {
            val target = handler() ?: return@postMain
            val now = host.consentSnapshot()
            if (!now.enabled || !snapshot.sameSession(now)) return@postMain
            if (operation == Failure.Operation.LINK &&
                (!now.collectionEnabled || now.unavailable != null || now.wipePending || now.logoutPending ||
                    now.retired || snapshot.deviceId != now.deviceId)
            ) return@postMain
            try {
                target.onAuthenticationFailed(Failure(userId, error, operation, disposition, snapshot.linkPending))
            } catch (_: Exception) {
                report("Push authentication failure handler threw")
            }
        }
    }
}
