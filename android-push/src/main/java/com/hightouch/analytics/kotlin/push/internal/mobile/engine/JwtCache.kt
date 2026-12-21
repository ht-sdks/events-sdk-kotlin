package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushAuthFailure
import com.hightouch.analytics.kotlin.push.HightouchPushAuthHandler
import com.hightouch.analytics.kotlin.push.HightouchPushJwtError as JwtError
import com.hightouch.analytics.kotlin.push.HightouchPushJwtRequestReason as Reason
import com.hightouch.analytics.kotlin.push.internal.mobile.Base64Url
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileClock
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileHash
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import com.hightouch.analytics.kotlin.push.internal.mobile.api.jsonObjectOrNull
import java.lang.ref.WeakReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/** One process-local session entry, shared by link and consent for exactly that user. */
internal class JwtCache(
    private val host: ConsentHost,
    private val clock: MobileClock,
    private val scope: CoroutineScope,
    private val postMain: (() -> Unit) -> Unit,
    private val handler: () -> HightouchPushAuthHandler?,
    private val report: (String) -> Unit,
) {
    private var session: JwtState? = null
    private val pending = mutableMapOf<RequestKey, CompletableDeferred<String?>>()
    private val notices = mutableSetOf<Notice>()
    private var notifiedHandler: WeakReference<HightouchPushAuthHandler>? = null

    @Synchronized
    fun clear() {
        session?.invalidate()
        session = null
        notices.clear()
        val old = pending.values.toList()
        pending.clear()
        old.forEach { it.complete(null) }
    }

    /** False also means that a caller must not clear a persisted auth block. */
    fun setJwt(userId: String, jwt: String): Boolean {
        if (!MobileValidation.jwt(jwt)) {
            report(if (MobileValidation.jwt(userId)) "setJwt arguments appear swapped" else "Invalid push JWT")
            return false
        }
        val snapshot = host.consentSnapshot()
        if (snapshot.userId != userId || snapshot.sessionId == null) return false
        val entry = state(snapshot, userId)
        if (!entry.provide(jwt)) return false
        supersedeRequests(entry)
        return true
    }

    // Never consult or modify the session entry for a different explicit profile.
    private fun state(snapshot: ConsentSnapshot, subject: String): JwtState {
        if (subject != snapshot.userId || snapshot.sessionId == null) return JwtState(subject, null)
        synchronized(this) {
            // A queued operation for an old session must not evict a newer session's JWT.
            if (!snapshot.sameSession(host.consentSnapshot())) {
                return JwtState(subject, snapshot.sessionId).also { it.invalidate() }
            }
            session?.let { if (it.sessionId == snapshot.sessionId && it.subject == subject) return it }
            session?.invalidate()
            return JwtState(subject, snapshot.sessionId).also { session = it }
        }
    }

    fun link(snapshot: ConsentSnapshot): JwtAttempt =
        JwtAttempt(this, snapshot, state(snapshot, requireNotNull(snapshot.userId)), null)

    fun profile(snapshot: ConsentSnapshot, pkid: String, jwt: String?): JwtAttempt =
        JwtAttempt(this, snapshot, state(snapshot, pkid), jwt)

    fun markLinkTried(snapshot: ConsentSnapshot, jwt: String) {
        if (snapshot.sameSession(host.consentSnapshot())) {
            snapshot.userId?.let { state(snapshot, it).markTried(jwt) }
        }
    }

    fun wasLinkTried(snapshot: ConsentSnapshot, jwt: String): Boolean =
        snapshot.sameSession(host.consentSnapshot()) && snapshot.userId?.let { state(snapshot, it).tried(jwt) } == true

    fun markVerificationOff(snapshot: ConsentSnapshot) {
        snapshot.userId?.let { state(snapshot, it).verificationOff = true }
    }

    internal fun current(snapshot: ConsentSnapshot, state: JwtState): Boolean {
        val now = host.consentSnapshot()
        return state.active && if (state.sessionId == null) snapshot.sameIdentity(now) else snapshot.sameSession(now)
    }

    internal fun expiring(exp: Double?) = exp != null && exp <= clock.now().wall / 1000.0 + 60

    internal fun supersedeRequests(state: JwtState) {
        if (state.sessionId == null) return
        val stale = synchronized(this) {
            if (state !== session) return
            pending.filterKeys { it.session == state.sessionId && it.generation < state.generation }.values
        }
        stale.forEach { it.complete(null) }
    }

    private data class RequestKey(
        val environment: String,
        val subject: String,
        val session: String?,
        val epoch: Long?,
        val generation: Long,
    ) {
        override fun toString() = "JwtRequest"
    }

    /** The host's callback never owns a coroutine continuation or a reference to an engine. */
    internal suspend fun request(
        snapshot: ConsentSnapshot,
        state: JwtState,
        generation: Long,
        reason: Reason,
        automatic: Boolean,
    ): String? {
        if (handler() == null || !current(snapshot, state)) return null
        val key = RequestKey(
            snapshot.environment.key, state.subject, state.sessionId,
            snapshot.identityEpoch.takeIf { state.sessionId == null }, generation,
        )
        val kind = reason.javaClass
        val answer = CompletableDeferred<String?>()
        val shared = synchronized(this) {
            if (!state.active || generation != state.generation) return null
            pending[key] ?: run {
                if (automatic && state.recent(kind, clock.now().elapsed)) return null
                pending[key] = answer
                answer
            }
        }
        if (shared === answer) {
            // A cancelled caller must not cancel a request that a link or another screen joined.
            scope.launch {
                val callback = CompletableDeferred<String?>()
                answer.invokeOnCompletion { callback.cancel() }
                try {
                    val value = withTimeoutOrNull(10_000) {
                        postMain {
                            val target = handler()
                            if (!answer.isActive || !callback.isActive || target == null ||
                                !current(snapshot, state) || generation != state.generation
                            ) {
                                callback.complete(null)
                            } else {
                                try {
                                    target.onJwtRequested(state.subject, reason) { callback.complete(it) }
                                } catch (_: Exception) {
                                    callback.complete(null)
                                    report("Push JWT handler threw")
                                }
                            }
                        }
                        callback.await()
                    }
                    state.finished(kind, clock.now().elapsed)
                    answer.complete(value?.takeIf(MobileValidation::jwt))
                } finally {
                    callback.cancel()
                    synchronized(this@JwtCache) {
                        if (pending[key] === answer) pending.remove(key)
                    }
                }
            }.invokeOnCompletion { answer.complete(null) }
        }
        return shared.await()
    }

    fun notifyLink(snapshot: ConsentSnapshot, error: JwtError, warning: Boolean = false) {
        val userId = snapshot.userId ?: return
        notify(snapshot, userId, error, HightouchPushAuthFailure.Operation.LINK, warning)
    }

    private data class Notice(
        val session: String?,
        val generation: String?,
        val user: String,
        val error: JwtError,
        val operation: HightouchPushAuthFailure.Operation,
        val disposition: HightouchPushAuthFailure.Disposition,
    ) {
        override fun toString() = "AuthNotice"
    }

    /** Use the current handler at delivery; a missing handler never consumes a pending notice. */
    fun notify(
        snapshot: ConsentSnapshot,
        userId: String,
        error: JwtError,
        operation: HightouchPushAuthFailure.Operation,
        warning: Boolean,
    ) {
        val disposition = if (warning) HightouchPushAuthFailure.Disposition.ACCEPTED_WITH_WARNING
        else HightouchPushAuthFailure.Disposition.REJECTED
        val key = Notice(
            snapshot.sessionId, snapshot.installationGeneration, MobileHash.sha256(userId), error, operation, disposition,
        )
        postMain {
            val target = handler() ?: return@postMain
            val now = host.consentSnapshot()
            if (!now.enabled || !snapshot.sameIdentity(now)) return@postMain
            if (operation == HightouchPushAuthFailure.Operation.LINK &&
                (!now.collectionEnabled || !snapshot.sameSession(now) || now.unavailable != null ||
                    now.wipePending || now.logoutPending || now.retired ||
                    snapshot.installationGeneration != now.installationGeneration)
            ) return@postMain
            synchronized(this) {
                if (notifiedHandler?.get() !== target) {
                    notices.clear()
                    notifiedHandler = WeakReference(target)
                }
                if (!notices.add(key)) return@postMain
            }
            try {
                target.onAuthenticationFailed(
                    HightouchPushAuthFailure(userId, error, operation, disposition, snapshot.linkPending),
                )
            } catch (_: Exception) {
                report("Push authentication failure handler threw")
            }
        }
    }
}

/** Only [JwtCache.setJwt] and the engine update this object. Never a data class. */
internal class JwtState(val subject: String, val sessionId: String?) {
    @Volatile var active = true
        private set
    @Volatile var generation = 0L
        private set
    var token: String? = null
        private set
    var exp: Double? = null
        private set
    private val rejected = mutableMapOf<String, JwtError>()
    private val tried = mutableSetOf<String>()
    @Volatile var verificationOff = false
    private val lastRequest = mutableMapOf<Class<*>, Long>()

    @Synchronized fun markTried(jwt: String) { tried.add(MobileHash.sha256(jwt)) }
    @Synchronized fun tried(jwt: String) = verificationOff || MobileHash.sha256(jwt) in tried
    @Synchronized fun rejection(jwt: String) = rejected[MobileHash.sha256(jwt)]
    @Synchronized fun finished(kind: Class<*>, elapsed: Long) { lastRequest[kind] = elapsed }
    @Synchronized fun recent(kind: Class<*>, elapsed: Long) =
        lastRequest[kind]?.let { elapsed - it in 0L until 60_000L } == true

    @Synchronized
    fun invalidate() {
        active = false
        token = null
        exp = null
        generation++
    }

    @Synchronized
    fun provide(jwt: String): Boolean {
        if (!active || !MobileValidation.jwt(jwt) || rejection(jwt) != null) return false
        token = jwt
        exp = expiry(jwt)
        generation++
        return true
    }

    @Synchronized
    fun reject(sent: String?, error: JwtError) {
        if (sent != null) rejected.getOrPut(MobileHash.sha256(sent)) { error }
        if (sent == token) {
            token = null
            exp = null
            generation++
        }
    }

    private fun expiry(jwt: String): Double? {
        val bytes = Base64Url.decode(jwt.substringAfter('.').substringBefore('.')) ?: return null
        val payload = bytes.toString(Charsets.UTF_8).jsonObjectOrNull() ?: return null
        val exp = payload["exp"] as? JsonPrimitive ?: return null
        return exp.takeUnless { it.isString }?.doubleOrNull?.takeIf { it.isFinite() }
    }
}

/** A logical link cycle or profile call gets one preflight and one rejection refresh. */
internal class JwtAttempt(
    private val cache: JwtCache,
    private val snapshot: ConsentSnapshot,
    private val state: JwtState,
    private val supplied: String?,
) {
    var blockedError: JwtError? = null
        private set
    private var started = false
    private var refreshed = false
    // A recovered replay may enter rejected() straight from its evidence probe.
    // Only an explicit initial() may bypass the automatic request cooldown.
    private var automatic = true

    suspend fun initial(block: JwtError? = null, automatic: Boolean = false, ask: Boolean = true): String? {
        if (!cache.current(snapshot, state)) return null
        if (supplied != null && !started) {
            if (!state.provide(supplied)) {
                blockedError = state.rejection(supplied) ?: JwtError.INVALID
                return null
            }
            cache.supersedeRequests(state)
        }
        val reason: Reason
        val generation: Long
        synchronized(state) {
            if (started) return state.token
            started = true
            this.automatic = automatic
            generation = state.generation
            reason = when {
                state.token == null && !ask -> return null
                state.token == null && block != null -> Reason.Rejected(block)
                state.token == null -> Reason.Initial
                cache.expiring(state.exp) -> Reason.Expiring
                else -> return state.token
            }
        }
        return refresh(reason, generation)
    }

    suspend fun rejected(sent: String?, error: JwtError, ask: Boolean = true): String? {
        if (!cache.current(snapshot, state)) return null
        val generation: Long
        synchronized(state) {
            state.reject(sent, error)
            blockedError = error
            if (refreshed || !ask) return null
            refreshed = true
            // A setter won the race with this rejection. Never erase or replace its answer.
            state.token?.let {
                blockedError = null
                return it
            }
            generation = state.generation
        }
        return refresh(Reason.Rejected(error), generation)
    }

    private suspend fun refresh(reason: Reason, generation: Long): String? {
        val answer = cache.request(snapshot, state, generation, reason, automatic)
        if (!cache.current(snapshot, state)) return null
        return synchronized(state) {
            if (generation == state.generation && answer != null && !state.provide(answer)) {
                blockedError = state.rejection(answer)
                return null
            }
            if (state.token != null) blockedError = null
            state.token
        }
    }

    fun canSend(jwt: String?): Boolean =
        cache.current(snapshot, state) && synchronized(state) {
            blockedError == null && state.token == jwt && (jwt == null || state.rejection(jwt) == null)
        }
}
