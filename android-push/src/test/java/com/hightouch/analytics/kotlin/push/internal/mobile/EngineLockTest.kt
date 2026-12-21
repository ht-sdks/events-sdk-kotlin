package com.hightouch.analytics.kotlin.push.internal.mobile

import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class EngineLockTest {
    @AfterEach
    fun reset() = EngineLock.resetForTesting()

    @Test
    fun repeatedInitializationReusesLockAcrossEquivalentPaths(@TempDir dir: File) {
        val root = File(dir, "hightouch/mobile")
        assertTrue(EngineLock.acquire(root))
        assertTrue(File(root, "engine.lock").isFile)
        assertTrue(EngineLock.acquire(File(root, "../mobile")))
        assertTrue(EngineLock.acquire(File(dir, "another")))
        EngineLock.resetForTesting()
        assertTrue(EngineLock.acquire(root))
    }

    @Test
    fun failedOpenCanRetryWithoutProcessReset(@TempDir dir: File) {
        val blocked = File(dir, "engine.lock")
        assertTrue(blocked.mkdir())
        assertSame(EngineLock.Result.IO_ERROR, EngineLock.tryAcquire(dir))
        assertFalse(EngineLock.acquire(dir))
        assertTrue(blocked.delete())
        assertSame(EngineLock.Result.ACQUIRED, EngineLock.tryAcquire(dir))
        assertTrue(blocked.isFile)
    }

    @Test
    fun transientLockFailureRetriesOnOriginalChannelOnly(@TempDir dir: File) {
        lateinit var original: FileChannel
        val failed = EngineLock.tryAcquire(dir) {
            original = it
            throw IOException()
        }
        assertSame(EngineLock.Result.IO_ERROR, failed)
        val retry = EngineLock.tryAcquire(File(dir, ".")) {
            assertSame(original, it)
            it.tryLock()
        }
        assertSame(EngineLock.Result.ACQUIRED, retry)
        assertSame(EngineLock.Result.ACQUIRED, EngineLock.tryAcquire(dir) { error("Already locked") })
        assertTrue(original.isOpen)
        assertTrue(EngineLock.acquire(dir))
    }

    @Test
    fun onlyContentionDisablesEngineUntilProcessReset(@TempDir dir: File) {
        for (overlap in listOf(false, true)) {
            val result = EngineLock.tryAcquire(dir) {
                if (overlap) throw OverlappingFileLockException()
                null
            }
            assertSame(EngineLock.Result.CONTENDED, result)
            assertSame(EngineLock.Result.CONTENDED, EngineLock.tryAcquire(dir))
            assertFalse(EngineLock.acquire(dir))
            EngineLock.resetForTesting()
        }
        assertTrue(EngineLock.acquire(dir))
    }
}
