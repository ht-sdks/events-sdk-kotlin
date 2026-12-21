package com.hightouch.analytics.kotlin.push.internal.mobile

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException

/** Closing *any* descriptor for the inode releases this process's POSIX lock. */
internal object EngineLock {
    enum class Result { ACQUIRED, CONTENDED, IO_ERROR }

    private class Entry(val channel: FileChannel) {
        var lock: FileLock? = null
        var contended = false
    }

    private val locks = mutableMapOf<File, Entry>()

    fun acquire(root: File): Boolean = tryAcquire(root) == Result.ACQUIRED

    fun tryAcquire(root: File): Result = tryAcquire(root) { it.tryLock() }

    @Synchronized
    internal fun tryAcquire(root: File, attempt: (FileChannel) -> FileLock?): Result {
        return try {
            val directory = root.canonicalFile
            // Failed opens can retry. Once opened, even a failed tryLock must reuse this channel.
            val entry = locks.getOrPut(directory) {
                if (!directory.mkdirs() && !directory.isDirectory) return Result.IO_ERROR
                val file = File(directory, "engine.lock")
                if (file.canonicalFile != file) return Result.IO_ERROR
                Entry(RandomAccessFile(file, "rw").channel)
            }
            if (entry.contended) return Result.CONTENDED
            entry.lock?.let { return if (it.isValid) Result.ACQUIRED else Result.IO_ERROR }
            entry.lock = try {
                attempt(entry.channel)
            } catch (_: OverlappingFileLockException) {
                null
            }
            entry.contended = entry.lock == null
            if (entry.contended) Result.CONTENDED else Result.ACQUIRED
        } catch (_: Exception) {
            Result.IO_ERROR
        }
    }

    @Synchronized
    fun resetForTesting() {
        for (entry in locks.values) {
            try {
                entry.lock?.release()
            } finally {
                entry.channel.close()
            }
        }
        locks.clear()
    }
}
