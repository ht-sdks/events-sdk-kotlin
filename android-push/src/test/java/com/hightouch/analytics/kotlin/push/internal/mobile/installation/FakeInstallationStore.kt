package com.hightouch.analytics.kotlin.push.internal.mobile.installation

/** Keep this instance across simulated relaunches. Hooks may throw to abandon a pass at a boundary. */
internal class FakeInstallationStore(
    var result: CredentialResult = CredentialResult.NotFound,
) : InstallationStore {
    enum class Step { READ, DELETE_KEY, GENERATE_KEY, WRITE_BLOB, DELETE_BLOB }

    val calls = mutableListOf<Pair<Step, Thread>>()
    var before: (Step) -> Unit = {}
    var after: (Step) -> Unit = {}
    var fail: Step? = null
    var hasKey = result is CredentialResult.Found
        private set

    private fun step(step: Step, perform: () -> Unit = {}): Boolean {
        calls += step to Thread.currentThread()
        before(step)
        if (fail == step) return false
        perform()
        after(step)
        return true
    }

    override fun read(): CredentialResult {
        if (!step(Step.READ)) return CredentialResult.Inaccessible(InaccessibleReason.BLOB_IO)
        if (result == CredentialResult.NotFound && hasKey && !deleteKey()) {
            return CredentialResult.Inaccessible(InaccessibleReason.KEYSTORE_ERROR)
        }
        return result
    }

    override fun write(credential: InstallationCredential): Boolean {
        if (result != CredentialResult.NotFound || !deleteKey()) return false
        if (!step(Step.GENERATE_KEY) { hasKey = true }) return false
        if (step(Step.WRITE_BLOB) { result = CredentialResult.Found(credential) } &&
            (read() as? CredentialResult.Found)?.credential?.matches(credential) == true
        ) return true
        delete()
        return false
    }

    override fun delete(): Boolean =
        step(Step.DELETE_BLOB) { result = CredentialResult.NotFound } && deleteKey()

    private fun deleteKey() = step(Step.DELETE_KEY) { hasKey = false }
}
