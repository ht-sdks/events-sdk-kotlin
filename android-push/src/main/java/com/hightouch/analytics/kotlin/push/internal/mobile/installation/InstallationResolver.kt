package com.hightouch.analytics.kotlin.push.internal.mobile.installation

import com.hightouch.analytics.kotlin.push.internal.mobile.Stamp
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileRecord
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Phase
import com.hightouch.analytics.kotlin.push.internal.mobile.state.ReadResult
import kotlinx.serialization.Serializable

@Serializable
internal data class CredentialHealth(
    val firstFailureAt: Stamp,
    val failedLaunches: Int,
    val lastLaunchId: String,
) {
    override fun toString() = "CredentialHealth(failedLaunches=$failedLaunches)"
}

/** Pure stage-two decisions. The engine owns the ordered record, credential and callback effects. */
internal object InstallationResolver {
    private const val DAY_MS = 24 * 60 * 60 * 1000L

    class Assessment(val health: CredentialHealth?, val credential: CredentialResult)

    fun assess(
        health: CredentialHealth?,
        credential: CredentialResult,
        launchId: String,
        now: Stamp,
    ): Assessment {
        if (credential is CredentialResult.Found) return Assessment(null, credential)
        if (credential !is CredentialResult.Inaccessible ||
            (credential.reason != InaccessibleReason.KEY_LOOKUP_NEGATIVE &&
                credential.reason != InaccessibleReason.KEYSTORE_ERROR)
        ) return Assessment(health, credential)

        val first = health?.firstFailureAt?.takeIf { it.wall <= now.wall } ?: now
        val launches = when {
            health == null -> 1
            health.lastLaunchId == launchId || health.failedLaunches == Int.MAX_VALUE -> health.failedLaunches
            else -> health.failedLaunches + 1
        }
        val updated = CredentialHealth(first, launches, launchId)
        val escalated = launches >= 3 && (first.age(now) ?: 0) >= DAY_MS
        return Assessment(updated, if (escalated) CredentialResult.Lost(LostReason.KEYSTORE_UNUSABLE) else credential)
    }

    enum class Action {
        UNAVAILABLE,
        MINT,                    // Persist a fresh ID and generation before creating a credential.
        CONTINUE_MINT,           // Same journaled ID/generation; new secret.
        DELETE_AND_CONTINUE_MINT,
        FINISH_MINT,             // Persist UNCONFIRMED without writing another credential.
        USE,
        REMINT,                  // Preserve session and cleanup. No reset notification.
        RECOVER,                 // Assume registered and linked; probe before recovery wipe.
        INVALIDATE,              // Lost confirmed or unknown installation. Void session and notify.
        RETIRED,                 // Remove remnants after the durable tombstone.
        CONFIRM_WIPE,
        FAIL_WIPE,               // Terminal credential_lost, including decommission.
    }

    fun resolve(
        record: ReadResult<MobileRecord>,
        credential: CredentialResult,
        pendingWipe: Boolean = false,
        registrationAttempted: Boolean = false,
    ): Action {
        if (credential is CredentialResult.Inaccessible) return Action.UNAVAILABLE
        val found = (credential as? CredentialResult.Found)?.credential
        val state = when (record) {
            ReadResult.Inaccessible, ReadResult.FutureVersion -> return Action.UNAVAILABLE
            ReadResult.Missing, ReadResult.Corrupt -> return when {
                found != null -> Action.RECOVER
                record == ReadResult.Missing && credential == CredentialResult.NotFound ->
                    if (pendingWipe) Action.CONFIRM_WIPE else Action.MINT
                pendingWipe -> Action.FAIL_WIPE
                else -> Action.INVALIDATE
            }
            is ReadResult.Ok -> record.value
        }
        val wiping = pendingWipe || state.wiping || state.decommission
        val matches = found != null && found.deviceId == state.deviceId && found.generation == state.generation
        return when (state.phase) {
            Phase.REVOKED, Phase.INVALIDATED -> Action.RETIRED
            Phase.MINTING -> when {
                matches -> Action.FINISH_MINT
                found != null && state.deviceId == found.deviceId -> Action.RECOVER
                wiping -> Action.CONFIRM_WIPE
                found != null || credential is CredentialResult.Lost -> Action.DELETE_AND_CONTINUE_MINT
                state.deviceId.isEmpty() -> Action.MINT
                else -> Action.CONTINUE_MINT
            }
            Phase.CONFIRMED, Phase.UNCONFIRMED -> when {
                matches -> Action.USE
                found != null -> Action.RECOVER
                wiping && state.phase == Phase.UNCONFIRMED && !registrationAttempted -> Action.CONFIRM_WIPE
                wiping -> Action.FAIL_WIPE
                state.phase == Phase.UNCONFIRMED -> Action.REMINT
                else -> Action.INVALIDATE
            }
        }
    }
}
