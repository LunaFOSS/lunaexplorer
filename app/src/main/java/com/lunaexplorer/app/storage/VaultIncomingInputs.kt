package com.lunaexplorer.app.storage

import com.lunaexplorer.app.storage.lunacrypt.LunaCryptWriteBuffer
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.ExpectedOperationSource
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.VAULT_PROVIDER_PREFIX
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream

internal class VaultIncomingInputs(
    private val directory: File,
    private val incoming: IncomingStorageProvider,
    private val unlocked: (String) -> Boolean,
) : SessionOperationInputs<VaultIncomingInputs.Input>("${VAULT_PROVIDER_PREFIX}incoming-inputs", "Shared file", unlocked) {
    suspend fun withQueuedCopies(entries: List<Entry>, vault: String, pending: suspend () -> Set<NodeRef>,
        verify: Boolean = false, enqueue: suspend (List<ExpectedOperationSource>) -> Unit) = withContext(Dispatchers.IO) {
        require(entries.isNotEmpty() && entries.all { !it.directory && it.ref.provider == incoming.id })
        val inputs = entries.map { Input(it.name, it.mimeType, vault) }
        // Register before reading the sender so locking the vault also revokes unfinished copies.
        withQueuedInputs(inputs, pending) { refs ->
            val sources = entries.mapIndexed { index, entry ->
                ensureActive()
                check(unlocked(vault)) { "Vault locked" }
                val input = inputs[index]
                val hash = incoming.prepareInput(entry.size, verify, { incoming.openRead(entry.ref) },
                    { input.start(directory) }, { input.size })
                ExpectedOperationSource(stat(refs[index])).copy(sha256 = hash)
            }
            ensureActive()
            check(unlocked(vault)) { "Vault locked" }
            enqueue(sources)
        }
    }

    class Input(override val name: String, override val mimeType: String, override val vault: String) : SessionInput {
        private var scratch: LunaCryptWriteBuffer? = null
        private var closed = false
        private var reading = false
        override val size get() = active().size

        private fun active() = checkNotNull(scratch) { "Vault locked" }

        @Synchronized fun start(directory: File): OutputStream {
            check(!closed && scratch == null) { "Vault locked" }
            scratch = LunaCryptWriteBuffer(directory)
            return object : OutputStream() {
                override fun write(value: Int) = write(byteArrayOf(value.toByte()))
                override fun write(bytes: ByteArray, offset: Int, length: Int) = synchronized(this@Input) {
                    active().write(bytes, offset, length)
                }
                override fun close() = synchronized(this@Input) { active().finishWriting() }
            }
        }

        // The encrypted scratch file has one cursor. Conflict retries reopen it from the beginning.
        @Synchronized override fun open(): InputStream {
            check(!reading) { "Shared file is already being read" }
            val reader = active().input {}
            reading = true
            return object : FilterInputStream(reader) {
                override fun close() {
                    synchronized(this@Input) { reading = false }
                    super.close()
                }
            }
        }

        @Synchronized override fun close() {
            closed = true
            runCatching { scratch?.close() }
            scratch = null
        }
    }
}
