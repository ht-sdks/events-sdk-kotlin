package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.ConsentBinding
import com.hightouch.analytics.kotlin.push.HightouchPushAuthFailure.Operation as AuthOperation
import com.hightouch.analytics.kotlin.push.HightouchPushConsentVersion as Version
import com.hightouch.analytics.kotlin.push.HightouchPushConsentVersionReason as VersionReason
import com.hightouch.analytics.kotlin.push.HightouchPushJwtError as JwtError
import com.hightouch.analytics.kotlin.push.HightouchPushSubscription as Subscription
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionResult as Result
import com.hightouch.analytics.kotlin.push.HightouchPushSubscriptionStatus as Status
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason as Reason
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobilePayload
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileRequest
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileResponse
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileSuccess
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationCredential
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

internal interface ConsentHost {
    fun consentSnapshot(): ConsentSnapshot
    suspend fun awaitConsentReady(guest: Boolean)

    /** Check beforeSend exactly once in the lifecycle send slot. Only unsubscribes use the safety pool. */
    suspend fun sendConsent(request: MobileRequest, safety: Boolean, beforeSend: () -> Boolean): MobileResponse?
}

/** Stable across readiness changes, distinct even after signing back in as the same user. */
internal data class SessionKey(
    val environmentKey: String,
    val engineGeneration: Long,
    val identityEpoch: Long,
    val userId: String?,
    val sessionId: String?,
) {
    override fun toString() = "SessionKey(redacted)"
}

internal data class ConsentSnapshot(
    val environment: MobileEnvironment,
    val engineGeneration: Long,
    val identityEpoch: Long,
    val sessionId: String? = null,
    val userId: String? = null,
    val installationGeneration: String? = null,
    val credential: InstallationCredential? = null,
    /** Non-null only for a confirmed guest with no pending or uncertain link intent. */
    val guestLinkVersion: Long? = null,
    val enabled: Boolean = true,
    val collectionEnabled: Boolean = true,
    val unavailable: Reason? = null,
    val recordReady: Boolean = true,
    val credentialReady: Boolean = true,
    val credentialInaccessible: Boolean = false,
    val wipePending: Boolean = false,
    val logoutPending: Boolean = false,
    val retired: Boolean = false,
    val evidencePending: Boolean = false,
    val standardLimited: Boolean = false,
    val safetyLimited: Boolean = false,
    val linkPending: Boolean = false,
) {
    override fun toString() = "ConsentSnapshot"

    val session = SessionKey(environment.key, engineGeneration, identityEpoch, userId, sessionId)

    fun sameSession(other: ConsentSnapshot) = session == other.session

    fun ready(guest: Boolean) = recordReady && (!guest || credentialReady)

    fun engineRefusal(): Result? = when {
        !enabled -> Result.Unavailable(Reason.SDK_DISABLED)
        unavailable != null && unavailable != Reason.MOBILE_API_NOT_CONFIGURED -> Result.Unavailable(unavailable)
        else -> null
    }

    fun refusal(guest: Boolean, status: Status?, prepare: Boolean, expectedLinkVersion: Long? = guestLinkVersion): Result? =
        engineRefusal() ?: when {
            !ready(guest) || (guest && credentialInaccessible) -> Result.Unavailable(Reason.CREDENTIAL_STORAGE)
            !collectionEnabled && (status == Status.SUBSCRIBED || (!guest && !prepare && status == null)) ->
                Result.Unavailable(Reason.DATA_COLLECTION_DISABLED)
            unavailable != null -> Result.Unavailable(unavailable)
            wipePending -> if (guest) Result.NotGuest else Result.Unavailable(Reason.DELETION_PENDING)
            logoutPending -> if (guest) Result.NotGuest else Result.Deferred("unlinking")
            retired -> if (guest) Result.NotGuest else Result.Deferred("registration_required")
            guest && (credential == null || guestLinkVersion == null || guestLinkVersion != expectedLinkVersion ||
                userId != null || sessionId != null || linkPending) -> Result.NotGuest
            guest && status != null && evidencePending -> Result.Deferred("evidence_pending")
            (if (status == Status.UNSUBSCRIBED) safetyLimited else standardLimited) -> Result.Deferred("rate_limited")
            else -> null
        }
}

/** Caller-driven only: no persisted choices or automatic retries of ambiguous writes. */
internal class ConsentCoordinator(
    private val host: ConsentHost,
    private val scope: CoroutineScope,
    private val jwts: JwtCache,
) {
    suspend fun getSubscription(pkid: String, topicId: String, jwt: String? = null) =
        Call(pkid, topicId, jwt = jwt).submit()

    suspend fun prepareSubscriptionUpdate(pkid: String, topicId: String, jwt: String? = null) =
        Call(pkid, topicId, prepare = true, jwt = jwt).submit()

    suspend fun updateSubscription(pkid: String, topicId: String, status: Status, version: Version?, jwt: String? = null) =
        Call(pkid, topicId, status, version, jwt = jwt).submit()

    suspend fun getGuestSubscription(topicId: String) = Call(null, topicId).submit()

    suspend fun updateGuestSubscription(topicId: String, status: Status, version: Version?) =
        Call(null, topicId, status, version).submit()

    // Version handles must not retain the engine or its installation credential.
    private val owner = Any()
    private class Origin(val owner: Any, val session: SessionKey, val guest: Boolean) : ConsentBinding
    private class Write(val status: Status, val version: Version)

    private inner class Call(
        val profile: String?,
        val topic: String,
        val status: Status? = null,
        val version: Version? = null,
        val prepare: Boolean = false,
        val jwt: String? = null,
    ) {
        val guest = profile == null
        var fence = host.consentSnapshot()
        val handedOff = AtomicBoolean()
        var caller: Job? = null
        var sends = 0
        var auth: JwtAttempt? = null

        suspend fun submit(): Result {
            val context = currentCoroutineContext()
            context.ensureActive()
            caller = context[Job]
            fence.engineRefusal()?.let { return it }
            if (profile != null && !MobileValidation.pkid(profile)) return Result.Unavailable(Reason.INVALID_USER_ID)
            if (!MobileValidation.topicId(topic)) return Result.Rejected("invalid_request")
            if (jwt != null && !MobileValidation.jwt(jwt)) return Result.AuthenticationFailed(JwtError.INVALID)
            if (fence.ready(guest)) fence.refusal(guest, status, prepare)?.let { return it }

            // After handoff the engine finishes the exchange even if the caller leaves.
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
            if (!fence.ready(guest)) {
                withTimeoutOrNull(10_000) { host.awaitConsentReady(guest) }
                val now = host.consentSnapshot()
                if (!fence.sameSession(now)) return Result.Superseded
                fence = now
            }
            refusal(status)?.let { return it }
            val write = if (status != null) {
                if (version == null || version.rawValue.isEmpty()) return Result.NeedsVersion(VersionReason.MISSING)
                if (version.alreadyUsed) return Result.NeedsVersion(VersionReason.ALREADY_USED)
                val origin = version.binding as? Origin
                if (guest != (origin?.guest == true)) return Result.NeedsVersion(VersionReason.MISMATCHED)
                if (origin != null && (origin.owner !== owner || origin.session != fence.session)) return Result.Superseded
                Write(status, version)
            } else null
            val body = try {
                body(write)
            } catch (_: IllegalArgumentException) {
                return Result.Rejected("invalid_request")
            }
            auth = profile?.let { jwts.profile(fence, it, jwt) }
            return exchange(write, body, auth?.initial())
        }

        private fun refusal(choice: Status?): Result? {
            val now = host.consentSnapshot()
            if (!fence.sameSession(now) || caller?.isActive == false) return Result.Superseded
            if (guest && (fence.credential?.generation != now.credential?.generation ||
                    fence.credential?.deviceId != now.credential?.deviceId)
            ) return Result.NotGuest
            return now.refusal(guest, choice, prepare, fence.guestLinkVersion)
        }

        private fun body(write: Write?): MobilePayload {
            if (profile != null) {
                return if (write == null) MobilePayload.profileRead(profile, topic, prepare)
                else MobilePayload.profileUpdate(profile, topic, write.version.rawValue, write.status)
            }
            val device = requireNotNull(fence.credential).deviceId
            val link = requireNotNull(fence.guestLinkVersion)
            return if (write == null) MobilePayload.guestRead(device, link, topic)
            else MobilePayload.guestUpdate(device, link, topic, write.version.rawValue, write.status)
        }

        private suspend fun exchange(write: Write?, payload: MobilePayload, token: String?): Result {
            val choice = write?.status
            refusal(choice)?.let { return it }
            val request = MobileRequest(fence.environment, payload, fence.credential.takeIf { guest }, token)
            var refused: Result? = null
            val before = sends
            val response = host.sendConsent(request, choice == Status.UNSUBSCRIBED) {
                refused = refusal(choice) ?: when {
                    sends == 0 && !handedOff.compareAndSet(false, true) -> Result.Superseded
                    sends == 0 && write != null && !write.version.consume() -> Result.NeedsVersion(VersionReason.ALREADY_USED)
                    else -> null
                }
                if (refused == null) sends++
                refused == null
            } ?: if (sends > before) MobileResponse(0) else return refused ?: refusal(choice) ?: Result.Superseded
            if (!fence.sameSession(host.consentSnapshot())) return Result.Superseded

            val error = JwtError.entries.firstOrNull { it.code == response.code }
            val op = if (write != null) AuthOperation.SUBSCRIPTION_UPDATE else AuthOperation.SUBSCRIPTION_READ
            if (profile != null && error != null && (response.status == 401 || response.status == 403)) {
                refusal(choice)?.let { return it }
                val retry = if (choice == status) auth?.refresh(error, token) else null
                if (retry != null) return exchange(write, payload, retry)
                refusal(choice)?.let { return it }
                jwts.notify(fence, profile, error, op, warning = false)
                return Result.AuthenticationFailed(error)
            }
            return when {
                response.success -> success(response, op, write != null)
                response.ambiguous && write != null -> {
                    // One optional display read, never a second write or a new JWT prompt.
                    val read = if (sends == 1 && host.consentSnapshot().collectionEnabled) {
                        exchange(null, body(null), token)
                    } else null
                    if (read == Result.Superseded) read else Result.Indeterminate((read as? Result.Loaded)?.subscription)
                }
                response.ambiguous || response.status == 503 -> Result.Deferred("retry")
                response.status == 429 -> Result.Deferred("rate_limited")
                response.code == "stale_consent" -> Result.StaleConsent
                guest && response.code == "stale_link" -> Result.NotGuest
                else -> Result.Rejected(response.code ?: "invalid_request")
            }
        }

        private fun success(response: MobileResponse, op: AuthOperation, write: Boolean): Result {
            val data = requireNotNull(response.data)
            val warning = JwtError.entries.firstOrNull { it.code == response.warning }
            if (warning != null && profile != null) jwts.notify(fence, profile, warning, op, warning = true)
            val origin = Origin(owner, fence.session, guest)
            return when (data) {
                MobileSuccess.Accepted -> Result.SavedUnverified(warning)
                is MobileSuccess.Prepared -> Result.Prepared(Version.issued(data.version, origin))
                is MobileSuccess.Subscription -> {
                    val subscription = Subscription(
                        data.topicId, data.status, data.source, Version.issued(data.version, origin),
                    )
                    if (write) Result.Saved(subscription) else Result.Loaded(subscription)
                }
                is MobileSuccess.Device, MobileSuccess.Revoked -> error("Unexpected device result for consent")
            }
        }
    }
}
