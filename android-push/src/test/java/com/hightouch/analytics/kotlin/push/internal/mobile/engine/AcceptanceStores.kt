package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.internal.mobile.Base64Url
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.CredentialResult
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationCredential
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationStore
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.LostReason
import com.hightouch.analytics.kotlin.push.internal.mobile.state.DurableFiles
import com.hightouch.analytics.kotlin.push.internal.mobile.state.MobileRecordStore
import com.hightouch.analytics.kotlin.push.internal.mobile.state.Phase
import com.hightouch.analytics.kotlin.push.internal.mobile.state.ReadResult
import com.hightouch.analytics.kotlin.push.internal.mobile.state.WriteResult
import kotlinx.coroutines.CancellationException

/**
 * The crash is sticky. Cancellation unwinds a coroutine, but it cannot prevent another
 * runnable on the same dispatcher from trying to commit. Freeze ALL effects until reboot.
 * Keep assertion failures outside the engine as well: a caught exception isn't a pass.
 */
internal class CrashPoints(private val target: Int?) {
    class Death : CancellationException("Simulated process death")
    val trace = mutableListOf<String>()
    var dead = false
        private set
    var crashed = false
        private set
    var onDeath: () -> Unit = {}
    private var failure: Throwable? = null

    fun checkAlive() {
        failure?.let { throw AssertionError("Failure at ${trace.lastOrNull()}", it) }
        if (dead) throw Death()
    }

    fun reboot() {
        check(dead)
        dead = false
    }

    private fun point(label: String) {
        checkAlive()
        check(trace.size < 1_000) { "Effect loop at $label" }
        trace += label
        if (trace.lastIndex == target) {
            onDeath()
            crashed = true
            dead = true
            throw Death()
        }
    }

    fun <T> step(label: String, effect: () -> T): T {
        point("before $label")
        val result = try {
            effect()
        } catch (t: Throwable) {
            failure = t
            throw t
        }
        point("after $label")
        return result
    }
}

/** Atomic namespace only. Encoding, validation, stale names and replay use the real stores. */
internal class AcceptanceFiles(val cuts: CrashPoints) : DurableFiles {
    private val directory = mutableSetOf("")
    private val contents = mutableMapOf<String, ByteArray>()
    val denied = mutableSetOf<String>()
    val threads = mutableSetOf<Thread>()
    val secrets = mutableSetOf<String>()
    var onRecord: () -> Unit = {}

    /** External replacement, e.g. an upgrade to a schema this SDK cannot read. */
    fun inject(path: String, bytes: ByteArray) {
        check(path in contents)
        contents[path] = bytes.copyOf()
    }

    override fun read(path: String): ReadResult<ByteArray> {
        threads += Thread.currentThread()
        return contents[path]?.let { ReadResult.Ok(it.copyOf()) } ?: ReadResult.Missing
    }

    override fun list(path: String): ReadResult<List<String>> {
        if (path !in directory) return ReadResult.Missing
        val names = (directory + contents.keys).filter { it != "" && it.substringBeforeLast('/', "") == path }
        return ReadResult.Ok(names.map { it.substringAfterLast('/') })
    }

    override fun mkdir(path: String) = cuts.step("mkdir") { directory += path; true }

    override fun replace(path: String, bytes: ByteArray) = replace(path, bytes) {}

    fun replace(path: String, bytes: ByteArray, onWritten: () -> Unit) =
        cuts.step("replace ${path.substringAfterLast('/')}") {
            threads += Thread.currentThread()
            if (path in denied || path.substringBeforeLast('/', "") !in directory) return@step WriteResult.Failed
            if (!path.endsWith(".bin")) assertRedacted(bytes.decodeToString())
            contents[path] = bytes.copyOf()
            if (path.endsWith("/record.json")) onRecord()
            onWritten()
            WriteResult.Written
        }

    override fun rename(from: String, to: String) = cuts.step("rename ${to.substringAfterLast('/')}") {
        val bytes = contents.remove(from) ?: return@step false
        contents[to] = bytes
        true
    }

    override fun delete(path: String) = cuts.step("delete ${path.substringAfterLast('/')}") {
        if (contents.keys.any { it.startsWith("$path/") }) return@step false
        contents.remove(path)
        directory.remove(path)
        true
    }

    fun assertRedacted(text: String) {
        check("header." !in text && secrets.none { it in text }) { "JWT or installation secret leaked" }
    }
}

/** Blob and alias are independent crash points. A blob is an opaque handle, never plaintext. */
internal class AcceptanceInstallations(
    private val files: AcceptanceFiles,
    private val key: String,
) : InstallationStore {
    private val path = "$key/credential.bin"
    private var alias: InstallationCredential? = null
    var unavailable: CredentialResult? = null
    val mints = mutableListOf<InstallationCredential>()
    val threads = mutableSetOf<Thread>()

    override fun read(): CredentialResult {
        threads += Thread.currentThread()
        unavailable?.let { return it }
        val blob = files.read(path) as? ReadResult.Ok ?: run {
            if (alias != null) forgetKey()
            return CredentialResult.NotFound
        }
        val key = alias ?: return CredentialResult.Lost(LostReason.KEY_ABSENT)
        if (blob.value.decodeToString() != key.generation) return CredentialResult.Lost(LostReason.AUTH_TAG)
        return CredentialResult.Found(key)
    }

    override fun write(credential: InstallationCredential): Boolean {
        threads += Thread.currentThread()
        if (files.read(path) != ReadResult.Missing || unavailable != null) return false
        files.cuts.step("generate key") {
            val record = (MobileRecordStore(files, key).read() as ReadResult.Ok).value
            check(record.phase == Phase.MINTING && record.deviceId == credential.deviceId &&
                record.generation == credential.generation) { "Mint without durable reservation" }
            files.secrets += Base64Url.encode(credential.secret)
            alias = credential
        }
        // Account for a durable mint even if the process dies immediately after the rename.
        val result = files.replace(path, credential.generation.encodeToByteArray()) { mints += credential }
        if (result == WriteResult.Failed) {
            forgetKey()
            return false
        }
        return true
    }

    fun forgetKey() = files.cuts.step("delete key") { alias = null }

    override fun delete(): Boolean {
        threads += Thread.currentThread()
        if (!files.delete(path)) return false
        forgetKey()
        return true
    }
}
