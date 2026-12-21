package com.hightouch.analytics.kotlin.push.internal.mobile.state

import kotlinx.serialization.encodeToString

internal class MobileRecordStore(private val files: DurableFiles, private val key: String) {
    private val path = "$key/record.json"

    @Synchronized
    fun read(): ReadResult<MobileRecord> = files.read(path).decodeJournal(MAX_BYTES) { it.valid(key) }

    /** Copy only: until the replacement commits, a restart must still see Corrupt, not Missing. */
    @Synchronized
    fun preserveCorrupt() {
        if (files.read("$key/record.corrupt") != ReadResult.Missing) return
        val bytes = (files.read(path) as? ReadResult.Ok)?.value ?: return
        if (bytes.size <= MAX_BYTES) files.replace("$key/record.corrupt", bytes)
    }

    @Synchronized
    fun write(record: MobileRecord): Boolean {
        if (!record.valid(key)) return false
        val bytes = journalJson.encodeToString(record).toByteArray()
        return bytes.size <= MAX_BYTES && files.replace(path, bytes) != WriteResult.Failed
    }

    private companion object {
        // Includes JSON escaping of the frozen request text.
        const val MAX_BYTES = 160 * 1024
    }
}
