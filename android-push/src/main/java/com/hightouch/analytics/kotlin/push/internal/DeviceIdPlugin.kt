package com.hightouch.analytics.kotlin.push.internal

import com.hightouch.analytics.kotlin.core.Analytics
import com.hightouch.analytics.kotlin.core.BaseEvent
import com.hightouch.analytics.kotlin.core.platform.Plugin
import com.hightouch.analytics.kotlin.core.utilities.putInContextUnderKey
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Enrichment plugin registered by [com.hightouch.analytics.kotlin.push.HightouchPush] that stamps
 * this install's device ID at `context.htevents.device_id` on every analytics event (`track`,
 * `screen`, `identify`, `group`, `alias`).
 *
 * Runs in [Plugin.Type.Enrichment] so it executes after `ContextPlugin` and `AndroidContextPlugin`
 * regardless of registration order, and writes under `context.htevents` so `context.device.id` is
 * preserved and warehouse flattening produces `context_htevents_device_id` without colliding with
 * `context_device_id`. Omits the field cleanly whenever [deviceId] returns `null` or empty.
 */
internal class DeviceIdPlugin(
    mobile: Boolean = false,
    deviceId: () -> String?,
) : Plugin {

    private class Binding(val mobile: Boolean, val deviceId: () -> String?)

    @Volatile private var binding = Binding(mobile, deviceId)

    // Keep this plugin in the timeline while changing modes. Both decisions for a given
    // event must come from the same binding, even during a concurrent initialize().
    fun rebind(mobile: Boolean, deviceId: () -> String?) {
        binding = Binding(mobile, deviceId)
    }

    override val type: Plugin.Type = Plugin.Type.Enrichment
    override lateinit var analytics: Analytics

    override fun execute(event: BaseEvent): BaseEvent {
        val current = binding
        val id = current.deviceId()
        if (current.mobile) {
            // A host or an earlier legacy initialization may have installed DeviceToken.
            event.removeContextField("device", "token")
            if (id.isNullOrEmpty()) event.removeContextField(CONTEXT_NAMESPACE, DEVICE_ID_KEY)
        }
        if (id.isNullOrEmpty()) return event
        event.putInContextUnderKey(CONTEXT_NAMESPACE, DEVICE_ID_KEY, JsonPrimitive(id))
        return event
    }

    private fun BaseEvent.removeContextField(parent: String, key: String) {
        val fields = context[parent] as? JsonObject ?: return
        if (key in fields) context = JsonObject(context + (parent to JsonObject(fields - key)))
    }

    internal companion object {
        const val CONTEXT_NAMESPACE = "htevents"
        const val DEVICE_ID_KEY = "device_id"
    }
}
