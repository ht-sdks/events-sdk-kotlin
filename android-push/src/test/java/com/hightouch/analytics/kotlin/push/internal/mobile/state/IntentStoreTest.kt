package com.hightouch.analytics.kotlin.push.internal.mobile.state

import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import java.io.File
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Exercise the real replace/rename implementation, with Android stat and sync injected. */
internal class IntentTestFiles(
    root: File,
    private val disk: DurableFiles = AndroidDurableFiles(root, File::exists, {})
) : DurableFiles by disk {
    val mutations = mutableListOf<String>()
    val inaccessible = mutableSetOf<String>()
    var failWrite: String? = null
    var failRename = false
    var failDelete = false
    var notSynced = false

    override fun read(path: String): ReadResult<ByteArray> {
        check(!path.endsWith("credential.bin")) { "Stage one read a credential" }
        return if (path in inaccessible) ReadResult.Inaccessible else disk.read(path)
    }

    override fun list(path: String) = if (path in inaccessible) ReadResult.Inaccessible else disk.list(path)

    override fun replace(path: String, bytes: ByteArray): WriteResult {
        mutations += "replace $path"
        if (path == failWrite) return WriteResult.Failed
        val result = disk.replace(path, bytes)
        return if (notSynced && result == WriteResult.Written) WriteResult.WrittenNotSynced else result
    }

    override fun rename(from: String, to: String): Boolean {
        mutations += "rename $from $to"
        return !failRename && disk.rename(from, to)
    }

    override fun delete(path: String): Boolean {
        mutations += "delete $path"
        return !failDelete && disk.delete(path)
    }

    override fun mkdir(path: String): Boolean {
        mutations += "mkdir $path"
        return disk.mkdir(path)
    }

    fun put(path: String, text: String) {
        check(disk.replace(path, text.encodeToByteArray()) == WriteResult.Written)
    }
}

class IntentStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val env = MobileEnvironment("d76a8a65-fb33-41c7-bd0d-cfd434b9a3a1", "https://api.hightouch.com/v1/mobile")
    private val live = "${env.key}/intent.json"
    private val stale = "${env.key}/intent.stale.json"
    private val wipe = "${env.key}/intent.stale-wipe.json"
    private val files by lazy { IntentTestFiles(tmp.root).also { it.mkdir(env.key) } }
    private val store by lazy { IntentStore(files, env.key) }
    private val first = MobileIntent(env).identify("alice")

    @Test
    fun `session changes follow the floor and logout or wipe even for the same user`() {
        assertSame(first, first.identify("alice"))
        assertNull(first.effectiveSession(first.revision))
        assertNotEquals(first.session, first.identify("alice", first.revision).session)
        assertNotEquals(first.session?.id, first.identify("bob").session?.id)
        val loggedOut = first.logout()
        assertNull(loggedOut.session)
        assertEquals(loggedOut.revision, loggedOut.logoutRevision)
        assertNull(loggedOut.copy(session = first.session).effectiveSession())
        val again = loggedOut.identify("alice")
        assertNotEquals(first.session?.id, again.session?.id)
        val wiped = again.wipe()
        assertNull(wiped.session)
        assertNull(wiped.copy(session = again.session).effectiveSession())
        assertEquals(wiped.revision, wiped.wipeRevision)
        assertEquals(wiped.wipeRevision, wiped.collectionOffRevision)
        assertSame(wiped, wiped.collection(false))
        val enabled = wiped.collection(true)
        assertSame(enabled, enabled.collection(true))
        assertEquals(0L, enabled.collectionOffRevision)
        assertEquals(wiped.wipeRevision, enabled.wipeRevision)
        assertEquals(loggedOut.logoutRevision, enabled.logoutRevision)
        assertEquals("alice", enabled.identify("alice").effectiveSession()?.userId)
        assertTrue(store.write(enabled))
        assertEquals(enabled, (store.read() as ReadResult.Ok).value)
    }

    @Test
    fun `failed writes upgrade but never downgrade a marker and replace precedes cleanup`() {
        assertTrue(store.write(first))
        files.failWrite = live
        assertFalse(store.write(first.collection(false)))
        assertFalse(store.write(first.leaving()))
        assertFalse(store.inspect().stale)
        assertFalse(store.write(first.identify("bob"), markStale = true))
        assertTrue(store.inspect().stale)
        assertEquals(first.logout(), (store.read() as ReadResult.Ok).value)
        assertFalse(store.write(first.wipe(), markStale = true, wipe = true))
        assertTrue(store.markStale(wipe = false))
        assertEquals(first.wipe(), (store.read() as ReadResult.Ok).value)
        assertTrue(files.read(stale) == ReadResult.Missing)
        files.failWrite = null
        files.notSynced = true
        files.mutations.clear()
        assertTrue(store.write(first.wipe(), markStale = true, wipe = true))
        assertEquals(listOf("replace $live", "delete $stale", "delete $wipe"), files.mutations)
        assertFalse(store.inspect().stale)
        assertEquals(first.wipe(), (store.read() as ReadResult.Ok).value)
    }

    @Test
    fun `rename failure keeps old bytes and an inaccessible live name can still be marked`() {
        assertTrue(store.write(first))
        files.failRename = true
        assertFalse(store.markStale(false))
        assertEquals(first, (store.read() as ReadResult.Ok).value)
        files.failRename = false
        files.inaccessible += live
        assertSame(ReadResult.Inaccessible, store.read())
        assertTrue(store.markStale(true))
        files.inaccessible.clear()
        assertEquals(first.wipe(), (store.read() as ReadResult.Ok).value)
    }

    @Test
    fun `retry cleanup cannot erase a concurrent stale rename or resurrect an obsolete wipe`() {
        assertTrue(store.write(first))
        assertTrue(store.markStale(true))
        files.failDelete = true
        val second = first.identify("bob")
        assertTrue(store.write(second))
        files.failDelete = false
        assertTrue(store.markStale(false))
        store.clearMarkers()
        assertEquals(second.logout(), (store.read() as ReadResult.Ok).value)
        files.inaccessible += live
        assertTrue(store.markStale(true))
        files.inaccessible.clear()
        assertEquals(second.wipe(), (store.read() as ReadResult.Ok).value)
    }

    @Test
    fun `unrecognized schema on any name prevents writes and renames`() {
        for (name in listOf(live, stale, wipe)) {
            files.put(name, """{"v":2,"unrecognized":1}""")
            files.mutations.clear()
            assertSame(ReadResult.FutureVersion, store.read())
            assertFalse(store.write(first, markStale = true))
            assertFalse(store.markStale(true))
            assertTrue(files.mutations.isEmpty())
            files.delete(name)
        }
    }

    @Test
    fun `invalid bytes bounds key and revisions fail closed`() {
        assertSame(ReadResult.Missing, store.read())
        for (text in listOf("x", "{}", """{"v":0}""", """{"v":"1"}""",
            journalJson.encodeToString(first.copy(revision = 0)),
            journalJson.encodeToString(first.copy(logoutRevision = first.revision + 1)),
            journalJson.encodeToString(first.copy(session = first.session!!.copy(userId = " "))),
            journalJson.encodeToString(first).replace("api.hightouch", "other.hightouch"),
            journalJson.encodeToString(first) + " ".repeat(40 * 1024)
        )) {
            files.put(live, text)
            assertSame(ReadResult.Corrupt, store.read())
        }
        val migration = Migration("x".repeat(40 * 1024), "secret-token", env.appId, "a".repeat(64),
            MigrationSeed.NO_USER, false)
        assertFalse(store.write(first.copy(migration = migration)))
        assertFalse(first.toString().contains("alice"))
        assertFalse(first.session.toString().contains("alice"))
        assertFalse(migration.toString().contains("secret-token"))
    }
}
