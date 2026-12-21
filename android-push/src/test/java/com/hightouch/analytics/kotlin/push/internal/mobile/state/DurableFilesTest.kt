package com.hightouch.analytics.kotlin.push.internal.mobile.state

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DurableFilesTest {
    @TempDir lateinit var root: File

    private val bytes = byteArrayOf(1, 2, 3)
    private val files by lazy { AndroidDurableFiles(root, File::exists) { } }

    @Test
    fun existingButUnreadableNeverMeansMissing() {
        assertEquals(ReadResult.Missing, files.list("a"))
        assertEquals(ReadResult.Missing, files.read("a/file"))
        assertTrue(files.mkdir("a"))
        assertEquals(ReadResult.Inaccessible, files.read("a"))
        File(root, "b").createNewFile()
        assertEquals(ReadResult.Inaccessible, files.list("b"))
        for (failure in listOf(FileNotFoundException(), SecurityException(), IOException())) {
            val broken = AndroidDurableFiles(root, { throw failure }) { }
            assertEquals(ReadResult.Inaccessible, broken.read("b"))
            assertEquals(ReadResult.Inaccessible, broken.list(""))
            assertFalse(broken.delete("b"))
        }
        assertTrue(File(root, "b").exists())
    }

    @Test
    fun replaceLeavesOldContentOnFailureAndReplacesInterruptedTemp() {
        assertEquals(WriteResult.Written, files.replace("file", bytes))
        assertTrue(files.mkdir("file.tmp"))
        assertEquals(WriteResult.Failed, files.replace("file", byteArrayOf(4)))
        assertArrayEquals(bytes, (files.read("file") as ReadResult.Ok).value)
        assertTrue(files.delete("file.tmp"))
        File(root, "file.tmp").writeText("interrupted")
        assertEquals(WriteResult.Written, files.replace("file", byteArrayOf(5)))
        assertEquals(listOf("file"), (files.list("") as ReadResult.Ok).value)
        assertTrue(files.rename("file", "stale"))
        assertArrayEquals(byteArrayOf(5), (files.read("stale") as ReadResult.Ok).value)
        assertFalse(files.delete(""))
        assertTrue(files.delete("stale"))
        assertTrue(files.delete("stale"))
    }

    @Test
    fun failedDirectorySyncIsCommittedAndRetriedOnNextMutation() {
        val syncs = mutableListOf<File>()
        val flaky = AndroidDurableFiles(root, File::exists) {
            syncs += it
            if (syncs.size == 1) throw IOException()
        }
        assertEquals(WriteResult.WrittenNotSynced, flaky.replace("file", bytes))
        assertArrayEquals(bytes, (flaky.read("file") as ReadResult.Ok).value)
        assertTrue(flaky.mkdir("other"))
        flaky.retryPendingSyncs()
        assertEquals(listOf(root, root, root), syncs)
    }

    @Test
    fun pathsCannotEscapeOrOpenTheLock() {
        Files.createSymbolicLink(File(root, "link").toPath(), root.toPath().parent)
        for (path in listOf("../other", "link/other", "/other", "./other", "engine.lock")) {
            assertEquals(ReadResult.Inaccessible, files.read(path))
            assertEquals(WriteResult.Failed, files.replace(path, bytes))
            assertFalse(files.mkdir(path))
            assertFalse(files.delete(path))
        }
    }
}
