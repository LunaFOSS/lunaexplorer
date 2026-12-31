package com.lunaexplorer.app.storage

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.lunaexplorer.core.BudgetedReads
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.ReadBudget
import com.lunaexplorer.core.PathAddressable
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

internal class ViewerInput private constructor(val file: File, private val original: BasicFileAttributes?) : Closeable {
    val temporary get() = original == null

    fun checkUnchanged() {
        val before = original ?: return
        val current = attributes(file)
        if (!current.isRegularFile || before.fileKey() != current.fileKey() || before.size() != current.size() ||
            before.lastModifiedTime() != current.lastModifiedTime()) {
            throw StorageException(StorageError.CONFLICT, "The file changed while it was open. Reopen it to continue.")
        }
    }

    override fun close() {
        if (temporary) file.delete()
    }

    companion object {
        fun borrowed(file: File) = ViewerInput(file, attributes(file))
        fun owned(file: File) = ViewerInput(file, null)
        private fun attributes(file: File) =
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

        fun direct(provider: StorageProvider, entry: Entry, limit: Long, tooLarge: String): ViewerInput? {
            if (entry.ref.isVaultEntry || entry.directory || entry.link || Capability.READ !in entry.capabilities) return null
            val path = (provider as? PathAddressable)?.pathOf(entry.ref) ?: return null
            val file = File(path)
            val snapshot = attributes(file)
            if (!snapshot.isRegularFile || !file.canRead()) return null
            if (snapshot.size() > limit) throw StorageException(StorageError.UNSUPPORTED, tooLarge)
            return ViewerInput(file, snapshot)
        }
    }
}

internal object ViewerFiles {
    suspend fun vaultPdf(provider: StorageProvider, entry: Entry, limit: Long = ReadingDocument.MAX_FILE_BYTES,
        budget: ReadBudget? = null, checkCancelled: () -> Unit = {}): ParcelFileDescriptor {
        if (Build.VERSION.SDK_INT < 30) throw StorageException(StorageError.UNSUPPORTED, "Vault PDFs need Android 11 or later")
        if ((entry.size ?: 0) > limit) throw StorageException(StorageError.UNSUPPORTED, "This PDF is too large to open in memory")
        val fd = Os.memfd_create("luna-pdf", OsConstants.MFD_CLOEXEC)
        try {
            val source = if (budget == null) provider.openRead(entry.ref) else
                (provider as? BudgetedReads)?.openRead(entry.ref, budget)
                    ?: throw StorageException(StorageError.UNSUPPORTED, "This storage cannot limit preview downloads")
            source.use { input ->
                val buffer = ByteArray(128 * 1024)
                var total = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    checkCancelled()
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(count > 0) { "The PDF stopped returning bytes" }
                    total += count
                    if (total > limit) throw StorageException(StorageError.UNSUPPORTED, "This PDF is too large to open in memory")
                    var position = 0
                    while (position < count) {
                        val written = Os.write(fd, buffer, position, count - position)
                        check(written > 0) { "The PDF could not be buffered" }
                        position += written
                    }
                }
            }
            Os.lseek(fd, 0, OsConstants.SEEK_SET)
            return ParcelFileDescriptor.dup(fd)
        } finally {
            Os.close(fd)
        }
    }

    suspend fun stage(cacheDir: File, provider: StorageProvider, entry: Entry, limit: Long, tooLarge: String = TOO_LARGE,
        budget: ReadBudget? = null, beforeCopy: suspend () -> Unit = {}): Result<File> {
        var staged: File? = null
        return try {
            Result.success(withContext(Dispatchers.IO) {
                if (entry.ref.isVaultEntry) throw StorageException(StorageError.UNSUPPORTED, "This viewer needs a temporary file outside the vault")
                require(limit > 0)
                if ((entry.size ?: 0) > limit) throw StorageException(StorageError.UNSUPPORTED, tooLarge)
                if (budget != null && provider !is BudgetedReads) {
                    throw StorageException(StorageError.UNSUPPORTED, "This storage cannot limit preview downloads")
                }
                beforeCopy()
                currentCoroutineContext().ensureActive()
                val directory = File(cacheDir, "viewers")
                check(directory.isDirectory || directory.mkdirs()) { "The document cache could not be created" }
                // A viewer deletes its own copy; one here for a day was left by a process that died.
                val stale = System.currentTimeMillis() - STALE_MILLIS
                directory.listFiles()?.forEach { if (it.lastModified() < stale) it.delete() }
                val file = File.createTempFile("document-", ".${entry.name.substringAfterLast('.', "bin")}", directory)
                staged = file
                val source = if (budget == null) provider.openRead(entry.ref) else
                    (provider as BudgetedReads).openRead(entry.ref, budget)
                source.use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(128 * 1024)
                        var total = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) throw StorageException(StorageError.IO, "The document stopped returning bytes")
                            total += read
                            if (total > limit) throw StorageException(StorageError.UNSUPPORTED, tooLarge)
                            output.write(buffer, 0, read)
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                file
            })
        } catch (error: Exception) {
            withContext(NonCancellable + Dispatchers.IO) { staged?.delete() }
            if (error is CancellationException) throw error
            Result.failure(error)
        }
    }

    const val TOO_LARGE = "This document is too large for the built-in viewer. Open it with another app."
    private const val STALE_MILLIS = 24 * 60 * 60 * 1000L
}
