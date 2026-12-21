package com.hightouch.analytics.kotlin.push.internal.mobile

import com.hightouch.analytics.kotlin.push.internal.mobile.EnvironmentResolution.Legacy
import com.hightouch.analytics.kotlin.push.internal.mobile.EnvironmentResolution.Ready
import com.hightouch.analytics.kotlin.push.internal.mobile.EnvironmentResolution.Unavailable
import com.hightouch.analytics.kotlin.push.internal.mobile.EnvironmentResolution.Unreadable
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Barrier
import com.hightouch.analytics.kotlin.push.internal.mobile.state.IntentStore
import com.hightouch.analytics.kotlin.push.internal.mobile.state.IntentTestFiles
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Kind
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MigrationSeed
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileIntent
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileRecord
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileRecordStore
import com.hightouch.analytics.kotlin.push.internal.mobile.state.ReadResult
import com.hightouch.analytics.kotlin.push.internal.mobile.state.SessionOrigin
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EnvironmentResolverTest {
    @get:Rule val tmp = TemporaryFolder()
    private val a = MobileEnvironment("d76a8a65-fb33-41c7-bd0d-cfd434b9a3a1", "https://api.hightouch.com/v1/mobile")
    private val b = MobileEnvironment(a.appId, "https://b.hightouch.com/v1/mobile")
    private val c = MobileEnvironment(a.appId, "https://c.hightouch.com/v1/mobile")
    private val key = a.key
    private val live = "$key/intent.json"
    private val stale = "$key/intent.stale.json"
    private val wipe = "$key/intent.stale-wipe.json"
    private val record = "$key/record.json"
    private val evidence = BootstrapEvidence("legacy-id", "legacy-token", "alice", a.appId.uppercase(), "write-key", true)
    private val files by lazy { IntentTestFiles(File(tmp.root, "mobile")) }
    private val resolver by lazy { EnvironmentResolver(files) }
    private val store by lazy { IntentStore(files, key) }
    private val index by lazy { MobileIndexStore(files) }

    private fun resume(configured: MobileEnvironment? = a) =
        resolver.resolve(configured, true) { error("Unexpected second bootstrap") }

    private fun create(): MobileIntent = (resolver.resolve(a, true) { evidence } as Ready).intent

    @Test
    fun `invalid config and legacy with no directory do not touch storage or capture evidence`() {
        files.inaccessible += ""
        assertTrue((resume(MobileEnvironment("bad", a.baseUrl)) as Unavailable).invalidConfiguration)
        files.inaccessible.clear()
        assertSame(Legacy, resume(null))
        assertTrue(files.mutations.isEmpty())
        assertSame(ReadResult.Missing, files.list(""))
    }

    @Test
    fun `first creation captures and persists one seed before index and immediate logout wins`() {
        val first = resolver.resolve(a, false) {
            assertFalse(Thread.holdsLock(IntentStore.lock))
            evidence
        } as Ready
        assertEquals(listOf("mkdir $key", "replace $live", "replace index.json"), files.mutations)
        assertTrue(first.collectionOff)
        assertTrue(first.durable)
        assertEquals("alice", first.intent.effectiveSession()?.userId)
        assertEquals(SessionOrigin.MIGRATED_FROM_LEGACY, first.intent.session?.origin)
        val migration = checkNotNull(first.intent.migration)
        assertEquals(MigrationSeed.SEEDED, migration.seed)
        assertEquals(evidence.appIdOriginal, migration.appIdOriginal)
        assertEquals(MobileHash.sha256("write-key"), migration.writeKeyHash)
        assertEquals("legacy-token", migration.legacyToken)
        assertFalse(migration.looksRestored)
        assertFalse((files.read(live) as ReadResult.Ok).value.decodeToString().contains("write-key"))
        assertFalse(evidence.toString().contains("alice"))
        assertTrue(store.write(first.intent.logout()))
        val next = resume() as Ready
        assertNull(next.intent.session)
        assertTrue(next.collectionOff)
        assertEquals(migration, next.intent.migration)
    }

    @Test
    fun `no user no evidence and restored token guards are distinct`() {
        for ((input, seed, restored) in listOf(
            Triple(evidence.copy(analyticsUser = " "), MigrationSeed.NO_USER, false),
            Triple(evidence.copy(analyticsUser = null), MigrationSeed.NO_USER, false),
            Triple(evidence.copy(legacyDeviceId = null), MigrationSeed.NO_EVIDENCE, true),
            Triple(evidence.copy(legacyDeviceId = null, firstInstallEqualsLastUpdate = false),
                MigrationSeed.NO_EVIDENCE, false),
            Triple(evidence.copy(legacyDeviceId = null, cachedToken = "bad token"), MigrationSeed.NO_EVIDENCE, false)
        )) {
            val result = EnvironmentResolver(IntentTestFiles(tmp.newFolder())).resolve(a, true) { input } as Ready
            val migration = checkNotNull(result.intent.migration)
            assertEquals(seed, migration.seed)
            assertEquals(restored, migration.looksRestored)
            assertNull(result.intent.session)
            if (input.cachedToken == "bad token") assertNull(migration.legacyToken)
        }
    }

    @Test
    fun `creation interrupted before intent retries seed and interruption after intent cannot reseed`() {
        files.failWrite = live
        assertTrue(resolver.resolve(a, true) { evidence } is Unavailable)
        files.put("$live.tmp", "unfinished")
        files.failWrite = "index.json"
        assertTrue(resolver.resolve(a, true) { evidence } is Unavailable)
        val original = (store.read() as ReadResult.Ok).value
        files.failWrite = null
        assertEquals(original, (resume() as Ready).intent)
        assertTrue((index.read() as ReadResult.Ok).value.bootstrapped)
    }

    @Test
    fun `corrupt index is rewritten and suppresses first seed`() {
        files.mkdir("")
        files.put("index.json", "{")
        val result = resume() as Ready
        assertNull(result.intent.migration)
        assertNull(result.intent.session)
        assertTrue((index.read() as ReadResult.Ok).value.bootstrapped)
    }

    @Test
    fun `inaccessible listing index intent or record blocks all repairs even for legacy`() {
        create()
        files.put("index.json", "bad")
        files.mkdir(b.key)
        files.mutations.clear()
        for (path in listOf("", key, "index.json", live, stale, wipe, record)) {
            files.inaccessible += path
            assertTrue(resume(null) is Unavailable)
            assertTrue(resume() is Unavailable)
            assertTrue(files.mutations.isEmpty())
            files.inaccessible.clear()
        }
    }

    @Test
    fun `a newer file even behind a live intent blocks all mutations across directories`() {
        create()
        files.mkdir(b.key)
        for (path in listOf("index.json", stale, wipe, record, live)) {
            files.put(path, """{"v":99}""")
            files.mutations.clear()
            assertTrue((resume(null) as Unavailable).futureVersion)
            assertTrue((resume(c) as Unavailable).futureVersion)
            assertTrue(files.mutations.isEmpty())
            files.delete(path)
        }
    }

    @Test
    fun `stale logout and wipe are honored in memory on failure and persisted exactly once on retry`() {
        for (isWipe in listOf(false, true)) {
            val disk = IntentTestFiles(tmp.newFolder())
            val local = EnvironmentResolver(disk)
            val saved = (local.resolve(a, true) { evidence } as Ready).intent
            val expected = if (isWipe) saved.wipe() else saved.logout()
            assertTrue(IntentStore(disk, key).markStale(isWipe))
            disk.failWrite = live
            val failed = local.resolve(a, true) { error("reseed") } as Ready
            assertFalse(failed.durable)
            assertEquals(expected, failed.intent)
            assertEquals(isWipe, failed.collectionOff)
            disk.failWrite = null
            repeat(2) {
                val retry = local.resolve(a, true) { error("reseed") } as Ready
                assertTrue(retry.durable)
                assertEquals(expected, retry.intent)
                assertSame(ReadResult.Missing, disk.read(if (isWipe) wipe else stale))
            }
        }
    }

    @Test
    fun `lost wipe outranks a record ahead of stale intent`() {
        create()
        store.markStale(true)
        val ahead = MobileRecord(a, appliedRevision = 9, sessionFloor = 7, wipeResolvedRevision = 8)
        assertTrue(MobileRecordStore(files, key).write(ahead))
        val result = resume() as Ready
        assertEquals(10L, result.intent.wipeRevision)
        assertEquals(10L, result.intent.collectionOffRevision)
        assertEquals(ahead, (result.record as ReadResult.Ok).value)
    }

    @Test
    fun `crash after replace live file wins even with both stale names`() {
        val next = create().identify("bob")
        assertTrue(store.markStale(true))
        files.failDelete = true
        assertTrue(store.write(next))
        files.failDelete = false
        files.put(stale, "partial")
        assertEquals(next, (resume() as Ready).intent)
        assertSame(ReadResult.Missing, files.read(stale))
        assertSame(ReadResult.Missing, files.read(wipe))
    }

    @Test
    fun `A to B to C to legacy to A never cancels or contacts a replacement`() {
        val initial = create()
        files.failWrite = live
        assertFalse((resume(b) as Ready).durable)
        assertEquals(initial, (store.read() as ReadResult.Ok).value)
        files.failWrite = null
        for (configured in listOf(b, c, null, a)) {
            val result = resume(configured) as Ready
            assertEquals(initial.leaving(), result.intent)
            assertFalse(result.recovery)
            assertSame(ReadResult.Missing, files.list(b.key))
            assertSame(ReadResult.Missing, files.list(c.key))
        }
    }

    @Test
    fun `removing or decommission record wins even if intent not yet marked`() {
        val saved = create()
        for (state in listOf(
            MobileRecord(a, removing = true),
            MobileRecord(a, decommission = true),
            MobileRecord(a, barrier = Barrier(1, Kind.DECOMMISSION))
        )) {
            assertTrue(store.write(saved))
            assertTrue(MobileRecordStore(files, key).write(state))
            assertTrue((resume() as Ready).intent.decommission)
        }
    }

    @Test
    fun `missing or corrupt intent recovers via record without using configured endpoint`() {
        create()
        assertTrue(MobileRecordStore(files, key).write(MobileRecord(a, appliedRevision = 7)))
        for (name in listOf(null, live, stale, wipe)) {
            files.delete(live)
            if (name != null) files.put(name, "bad")
            val result = resume() as Ready
            assertTrue(result.recovery)
            assertTrue(result.intent.decommission)
            assertTrue(result.intent.revision > 7)
            assertEquals(name == wipe, result.collectionOff)
        }
        files.put(live, "bad")
        val leaving = resume(b) as Ready
        assertEquals(a, leaving.intent.environment)
        assertTrue(leaving.intent.decommission)
        assertFalse(leaving.recovery)
    }

    @Test
    fun `corrupt record alone goes to stage two and no trusted endpoint delegates removal`() {
        val saved = create()
        files.put(record, "{")
        val result = resume() as Ready
        assertSame(ReadResult.Corrupt, result.record)
        assertEquals(saved, result.intent)
        files.put(live, "{")
        assertEquals(key, (resume(b) as Unreadable).key)
        files.delete(live)
        files.delete(record)
        files.put("$key/credential.bin", "opaque")
        assertEquals(key, (resume() as Unreadable).key)
        files.put(wipe, "bad")
        assertTrue((resume(null) as Unreadable).hostWipeRequested)
        assertTrue(files.list(key) is ReadResult.Ok)
    }

    @Test
    fun `shell deletion failure stops creation and leaving directory has priority over configured one`() {
        create()
        files.mkdir(b.key)
        files.failDelete = true
        assertTrue(resume(c) is Unavailable)
        assertSame(ReadResult.Missing, files.list(c.key))
        files.failDelete = false
        assertTrue(IntentStore(files, b.key).write(MobileIntent(b, collectionOffRevision = 1)))
        val result = resume() as Ready
        assertEquals(b, result.intent.environment)
        assertTrue(result.intent.decommission)
        assertTrue(result.collectionOff)
        assertFalse((store.read() as ReadResult.Ok).value.decommission)
    }

    @Test
    fun `only a leaving intent with no record or credential can resume removal from index`() {
        create()
        val at = Stamp(100, 50, 1)
        assertTrue(index.recordDecommission(key, "credential_lost", at, false))
        val active = resume() as Ready
        assertFalse(active.intent.decommission)
        assertSame(ReadResult.Missing, active.record)
        assertSame(ReadResult.Missing, (resume(b) as Ready).record)
        files.put("$key/credential.bin", "opaque")
        assertSame(ReadResult.Missing, (resume(b) as Ready).record)
        files.delete("$key/credential.bin")
        val restored = ((resume(b) as Ready).record as ReadResult.Ok).value
        assertTrue(restored.removing)
        assertEquals("credential_lost", restored.deletion)
        assertSame(ReadResult.Missing, files.read(record))
    }

    @Test
    fun `host wipe outcome survives removal and intent creation until durable handoff`() {
        create()
        resume(b)
        val at = Stamp(100, 50, 1)
        files.failWrite = "index.json"
        assertFalse(index.recordDecommission(key, "no_server_record", at, true))
        files.failWrite = null
        assertTrue(index.recordDecommission(key, "no_server_record", at, true))
        assertNull((resume(b) as Ready).handoff)
        files.delete(live)
        files.delete(key)
        repeat(2) {
            val next = resume(b) as Ready
            assertEquals("no_server_record", next.handoff)
            assertTrue(next.collectionOff)
            assertNull(next.intent.migration)
        }
        files.failWrite = "index.json"
        assertFalse(index.completeHandoff())
        assertEquals("no_server_record", (resume(b) as Ready).handoff)
        files.failWrite = null
        assertTrue(index.completeHandoff())
        assertNull((resume(b) as Ready).handoff)
        val last = (index.read() as ReadResult.Ok).value.lastDecommission
        assertEquals(LastDecommission(key, "no_server_record", at, false), last)
    }
}
