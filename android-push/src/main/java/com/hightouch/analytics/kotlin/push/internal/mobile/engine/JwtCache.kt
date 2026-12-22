package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushAuthFailure as Failure
import com.hightouch.analytics.kotlin.push.HightouchPushAuthHandler
import com.hightouch.analytics.kotlin.push.HightouchPushJwtError as JwtError
import com.hightouch.analytics.kotlin.push.HightouchPushJwtRequestReason as Reason
import com.hightouch.analytics.kotlin.push.internal.mobile.Base64Url
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import com.hightouch.analytics.kotlin.push.internal.mobile.api.jsonObjectOrNull
import java.util.concurrent.atomic.AtomicReference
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
    suspend fun initial(automatic: Boolean = false, ask: Boolean = true): String?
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
    private class ExpiryRefresh(val token: String, val work: Deferred<Unit>)

    private class Slot(val owner: ConsentSnapshot? = null) {
        val token = AtomicReference<String?>()
        var refresh: ExpiryRefresh? = null // Guarded by this slot.
    }

    @Volatile private var session: Slot? = null

    @Synchronized
    fun clear() {
        session?.token?.set(null)
        session = null
    }

    @Synchronized
    private fun slot(snapshot: ConsentSnapshot, subject: String): Slot {
        if (snapshot.userId != subject || snapshot.sessionId == null || !snapshot.sameSession(host.consentSnapshot())) {
            return Slot()
        }
        session?.let { if (it.owner?.sameSession(snapshot) == true) return it }
        return Slot(snapshot.copy(credential = null)).also { session = it }
    }

    fun setJwt(userId: String, jwt: String): Boolean {
        if (!MobileValidation.jwt(jwt)) {
            report(if (MobileValidation.jwt(userId)) "setJwt arguments appear swapped" else "Invalid push JWT")
            return false
        }
        val snapshot = host.consentSnapshot()
        val entry = slot(snapshot, userId)
        if (entry.owner == null) return false
        entry.token.set(jwt)
        return entry === session
    }

    fun link(snapshot: ConsentSnapshot): JwtAttempt = Attempt(snapshot, snapshot.userId.orEmpty(), null)

    fun profile(snapshot: ConsentSnapshot, pkid: String, jwt: String?): JwtAttempt = Attempt(snapshot, pkid, jwt)

    private inner class Attempt(
        val snapshot: ConsentSnapshot,
        val subject: String,
        val supplied: String?,
    ) : JwtAttempt {
        private val entry = slot(snapshot, subject)
        private var refreshed = false

        private fun current() = subject.isNotEmpty() && (entry.owner == null || entry === session) &&
            snapshot.sameSession(host.consentSnapshot())

        override suspend fun initial(automatic: Boolean, ask: Boolean): String? {
            if (!current()) return null
            if (supplied != null) {
                if (!MobileValidation.jwt(supplied)) return null
                entry.token.set(supplied)
            }
            val token = entry.token.get()
            return when {
                token == null -> if (ask) request(Reason.Initial, null) else null
                expiring(token) -> refreshExpiring(token)
                else -> token
            }
        }

        private suspend fun refreshExpiring(token: String): String? {
            if (entry.owner == null) return request(Reason.Expiring, token)

            // Match the exact cached token, as in request's compareAndSet. An older caller
            // must never replace a refresh already in progress for a newer token.
            val work = synchronized(entry) {
                val pending = entry.refresh
                when {
                    entry.token.get() !== token -> null
                    pending != null && pending.token === token -> pending.work
                    else -> startExpiryRefresh(token)
                }
            }
            work?.await()
            return if (current()) entry.token.get() else null
        }

        // Share the engine's lifetime, not the first caller's. Start outside the slot lock.
        private fun startExpiryRefresh(token: String): Deferred<Unit> {
            val work = scope.async(start = CoroutineStart.LAZY) {
                if (current() && entry.token.get() === token) request(Reason.Expiring, token)
            }
            entry.refresh = ExpiryRefresh(token, work)
            work.invokeOnCompletion {
                synchronized(entry) {
                    if (entry.refresh?.work === work) entry.refresh = null
                }
            }
            return work
        }

        override suspend fun refresh(error: JwtError, rejected: String?): String? {
            if (!current()) return null
            val cached = entry.token.get()
            if (cached == rejected) entry.token.compareAndSet(cached, null)
            if (refreshed) return null
            refreshed = true
            // A setter may already have replaced the rejected JWT while the request was in flight.
            val replacement = entry.token.get() ?: request(Reason.Rejected(error), null, rejected)
            return replacement?.takeUnless { it == rejected }
        }

        private suspend fun request(reason: Reason, previous: String?, rejected: String? = null): String? {
            if (handler() == null) return previous
            val answer = CompletableDeferred<String?>(scope.coroutineContext[Job])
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
            if (!current()) return null
            if (value != null && value != rejected && MobileValidation.jwt(value)) {
                entry.token.compareAndSet(previous, value)
            }
            return entry.token.get()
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
                    now.retired || snapshot.installationGeneration != now.installationGeneration)
            ) return@postMain
            try {
                target.onAuthenticationFailed(Failure(userId, error, operation, disposition, snapshot.linkPending))
            } catch (_: Exception) {
                report("Push authentication failure handler threw")
            }
        }
    }
}
