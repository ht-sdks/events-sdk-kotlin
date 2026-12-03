package com.hightouch.analytics.kotlin.core.platform.plugins

import com.hightouch.analytics.kotlin.core.*
import com.hightouch.analytics.kotlin.core.platform.Plugin

/**
 * Analytics plugin used to populate events with basic UserInfo data.
 * Auto-added to analytics client on construction
 */
class UserInfoPlugin : Plugin {

    override val type: Plugin.Type = Plugin.Type.Before
    override lateinit var analytics: Analytics

    override fun execute(event: BaseEvent): BaseEvent {
        if (event.startupIdentityCaptured) return event
        if (event.type == EventType.Identify || event.type == EventType.Alias) return event

        val current = analytics.userInfo
        current.userId?.let {
            event.userId = it
        }
        event.anonymousId = current.anonymousId

        return event
    }

}

