package com.hightouch.analytics.kotlin.push.messages.internal

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Mirrors iOS `MessageConsumptionLog_Tests`. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class MessageConsumptionLogTest {

    private lateinit var prefs: MessagesPreferences
    private lateinit var log: MessageConsumptionLog
    private val alice = MessageOwner(MessageOwner.Kind.USER_ID, "alice")
    private val bob = MessageOwner(MessageOwner.Kind.USER_ID, "bob")
    private val t0 = 1_700_000_000_000L
    private val maxAge = MessageConsumptionLog.MAX_AGE_MILLIS

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        prefs = MessagesPreferences(context).also { it.clear() }
        log = MessageConsumptionLog(prefs)
    }

    @After
    fun tearDown() {
        prefs.clear()
    }

    @Test
    fun `record returns false for an id already present, and owners are separate`() {
        assertTrue(log.record("m1", alice, t0))
        assertFalse("a repeat consume must not count twice", log.record("m1", alice, t0 + 1))
        assertTrue("another owner's consume is its own", log.record("m1", bob, t0))

        assertEquals(setOf("m1"), log.pendingIds(alice, t0))
        assertEquals(setOf("m1"), log.pendingIds(bob, t0))
    }

    @Test
    fun `an entry counts until max age and is gone at it`() {
        log.record("m1", alice, t0)

        assertEquals(setOf("m1"), log.pendingIds(alice, t0 + maxAge - 1_000))
        assertEquals(emptySet<String>(), log.pendingIds(alice, t0 + maxAge))
    }

    @Test
    fun `an expired entry can be recorded again`() {
        log.record("m1", alice, t0)

        assertTrue(log.record("m1", alice, t0 + maxAge))
        assertEquals(setOf("m1"), log.pendingIds(alice, t0 + maxAge))
    }

    @Test
    fun `prune keeps only returned ids and only for the given owner`() {
        log.record("m1", alice, t0)
        log.record("m2", alice, t0)
        log.record("m1", bob, t0)

        log.prune(alice, setOf("m2", "other"), t0)

        assertEquals(setOf("m2"), log.pendingIds(alice, t0))
        assertEquals(setOf("m1"), log.pendingIds(bob, t0))
    }

    @Test
    fun `an owner left empty is removed from storage`() {
        log.record("m1", alice, t0)

        log.prune(alice, emptySet(), t0)

        assertEquals(null, prefs.consumedJson)
    }

    @Test
    fun `clear of one owner leaves the others, and clear of none removes all`() {
        log.record("a", alice, t0)
        log.record("b", bob, t0)

        log.clear(alice)

        assertEquals(emptySet<String>(), log.pendingIds(alice, t0))
        assertEquals(setOf("b"), log.pendingIds(bob, t0))

        log.clear()

        assertEquals(emptySet<String>(), log.pendingIds(bob, t0))
    }

    @Test
    fun `the log survives a new instance and reads empty when corrupt`() {
        log.record("m1", alice, t0)

        assertEquals(setOf("m1"), MessageConsumptionLog(prefs).pendingIds(alice, t0))

        prefs.consumedJson = "{not json"
        assertEquals(emptySet<String>(), MessageConsumptionLog(prefs).pendingIds(alice, t0))
    }
}
