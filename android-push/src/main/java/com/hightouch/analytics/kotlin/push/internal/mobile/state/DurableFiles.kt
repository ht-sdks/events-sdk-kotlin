package com.hightouch.analytics.kotlin.push.internal.mobile.state

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.logging.Logger

internal sealed class ReadResult<out T> {
    class Ok<T>(val value: T) : ReadResult<T>()
    object Missing : ReadResult<Nothing>()
    object Corrupt : ReadResult<Nothing>()
    object FutureVersion : ReadResult<Nothing>()
    object Inaccessible : ReadResult<Nothing>()
}

internal enum class WriteResult { Written, Failed, WrittenNotSynced }

/** Paths are relative to the Mobile directory; "" names the directory itself. */
internal interface DurableFiles {
    fun read(path: String): ReadResult<ByteArray>
    fun list(path: String): ReadResult<List<String>>
    fun replace(path: String, bytes: ByteArray): WriteResult
    fun rename(from: String, to: String): Boolean
    fun delete(path: String): Boolean
    fun mkdir(path: String): Boolean
}

internal class AndroidDurableFiles(
    private val root: File,
    private val present: (File) -> Boolean = ::stat,
    private val sync: (File) -> Unit = ::syncDirectory,
) : DurableFiles {
    private val pendingSyncs = mutableSetOf<File>()
    private var warned = false

    private fun resolve(path: String): File {
        require(path != "engine.lock" && '\u0000' !in path)
        if (path.isNotEmpty()) {
            require(path.split('/').none { it.isEmpty() || it == "." || it == ".." })
        }
        val file = if (path.isEmpty()) root else File(root, path)
        require(file.canonicalFile == file.absoluteFile)
        return file
    }

    private inline fun <T> inspect(path: String, read: (File) -> T): ReadResult<T> = try {
        val file = resolve(path)
        // Only a negative stat is evidence of absence. Failure to open after stat isn't.
        if (!present(file)) ReadResult.Missing else ReadResult.Ok(read(file))
    } catch (_: Exception) {
        ReadResult.Inaccessible
    }

    override fun read(path: String): ReadResult<ByteArray> = inspect(path) {
        // Even the largest record is ~130 KiB. Don't allocate unbounded memory on corruption.
        if (!it.isFile || it.length() > 1024 * 1024) throw IOException()
        it.readBytes()
    }

    override fun list(path: String): ReadResult<List<String>> = inspect(path) {
        it.list()?.toList() ?: throw IOException()
    }

    override fun replace(path: String, bytes: ByteArray): WriteResult {
        retryPendingSyncs()
        val directory = try {
            require(path.isNotEmpty())
            val target = resolve(path)
            val temp = resolve("$path.tmp")
            val parent = requireNotNull(target.parentFile)
            if (present(temp) && (!temp.isFile || !temp.delete())) return WriteResult.Failed
            if (!temp.createNewFile()) return WriteResult.Failed
            try {
                FileOutputStream(temp).use {
                    it.write(bytes)
                    it.fd.sync()
                }
                // Same directory: Android implements renameTo with a single rename(2).
                if (!temp.renameTo(target)) throw IOException()
            } catch (e: Exception) {
                temp.delete()
                throw e
            }
            parent
        } catch (_: Exception) {
            return WriteResult.Failed
        }
        // The old file is gone. A failure here must never be treated as a failed replace.
        return if (syncOrDefer(directory)) WriteResult.Written else WriteResult.WrittenNotSynced
    }

    override fun rename(from: String, to: String): Boolean = mutate {
        require(from.isNotEmpty() && to.isNotEmpty())
        val source = resolve(from)
        val target = resolve(to)
        if (!source.renameTo(target)) return@mutate false
        syncOrDefer(target.parentFile!!)
        if (source.parentFile != target.parentFile) syncOrDefer(source.parentFile!!)
        true
    }

    override fun delete(path: String): Boolean = mutate {
        val file = resolve(path)
        if (!present(file)) return@mutate true
        if (!file.delete()) return@mutate false
        synchronized(pendingSyncs) { pendingSyncs.remove(file) }
        syncOrDefer(file.parentFile!!)
        true
    }

    override fun mkdir(path: String): Boolean = mutate {
        val file = resolve(path)
        if (!file.mkdirs()) return@mutate file.isDirectory
        syncOrDefer(file.parentFile!!)
        true
    }

    private inline fun mutate(operation: () -> Boolean): Boolean = try {
        retryPendingSyncs()
        operation()
    } catch (_: Exception) {
        false
    }

    fun retryPendingSyncs() {
        val pending = synchronized(pendingSyncs) { pendingSyncs.toList() }
        for (dir in pending) syncOrDefer(dir)
    }

    private fun syncOrDefer(directory: File): Boolean = try {
        sync(directory)
        synchronized(pendingSyncs) { pendingSyncs.remove(directory) }
        true
    } catch (_: Exception) {
        synchronized(pendingSyncs) {
            pendingSyncs.add(directory)
            if (!warned) {
                warned = true
                Logger.getLogger("HightouchPush").warning("Mobile directory sync failed; will retry")
            }
        }
        false
    }
}

private fun stat(file: File): Boolean = try {
    Os.stat(file.path)
    true
} catch (e: ErrnoException) {
    if (e.errno != OsConstants.ENOENT) throw e
    false
}

private fun syncDirectory(dir: File) {
    val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
    try {
        Os.fsync(fd)
    } catch (e: ErrnoException) {
        if (e.errno != OsConstants.EINVAL) throw e
    } finally {
        Os.close(fd)
    }
}
