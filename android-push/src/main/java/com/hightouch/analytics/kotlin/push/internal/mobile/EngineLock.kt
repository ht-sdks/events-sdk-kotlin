package com.hightouch.analytics.kotlin.push.internal.mobile

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock

/** Closing *any* descriptor for the inode releases this process's POSIX lock. */
internal object EngineLock {
    // FileLock retains its channel. A null entry is a failed, non-retryable acquisition.
    private val locks = mutableMapOf<File, FileLock?>()

    @Synchronized
    fun acquire(root: File): Boolean {
        val directory = try {
            root.canonicalFile
        } catch (_: Exception) {
            return false
        }
        if (locks.containsKey(directory)) return locks[directory]?.isValid == true

        locks[directory] = null
        return try {
            if (!directory.mkdirs() && !directory.isDirectory) return false
            val file = File(directory, "engine.lock")
            if (file.canonicalFile != file) return false
            val channel = RandomAccessFile(file, "rw").channel
            try {
                locks[directory] = channel.tryLock() ?: return false
                true
            } finally {
                if (locks[directory] == null) channel.close()
            }
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun resetForTesting() {
        for (lock in locks.values.filterNotNull()) {
            try {
                lock.release()
            } finally {
                lock.channel().close()
            }
        }
        locks.clear()
    }
}
