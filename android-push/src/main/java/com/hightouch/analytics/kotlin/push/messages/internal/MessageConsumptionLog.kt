package com.hightouch.analytics.kotlin.push.messages.internal

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * Message ids the host consumed, so a sync doesn't re-insert them while the server still returns
 * them (until it processes the `consumed` event). Unlike [MessageDismissalLog], an entry ends: it
 * is pruned once a complete sync response omits the id, or after [MAX_AGE_MILLIS] if the server
 * never drops it, so a later send of the same message gets through. Kept in SharedPreferences for
 * the same reason as the dismissal log. Mirrors iOS `MessageConsumptionLog`.
 */
internal class MessageConsumptionLog(private val prefs: MessagesPreferences) {

    /**
     * Records [messageId] as consumed at [nowMillis]. Returns false, changing nothing, if it's
     * already pending: checking and inserting under one lock is what makes a double tap count once.
     */
    fun record(messageId: String, owner: MessageOwner, nowMillis: Long = System.currentTimeMillis()): Boolean =
        update(owner, nowMillis) { entries ->
            if (messageId in entries) {
                false
            } else {
                entries[messageId] = nowMillis
                true
            }
        }

    /** [owner]'s ids that haven't expired. */
    fun pendingIds(owner: MessageOwner, nowMillis: Long = System.currentTimeMillis()): Set<String> =
        synchronized(lock) { unexpired(readAll()[owner.storageKey], nowMillis).keys }

    /**
     * Keeps only [owner]'s ids in [returnedIds]: the server has processed the rest. Call only with a
     * complete server response, or a consumption the server hasn't processed yet is forgotten.
     */
    fun prune(owner: MessageOwner, returnedIds: Set<String>, nowMillis: Long = System.currentTimeMillis()) {
        update(owner, nowMillis) { entries -> entries.keys.retainAll(returnedIds) }
    }

    /** Forgets [owner]'s consumptions, or every owner's if null. */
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

    /** Drops [owner]'s expired entries, applies [block], and removes the owner once it's empty. */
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
        } catch (_: Exception) {
            // A corrupt log reads as empty: a consumed message may resurface once, nothing worse.
        }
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
        /**
         * Long enough to cover a `consumed` event queued while the device was offline; only reached
         * if the server never drops the id (the event was lost, or the backend doesn't handle it).
         */
        const val MAX_AGE_MILLIS = 24 * 60 * 60 * 1000L

        /** Static because the log is shared state behind one SharedPreferences file. */
        private val lock = Any()
    }
}
