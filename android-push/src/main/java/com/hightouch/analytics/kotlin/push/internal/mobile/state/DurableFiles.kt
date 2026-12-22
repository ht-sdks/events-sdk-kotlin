package com.hightouch.analytics.kotlin.push.internal.mobile.state

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream

internal sealed class ReadResult<out T> {
    class Ok<T>(val value: T) : ReadResult<T>()
    object Missing : ReadResult<Nothing>()
    object Corrupt : ReadResult<Nothing>()
    object Inaccessible : ReadResult<Nothing>()
}

internal enum class WriteResult { Written, Failed }

/** Paths are relative to the Mobile directory; "" names the directory itself. */
internal interface DurableFiles {
    fun read(path: String): ReadResult<ByteArray>
    fun list(path: String): ReadResult<List<String>>
    fun replace(path: String, bytes: ByteArray): WriteResult
    fun delete(path: String): Boolean
    fun mkdir(path: String): Boolean
}

internal class AndroidDurableFiles(
    private val root: File,
    private val present: (File) -> Boolean = ::stat,
) : DurableFiles {
    private fun resolve(path: String): File {
        require('\u0000' !in path)
        require(path.isEmpty() || path.split('/').none { it.isEmpty() || it == "." || it == ".." })
        val file = if (path.isEmpty()) root else File(root, path)
        require(file.canonicalFile == file.absoluteFile)
        return file
    }

    private inline fun <T> access(path: String, failure: T, action: (File) -> T): T = try {
        action(resolve(path))
    } catch (_: Exception) {
        failure
    }

    // Only a negative stat is evidence of absence. Failure to open after stat isn't.
    private inline fun <T> inspect(path: String, read: (File) -> T): ReadResult<T> =
        access(path, ReadResult.Inaccessible) { if (present(it)) ReadResult.Ok(read(it)) else ReadResult.Missing }

    override fun read(path: String): ReadResult<ByteArray> = inspect(path) {
        check(it.isFile && it.length() <= 1024 * 1024)
        it.readBytes()
    }

    override fun list(path: String) = inspect(path) { checkNotNull(it.list()).toList() }

    override fun replace(path: String, bytes: ByteArray) = access(path, WriteResult.Failed) { target ->
        require(path.isNotEmpty())
        val temp = resolve("$path.tmp")
        if (present(temp)) check(temp.isFile && temp.delete())
        check(temp.createNewFile())
        try {
            FileOutputStream(temp).use {
                it.write(bytes)
                it.fd.sync()
            }
            // Same directory: rename(2) commits the whole file or leaves the old one intact.
            check(temp.renameTo(target))
            WriteResult.Written
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    override fun delete(path: String) = access(path, false) { !present(it) || it.delete() }
    override fun mkdir(path: String) = access(path, false) { it.mkdirs() || it.isDirectory }
}

private fun stat(file: File): Boolean = try {
    Os.stat(file.path)
    true
} catch (e: ErrnoException) {
    if (e.errno != OsConstants.ENOENT) throw e
    false
}
