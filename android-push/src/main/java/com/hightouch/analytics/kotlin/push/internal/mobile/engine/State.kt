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

@Serializable
internal data class Snapshot(
    val linkState: String, val linkVersion: Long, val tokenVersion: Long, val stateSeq: Long,
    val providerStatus: String, val linkVerified: Boolean,
    val intentRequestId: String? = null, val linkRequestId: String? = null,
)

/** Only hashes cross the persistence boundary. Never save a request, FCM token, secret or JWT. */
@Serializable
internal data class Address(val token: String, val metadata: String) {
    constructor(token: String, metadata: JsonObject?) : this(MobileHash.sha256(token), MobileHash.sha256(metadata.toString()))
    override fun toString() = "Address"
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
) {
    val linked get() = user != null && mine != null && server?.linkState == "linked" && server.linkRequestId == mine
    val ownsIntent get() = user != null && mine != null && server?.linkState == "link_pending" && server.intentRequestId == mine
    val unknownInstallation get() = server == null && (probe || conflict)
    val unlinking get() = user == null && deviceId != null &&
        (server != null && server.linkState != "guest" || inFlight?.op == LINK_INTENT ||
            inFlight?.op == REGISTER && inFlight.userSeq != null || unknownInstallation)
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
        copy(user = id, userSeq = userSeq + 1, mine = null, authBlock = null)

    /** A receipt belongs to a past write, but its accompanying snapshot is current. Never
     * assign ownership from the receipt alone, even when the user signed back in as A. */
    fun accept(data: JsonObject, now: Long): State {
        require(data.text("deviceId") == deviceId)
        val snapshot = json.decodeFromJsonElement(Snapshot.serializer(), data)
        if (server != null && snapshot.stateSeq < server.stateSeq) return copy(probe = true)
        val write = inFlight
        val receipt = write != null && data.text("requestId") == write.key && data.text("outcome") == "applied"
        val key = write?.key?.takeIf {
            user != null && write.userSeq == userSeq && when (write.op) {
                REGISTER -> receipt && snapshot.linkVersion == 0L && snapshot.linkState == "link_pending"
                LINK_INTENT -> snapshot.linkState == "link_pending"
                LINK -> snapshot.linkState == "linked"
                else -> false
            }
        }
        val owner = when (snapshot.linkState) {
            "linked" -> snapshot.linkRequestId
            "link_pending" -> snapshot.intentRequestId
            else -> null
        }
        val expected = when {
            write?.op == REGISTER -> 1L
            write?.op != TOKEN || server == null -> null
            ack == null || ack.token == write.address?.token -> server.tokenVersion
            else -> server.tokenVersion + 1
        }
        val proven = write?.address?.takeIf { receipt && snapshot.tokenVersion == expected }
        return copy(
            server = snapshot, inFlight = null, probe = false, conflict = false,
            mine = owner?.takeIf { it == mine || it == key },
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
    val op = when {
        wipe && deviceId == null -> null
        inFlight?.op == WIPE -> WIPE // only an exact replay can recover a revocation receipt
        // Resolve uncertainty or a known stale version first. A routine refresh can wait.
        inFlight != null || conflict || unknownInstallation -> STATE
        wipe -> WIPE
        user == null && server != null && server.linkState != "guest" -> UNLINK
        probe -> STATE
        server == null -> if (address != null && collect) REGISTER else null
        !collect -> null
        user != null && !linked && !ownsIntent -> LINK_INTENT
        address != null && (address.token != ack?.token || server.providerStatus == "active" &&
            (address != ack || now < ackAt || now - ackAt >= interval)) -> TOKEN
        ownsIntent && authBlock == null && wait(Pool.VERIFICATION, now) == 0L -> LINK
        else -> null
    }
    return op?.takeIf { wait(it.pool, now) == 0L }
}
