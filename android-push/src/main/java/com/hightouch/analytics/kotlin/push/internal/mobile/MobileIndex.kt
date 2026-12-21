package com.hightouch.analytics.kotlin.push.internal.mobile

import com.hightouch.analytics.kotlin.push.internal.mobile.state.DurableFiles
import com.hightouch.analytics.kotlin.push.internal.mobile.state.IntentStore
import com.hightouch.analytics.kotlin.push.internal.mobile.state.ReadResult
import com.hightouch.analytics.kotlin.push.internal.mobile.state.WriteResult
import com.hightouch.analytics.kotlin.push.internal.mobile.state.decodeJournal
import com.hightouch.analytics.kotlin.push.internal.mobile.state.journalJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

internal val environmentKeyPattern = Regex("[0-9a-f]{32}")

@Serializable
internal data class LastDecommission(
    val environmentKey: String,
    val outcome: String,
    val at: Stamp,
    val hostWipeRequested: Boolean
) {
    override fun toString() = "LastDecommission([redacted])"
}

/** No active key: the directory listing, not this file, decides which engine may run. */
@Serializable
internal data class MobileIndex(
    val bootstrapped: Boolean,
    val lastDecommission: LastDecommission? = null,
    val v: Int = 1
) {
    fun valid(): Boolean {
        if (v != 1) return false
        val last = lastDecommission ?: return true
        return bootstrapped && environmentKeyPattern.matches(last.environmentKey) &&
            last.outcome.matches(Regex("[a-z0-9_]{1,128}"))
    }
}

internal class MobileIndexStore(private val files: DurableFiles) {
    fun read(): ReadResult<MobileIndex> = synchronized(IntentStore.lock) {
        files.read("index.json").decodeJournal(4096, MobileIndex::valid)
    }

    /** Must succeed before deleting even the first file of a leaving installation. */
    fun recordDecommission(
        key: String,
        outcome: String,
        at: Stamp,
        hostWipeRequested: Boolean
    ): Boolean = synchronized(IntentStore.lock) {
        val old = read()
        if (old == ReadResult.Inaccessible || old == ReadResult.FutureVersion) return false
        val pending = (old as? ReadResult.Ok)?.value?.lastDecommission?.hostWipeRequested == true
        val last = LastDecommission(key, outcome, at, pending || hostWipeRequested)
        replace(MobileIndex(bootstrapped = true, lastDecommission = last))
    }

    /** Resume at any step. The index must outlive both the record and the last intent. */
    fun removeEnvironment(
        key: String,
        outcome: String,
        at: Stamp,
        hostWipeRequested: Boolean,
        active: () -> Boolean,
        clearMessages: () -> Boolean,
        deleteCredential: () -> Boolean,
        pendingWipe: () -> Boolean,
        finishRemoval: (() -> Boolean) -> Boolean = { it() },
    ): Boolean {
        if (!active() || !recordDecommission(key, outcome, at, hostWipeRequested)) return false
        if (!clearMessages() || !active() || !deleteCredential()) return false
        // The binding serializes this last step with replacement, but must drop the
        // store lock before resolving the next environment or posting callbacks.
        return finishRemoval {
            if (!active()) return@finishRemoval false
            synchronized(IntentStore.lock) {
                // A wipe may have arrived while waiting for SQLite or the Keystore.
                if (!hostWipeRequested && pendingWipe() && !recordDecommission(key, outcome, at, true)) {
                    return@synchronized false
                }
                for (name in listOf(
                    "record.json", "record.corrupt", "intent.stale.json", "intent.stale-wipe.json",
                    "intent.json", "record.json.tmp", "credential.bin.tmp", "intent.json.tmp", "record.corrupt.tmp",
                )) if (!files.delete("$key/$name")) return@synchronized false
                files.delete(key)
            }
        }
    }

    /** Called only after the new record durably carries the outcome, never just on intent creation. */
    fun completeHandoff(): Boolean = synchronized(IntentStore.lock) {
        val index = (read() as? ReadResult.Ok)?.value ?: return false
        val last = index.lastDecommission ?: return true
        !last.hostWipeRequested || replace(index.copy(lastDecommission = last.copy(hostWipeRequested = false)))
    }

    fun markBootstrapped(): Boolean = synchronized(IntentStore.lock) {
        when (val old = read()) {
            ReadResult.Inaccessible, ReadResult.FutureVersion -> false
            is ReadResult.Ok -> old.value.bootstrapped || replace(old.value.copy(bootstrapped = true))
            ReadResult.Corrupt, ReadResult.Missing -> replace(MobileIndex(bootstrapped = true))
        }
    }

    private fun replace(index: MobileIndex): Boolean = index.valid() &&
        files.replace("index.json", journalJson.encodeToString(index).encodeToByteArray()) != WriteResult.Failed
}
