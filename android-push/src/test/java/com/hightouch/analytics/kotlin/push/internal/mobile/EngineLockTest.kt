package com.hightouch.analytics.kotlin.push.internal.mobile

import java.io.File
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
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
    fun failedLockDisablesEngineUntilProcessReset(@TempDir dir: File) {
        val blocked = File(dir, "engine.lock")
        assertTrue(blocked.mkdir())
        assertFalse(EngineLock.acquire(dir))
        assertTrue(blocked.delete())
        assertFalse(EngineLock.acquire(dir))
        assertFalse(blocked.exists())
        EngineLock.resetForTesting()
        assertTrue(EngineLock.acquire(dir))
    }
}
