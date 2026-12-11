package com.hightouch.analytics.kotlin.push.internal

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class OsNotificationPermissionTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PushPreferences(context).clear()
    }

    @After
    fun tearDown() {
        PushPreferences(context).clear()
    }

    @Test
    fun `wire values and property name match the backend contract`() {
        assertEquals("os_notification_permission", OsNotificationPermission.PROPERTY)
        assertEquals(
            listOf("authorized", "denied"),
            OsNotificationPermission.values().map { it.wireValue },
        )
    }

    @Test
    fun `read maps enabled notifications to authorized`() {
        setNotificationsEnabled(true)

        assertEquals(OsNotificationPermission.AUTHORIZED, OsNotificationPermission.read(context))
    }

    @Test
    fun `read maps disabled notifications to denied`() {
        setNotificationsEnabled(false)

        assertEquals(OsNotificationPermission.DENIED, OsNotificationPermission.read(context))
    }

    @Test
    fun `lastReportedNotificationPermission persists and null removes it`() {
        val prefs = PushPreferences(context)
        assertNull(prefs.lastReportedNotificationPermission)

        prefs.lastReportedNotificationPermission = "denied"
        assertEquals("denied", PushPreferences(context).lastReportedNotificationPermission)

        prefs.lastReportedNotificationPermission = null
        assertNull(PushPreferences(context).lastReportedNotificationPermission)
    }

    private fun setNotificationsEnabled(enabled: Boolean) {
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(enabled)
    }
}
