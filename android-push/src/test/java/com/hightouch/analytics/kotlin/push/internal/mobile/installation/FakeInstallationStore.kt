package com.hightouch.analytics.kotlin.push.internal.mobile.installation

internal class FakeInstallationStore(
    var result: CredentialResult = CredentialResult.NotFound,
) : InstallationStore {
    enum class Step { READ, WRITE_BLOB, DELETE_BLOB }

    val calls = mutableListOf<Pair<Step, Thread>>()
    var before: (Step) -> Unit = {}

    private fun step(step: Step) {
        calls += step to Thread.currentThread()
        before(step)
    }

    override fun read(): CredentialResult {
        step(Step.READ)
        return result
    }

    override fun write(credential: InstallationCredential): Boolean {
        if (result != CredentialResult.NotFound) return false
        step(Step.WRITE_BLOB)
        result = CredentialResult.Found(credential)
        return true
    }

    override fun delete(): Boolean {
        step(Step.DELETE_BLOB)
        result = CredentialResult.NotFound
        return true
    }
}
