package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.internal.mobile.MobileHash
import com.hightouch.analytics.kotlin.push.internal.mobile.Stamp
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileBodies
import com.hightouch.analytics.kotlin.push.internal.mobile.api.MobileRequest
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation
import com.hightouch.analytics.kotlin.push.internal.mobile.api.flag
import com.hightouch.analytics.kotlin.push.internal.mobile.api.jsonObjectOrNull
import com.hightouch.analytics.kotlin.push.internal.mobile.api.text
import com.hightouch.analytics.kotlin.push.internal.mobile.api.version
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationCredential
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Ack
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Attempt
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileRecord
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Phase
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Snapshot
import java.util.UUID
import kotlinx.serialization.json.JsonObject

/** The engine journals the returned attempt (and any outstanding intent key) before sending. */
internal object AttemptResolver {
    private const val DAY = 86_400_000L
    private val Operation.delete get() = this == Operation.UNLINK || this == Operation.WIPE
    private val Operation.tokenWrite get() = this == Operation.REGISTER || this == Operation.TOKEN

    private fun Attempt.live(now: Stamp): Boolean {
        val lifetime = if (operation == Operation.WIPE) 30 * DAY else DAY
        return (created.age(now) ?: lifetime) < lifetime
    }

    private fun MobileRecord.cancelKey(): String? = when (snapshot?.linkState) {
        "guest" -> outstanding.entries.firstOrNull { it.value.expected >= snapshot.linkVersion }?.key
        "linked", "link_pending" -> snapshot.intentRequestId
        else -> null
    }

    private fun metadataHash(metadata: JsonObject) = MobileHash.sha256(JsonObject(metadata.toSortedMap()).toString())

    fun fingerprint(r: MobileRecord, op: Operation, metadata: JsonObject): String =
        fingerprint(r, op, if (op.tokenWrite) metadataHash(metadata) else null)

    // A new precondition or the single metadata-free retry must not reset the conflict budget.
    private fun fingerprint(r: MobileRecord, op: Operation, metadataHash: String?): String {
        val input = when (op) {
            Operation.REGISTER, Operation.TOKEN -> "${r.observed?.hash}:$metadataHash"
            Operation.LINK_INTENT -> ""
            Operation.LINK -> "${r.snapshot?.intentRequestId}:${r.session?.userId}"
            Operation.UNLINK -> r.cancelKey()
            Operation.WIPE -> ""
            else -> error("Not a lifecycle write")
        }
        val session = if (op.delete) null else r.session?.id
        return MobileHash.sha256("$op:${r.deviceId}:$session:$input")
    }

    fun build(
        r: MobileRecord,
        op: Operation,
        metadata: JsonObject,
        now: Stamp,
        omitMetadata: Boolean = false,
    ): Attempt {
        val expected = when (op) {
            Operation.REGISTER -> 0L
            Operation.TOKEN -> requireNotNull(r.snapshot).tokenVersion
            Operation.WIPE -> r.snapshot?.linkVersion ?: 0L
            else -> requireNotNull(r.snapshot).linkVersion
        }
        val cancel = if (op == Operation.UNLINK) r.cancelKey() else null
        val sessionId = if (op.delete) null else r.session?.id
        if (op == Operation.LINK_INTENT || op == Operation.LINK) requireNotNull(sessionId)
        if (op == Operation.LINK) require(r.pendingSession == sessionId && r.snapshot?.linkState == "link_pending")

        val observation = if (op.tokenWrite) requireNotNull(r.observed) else null
        val tokenHash = observation?.hash
        val knownToken = r.ack?.takeIf { it.tokenVersion == expected }?.hash
        if (observation != null) {
            require(observation.retirementEpoch == r.retirementEpoch)
            require(observation.provider || (op == Operation.TOKEN && knownToken == tokenHash))
        }
        val metadataHash = if (op.tokenWrite) metadataHash(metadata) else null
        val fingerprint = fingerprint(r, op, metadataHash)
        val previous = r.attempts[op]?.takeIf {
            it.generation == r.generation && it.fingerprint == fingerprint && it.expected == expected &&
                it.cancel == cancel && (op.delete || it.sessionId == sessionId)
        }
        // A metadata-free attempt can itself time out, before suppression was acknowledged.
        val omit = metadataHash != null &&
            (omitMetadata || r.suppressedMetadataHash == metadataHash || previous?.omittedMetadata == true)
        if (previous != null && previous.live(now) && previous.omittedMetadata == omit) {
            return previous.copy(sent = now, uncertain = true, replay = true, conflict = null, rejected = null)
        }

        val optional = metadata.takeUnless { omit }
        val body = when (op) {
            Operation.REGISTER -> MobileBodies.register(
                r.deviceId, requireNotNull(observation).token, optional, startLinkIntent = sessionId != null,
            )
            Operation.TOKEN -> MobileBodies.token(r.deviceId, requireNotNull(observation).token, expected, optional)
            Operation.LINK_INTENT -> MobileBodies.linkIntent(r.deviceId, expected)
            Operation.LINK -> MobileBodies.link(
                r.deviceId, expected, requireNotNull(r.snapshot?.intentRequestId), requireNotNull(r.session).userId,
            )
            Operation.UNLINK, Operation.WIPE -> null
            else -> error("Not a lifecycle write")
        }
        val resulting = when (op) {
            // With no prior proof, first prove a heartbeat. If this actually rotates the token,
            // the higher version needs a fresh PUT there, just like any superseding write.
            Operation.TOKEN -> if (knownToken != null && knownToken != tokenHash) expected + 1 else expected
            Operation.UNLINK -> if (r.snapshot?.linkState == "guest") expected else expected + 1
            Operation.WIPE -> expected
            else -> expected + 1
        }
        return Attempt(
            operation = op, key = UUID.randomUUID().toString(), body = body,
            expected = expected, resulting = resulting, cancel = cancel, sessionId = sessionId,
            generation = r.generation, fingerprint = fingerprint, created = now,
            metadataHash = metadataHash, tokenHash = tokenHash, omittedMetadata = omit,
        )
    }

    fun request(r: MobileRecord, attempt: Attempt, credential: InstallationCredential, jwt: String?): MobileRequest {
        require(credential.generation == r.generation && credential.deviceId == r.deviceId)
        require(attempt.generation == r.generation && attempt.operation.requiresKey)
        return MobileRequest(
            r.environment, attempt.operation, credential, attempt.body,
            jwt = jwt.takeIf { attempt.operation == Operation.LINK },
            cancelIntent = attempt.cancel, idempotencyKey = attempt.key,
            linkVersion = attempt.expected.takeIf { attempt.operation.delete },
        )
    }

    fun probe(r: MobileRecord, credential: InstallationCredential, key: String?): MobileRequest {
        require(credential.generation == r.generation && credential.deviceId == r.deviceId)
        return MobileRequest(r.environment, Operation.STATE, credential, MobileBodies.state(r.deviceId, key))
    }

    /** Accept only forward progress. A receipt is processed separately, even at the same sequence. */
    fun applySnapshot(r: MobileRecord, data: JsonObject): MobileRecord {
        if (r.retired || data.text("deviceId") != r.deviceId) return r
        val old = r.snapshot
        val seq = data.version("stateSeq", 1) ?: return r
        if (old != null && seq <= old.stateSeq) return r
        val next = Snapshot(
            deviceId = r.deviceId,
            linkState = data.text("linkState") ?: return r,
            linkVersion = data.version("linkVersion") ?: return r,
            tokenVersion = data.version("tokenVersion", 1) ?: return r,
            stateSeq = seq,
            providerStatus = data.text("providerStatus") ?: return r,
            guestPaused = data.flag("guestPaused"),
            linkVerified = data.flag("linkVerified") ?: return r,
            intentRequestId = data.text("intentRequestId"),
            linkRequestId = data.text("linkRequestId"),
        )
        return r.copy(
            phase = Phase.CONFIRMED,
            snapshot = next,
            ack = r.ack?.takeIf { it.tokenVersion == next.tokenVersion },
            linkedSession = r.linkedSession?.takeIf {
                next.linkState == "linked" && next.linkRequestId != null && next.linkRequestId == old?.linkRequestId
            },
            pendingSession = r.pendingSession?.takeIf {
                next.linkState == "link_pending" && next.intentRequestId != null &&
                    next.intentRequestId == old?.intentRequestId
            },
            outstanding = r.outstanding.filterValues { it.expected >= next.linkVersion },
        )
    }

    /** [r] already includes the newest snapshot. [data] is the validated success's nested data. */
    fun completeAttempt(r: MobileRecord, attempt: Attempt, data: JsonObject, now: Stamp): MobileRecord {
        val op = attempt.operation
        if (r.retired || r.generation != attempt.generation || r.attempts[op]?.key != attempt.key) return r
        val done = r.copy(attempts = r.attempts - op)
        if (op == Operation.WIPE) return if (data.flag("revoked") == true) done else r
        val snapshot = r.snapshot ?: return r
        if (data.text("deviceId") != r.deviceId) return r
        val receipt = data.text("requestId") == attempt.key && data.text("outcome") in setOf("applied", "noop")
        val current = !r.wiping && r.session?.id == attempt.sessionId
        fun replay(): MobileRecord {
            if (!attempt.live(now)) return done
            val retry = attempt.copy(uncertain = false, replay = true)
            return r.copy(attempts = r.attempts + (op to retry))
        }

        return when (op) {
            Operation.REGISTER, Operation.TOKEN -> when {
                // The receipt proves an installation address, independent of the current user.
                r.wiping -> done
                receipt && snapshot.tokenVersion == attempt.resulting -> {
                    val body = attempt.body?.jsonObjectOrNull() ?: return done
                    val token = body.text("token") ?: return done
                    val metadataHash = attempt.metadataHash ?: return done
                    // The receipt can arrive with a newer snapshot or after a user switch.
                    val ownsIntent = current && op == Operation.REGISTER && body.flag("startLinkIntent") == true &&
                        snapshot.linkState == "link_pending" && snapshot.intentRequestId == attempt.key
                    done.copy(
                        pendingSession = if (ownsIntent) attempt.sessionId else done.pendingSession,
                        ack = Ack(MobileHash.sha256(token), token.takeLast(4), metadataHash, snapshot.tokenVersion, now),
                        suppressedMetadataHash = metadataHash.takeIf { attempt.omittedMetadata },
                    )
                }
                current && op == Operation.TOKEN && !receipt && snapshot.tokenVersion == attempt.expected &&
                    r.observed?.hash == attempt.tokenHash -> replay()
                else -> done
            }
            Operation.LINK_INTENT -> when {
                !current -> done
                snapshot.linkState == "link_pending" && snapshot.intentRequestId == attempt.key ->
                    done.copy(pendingSession = attempt.sessionId)
                !receipt && snapshot.linkVersion == attempt.expected -> replay()
                else -> done
            }
            Operation.LINK -> when {
                !current -> done
                snapshot.linkState == "linked" && snapshot.linkRequestId == attempt.key ->
                    done.copy(linkedSession = attempt.sessionId)
                !receipt && snapshot.linkState == "link_pending" && snapshot.linkVersion == attempt.expected &&
                    snapshot.intentRequestId == attempt.body?.jsonObjectOrNull()?.text("intentRequestId") -> replay()
                else -> done
            }
            Operation.UNLINK -> {
                if (!receipt && snapshot.linkVersion == attempt.expected && r.cancelKey() == attempt.cancel) {
                    return replay()
                }
                // A fast-path DELETE can finish while the older identity write is still uncertain.
                // Its dead precondition (or explicit cancellation) no longer needs a state probe.
                val cancelled = attempt.cancel.takeIf { receipt }
                done.copy(
                    outstanding = if (cancelled == null) done.outstanding else done.outstanding - cancelled,
                    attempts = done.attempts.filterValues {
                        when (it.operation) {
                            Operation.LINK_INTENT -> it.key != cancelled && it.expected >= snapshot.linkVersion
                            Operation.LINK -> it.expected >= snapshot.linkVersion
                            else -> true
                        }
                    },
                )
            }
            else -> error("Not a lifecycle write")
        }
    }
}
