package com.hightouch.analytics.kotlin.push

import com.hightouch.analytics.kotlin.core.InternalHightouchApi
import com.hightouch.analytics.kotlin.core.platform.EnrichmentClosure
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Shared CEP event constants and `track` helper.
 *
 * Mirrors iOS `CepEventTracking.swift`. All push events the SDK emits go through here so the
 * wire-format (event names, base properties, and merge precedence) is defined in exactly one
 * place.
 */
@OptIn(InternalHightouchApi::class)
internal object CepEventTracking {

    const val PUSH_TOKEN_EVENTS = "CEP Push Token Events"
    const val ENGAGEMENT_EVENTS = "CEP Engagement Events"

    // provider_event_type values: lowercase, single-verb. The category-vs-subtype split lives at
    // the track-event-name layer (PUSH_TOKEN_EVENTS), so these values don't repeat "Push Token".
    const val TOKEN_REGISTERED = "registered"
    const val TOKEN_DISABLED = "disabled"
    const val TOKEN_DELETED = "deleted"

    /** Canonical event type value sent on the wire. */
    const val PUSH_OPENED = "opened"
    const val PUSH_DELIVERED = "delivered"

    // In-app events share ENGAGEMENT_EVENTS with push; `channel_type` distinguishes them.
    const val MESSAGE_DISPLAYED = "displayed"

    /** Deliberately not `opened`, which for push means the notification opened the app. */
    const val MESSAGE_CLICKED = "clicked"
    const val MESSAGE_DISMISSED = "dismissed"

    /** The channel an event belongs to. Sent as `channel_type`; also selects `_ht_cep_source`. */
    enum class Channel(val channelType: String, val source: String) {
        PUSH("push", "push_sdk"),
        IN_APP("in_app", "in_app_sdk"),
    }

    /** Properties attached to every CEP event. */
    fun baseProperties(channel: Channel = Channel.PUSH): JsonObject = buildJsonObject {
        put("channel_type", channel.channelType)
        put("_ht_cep_source", channel.source)
        put("app_id", HightouchPush.cepAppId)
        HightouchPush.cepDeviceId?.let { put("device_id", it) }
    }

    /**
     * Merge properties with the documented precedence (highest wins):
     *
     *     baseProperties  >  properties  >  messageContext
     *
     * `messageContext` is the opaque bag delivered inside the push payload; it fills in keys
     * that neither the SDK nor the caller set, and can never overwrite them.
     */
    fun mergedProperties(
        properties: JsonObject = EMPTY,
        messageContext: JsonObject? = null,
        channel: Channel = Channel.PUSH,
    ): JsonObject = buildJsonObject {
        // for-loop iteration (not Map.forEach) to avoid the API-24 java.util.Map.forEach binding;
        // the minSdk is 21.
        messageContext?.let { for ((k, v) in it) put(k, v) }
        for ((k, v) in properties) put(k, v)
        for ((k, v) in baseProperties(channel)) put(k, v)
    }

    /**
     * Track a CEP event via the underlying analytics instance. A no-op if the SDK has not been
     * initialized yet (`HightouchPush.initialize` not called) — events fired before init are
     * intentionally dropped rather than queued.
     *
     * [flush] uploads the event as soon as it has been processed, for callers whose process may
     * not live long. A bypass event is always flushed.
     */
    fun track(
        name: String,
        properties: JsonObject = EMPTY,
        messageContext: JsonObject? = null,
        enrichment: EnrichmentClosure? = null,
        channel: Channel = Channel.PUSH,
        bypassDataCollection: Boolean = false,
        flush: Boolean = false,
    ) {
        val analytics = HightouchPush.cepAnalytics ?: return
        val merged = mergedProperties(properties, messageContext, channel)
        when {
            bypassDataCollection -> analytics.trackBypassingDataCollection(name, merged, enrichment)
            flush -> analytics.trackAndFlush(name, merged, enrichment)
            else -> analytics.track(name, merged, enrichment)
        }
    }

    private val EMPTY: JsonObject = JsonObject(emptyMap())
}
