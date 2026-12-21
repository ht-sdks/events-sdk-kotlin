package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.internal.mobile.EnvironmentResolution
import com.hightouch.analytics.kotlin.push.internal.mobile.EnvironmentResolver
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileEnvironment
import com.hightouch.analytics.kotlin.push.internal.mobile.MobileIndexStore
import com.hightouch.analytics.kotlin.push.internal.mobile.Stamp
import com.hightouch.analytics.kotlin.push.internal.mobile.state.IntentStore
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileIntent
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileRecord
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileRecordStore
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Phase
import com.hightouch.analytics.kotlin.push.internal.mobile.state.ReadResult
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RemovalCrashTest {
    private val a = MobileEnvironment("aaaa1111-1111-4111-8111-111111111111", "https://a.hightouch.dev/v1/mobile")
    private val c = MobileEnvironment(a.appId, "https://c.hightouch.dev/v1/mobile")

    @Test fun `A leaving for B cannot be revived by a crash or another configuration change`() {
        for (next in listOf(c, null, a)) {
            for (wipe in listOf(true, false)) {
                for (step in runRemoval(next, wipe, null)) runRemoval(next, wipe, step)
            }
        }
    }

    private fun runRemoval(next: MobileEnvironment?, wipe: Boolean, cut: Int?): IntRange {
        val cuts = CrashPoints(cut)
        val files = AcceptanceFiles(cuts)
        val index = MobileIndexStore(files)
        val resolver = EnvironmentResolver(files)
        val key = a.key
        val leaving = MobileIntent(a).leaving().let { if (wipe) it.wipe() else it }
        assertTrue(files.mkdir(key))
        assertTrue(IntentStore(files, key).write(leaving))
        assertTrue(index.markBootstrapped())
        files.replace("$key/credential.bin", byteArrayOf(42))
        val tombstone = MobileRecord(a, phase = Phase.REVOKED, removing = true,
            decommission = true, deletion = "credential_lost")
        assertTrue(MobileRecordStore(files, key).write(tombstone))
        var alias = true
        var cachedMessages = true
        val start = cuts.trace.size
        fun resume() = resolver.resolve(next, true) { error("Unexpected second migration seed") }
        fun remove() = index.removeEnvironment(
            key, "credential_lost", Stamp(100, 50, 1), wipe, active = { true },
            clearMessages = {
                cuts.step("clear inbox") { cachedMessages = false; true }
            },
            deleteCredential = {
                check(!cachedMessages)
                check(files.delete("$key/credential.bin"))
                cuts.step("delete key") { alias = false; true }
            },
            pendingWipe = { wipe },
        )
        try {
            assertTrue(remove())
        } catch (_: CrashPoints.Death) {
            cuts.reboot()
            val restored = resume()
            if (restored is EnvironmentResolution.Ready && restored.intent.decommission) {
                val record = (restored.record as ReadResult.Ok).value
                assertTrue(record.removing)
                assertEquals("credential_lost", record.deletion)
                assertTrue(remove())
            }
        }
        val end = cuts.trace.size
        assertEquals(cut != null, cuts.crashed)
        assertFalse(alias || cachedMessages)
        assertSame(ReadResult.Missing, files.read("$key/credential.bin"))
        val last = (index.read() as ReadResult.Ok).value.lastDecommission!!
        assertEquals(wipe, last.hostWipeRequested)
        assertEquals("credential_lost", last.outcome)
        val result = resume()
        if (next == null) assertSame(EnvironmentResolution.Legacy, result)
        else {
            val ready = result as EnvironmentResolution.Ready
            assertEquals(next, ready.intent.environment)
            assertFalse(ready.intent.decommission)
            assertNull(ready.intent.session)
            assertEquals(if (wipe) last.outcome else null, ready.handoff)
        }
        return start until end
    }
}
