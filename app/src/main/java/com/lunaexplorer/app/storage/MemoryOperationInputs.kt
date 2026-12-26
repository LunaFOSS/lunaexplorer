package com.lunaexplorer.app.storage

import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.RetainedObjects
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.VAULT_PROVIDER_PREFIX
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

internal interface SessionInput : AutoCloseable {
    val name: String
    val mimeType: String
    val vault: String?
    val size: Long
    fun open(): InputStream
}

internal abstract class SessionOperationInputs<I : SessionInput>(
    override val id: String,
    private val label: String,
    private val isUnlocked: (String) -> Boolean = { true },
) : StorageProvider {
    private val inputs = mutableMapOf<NodeRef, I>()
    override fun concurrency(ref: NodeRef) = com.lunaexplorer.core.StorageConcurrency(
        id, com.lunaexplorer.core.StorageKind.PRIVATE, listOf(ref.key), read = true)
    private val preparing = mutableSetOf<NodeRef>()

    // The provider owns and wipes the inputs after the request settles.
    suspend fun <T> withQueuedInputs(batch: List<I>, pending: suspend () -> Set<NodeRef>,
        enqueue: suspend (List<NodeRef>) -> T): T {
        val refs = batch.map { NodeRef(id, UUID.randomUUID().toString()) }
        synchronized(this) {
            if (batch.any { it.vault?.let(isUnlocked) == false }) {
                batch.forEach { it.close() }
                locked()
            }
            refs.forEachIndexed { index, ref -> inputs[ref] = batch[index] }
            preparing.addAll(refs)
        }
        return try {
            enqueue(refs)
        } finally {
            withContext(NonCancellable) {
                synchronized(this@SessionOperationInputs) { preparing.removeAll(refs) }
                discardFinished(pending)
            }
        }
    }

    @Synchronized fun revoke(vault: String) {
        val revoked = inputs.filterValues { it.vault == vault }.keys
        for (ref in revoked) inputs.remove(ref)?.close()
    }

    suspend fun discardFinished(pending: suspend () -> Set<NodeRef>) {
        val candidates = synchronized(this) { inputs.keys - preparing }
        if (candidates.isEmpty()) return
        val retained = pending()
        synchronized(this) {
            for (ref in candidates - retained) inputs.remove(ref)?.close()
        }
    }

    private fun input(ref: NodeRef): I {
        val input = inputs[ref] ?: throw StorageException(StorageError.NOT_FOUND, "$label export input is unavailable")
        if (input.vault?.let(isUnlocked) == false) locked()
        return input
    }

    override suspend fun stat(ref: NodeRef): Entry = synchronized(this) {
        val input = input(ref)
        Entry(ref, input.name, false, size = input.size, mimeType = input.mimeType,
            capabilities = setOf(Capability.READ))
    }

    override suspend fun openRead(ref: NodeRef): InputStream {
        val stream = synchronized(this) { input(ref).open() }
        return object : InputStream() {
            private var closed = false

            private fun checkAccess() {
                if (closed) throw StorageException(StorageError.IO, "$label input is closed")
                input(ref)
            }

            override fun read(): Int = synchronized(this@SessionOperationInputs) {
                checkAccess()
                stream.read().also { checkAccess() }
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = synchronized(this@SessionOperationInputs) {
                checkAccess()
                readVaultBytes(buffer, offset, ::checkAccess) { stream.read(buffer, offset, length) }
            }

            override fun close() {
                synchronized(this@SessionOperationInputs) {
                    if (!closed) {
                        closed = true
                        stream.close()
                    }
                }
            }
        }
    }

    override suspend fun isDescendant(candidate: NodeRef, ancestor: NodeRef): Boolean = synchronized(this) {
        input(candidate)
        input(ancestor)
        candidate == ancestor
    }

    override fun list(parent: NodeRef, complete: Boolean): Flow<List<Entry>> = unsupported()
    override suspend fun create(parent: NodeRef, name: String, directory: Boolean, mimeType: String): Entry = unsupported()
    override suspend fun delete(ref: NodeRef): Unit = unsupported()
    override suspend fun rename(ref: NodeRef, name: String): Entry = unsupported()
    override suspend fun openWrite(ref: NodeRef): OutputStream = unsupported()
    override suspend fun commit(staged: NodeRef, parent: NodeRef, name: String, replace: Entry?, onRetained: RetainedObjects?): Entry = unsupported()

    private fun unsupported(): Nothing = throw StorageException(StorageError.UNSUPPORTED, "$label export inputs are read-only files")
    private fun locked(): Nothing = throw StorageException(StorageError.DISCONNECTED, "Vault locked")
}

internal open class MemoryOperationInputs(
    id: String, label: String, isUnlocked: (String) -> Boolean = { true },
) : SessionOperationInputs<MemoryOperationInputs.Input>(id, label, isUnlocked) {
    data class Input(override val name: String, override val mimeType: String,
        val bytes: ByteArray, override val vault: String?) : SessionInput {
        override val size get() = bytes.size.toLong()
        override fun open() = ByteArrayInputStream(bytes)
        override fun close() = bytes.fill(0)
    }

    suspend fun <T> withQueuedInput(name: String, mimeType: String, bytes: ByteArray, pending: suspend () -> Set<NodeRef>,
        vault: String? = null, enqueue: suspend (NodeRef) -> T): T =
        withQueuedInputs(listOf(Input(name, mimeType, bytes, vault)), pending) { enqueue(it.single()) }
}

internal class VaultSubtitleInputs(isUnlocked: (String) -> Boolean) :
    MemoryOperationInputs("${VAULT_PROVIDER_PREFIX}subtitle-inputs", "Subtitle", isUnlocked) {
    suspend fun withQueuedSubtitle(vault: String, text: String, pending: suspend () -> Set<NodeRef>,
        enqueue: suspend (NodeRef) -> Unit) =
        withQueuedInput("Subtitles", "text/plain", text.encodeToByteArray(), pending, vault, enqueue)
}
