package com.hightouch.analytics.kotlin.push.messages.internal

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

internal class MessageConsumptionLog(private val prefs: MessagesPreferences) {

    fun record(messageId: String, owner: MessageOwner, nowMillis: Long = System.currentTimeMillis()): Boolean =
        update(owner, nowMillis) { entries ->
            if (messageId in entries) {
                false
            } else {
                entries[messageId] = nowMillis
                true
            }
        }

    fun pendingIds(owner: MessageOwner, nowMillis: Long = System.currentTimeMillis()): Set<String> =
        synchronized(lock) { unexpired(readAll()[owner.storageKey], nowMillis).keys }

    fun prune(owner: MessageOwner, returnedIds: Set<String>, nowMillis: Long = System.currentTimeMillis()) {
        update(owner, nowMillis) { entries -> entries.keys.retainAll(returnedIds) }
    }

    fun clear(owner: MessageOwner? = null) {
        synchronized(lock) {
            if (owner == null) {
                prefs.consumedJson = null
                return
            }
            val all = readAll()
            if (all.remove(owner.storageKey) != null) writeAll(all)
        }
    }

    private fun <T> update(owner: MessageOwner, nowMillis: Long, block: (MutableMap<String, Long>) -> T): T =
        synchronized(lock) {
            val all = readAll()
            val entries = unexpired(all[owner.storageKey], nowMillis)
            val result = block(entries)
            if (entries.isEmpty()) all.remove(owner.storageKey) else all[owner.storageKey] = entries
            writeAll(all)
            result
        }

    private fun unexpired(entries: Map<String, Long>?, nowMillis: Long): MutableMap<String, Long> {
        val result = LinkedHashMap<String, Long>()
        for ((id, at) in entries.orEmpty()) {
            if (nowMillis - at < MAX_AGE_MILLIS) result[id] = at
        }
        return result
    }

    private fun readAll(): MutableMap<String, Map<String, Long>> {
        val text = prefs.consumedJson ?: return LinkedHashMap()
        val result = LinkedHashMap<String, Map<String, Long>>()
        try {
            for ((key, value) in Json.parseToJsonElement(text).jsonObject) {
                val entries = (value as? JsonObject) ?: continue
                val parsed = LinkedHashMap<String, Long>()
                for ((id, at) in entries) {
                    (at as? JsonPrimitive)?.longOrNull?.let { parsed[id] = it }
                }
                result[key] = parsed
            }
        } catch (_: Exception) {}
        return result
    }

    private fun writeAll(all: Map<String, Map<String, Long>>) {
        prefs.consumedJson = if (all.isEmpty()) {
            null
        } else {
            JsonObject(all.mapValues { (_, entries) -> JsonObject(entries.mapValues { (_, at) -> JsonPrimitive(at) }) })
                .toString()
        }
    }

    companion object {
        const val MAX_AGE_MILLIS = 24 * 60 * 60 * 1000L

        private val lock = Any()
    }
}
