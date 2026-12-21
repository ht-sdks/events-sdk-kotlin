package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.internal.mobile.MobileHash
import com.hightouch.analytics.kotlin.push.internal.mobile.Stamp
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Attempt
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Barrier
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Kind
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileRecord
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Phase
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Snapshot
import kotlinx.serialization.json.JsonObject

internal sealed class Action {
    object Idle : Action()
    object FinishLogout : Action()
    object FinishWipe : Action()
    object Reenroll : Action()
    data class Sleep(val millis: Long) : Action()
    data class Send(val operation: Operation, val fastPath: Boolean = false) : Action()
    data class Probe(val attempt: Attempt?) : Action()
}

/** Select one action from the durable, merged state. The engine rechecks it before hand-off. */
internal object MobileScheduler {
    fun next(
        r: MobileRecord,
        now: Stamp,
        enabled: Boolean,
        collection: Boolean,
        launchId: String,
        metadata: JsonObject,
        heartbeatMillis: Long,
        safetyOnly: Boolean = false,
        ordinaryParked: Boolean = false,
    ): Action {
        if (!enabled) return Action.Idle
        val barrier = r.barrier
        if (barrier != null && (r.wiping || !barrier.parked)) return safety(r, barrier, now)
        if (safetyOnly || r.credentialHealth != null) return Action.Idle

        val observed = r.observed?.takeIf { it.retirementEpoch == r.retirementEpoch }
        val provider = observed != null && observed.provider && observed.launchId == launchId
        if (r.retired) {
            if (!collection || !provider) return Action.Idle
            val allowed = RetryPolicy.reenrollmentsAfter(
                r.reenrollments, now, r.phase == Phase.INVALIDATED,
                tokenChanged = r.retiredHash != null && observed.hash != r.retiredHash,
                explicit = observed.explicit,
            )
            return if (allowed != null) Action.Reenroll else Action.Idle
        }

        // Guest consent can owe a stale_link read even with collection off. Launch recovery
        // for a pending link must not use this exception to the ordinary gate.
        val standard = r.waitFor(Pool.STANDARD, now)
        if (r.stateReadOwed && r.phase == Phase.CONFIRMED && r.session == null && r.snapshot?.linkState == "guest") {
            return if (standard > 0L) Action.Sleep(standard) else Action.Probe(null)
        }
        if (!collection || ordinaryParked) return Action.Idle
        r.configurationBlock?.remaining(now)?.takeIf { it > 0 }?.let { return Action.Sleep(it) }

        // A floor postpones only the candidate that uses it. Keep looking for independent work.
        var wake: Action.Sleep? = null
        fun ready(wait: Long): Boolean {
            if (wait == 0L) return true
            wake = Action.Sleep(minOf(wait, wake?.millis ?: wait))
            return false
        }
        fun runnable(op: Operation, pool: Pool): Boolean =
            AttemptResolver.fingerprint(r, op, metadata) !in r.blocked && ready(r.waitFor(pool, now))

        val registration = r.uncertain(Operation.REGISTER)
        val identity = r.uncertain(Operation.LINK_INTENT) ?: r.uncertain(Operation.LINK)
        val token = r.uncertain(Operation.TOKEN)
        val evidence = registration ?: identity ?: token
        if ((evidence != null || (r.stateReadOwed && r.phase == Phase.CONFIRMED)) && ready(standard)) {
            return Action.Probe(evidence)
        }
        if (registration != null) return wake ?: Action.Idle

        if (r.phase == Phase.UNCONFIRMED) {
            if (provider && runnable(Operation.REGISTER, Pool.REGISTRATION)) return Action.Send(Operation.REGISTER)
            return wake ?: Action.Idle
        }
        val snapshot = r.snapshot ?: return wake ?: Action.Idle
        val session = r.session?.id
        val linked = session != null && snapshot.linkState == "linked" && r.linkedSession == session
        val pending = session != null && snapshot.linkState == "link_pending" &&
            snapshot.intentRequestId != null && r.pendingSession == session
        if (session != null && !linked && !pending && identity == null &&
            runnable(Operation.LINK_INTENT, Pool.SAFETY)
        ) return Action.Send(Operation.LINK_INTENT)

        if (token == null && observed != null &&
            tokenDue(r, snapshot, observed.hash, provider, linked || pending, metadata, now, heartbeatMillis) &&
            runnable(Operation.TOKEN, Pool.STANDARD)
        ) return Action.Send(Operation.TOKEN)

        if (pending && identity == null && r.authBlock == null && runnable(Operation.LINK, Pool.STANDARD)) {
            return Action.Send(Operation.LINK)
        }
        return wake ?: Action.Idle
    }

    private fun safety(r: MobileRecord, barrier: Barrier, now: Stamp): Action {
        val snapshot = r.snapshot
        if (r.wiping) {
            if (r.retired || r.phase == Phase.MINTING ||
                (r.phase == Phase.UNCONFIRMED && Operation.REGISTER !in r.attempts)
            ) return Action.FinishWipe
        } else if (r.retired || snapshot == null) return Action.FinishLogout
        if (r.credentialHealth != null) return Action.Idle
        val safety = r.waitFor(Pool.SAFETY, now)
        if (safety > 0) return Action.Sleep(safety)

        // Only a replay can recover a lost wipe receipt. A logout needs identity evidence only.
        val delete = if (r.wiping) Operation.WIPE else Operation.UNLINK
        val evidence = if (r.wiping) null else r.uncertain(Operation.UNLINK)
            ?: r.uncertain(Operation.LINK_INTENT) ?: r.uncertain(Operation.LINK)
        if (barrier.mustProbe || evidence != null) {
            val standard = r.waitFor(Pool.STANDARD, now)
            if (standard == 0L) return Action.Probe(evidence)
            if (!barrier.fastPathUsed && barrier.refusedSeq == null && !barrier.cancelOverflow &&
                snapshot != null && barrier.kind != Kind.RECOVERY
            ) return Action.Send(delete, fastPath = true)
            return Action.Sleep(standard)
        }
        if (!r.wiping && snapshot?.linkState == "guest" &&
            r.outstanding.values.none { it.expected >= snapshot.linkVersion }
        ) return Action.FinishLogout
        return Action.Send(delete)
    }

    private fun tokenDue(
        r: MobileRecord,
        snapshot: Snapshot,
        hash: String,
        provider: Boolean,
        currentSession: Boolean,
        metadata: JsonObject,
        now: Stamp,
        heartbeatMillis: Long,
    ): Boolean {
        val ack = r.ack
        if (ack == null || ack.hash != hash || ack.tokenVersion != snapshot.tokenVersion) {
            // Never rotate an address onto a profile the host left, even with a parked logout.
            return provider && (snapshot.linkState == "guest" || currentSession)
        }
        if (snapshot.providerStatus != "active") return false
        if ((ack.at.age(now) ?: Long.MAX_VALUE) >= heartbeatMillis) return true
        val metadataHash = MobileHash.sha256(JsonObject(metadata.toSortedMap()).toString())
        return metadataHash != ack.metadataHash && metadataHash != r.suppressedMetadataHash
    }

    private fun MobileRecord.uncertain(operation: Operation) = attempts[operation]?.takeIf { it.uncertain }
    private fun MobileRecord.waitFor(pool: Pool, now: Stamp) = floors[pool]?.remaining(now) ?: 0L
}
