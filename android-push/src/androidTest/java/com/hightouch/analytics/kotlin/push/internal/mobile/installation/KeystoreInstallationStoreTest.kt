package com.hightouch.analytics.kotlin.push.internal.mobile.installation

import android.os.Build
import androidx.annotation.RequiresApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.hightouch.analytics.kotlin.push.internal.mobile.Base64Url
import com.hightouch.analytics.kotlin.push.internal.mobile.state.AndroidDurableFiles
import com.hightouch.analytics.kotlin.push.internal.mobile.state.DurableFiles
import com.hightouch.analytics.kotlin.push.internal.mobile.state.ReadResult
import com.hightouch.analytics.kotlin.push.internal.mobile.state.WriteResult
import java.io.File
import java.security.KeyStore
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 23)
@RequiresApi(23)
class KeystoreInstallationStoreTest {
    private val key = UUID.randomUUID().toString().replace("-", "")
    private val otherKey = UUID.randomUUID().toString().replace("-", "")
    private val alias = "hightouch.push.mobile.$key"
    private val path = "$key/credential.bin"
    private val credential = InstallationCredential.mint(UUID.randomUUID().toString(), "generation", 42)
    private val root = File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "test-$key")
    private val files = AndroidDurableFiles(root)
    private val store = KeystoreInstallationStore(files, key) { true }
    private val other = KeystoreInstallationStore(files, otherKey) { true }

    private fun keys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun blob() = (files.read(path) as ReadResult.Ok).value

    @Before
    fun prepare() {
        assertTrue(files.mkdir(key))
        assertTrue(files.mkdir(otherKey))
        assertTrue(store.write(credential))
    }

    @After
    fun cleanup() {
        store.delete()
        other.delete()
        root.deleteRecursively()
    }

    @Test
    fun readBackAfterRestartAndDelete() {
        val bytes = blob()
        assertEquals(1, bytes[0].toInt())
        assertEquals(12, bytes[1].toInt())
        assertNull(keys().getKey(alias, null).encoded)
        for (file in root.walk().filter { it.isFile }) {
            val text = file.readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(text.contains(credential.secret.toString(Charsets.ISO_8859_1)))
            assertFalse(text.contains(Base64Url.encode(credential.secret)))
            assertFalse(text.contains(credential.deviceId))
        }
        val restarted = KeystoreInstallationStore(files, key) { true }
        assertTrue((restarted.read() as CredentialResult.Found).credential.matches(credential))
        assertTrue(restarted.delete())
        assertEquals(ReadResult.Missing, files.read(path))
        assertNull(keys().getKey(alias, null))
        assertEquals(CredentialResult.NotFound, restarted.read())
    }

    @Test
    fun missingBlobRemovesOrphan() {
        assertTrue(files.delete(path))
        assertNotNull(keys().getKey(alias, null))
        assertEquals(CredentialResult.NotFound, store.read())
        assertNull(keys().getKey(alias, null))
    }

    @Test
    fun missingKeyNeedsReliableNegativeLookup() {
        keys().deleteEntry(alias)
        val expected = if (Build.VERSION.SDK_INT >= 31) {
            CredentialResult.Lost(LostReason.KEY_ABSENT)
        } else {
            CredentialResult.Inaccessible(InaccessibleReason.KEY_LOOKUP_NEGATIVE)
        }
        assertEquals(expected, store.read())
        assertTrue(files.read(path) is ReadResult.Ok)
    }

    @Test
    fun tamperAndEnvironmentSubstitutionAreRejected() {
        assertTrue(other.write(credential))
        val bytes = blob()
        assertTrue(files.replace("$otherKey/credential.bin", bytes) != WriteResult.Failed)
        assertEquals(CredentialResult.Lost(LostReason.AUTH_TAG), other.read())
        bytes[14] = (bytes[14].toInt() xor 1).toByte()
        assertTrue(files.replace(path, bytes) != WriteResult.Failed)
        assertEquals(CredentialResult.Lost(LostReason.AUTH_TAG), store.read())
        bytes[1] = 11
        assertTrue(files.replace(path, bytes) != WriteResult.Failed)
        assertEquals(CredentialResult.Lost(LostReason.BLOB_CORRUPT), store.read())
    }

    @Test
    fun readBackFailureRollsBackBlobAndKey() {
        assertTrue(store.delete())
        val faulty = object : DurableFiles by files {
            override fun read(path: String): ReadResult<ByteArray> =
                if (files.read(path) is ReadResult.Ok) ReadResult.Inaccessible else files.read(path)
        }
        assertFalse(KeystoreInstallationStore(faulty, key) { true }.write(credential))
        assertEquals(ReadResult.Missing, files.read(path))
        assertNull(keys().getKey(alias, null))
    }
}
