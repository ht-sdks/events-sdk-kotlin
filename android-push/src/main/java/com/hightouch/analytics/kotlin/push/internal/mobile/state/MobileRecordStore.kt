package com.hightouch.analytics.kotlin.push.internal.mobile.state

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class MobileRecordStore(private val files: DurableFiles, private val key: String) {
    private val path = "$key/record.json"
    private val json = Json { encodeDefaults = true }

    @Synchronized
    fun read(): ReadResult<MobileRecord> = when (val bytes = files.read(path)) {
        is ReadResult.Ok -> try {
            val text = bytes.value.decodeToString(throwOnInvalidSequence = true)
            val version = json.parseToJsonElement(text).jsonObject.getValue("v").jsonPrimitive.int
            when {
                version > 1 -> ReadResult.FutureVersion
                bytes.value.size > MAX_BYTES -> ReadResult.Corrupt
                else -> json.decodeFromString<MobileRecord>(text)
                    .takeIf { it.valid(key) }?.let { ReadResult.Ok(it) } ?: ReadResult.Corrupt
            }
        } catch (_: Exception) {
            ReadResult.Corrupt
        }
        ReadResult.Missing -> ReadResult.Missing
        ReadResult.FutureVersion -> ReadResult.FutureVersion
        ReadResult.Corrupt -> ReadResult.Corrupt
        ReadResult.Inaccessible -> ReadResult.Inaccessible
    }

    @Synchronized
    fun preserveCorrupt() {
        if (files.read("$key/record.corrupt") != ReadResult.Missing) return
        val bytes = (files.read(path) as? ReadResult.Ok)?.value ?: return
        if (bytes.size <= MAX_BYTES) files.replace("$key/record.corrupt", bytes)
    }

    @Synchronized
    fun write(record: MobileRecord): Boolean {
        if (!record.valid(key)) return false
        val bytes = json.encodeToString(record).toByteArray()
        return bytes.size <= MAX_BYTES && files.replace(path, bytes) != WriteResult.Failed
    }

    private companion object {
        // Includes JSON escaping of the frozen request text.
        const val MAX_BYTES = 160 * 1024
    }
}
