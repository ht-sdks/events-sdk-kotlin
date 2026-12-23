package com.hightouch.analytics.kotlin.push.internal.mobile.installation

import com.hightouch.analytics.kotlin.push.internal.mobile.Base64Url
import com.hightouch.analytics.kotlin.push.internal.mobile.state.AndroidDurableFiles
import com.hightouch.analytics.kotlin.push.internal.mobile.state.ReadResult
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class InstallationCredentialTest {
    private val id = "792f507c-5697-4b41-98ea-5d3c99b29f01"
    private val original = InstallationCredential.mint(id, "generation", 42)

    @Test
    fun changingInputBytesCannotChangeAnIssuedCredential() {
        val input = ByteArray(32) { it.toByte() }
        val expected = Base64Url.encode(input)
        val credential = InstallationCredential(id, input, "generation", 42)
        input.fill(0)
        assertEquals(expected, credential.secretHeader())
    }

    @Test
    fun freshCanonicalSecretRoundTripsWithoutLeakingThroughToString() {
        assertEquals(32, Base64Url.decode(original.secretHeader())!!.size)
        assertFalse(original.sameSecret(InstallationCredential.mint(id, "generation", 42)))
        val encoded = original.secretHeader()
        assertEquals(43, encoded.length)
        val result = InstallationCredential.parse(original.plaintext()) as CredentialResult.Found
        assertTrue(result.credential.matches(original))
        for (text in listOf(result.toString(), result.credential.toString())) {
            assertFalse(text.contains(encoded))
            assertFalse(text.contains(id))
        }
    }

    @Test
    fun invalidPlaintextIsLost() {
        val text = original.plaintext().decodeToString()
        val encoded = original.secretHeader()
        for (invalid in listOf(
            "{}", text.dropLast(1), text.replace(id, id.uppercase()),
            text.replace("-4b41-", "-1b41-"), text.replace("-98ea-", "-f8ea-"),
            text.replace(encoded, "$encoded="), text.replace(encoded, "x".repeat(43)),
            text.replace(encoded, encoded.dropLast(1)), text.replace(":\"generation\"", ":\"\""),
        )) {
            assertEquals(CredentialResult.Lost, InstallationCredential.parse(invalid.encodeToByteArray()))
        }
    }

    @Test
    fun lockedStorageIsNeverTouchedAndFailedReadsDoNotDeleteBlobs(@TempDir root: File) {
        var unlocked = false
        var calls = 0
        val files = AndroidDurableFiles(root.canonicalFile) { calls++; it.exists() }
        val store = KeystoreInstallationStore(files, "env") { unlocked }
        assertEquals(CredentialResult.Inaccessible, store.read())
        assertFalse(store.write(original))
        assertFalse(store.delete())
        assertEquals(0, calls)
        unlocked = true
        val path = "env/credential.bin"
        files.mkdir(path)
        assertEquals(CredentialResult.Inaccessible, store.read())
        assertFalse(store.write(original))
        assertTrue(files.list(path) is ReadResult.Ok)
        assertTrue(files.delete(path))
        files.replace(path, byteArrayOf(1, 11))
        assertEquals(CredentialResult.Lost, store.read())
        assertFalse(store.write(original))
        assertTrue(files.read(path) is ReadResult.Ok)
        for (version in listOf(2, 0x80, 0xff)) {
            files.replace(path, byteArrayOf(version.toByte(), 12))
            assertEquals(CredentialResult.Inaccessible, store.read())
            assertFalse(store.write(original))
        }
    }
}
