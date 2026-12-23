package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.HightouchPushDataDeletionStatus as Deletion
import com.hightouch.analytics.kotlin.push.HightouchPushJwtError
import com.hightouch.analytics.kotlin.push.HightouchPushLinkState as Link
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileHash
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation
import com.hightouch.analytics.kotlin.push.internal.mobile.api.*
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation.*
import com.hightouch.analytics.kotlin.push.internal.mobile.state.*
import java.io.IOException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

internal enum class Pool { REGISTRATION, HOLD, STANDARD, SAFETY, VERIFICATION }

internal val Operation.pool get() = when (this) {
    REGISTER -> Pool.REGISTRATION
    LINK_INTENT -> Pool.HOLD
    UNLINK, WIPE -> Pool.SAFETY
    else -> Pool.STANDARD
}

/** Only hashes cross the persistence boundary. Keep the original state file keys. */
@Serializable
internal class Address private constructor(
    @SerialName("token") val tokenHash: String,
    @SerialName("metadata") val metadataHash: String,
) {
    override fun equals(other: Any?) =
        other is Address && tokenHash == other.tokenHash && metadataHash == other.metadataHash

    override fun hashCode() = 31 * tokenHash.hashCode() + metadataHash.hashCode()
    override fun toString() = "Address"

    companion object {
        fun fromProvider(token: String, metadata: JsonObject?) =
            Address(MobileHash.sha256(token), MobileHash.sha256(metadata.toString()))
    }
}

@Serializable
internal data class InFlight(
    val op: Operation, val key: String, val at: Long,
    val userSeq: Long? = null, val address: Address? = null,
) {
    override fun toString() = "InFlight($op)"
}

private val json = Json { ignoreUnknownKeys = true }

/** One atomic value per environment. Only the host changes the desired identity; the server
 * never tells us a user ID. An ID matching our current session's write is proof of ownership. */
@Serializable
internal data class State(
    val env: MobileEnvironment,
    val user: String? = null,
    val userSeq: Long = 0,
    val wipe: Boolean = false,
    val collectionOff: Boolean = false,
    val deviceId: String? = null,
    val deletion: String? = null,
    val server: Snapshot? = null,
    val mine: String? = null,
    val ack: Address? = null,
    val ackAt: Long = 0,
    val inFlight: InFlight? = null,
    val probe: Boolean = false,
    val conflict: Boolean = false,
    val rejectedMetadata: String? = null,
    val authBlock: HightouchPushJwtError? = null,
    val retryAt: Map<Pool, Long> = emptyMap(),
    // Only a change of session can leave a previous association. A JWT upgrade also clears mine.
    val previousAssociation: Boolean = false,
    val unlinkRejected: Boolean = false,
) {
    val linked get() = user != null && mine != null && server?.linkState == LinkStatus.LINKED && server.linkRequestId == mine
    val ownsIntent get() = user != null && mine != null && server?.linkState == LinkStatus.LINK_PENDING && server.intentRequestId == mine
    val unknownInstallation get() = server == null && (probe || conflict)
    private val mayHaveAssociation get() = deviceId != null &&
        (server != null && server.linkState != LinkStatus.GUEST || inFlight?.op == LINK_INTENT ||
            inFlight?.op == REGISTER && inFlight.userSeq != null || unknownInstallation)
    val unlinking get() = inFlight?.op == UNLINK || (user == null && mayHaveAssociation)

    // With collection on, the next user's link intent detaches the old user.
    fun requiresLogout(collection: Boolean) = !wipe &&
        (unlinking || ((!collection || collectionOff) && previousAssociation && mayHaveAssociation))

    val linkState: Link get() = when {
        wipe -> Link.Unavailable(HightouchPushUnavailableReason.DELETION_PENDING)
        unlinking -> Link.Unlinking
        server == null -> Link.RegistrationRequired
        user == null -> Link.Guest
        linked -> Link.Linked(user, server.linkVerified)
        else -> Link.Pending(user, authBlock)
    }
    val deletionStatus: Deletion get() = when {
        wipe -> Deletion.Pending
        deletion == null -> Deletion.NotRequested
        deletion == "confirmed" -> Deletion.Confirmed
        deletion == "no_server_record" -> Deletion.NoServerRecord
        else -> Deletion.Failed(deletion)
    }

    fun want(id: String?) = if (id == user) this else
        copy(user = id, userSeq = userSeq + 1, mine = null, authBlock = null,
            previousAssociation = id != null && mayHaveAssociation)

    /** A receipt belongs to a past write, but its accompanying snapshot is current. Never
     * assign ownership from the receipt alone, even when the user signed back in as A. */
    fun accept(data: MobileSuccess.Device, now: Long): State {
        require(data.deviceId == deviceId)
        val snapshot = data.snapshot
        if (server != null && snapshot.stateSeq < server.stateSeq) return copy(probe = true)
        val write = inFlight
        val receipt = write != null && data.receipt?.requestId == write.key && data.receipt.applied
        val key = write?.key?.takeIf {
            user != null && write.userSeq == userSeq && when (write.op) {
                REGISTER -> receipt && snapshot.linkVersion == 0L && snapshot.linkState == LinkStatus.LINK_PENDING
                LINK_INTENT -> snapshot.linkState == LinkStatus.LINK_PENDING
                LINK -> snapshot.linkState == LinkStatus.LINKED
                else -> false
            }
        }
        val owner = when (snapshot.linkState) {
            LinkStatus.LINKED -> snapshot.linkRequestId
            LinkStatus.LINK_PENDING -> snapshot.intentRequestId
            LinkStatus.GUEST -> null
        }
        val expected = when {
            write?.op == REGISTER -> 1L
            write?.op != TOKEN || server == null -> null
            ack == null || ack.tokenHash == write.address?.tokenHash -> server.tokenVersion
            else -> server.tokenVersion + 1
        }
        val proven = write?.address?.takeIf { receipt && snapshot.tokenVersion == expected }
        val owned = owner?.takeIf { it == mine || it == key }
        // A local rejection applies only to that link version. Keep server rate limits intact.
        val clearRejection = unlinkRejected && server?.linkVersion != snapshot.linkVersion
        return copy(
            server = snapshot, inFlight = null, probe = false, conflict = false,
            mine = owned,
            previousAssociation = previousAssociation && snapshot.linkState != LinkStatus.GUEST && owned == null,
            retryAt = if (clearRejection) retryAt - Pool.SAFETY else retryAt,
            unlinkRejected = unlinkRejected && !clearRejection,
            ack = proven ?: ack?.takeIf { server?.tokenVersion == snapshot.tokenVersion },
            ackAt = if (proven != null) now else ackAt,
        )
    }

    fun write(files: DurableFiles) =
        files.replace("${env.key}/state.json", json.encodeToString(this).encodeToByteArray()) == WriteResult.Written

    override fun toString() = "State(${server?.linkState}, ${inFlight?.op})"

    companion object {
        fun read(files: DurableFiles, env: MobileEnvironment): State = when (val result = load(files, env.key)) {
            is ReadResult.Ok -> result.value.also { require(it.env == env) }
            ReadResult.Inaccessible -> throw IOException()
            else -> State(env) // If a credential survived, the engine probes it as a guest.
        }

        fun load(files: DurableFiles, key: String): ReadResult<State> {
            val raw = files.read("$key/state.json")
            if (raw !is ReadResult.Ok) {
                return if (raw == ReadResult.Inaccessible) ReadResult.Inaccessible else ReadResult.Missing
            }
            return try {
                val value = json.decodeFromString(serializer(), raw.value.decodeToString(throwOnInvalidSequence = true))
                require(value.env.valid() && value.env.key == key)
                require(value.user == null || MobileValidation.userId(value.user))
                require(value.deviceId == null || MobileValidation.lowercaseUuid(value.deviceId))
                ReadResult.Ok(value)
            } catch (_: Exception) {
                ReadResult.Corrupt
            }
        }
    }
}

internal const val DAY = 86_400_000L
internal fun State.wait(pool: Pool, now: Long): Long =
    retryAt[pool]?.minus(now)?.takeIf { it in 1..DAY } ?: 0L

/** One decision per pass. Safety work precedes collection gates; a disabled SDK sends nothing.
 * Never rotate onto someone else's link while a switch is waiting for its hold budget. */
internal fun State.next(address: Address?, now: Long, interval: Long, collection: Boolean = true): Operation? {
    val collect = collection && !collectionOff
    val logout = requiresLogout(collection)
    val op = when {
        wipe && deviceId == null -> null
        inFlight?.op == WIPE -> WIPE // only an exact replay can recover a revocation receipt
        // A token update cannot change the link version. Its lost reply need not delay logout.
        logout && inFlight?.op == TOKEN && !conflict && server?.linkState == LinkStatus.LINKED -> UNLINK
        // Resolve uncertainty or a known stale version first. A routine refresh can wait.
        inFlight != null || conflict || unknownInstallation -> STATE
        wipe -> WIPE
        logout -> UNLINK
        probe -> STATE
        server == null -> if (address != null && collect) REGISTER else null
        !collect -> null
        user != null && !linked && !ownsIntent -> LINK_INTENT
        address != null && (address.tokenHash != ack?.tokenHash || server.providerStatus == ProviderStatus.ACTIVE &&
            (address != ack || now < ackAt || now - ackAt >= interval)) -> TOKEN
        ownsIntent && authBlock == null && wait(Pool.VERIFICATION, now) == 0L -> LINK
        else -> null
    }
    return op?.takeIf { wait(it.pool, now) == 0L }
}
