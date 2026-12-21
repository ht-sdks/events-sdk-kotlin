package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushAuthFailure
import com.hightouch.analytics.kotlin.push.HightouchPushConsentVersion as Version
import com.hightouch.analytics.kotlin.push.HightouchPushJwtError as JwtError
import com.hightouch.analytics.kotlin.push.HightouchPushSubscription as Subscription
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult as Result
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus as Status
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason as Reason
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileClock
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileBodies
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileRequest
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileResponse
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation
import com.hightouch.analytics.kotlin.push.internal.mobile.api.flag
import com.hightouch.analytics.kotlin.push.internal.mobile.api.text
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Consent is caller-driven, not journaled. Only the shared send slot may hand off a request. */
internal class ConsentCoordinator(
    private val host: ConsentHost,
    private val scope: CoroutineScope,
    private val jwts: JwtCache,
    clock: MobileClock,
) {
    private val versions = ConsentVersions(clock)

    suspend fun getSubscription(pkid: String, topicId: String, jwt: String? = null) =
        Call(pkid, topicId, jwt = jwt).submit()

    suspend fun prepareSubscriptionUpdate(pkid: String, topicId: String, jwt: String? = null) =
        Call(pkid, topicId, prepare = true, jwt = jwt).submit()

    suspend fun updateSubscription(
        pkid: String,
        topicId: String,
        status: Status,
        version: Version?,
        jwt: String? = null,
    ) = Call(pkid, topicId, status, version, jwt = jwt).submit()

    suspend fun getGuestSubscription(topicId: String) = Call(null, topicId).submit()

    suspend fun updateGuestSubscription(topicId: String, status: Status, version: Version?) =
        Call(null, topicId, status, version).submit()

    private inner class Call(
        val profile: String?,
        val topic: String,
        val status: Status? = null,
        val version: Version? = null,
        val prepare: Boolean = false,
        val jwt: String? = null,
    ) {
        val guest = profile == null
        val write = status != null
        val submitted = host.consentSnapshot()
        val handedOff = AtomicBoolean()
        var caller: Job? = null
        lateinit var fence: ConsentSnapshot
        lateinit var slot: ConsentVersions.Slot
        var auth: JwtAttempt? = null
        var sends = 0

        suspend fun submit(): Result {
            val context = currentCoroutineContext()
            context.ensureActive()
            caller = context[Job]
            // Only SDK and engine unavailability take precedence over malformed arguments.
            submitted.engineRefusal()?.let { return it }
            if (profile != null && !MobileValidation.pkid(profile)) return Result.Unavailable(Reason.INVALID_USER_ID)
            if (!MobileValidation.topicId(topic)) return Result.Rejected("invalid_request")
            if (jwt != null && !MobileValidation.jwt(jwt)) return Result.AuthenticationFailed(JwtError.INVALID)
            if (submitted.ready(guest)) submitted.refusal(guest, status, prepare)?.let { return it }

            // At handoff ownership moves from the awaiting caller to the engine. Cancellation
            // before that point releases a pending topic lock and cannot race into a send.
            val work = scope.async { execute() }
            return try {
                work.await()
            } catch (cancelled: CancellationException) {
                if (handedOff.compareAndSet(false, true)) work.cancel()
                context.ensureActive()
                Result.Superseded
            }
        }

        private suspend fun execute(): Result {
            if (!submitted.ready(guest)) {
                withTimeoutOrNull(10_000) { host.awaitConsentReady(guest) }
            }
            val now = host.consentSnapshot()
            if (!submitted.sameIdentity(now)) return Result.Superseded
            fence = if (submitted.ready(guest)) submitted else now
            refusal()?.let { return it }
            slot = versions.slot(fence, profile, topic)
            if (!write) return perform()
            return slot.mutex.withLock {
                refusal()?.let { return it }
                versions.check(version, fence, slot)?.let { return Result.NeedsVersion(it) }
                try {
                    perform()
                } finally {
                    if (sends > 0 && caller?.isActive == false) versions.consume(requireNotNull(version))
                }
            }
        }

        private fun refusal(reread: Boolean = false): Result? {
            val now = host.consentSnapshot()
            if (!fence.sameIdentity(now)) return Result.Superseded
            if (reread && !now.collectionEnabled) return Result.Unavailable(Reason.DATA_COLLECTION_DISABLED)
            now.refusal(guest, if (reread) null else status, prepare, fence.guestLinkVersion)?.let { return it }
            if (guest && (fence.credential?.generation != now.credential?.generation ||
                    fence.credential?.deviceId != now.credential?.deviceId)
            ) return Result.NotGuest
            return null
        }

        private suspend fun perform(): Result {
            val body = try {
                body()
            } catch (_: IllegalArgumentException) {
                return Result.Rejected("invalid_request")
            }
            auth = profile?.let { jwts.profile(fence, it, jwt) }
            val token = auth?.initial()
            refusal()?.let { return it }
            auth?.blockedError?.let { return authenticationFailed(it) }
            return exchange(body, token)
        }

        private fun body(reread: Boolean = false): String {
            val choice = if (status == Status.SUBSCRIBED) "subscribed" else "unsubscribed"
            if (profile != null) {
                return if (write && !reread) MobileBodies.profileUpdate(profile, topic, version!!.rawValue, choice)
                else MobileBodies.profileRead(profile, topic, prepare)
            }
            val device = requireNotNull(fence.credential).deviceId
            val link = requireNotNull(fence.guestLinkVersion)
            return if (write && !reread) MobileBodies.guestUpdate(device, link, topic, version!!.rawValue, choice)
            else MobileBodies.guestRead(device, link, topic)
        }

        private suspend fun exchange(body: String, token: String?, reread: Boolean = false): Result {
            val updating = write && !reread
            val operation = when {
                guest && updating -> Operation.GUEST_UPDATE
                guest -> Operation.GUEST_READ
                updating -> Operation.PROFILE_UPDATE
                else -> Operation.PROFILE_READ
            }
            val request = MobileRequest(fence.environment, operation, fence.credential.takeIf { guest }, body, token)
            var refused: Result? = null
            val previousSends = sends
            val response = host.sendConsent(request, updating && status == Status.UNSUBSCRIBED) {
                refused = beforeSend(token, updating, reread)
                refused == null
            } ?: if (sends > previousSends) MobileResponse(0) else return refused ?: refusal(reread) ?: Result.Superseded

            if (updating && (response.ambiguous || response.success || response.code == "stale_consent")) {
                versions.consume(requireNotNull(version))
            }
            if (!fence.sameIdentity(host.consentSnapshot())) return Result.Superseded

            val error = jwtError(response.code)
            if (error != null && profile != null && (response.status == 401 || response.status == 403)) {
                val ask = sends < 2 && !reread && caller?.isActive != false && refusal() == null
                val retry = requireNotNull(auth).rejected(token, error, ask)
                refusal(reread)?.let { return it }
                if (retry != null) return exchange(body, retry)
                return authenticationFailed(error, updating)
            }
            return when {
                response.success -> success(response, updating)
                response.ambiguous && updating -> indeterminate(token)
                response.ambiguous || response.status == 503 -> Result.Deferred("retry")
                response.status == 429 -> Result.Deferred("rate_limited")
                response.code == "stale_consent" -> Result.StaleConsent
                guest && response.code == "stale_link" -> Result.NotGuest
                else -> Result.Rejected(response.code ?: "invalid_request")
            }
        }

        private fun beforeSend(token: String?, updating: Boolean, reread: Boolean): Result? {
            refusal(reread)?.let { return it }
            if (auth?.canSend(token) == false) return Result.Superseded
            if (sends == 0 && (caller?.isActive == false || !handedOff.compareAndSet(false, true))) {
                return Result.Superseded
            }
            if (updating) {
                versions.check(version, fence, slot, start = sends == 0)?.let { return Result.NeedsVersion(it) }
            }
            sends++
            return null
        }

        private suspend fun indeterminate(token: String?): Result {
            // Never replay the write. One optional display read shares the original fence,
            // JWT and two-send budget; it must not prompt for a fresh credential.
            if (sends >= 2 || refusal(reread = true) != null) return Result.Indeterminate()
            val result = exchange(body(reread = true), token, reread = true)
            if (result == Result.Superseded && !fence.sameIdentity(host.consentSnapshot())) return result
            return Result.Indeterminate((result as? Result.Loaded)?.subscription)
        }

        // The wire decoder has already checked the topic, enums and the operation-specific shape.
        private fun success(response: MobileResponse, updating: Boolean): Result {
            val data = requireNotNull(response.data)
            val warning = jwtError(response.warning)
            if (warning != null) notify(warning, updating, warning = true)
            if (updating && !guest && data.isEmpty()) return Result.SavedUnverified(warning)
            val next = versions.issue(requireNotNull(data.text("consentVersion")), fence, slot)
            if (prepare) return Result.Prepared(next)
            val subscription = Subscription(
                topic,
                if (data.text("consentStatus") == "subscribed") Status.SUBSCRIBED else Status.UNSUBSCRIBED,
                if (data.text("source") == "default") Subscription.Source.DEFAULT else Subscription.Source.EXPLICIT,
                if (guest) data.flag("guestPaused") else null,
                next,
            )
            return if (updating) Result.Saved(subscription) else Result.Loaded(subscription)
        }

        private fun jwtError(code: String?) = JwtError.entries.firstOrNull { it.code == code }

        private fun authenticationFailed(error: JwtError, updating: Boolean = write): Result {
            notify(error, updating, warning = false)
            return Result.AuthenticationFailed(error)
        }

        private fun notify(error: JwtError, updating: Boolean, warning: Boolean) {
            val operation = if (updating) HightouchPushAuthFailure.Operation.SUBSCRIPTION_UPDATE
            else HightouchPushAuthFailure.Operation.SUBSCRIPTION_READ
            if (profile != null) jwts.notify(fence, profile, error, operation, warning)
        }
    }
}
