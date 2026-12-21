package com.hightouch.analytics.kotlin.push.internal.mobile.state

import com.hightouch.analytics.kotlin.push.HightouchPushDataDeletionStatus as Deletion
import com.hightouch.analytics.kotlin.push.HightouchPushJwtError
import com.hightouch.analytics.kotlin.push.HightouchPushLinkState as Link
import com.hightouch.analytics.kotlin.push.HightouchPushUnavailableReason as Reason
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileValidation

/** A getter never waits behind a journal write or a Keystore operation. */
internal class MobileState(
    val intent: MobileIntent,
    val record: MobileRecord,
    val durable: Boolean = true,
    private val incomingHash: String? = null,
) {
    val leaving = intent.decommission || record.decommission || record.removing
    val wipe = intent.wipeRevision > record.wipeResolvedRevision
    val logout = intent.logoutRevision > maxOf(record.logoutResolvedRevision, intent.wipeRevision)
    val session = if (leaving) null else intent.effectiveSession(record.sessionFloor)
    val linked = session != null && session.id == record.linkedSession &&
        record.snapshot?.linkState == "linked" && record.snapshot.linkRequestId != null

    val linkState: Link get() = when {
        leaving || wipe || record.wiping -> Link.Unavailable(Reason.DELETION_PENDING)
        logout -> Link.Unlinking
        record.phase != Phase.CONFIRMED -> Link.RegistrationRequired
        session == null -> Link.Guest
        linked -> Link.Linked(session.userId, record.snapshot?.linkVerified == true)
        else -> Link.Pending(session.userId, HightouchPushJwtError.values().firstOrNull {
            record.session?.id == session.id && it.code == record.authBlock
        })
    }

    val deletion: Deletion get() = when {
        wipe -> Deletion.Pending
        leaving -> Deletion.Unavailable(Reason.DELETION_PENDING)
        record.deletion == "confirmed" -> Deletion.Confirmed
        record.deletion == "no_server_record" -> Deletion.NoServerRecord
        record.deletion != null -> Deletion.Failed(record.deletion)
        else -> Deletion.NotRequested
    }

    val inboxFence: String? get() {
        val owner = session ?: return null
        val snapshot = record.snapshot ?: return null
        val ack = record.ack ?: return null
        if (!durable || !linked || logout || wipe || record.wiping || record.phase != Phase.CONFIRMED ||
            snapshot.providerStatus != "active" || snapshot.tokenVersion != ack.tokenVersion ||
            record.observed?.hash != ack.hash || incomingHash != null && incomingHash != ack.hash ||
            !MobileValidation.headerExact(owner.userId)
        ) return null
        return listOf(intent.environment.key, record.generation, owner.id, snapshot.linkRequestId,
            snapshot.tokenVersion, ack.hash).joinToString(":")
    }

    fun merge(): MobileRecord {
        val current = record.barrier
        val next = when {
            record.wiping -> current
            leaving -> Barrier(intent.revision, Kind.DECOMMISSION)
            wipe -> Barrier(intent.wipeRevision, Kind.HOST)
            logout -> current ?: Barrier(intent.logoutRevision, Kind.LOGOUT)
            else -> null
        }
        val changed = session?.id != record.session?.id
        return record.copy(
            appliedRevision = intent.revision,
            decommission = leaving,
            session = session,
            authBlock = if (changed) null else record.authBlock,
            barrier = next,
        )
    }

    override fun toString() = "MobileState(redacted)"
}
