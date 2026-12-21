package com.hightouch.analytics.kotlin.push.internal.mobile

import com.hightouch.analytics.kotlin.push.internal.mobile.state.DurableFiles
import com.hightouch.analytics.kotlin.push.internal.mobile.state.IntentStore
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Kind
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Migration
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MigrationSeed
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileIntent
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileRecord
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileRecordStore
import com.hightouch.analytics.kotlin.push.internal.mobile.state.ReadResult
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Session
import com.hightouch.analytics.kotlin.push.internal.mobile.state.SessionOrigin
import java.util.UUID

/** Captured lazily by the binding, without minting a legacy device ID. */
internal data class BootstrapEvidence(
    val legacyDeviceId: String?,
    val cachedToken: String?,
    val analyticsUser: String?,
    val appIdOriginal: String,
    val writeKey: String,
    val firstInstallEqualsLastUpdate: Boolean
) {
    override fun toString() = "BootstrapEvidence([redacted])"
}

internal sealed class EnvironmentResolution {
    object Legacy : EnvironmentResolution()
    class Unavailable(
        val futureVersion: Boolean = false,
        val invalidConfiguration: Boolean = false
    ) : EnvironmentResolution()

    /** No trusted endpoint. The engine must remove the alias too, with outcome state_unreadable. */
    class Unreadable(val key: String, val hostWipeRequested: Boolean) : EnvironmentResolution()

    class Ready(
        val intent: MobileIntent,
        val record: ReadResult<MobileRecord>,
        val durable: Boolean,
        val recovery: Boolean = false,
        val handoff: String? = null,
        val collectionOff: Boolean = intent.collectionOffRevision != 0L
    ) : EnvironmentResolution()
}

/**
 * Stage one. The binding checks platform gates and holds the process engine lock before entry.
 * No credential reads, Keystore work, record writes, or calls to the host inside a store lock.
 */
internal class EnvironmentResolver(private val files: DurableFiles) {
    private val index = MobileIndexStore(files)

    fun resolve(
        configured: MobileEnvironment?,
        collectionEnabled: Boolean,
        evidence: () -> BootstrapEvidence
    ): EnvironmentResolution {
        if (configured != null && !configured.valid()) {
            return EnvironmentResolution.Unavailable(invalidConfiguration = true)
        }
        val names = when (val listing = files.list("")) {
            ReadResult.Missing -> {
                if (configured == null) return EnvironmentResolution.Legacy
                emptyList()
            }
            is ReadResult.Ok -> listing.value
            else -> return unavailable(listing)
        }
        val stored = index.read()
        if (stored.blocked()) return unavailable(stored)
        val previous = (stored as? ReadResult.Ok)?.value
        val last = previous?.lastDecommission
        val handoff = last?.takeIf { it.hostWipeRequested }?.outcome

        // Inspect *all* directories before any repair, including obsolete stale names. A
        // downgrade must not even clean a shell if a later directory needs a newer SDK.
        val directories = mutableListOf<Directory>()
        for (key in names.filter(environmentKeyPattern::matches).sorted()) {
            val entries = when (val listing = files.list(key)) {
                ReadResult.Missing -> continue
                is ReadResult.Ok -> listing.value
                else -> return unavailable(listing)
            }
            val snapshot = IntentStore(files, key).inspect()
            if (snapshot.result.blocked()) return unavailable(snapshot.result)
            val record = MobileRecordStore(files, key).read()
            if (record.blocked()) return unavailable(record)
            directories += Directory(key, entries, snapshot, record)
        }

        val (shells, existing) = directories.partition { it.empty }
        val spent = stored == ReadResult.Corrupt || previous?.bootstrapped == true || existing.isNotEmpty()
        if (spent && previous?.bootstrapped != true && !index.markBootstrapped()) {
            return EnvironmentResolution.Unavailable()
        }
        for (shell in shells) {
            // Only remove known scratch files. Never recurse into an unrecognized path.
            if (shell.entries.any { it !in scratchFiles || !files.delete("${shell.key}/$it") } ||
                !files.delete(shell.key)
            ) return EnvironmentResolution.Unavailable()
        }

        val selected = existing.firstOrNull { it.recordValue?.removing == true }
            ?: existing.firstOrNull { it.leaving(configured) }
            ?: existing.firstOrNull()
        if (selected == null) {
            if (configured == null) return EnvironmentResolution.Legacy
            return create(configured, collectionEnabled, if (spent) null else evidence(), handoff)
        }
        val off = existing.any {
            it.snapshot.staleWipe || (it.intent?.collectionOffRevision ?: 0) != 0L
        }
        return resume(selected, configured, last, off)
    }

    private fun resume(
        directory: Directory,
        configured: MobileEnvironment?,
        last: LastDecommission?,
        collectionOff: Boolean
    ): EnvironmentResolution {
        val snapshot = directory.snapshot
        val record = directory.recordValue
        val saved = directory.intent
        if (saved == null && record == null) {
            return EnvironmentResolution.Unreadable(directory.key, snapshot.staleWipe)
        }
        val leaving = directory.leaving(configured)
        val store = IntentStore(files, directory.key)
        // A failed replace can leave the durable record ahead of the stale file. A
        // synthesized barrier must still be newer than every merged or resolved revision.
        val floor = record?.let {
            maxOf(it.appliedRevision, it.sessionFloor, it.logoutResolvedRevision, it.wipeResolvedRevision)
        } ?: 0L
        var intent = saved ?: MobileIntent(checkNotNull(record).environment, revision = maxOf(1, floor))
        if (snapshot.stale && (saved == null || intent.revision <= floor)) {
            val base = intent.copy(revision = maxOf(intent.revision, floor))
            intent = if (snapshot.staleWipe) base.wipe() else base.logout()
        }
        if (leaving && !intent.decommission) {
            intent = intent.copy(revision = maxOf(intent.revision, floor)).leaving()
        }
        if (!intent.valid(directory.key)) return EnvironmentResolution.Unavailable()
        val durable = when {
            snapshot.stale || intent != saved -> store.write(intent)
            else -> {
                if (snapshot.needsCleanup) store.clearMarkers()
                true
            }
        }
        // Removal deletes the record after the credential, before the intent. A crash
        // in that gap must resume local removal with the indexed outcome, not mint or
        // report a fresh success. Only the *stored* intent can establish that it left.
        val removing = saved?.decommission == true && directory.record == ReadResult.Missing &&
            "credential.bin" !in directory.entries && last?.environmentKey == directory.key
        val recordView = if (removing) {
            ReadResult.Ok(
                MobileRecord(
                    intent.environment, removing = true, decommission = true, deletion = last.outcome,
                    wipeResolvedRevision = if (last.hostWipeRequested) 0 else intent.wipeRevision,
                )
            )
        } else directory.record
        return EnvironmentResolution.Ready(
            intent, recordView, durable,
            recovery = saved == null && directory.key == configured?.key,
            handoff = last?.takeIf { !leaving && it.hostWipeRequested }?.outcome,
            collectionOff = collectionOff || intent.collectionOffRevision != 0L
        )
    }

    private fun create(
        environment: MobileEnvironment,
        collectionEnabled: Boolean,
        evidence: BootstrapEvidence?,
        handoff: String?
    ): EnvironmentResolution {
        val initial = MobileIntent(
            environment,
            collectionOffRevision = if (collectionEnabled && handoff == null) 0 else 1
        )
        val intent = if (evidence == null) initial else initial.seed(evidence)
        val key = environment.key
        if (!files.mkdir(key) || !IntentStore(files, key).write(intent) || !index.markBootstrapped()) {
            return EnvironmentResolution.Unavailable()
        }
        return EnvironmentResolution.Ready(intent, ReadResult.Missing, durable = true, handoff = handoff)
    }

    private fun MobileIntent.seed(evidence: BootstrapEvidence): MobileIntent {
        val legacyId = evidence.legacyDeviceId?.takeUnless { it.isBlank() }
        val token = evidence.cachedToken?.takeIf(MobileValidation::token)
        val user = evidence.analyticsUser?.takeIf(MobileValidation::userId)
        val seed = when {
            legacyId == null -> MigrationSeed.NO_EVIDENCE
            user == null -> MigrationSeed.NO_USER
            else -> MigrationSeed.SEEDED
        }
        val migration = Migration(
            legacyId, token, evidence.appIdOriginal, MobileHash.sha256(evidence.writeKey), seed,
            looksRestored = legacyId == null && token != null && evidence.firstInstallEqualsLastUpdate
        )
        val session = if (seed == MigrationSeed.SEEDED) {
            Session(UUID.randomUUID().toString(), checkNotNull(user), revision, SessionOrigin.MIGRATED_FROM_LEGACY)
        } else null
        return copy(migration = migration, session = session)
    }

    private class Directory(
        val key: String,
        val entries: List<String>,
        val snapshot: IntentStore.Snapshot,
        val record: ReadResult<MobileRecord>
    ) {
        val intent = (snapshot.result as? ReadResult.Ok)?.value
        val recordValue = (record as? ReadResult.Ok)?.value
        val empty = snapshot.result == ReadResult.Missing && record == ReadResult.Missing &&
            "credential.bin" !in entries

        fun leaving(configured: MobileEnvironment?) = key != configured?.key || intent == null ||
            intent.decommission || recordValue?.removing == true || recordValue?.decommission == true ||
            recordValue?.barrier?.kind == Kind.DECOMMISSION
    }

    private fun ReadResult<*>.blocked() = this == ReadResult.Inaccessible || this == ReadResult.FutureVersion

    private fun unavailable(result: ReadResult<*>) =
        EnvironmentResolution.Unavailable(futureVersion = result == ReadResult.FutureVersion)

    private companion object {
        val scratchFiles = setOf(
            "intent.json.tmp", "record.json.tmp", "credential.bin.tmp", "record.corrupt", "record.corrupt.tmp"
        )
    }
}
