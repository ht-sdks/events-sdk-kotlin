package com.hightouch.analytics.kotlin.push.internal.mobile.engine

import com.hightouch.analytics.kotlin.push.internal.mobile.Base64Url
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.CredentialResult
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationCredential
import com.hightouch.analytics.kotlin.push.internal.mobile.installation.InstallationStore
import com.hightouch.analytics.kotlin.push.internal.mobile.state.DurableFiles
import com.hightouch.analytics.kotlin.push.internal.mobile.state.ReadResult
import com.hightouch.analytics.kotlin.push.internal.mobile.state.WriteResult
import kotlinx.coroutines.CancellationException

/**
 * The crash is sticky. Cancellation unwinds a coroutine, but it cannot prevent another
 * runnable on the same dispatcher from trying to commit. Freeze ALL effects until reboot.
 * Keep assertion failures outside the engine as well: a caught exception isn't a pass.
 */
internal class CrashPoints(var target: Int?) {
    class Death : CancellationException("Simulated process death")
    val trace = mutableListOf<String>()
    var dead = false
        private set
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
        check(trace.size < 2_000) { "Effect loop at $label" }
        trace += label
        if (trace.lastIndex == target) {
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

/** Atomic namespace only. The engine and test oracle both decode the actual persisted bytes. */
internal class AcceptanceFiles(val cuts: CrashPoints) : DurableFiles {
    private val directory = mutableSetOf("")
    private val contents = mutableMapOf<String, ByteArray>()
    val denied = mutableSetOf<String>()
    val secrets = mutableSetOf<String>()
    var onState: () -> Unit = {}

    override fun read(path: String): ReadResult<ByteArray> {
        return contents[path]?.let { ReadResult.Ok(it.copyOf()) } ?: ReadResult.Missing
    }

    override fun list(path: String): ReadResult<List<String>> {
        if (path !in directory) return ReadResult.Missing
        val names = (directory + contents.keys).filter { it != "" && it.substringBeforeLast('/', "") == path }
        return ReadResult.Ok(names.map { it.substringAfterLast('/') })
    }

    override fun mkdir(path: String) = cuts.step("mkdir") { directory += path; true }

    override fun replace(path: String, bytes: ByteArray) =
        cuts.step("replace ${path.substringAfterLast('/')}") {
            if (path in denied || path.substringBeforeLast('/', "") !in directory) return@step WriteResult.Failed
            if (!path.endsWith(".bin")) assertRedacted(bytes.decodeToString())
            contents[path] = bytes.copyOf()
            if (path.endsWith("/state.json")) onState()
            WriteResult.Written
        }

    override fun delete(path: String) = cuts.step("delete ${path.substringAfterLast('/')}") {
        if (contents.keys.any { it.startsWith("$path/") }) return@step false
        contents.remove(path)
        directory.remove(path)
        true
    }

    fun assertRedacted(text: String) {
        check("header." !in text && secrets.none { it in text }) { "JWT, provider token or installation secret leaked" }
    }
}

/** Blob and alias are independent crash points. A blob is an opaque handle, never plaintext. */
internal class AcceptanceInstallations(
    private val files: AcceptanceFiles,
    key: String,
) : InstallationStore {
    private val path = "$key/credential.bin"
    private var alias: InstallationCredential? = null
    var unavailable: CredentialResult? = null

    override fun read(): CredentialResult {
        unavailable?.let { return it }
        val blob = files.read(path) as? ReadResult.Ok ?: return CredentialResult.NotFound
        val key = alias ?: return CredentialResult.Lost
        if (blob.value.decodeToString() != key.deviceId) return CredentialResult.Lost
        return CredentialResult.Found(key)
    }

    override fun write(credential: InstallationCredential): Boolean {
        if (files.read(path) != ReadResult.Missing || unavailable != null) return false
        files.cuts.step("generate key") {
            files.secrets += Base64Url.encode(credential.secret)
            alias = credential
        }
        val result = files.replace(path, credential.deviceId.encodeToByteArray())
        if (result == WriteResult.Failed) {
            forgetKey()
            return false
        }
        return true
    }

    fun forgetKey() = files.cuts.step("delete key") { alias = null }

    override fun delete(): Boolean {
        if (!files.delete(path)) return false
        forgetKey()
        return true
    }
}
