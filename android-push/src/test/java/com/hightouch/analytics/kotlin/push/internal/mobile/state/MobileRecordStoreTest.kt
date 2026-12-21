package com.hightouch.analytics.kotlin.push.internal.mobile.state

import com.hightouch.analytics.kotlin.push.HightouchPushDataDeletionStatus
import com.hightouch.analytics.kotlin.push.HightouchPushLinkState
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.Stamp
import com.hightouch.analytics.kotlin.push.internal.mobile.Wait
import com.hightouch.analytics.kotlin.push.internal.mobile.api.Operation
import com.hightouch.analytics.kotlin.push.internal.mobile.engine.Pool
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class MobileRecordStoreTest {
    @TempDir lateinit var root: File
    private val environment = MobileEnvironment(
        "d76a8a65-fb33-41c7-bd0d-cfd434b9a3a1", "https://api.us-east-1.hightouch.com/v1/mobile",
    )
    private val stamp = Stamp(100L, 50L, 5)
    private val intent = MobileIntent(environment).identify("sensitive-user")
    private val record = MobileRecord(
        environment, deviceId = "d76a8a65-fb33-41c7-bd0d-cfd434b9a3a1", generation = "new",
        session = intent.session, phase = Phase.UNCONFIRMED, appliedRevision = intent.revision,
        observed = TokenObservation("sensitive-token", true, 1, "launch", 1, 0),
        floors = mapOf(Pool.SAFETY to Wait(stamp, 2_000)),
        legacyCleanup = LegacyCleanup("emitted", 1, "launch"),
    )
    private lateinit var files: IntentTestFiles
    private lateinit var store: MobileRecordStore
    private val path = "${environment.key}/record.json"

    @BeforeEach fun prepare() {
        files = IntentTestFiles(root)
        assertTrue(files.mkdir(environment.key))
        store = MobileRecordStore(files, environment.key)
    }

    @Test fun recordIsAtomicBoundedAndRedacted() {
        assertSame(ReadResult.Missing, store.read())
        files.notSynced = true
        assertTrue(store.write(record))
        files.failWrite = path
        assertFalse(store.write(record.copy(generation = "other")))
        assertEquals(record, (store.read() as ReadResult.Ok).value)
        files.failWrite = null
        assertFalse(store.write(record.copy(blocked = (1..33).associate { it.toString() to "code" })))
        val attempt = Attempt(Operation.REGISTER, "key", "x".repeat(16_385), 0, 1, null,
            null, "new", "fingerprint", stamp)
        assertFalse(store.write(record.copy(attempts = mapOf(Operation.REGISTER to attempt))))
        assertFalse(store.write(record.copy(outstanding = (1..9).associate { "$it" to IntentKey(1, stamp) })))
        assertFalse(listOf(intent, record, record.observed, record.session, attempt).toString().contains("sensitive"))
        assertEquals(record, (store.read() as ReadResult.Ok).value)
    }

    @Test fun journalReadClassifiesBeforeDecoding() {
        files.put(path, """{"v":2}""")
        assertSame(ReadResult.FutureVersion, store.read())
        files.put(path, """{"v":3000000000}""")
        assertSame(ReadResult.FutureVersion, store.read())
        files.put(path, """{"v":"2"}""")
        assertSame(ReadResult.Corrupt, store.read())
        files.put(path, """{"v":1}""")
        assertSame(ReadResult.Corrupt, store.read())
        files.inaccessible += path
        assertSame(ReadResult.Inaccessible, store.read())
    }

    @Test fun preservingCorruptionLeavesLiveEvidenceUntilReplacementCommits() {
        val backup = "${environment.key}/record.corrupt"
        files.put(path, "broken")
        files.mutations.clear()
        store.preserveCorrupt()
        assertEquals(listOf("replace $backup"), files.mutations)
        assertEquals("broken", (files.read(backup) as ReadResult.Ok).value.decodeToString())
        assertSame(ReadResult.Corrupt, MobileRecordStore(files, environment.key).read())
        files.failWrite = path
        assertFalse(store.write(record))
        assertSame(ReadResult.Corrupt, store.read())
        files.failWrite = null
        assertTrue(store.write(record))
        assertEquals(record, (store.read() as ReadResult.Ok).value)
    }

    @Test fun intentIsVisibleBeforeMergeAndReplacementsKeepObligations() {
        val next = intent.logout().identify("sensitive-user")
        assertNotEquals(intent.session, next.session)
        val state = MobileState(next, record)
        assertSame(HightouchPushLinkState.Unlinking, state.linkState)
        assertEquals(Kind.LOGOUT, state.merge().barrier?.kind)
        val wipe = MobileState(next.wipe().identify("another"), record)
        assertSame(HightouchPushDataDeletionStatus.Pending, wipe.deletion)
        val merged = wipe.merge()
        assertEquals("another", merged.session?.userId)
        val retired = merged.replaceInstallation("", "", Phase.REVOKED)
        assertEquals(Kind.HOST, retired.barrier?.kind)
        assertEquals(record.legacyCleanup, retired.legacyCleanup)
        assertEquals(record.floors, retired.floors)
        assertEquals(null, MobileState(wipe.intent, retired.copy(sessionFloor = merged.appliedRevision)).session)
    }
}
