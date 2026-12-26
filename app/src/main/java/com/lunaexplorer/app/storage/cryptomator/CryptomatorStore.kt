package com.lunaexplorer.app.storage.cryptomator

import com.lunaexplorer.core.AbortableOutput
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageFailureDetail.Delete
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException

internal data class CipherEntry(
    val name: String, val directory: Boolean, val size: Long?, val modified: Long?, val version: String? = null,
)

internal fun deleteConflict(reason: Delete): Nothing =
    throw StorageException(StorageError.CONFLICT, "Vault deletion stopped", detail = reason)

internal abstract class VaultOutputStream : OutputStream(), AbortableOutput

// One failing close must not skip revoking the other active file handles.
internal class VaultRevocation {
    private var failure: Exception? = null

    fun release(action: () -> Unit) {
        try { action() }
        catch (cancelled: CancellationException) { failure = cancelled }
        catch (_: Exception) {
            if (failure == null) failure = StorageException(StorageError.IO, "Vault resource cleanup failed")
        }
    }

    fun finish() { failure?.let { throw it } }
}

internal interface CryptomatorStore : AutoCloseable {
    val writable: Boolean
    // Opt in only when distinct leaves can be streamed and conditionally deleted concurrently.
    val parallelFiles: Boolean get() = false
    // Keep multi-object metadata changes coherent. Committed mutations have already changed the destination.
    fun <T> finishMutation(committed: Boolean = false, action: () -> T): T = action()
    val atomicReplace: Boolean get() = true
    val movable: Boolean
    val movableDirectories: Boolean get() = movable
    val stageWrappers: Boolean get() = movableDirectories
    fun list(path: String): List<CipherEntry>
    fun listFolder(path: String): List<CipherEntry> {
        if (stat(path)?.directory != true) throw StorageException(StorageError.NOT_FOUND, "Vault folder unavailable")
        return list(path)
    }
    fun listDeletionContents(path: String): List<CipherEntry> = listFolder(path)
    fun stat(path: String): CipherEntry?
    fun read(path: String, offset: Long = 0, length: Long? = null, expectedVersion: String? = null): InputStream
    fun readWhole(path: String, size: Long, expectedVersion: String?): InputStream = read(path, 0L, size, expectedVersion)
    fun mkdir(path: String)
    fun write(path: String, replace: Boolean, expectedVersion: String? = null): VaultOutputStream
    fun writeCreated(path: String, expectedVersion: String?, initialCiphertext: ByteArray): VaultOutputStream {
        if (expectedVersion == null) throw StorageException(StorageError.CONFLICT, "Vault file version unavailable")
        return write(path, true, expectedVersion)
    }
    /** The wrapper and its separately stored contents must both pass inspection before any marker is removed. */
    fun withDeletionLocks(wrapper: String, content: String?, action: () -> Unit) = action()
    fun delete(path: String, directory: Boolean, expectedVersion: String? = null)
    fun move(from: String, to: String, directory: Boolean = false)
}
