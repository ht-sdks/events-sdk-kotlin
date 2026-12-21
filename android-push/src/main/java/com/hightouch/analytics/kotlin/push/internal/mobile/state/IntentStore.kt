package com.hightouch.analytics.kotlin.push.internal.mobile.state

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/** One lock across bindings, including the index. Never call into the record store under it. */
internal class IntentStore(private val files: DurableFiles, private val key: String) {
    private val current = "$key/intent.json"
    private val stale = "$key/intent.stale.json"
    private val staleWipe = "$key/intent.stale-wipe.json"

    internal data class Snapshot(
        val result: ReadResult<MobileIntent>,
        val stale: Boolean,
        val staleWipe: Boolean,
        val needsCleanup: Boolean
    )

    /** Read-only: synthesize the lost intent, but defer any repair until all files pass preflight. */
    fun read(): ReadResult<MobileIntent> = inspect().result

    fun inspect(): Snapshot = synchronized(lock) {
        val live = readFile(current)
        val wipe = readFile(staleWipe)
        val logout = readFile(stale)
        val all = listOf(live, wipe, logout)
        val hasMarker = wipe != ReadResult.Missing || logout != ReadResult.Missing
        val lost = live == ReadResult.Missing && hasMarker
        val lostWipe = lost && wipe != ReadResult.Missing
        val result = when {
            ReadResult.FutureVersion in all -> ReadResult.FutureVersion
            ReadResult.Inaccessible in all -> ReadResult.Inaccessible
            !lost -> live
            lostWipe -> if (wipe is ReadResult.Ok) ReadResult.Ok(wipe.value.wipe()) else wipe
            logout is ReadResult.Ok -> ReadResult.Ok(logout.value.logout())
            else -> logout
        }
        Snapshot(result, lost, lostWipe, !lost && hasMarker)
    }

    fun write(intent: MobileIntent, markStale: Boolean = false, wipe: Boolean = false): Boolean =
        synchronized(lock) {
            val before = inspect()
            if (before.result == ReadResult.FutureVersion) return false
            val bytes = if (intent.valid(key)) journalJson.encodeToString(intent).encodeToByteArray() else null
            if (before.result == ReadResult.Inaccessible || bytes == null || bytes.size > MAX_BYTES ||
                files.replace(current, bytes) == WriteResult.Failed
            ) {
                if (markStale) renameStale(before, wipe)
                return false
            }
            // WrittenNotSynced has already replaced the live name. DurableFiles retries the sync.
            if (before.stale || before.needsCleanup) deleteMarkers()
            true
        }

    fun markStale(wipe: Boolean): Boolean = synchronized(lock) {
        val before = inspect()
        before.result != ReadResult.FutureVersion && renameStale(before, wipe)
    }

    private fun renameStale(before: Snapshot, wipe: Boolean): Boolean {
        // A readable live name wins over either leftover marker. Even if reads fail,
        // try the rename: changing a directory entry need not require read access.
        if (before.stale) return before.staleWipe || !wipe || files.rename(stale, staleWipe)
        // Don't let a marker left over from an earlier successful retry mask this
        // newer base. If we can't retire a leftover wipe name, replace it in place.
        val keepWipe = wipe || (before.needsCleanup && before.result is ReadResult.Ok && !files.delete(staleWipe))
        if (files.rename(current, if (keepWipe) staleWipe else stale)) return true
        if (before.result != ReadResult.Inaccessible || !wipe) return false
        val entries = (files.list(key) as? ReadResult.Ok)?.value ?: return false
        return "intent.json" !in entries &&
            ("intent.stale-wipe.json" in entries || files.rename(stale, staleWipe))
    }

    fun clearMarkers() = synchronized(lock) {
        // Resolution preflights every directory outside the lock. A host call could
        // have renamed the live file in the meantime; never delete the only copy.
        val current = inspect()
        if (current.needsCleanup && current.result is ReadResult.Ok) deleteMarkers()
    }

    private fun deleteMarkers() {
        files.delete(stale)
        files.delete(staleWipe)
    }

    private fun readFile(path: String): ReadResult<MobileIntent> =
        files.read(path).decodeJournal(MAX_BYTES) { it.valid(key) }

    companion object {
        val lock = Any()
        private const val MAX_BYTES = 40 * 1024
    }
}

internal val journalJson = Json { encodeDefaults = true }

/** Classify the version before trying to interpret the schema or applying its size limit. */
internal inline fun <reified T> ReadResult<ByteArray>.decodeJournal(
    limit: Int,
    valid: (T) -> Boolean
): ReadResult<T> = when (this) {
    ReadResult.Missing -> ReadResult.Missing
    ReadResult.Inaccessible -> ReadResult.Inaccessible
    ReadResult.FutureVersion -> ReadResult.FutureVersion
    ReadResult.Corrupt -> ReadResult.Corrupt
    is ReadResult.Ok -> try {
        val json = journalJson.parseToJsonElement(value.decodeToString(throwOnInvalidSequence = true))
        val version = json.jsonObject["v"] as? JsonPrimitive
        when {
            version == null || version.isString -> ReadResult.Corrupt
            (version.longOrNull ?: 0) > 1 -> ReadResult.FutureVersion
            version.longOrNull != 1L || value.size > limit -> ReadResult.Corrupt
            else -> {
                val parsed = journalJson.decodeFromJsonElement<T>(json)
                if (valid(parsed)) ReadResult.Ok(parsed) else ReadResult.Corrupt
            }
        }
    } catch (_: Exception) {
        ReadResult.Corrupt
    }
}
