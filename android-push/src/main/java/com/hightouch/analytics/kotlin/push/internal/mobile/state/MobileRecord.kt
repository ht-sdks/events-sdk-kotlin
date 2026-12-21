package com.hightouch.analytics.kotlin.push.internal.mobile.state

import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileHash
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import com.hightouch.analytics.kotlin.push.internal.mobile.Stamp
import com.hightouch.analytics.kotlin.push.internal.mobile.Wait
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.Pool
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.CredentialHealth
import kotlinx.serialization.Serializable

@Serializable
internal enum class Phase { MINTING, UNCONFIRMED, CONFIRMED, INVALIDATED, REVOKED }

@Serializable
internal enum class Kind { LOGOUT, HOST, DECOMMISSION, RECOVERY }

@Serializable
internal data class Barrier(
    val revision: Long,
    val kind: Kind,
    val mustProbe: Boolean = false,
    val fastPathUsed: Boolean = false,
    val noProgressCycles: Int = 0,
    val probedSeq: Long? = null,
    val refusedSeq: Long? = null,
    val firstRefusalAt: Stamp? = null,
    val refusals: Int = 0,
    val keyConflict: Boolean = false,
    val rechecking: Boolean = false,
    val cancelOverflow: Boolean = false,
    val parked: Boolean = false,
) {
    override fun toString() = "Barrier($kind)"
}

@Serializable
internal data class Snapshot(
    val deviceId: String,
    val linkState: String,
    val linkVersion: Long,
    val tokenVersion: Long,
    val stateSeq: Long,
    val providerStatus: String,
    val guestPaused: Boolean? = null,
    val linkVerified: Boolean,
    val intentRequestId: String? = null,
    val linkRequestId: String? = null,
) {
    override fun toString() = "Snapshot($linkState)"
}

@Serializable
internal data class TokenObservation(
    val token: String,
    val provider: Boolean,
    val sequence: Long,
    val launchId: String,
    val bindingEpoch: Long,
    val retirementEpoch: Long,
    val explicit: Boolean = false,
) {
    val hash get() = MobileHash.sha256(token)
    override fun toString() = "TokenObservation(redacted)"
}

@Serializable
internal data class Ack(
    val hash: String,
    val suffix: String,
    val metadataHash: String,
    val tokenVersion: Long,
    val at: Stamp,
) {
    override fun toString() = "Ack(redacted)"
}

@Serializable
internal data class IntentKey(val expected: Long, val sent: Stamp) {
    override fun toString() = "IntentKey(redacted)"
}

@Serializable
internal data class Attempt(
    val operation: Operation,
    val key: String,
    val body: String?,
    val expected: Long,
    val resulting: Long,
    val cancel: String?,
    val sessionId: String?,
    val generation: String,
    val fingerprint: String,
    val created: Stamp,
    val sent: Stamp = created,
    val metadataHash: String? = null,
    val tokenHash: String? = null,
    val omittedMetadata: Boolean = false,
    val uncertain: Boolean = true,
    val conflict: String? = null,
    val replay: Boolean = false,
    val rejected: String? = null,
) {
    override fun toString() = "Attempt($operation)"
}

@Serializable
internal data class LegacyCleanup(
    val state: String = "pending",
    val emissions: Int = 0,
    val emittedLaunchId: String? = null,
) {
    override fun toString() = "LegacyCleanup($state)"
}

/** Only this projection is serialized. The credential and bearer tokens have no fields here. */
@Serializable
internal data class MobileRecord(
    val environment: MobileEnvironment,
    val v: Int = 1,
    val appliedRevision: Long = 0,
    val sessionFloor: Long = 0,
    val logoutResolvedRevision: Long = 0,
    val wipeResolvedRevision: Long = 0,
    val session: Session? = null,
    val deviceId: String = "",
    val generation: String = "",
    val phase: Phase = Phase.MINTING,
    val replaces: String? = null,
    val credentialHealth: CredentialHealth? = null,
    val reenrollments: List<Stamp> = emptyList(),
    val retirementEpoch: Long = 0,
    val retiredHash: String? = null,
    val removing: Boolean = false,
    val decommission: Boolean = false,
    val deletion: String? = null,
    val barrier: Barrier? = null,
    val observed: TokenObservation? = null,
    val ack: Ack? = null,
    val suppressedMetadataHash: String? = null,
    val snapshot: Snapshot? = null,
    val linkedSession: String? = null,
    val pendingSession: String? = null,
    val outstanding: Map<String, IntentKey> = emptyMap(),
    val attempts: Map<Operation, Attempt> = emptyMap(),
    val blocked: Map<String, String> = emptyMap(),
    val conflicts: Map<String, Int> = emptyMap(),
    val floors: Map<Pool, Wait> = emptyMap(),
    val configurationBlock: Wait? = null,
    val authBlock: String? = null,
    val stateReadOwed: Boolean = false,
    val unsubscribeProbeOwed: Boolean = false,
    val legacyCleanup: LegacyCleanup = LegacyCleanup(),
) {
    val retired get() = phase == Phase.REVOKED || phase == Phase.INVALIDATED
    val wiping get() = barrier != null && barrier.kind != Kind.LOGOUT
    val evidence get() = attempts.values.any { it.uncertain && it.operation != Operation.WIPE }
    val needsGuestUnsubscribeProbe get() = stateReadOwed && unsubscribeProbeOwed && phase == Phase.CONFIRMED &&
        session == null && snapshot?.linkState == "guest"

    fun valid(key: String): Boolean =
        v == 1 && environment.valid() && environment.key == key &&
            appliedRevision >= 0 && sessionFloor >= 0 && retirementEpoch >= 0 &&
            (phase != Phase.CONFIRMED || snapshot != null || barrier?.kind == Kind.RECOVERY) &&
            (snapshot == null || snapshot.deviceId == deviceId && snapshot.stateSeq > 0 &&
                snapshot.tokenVersion > 0 && snapshot.linkVersion >= 0) &&
            (observed == null || MobileValidation.token(observed.token)) &&
            (session == null || MobileValidation.userId(session.userId)) &&
            outstanding.size <= 8 && blocked.size <= 32 && conflicts.size <= 32 &&
            reenrollments.size <= 2 && attempts.size <= 6 && attempts.all { (op, attempt) ->
                attempt.operation == op && attempt.generation == generation &&
                    (attempt.body?.toByteArray()?.size ?: 0) <= 16 * 1024
            }

    /** The single generation boundary. Never carry a previous address or link across it. */
    fun replaceInstallation(id: String, nextGeneration: String, nextPhase: Phase) = MobileRecord(
        environment = environment, appliedRevision = appliedRevision, sessionFloor = sessionFloor,
        logoutResolvedRevision = logoutResolvedRevision, wipeResolvedRevision = wipeResolvedRevision,
        session = session, deviceId = id, generation = nextGeneration, phase = nextPhase,
        retirementEpoch = retirementEpoch, reenrollments = reenrollments, retiredHash = retiredHash,
        barrier = barrier, deletion = deletion, decommission = decommission, removing = removing,
        legacyCleanup = legacyCleanup, floors = floors, configurationBlock = configurationBlock,
    )

    override fun toString() = "MobileRecord($phase)"
}
