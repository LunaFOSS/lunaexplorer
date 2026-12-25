package com.lunaexplorer.app.storage.cryptomator

import com.lunaexplorer.app.storage.MountedFileVault
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.core.*
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URLConnection
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

internal class CryptomatorStorageProvider private constructor(
    private val store: CryptomatorStore,
    private val volume: CryptomatorVolume,
    override val defaultVaultTitle: String,
    override val backingDirectory: File?,
    override val remoteBookmark: Destination.RemoteVault?,
) : MountedFileVault, BudgetedReads, CheckedDeletion {
    companion object {
        fun open(store: CryptomatorStore, password: ByteArray, create: Boolean, title: String, backing: File?,
            bookmark: Destination.RemoteVault? = null) =
            CryptomatorStorageProvider(store, CryptomatorVolume.open(store, password, create), title, backing, bookmark)
    }

    override val id = "$VAULT_PROVIDER_PREFIX${UUID.randomUUID()}"
    override val features = buildSet {
        add(Feature.STABLE_KEYS)
        add(Feature.RANGE_READ)
        if (backingDirectory == null) add(Feature.NETWORK)
        if (backingDirectory != null || !store.atomicReplace) add(Feature.UNGUARDED_REPLACE)
    }
    override val configName = VAULT_FILE
    override val vaultKind = remoteBookmark?.kind ?: VaultKind.CRYPTOMATOR
    @Volatile override var rememberedTitle: String? = null
    override val vaultSettingsId = volume.settingsId
    @Volatile override var accessAllowed: () -> Boolean = { true }
    @Volatile private var closed = false
    override val acceptsOperations: Boolean get() = !closed && accessAllowed()
    private val guard = Any()
    private val root = NodeRef(id, "root")
    private data class Child(val parent: NodeRef, val name: String)
    private val refs = mutableMapOf<Child, NodeRef>()
    private val locations = mutableMapOf<NodeRef, Child>()
    private val nodes = mutableMapOf(root to volume.root)
    private val createdFiles = mutableMapOf<NodeRef, CreatedVaultNode>()
    private val readers = mutableSetOf<Closeable>()
    private val writers = mutableMapOf<NodeRef, VaultOutputStream>()

    // The browser's node cache can be refreshed while a journal entry is being written.
    // Keep the operation's directory identities and a bounded set of versioned leaves separate.
    private class Deletion(val owner: CryptomatorStorageProvider) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Deletion>
        val locks = (owner.store as? WebDavVaultStore)?.DeletionLocks()
        val originals = mutableMapOf<NodeRef, CryptomatorNode>()

        fun remember(ref: NodeRef, node: CryptomatorNode) {
            val previous = originals[ref]
            if (previous != null) {
                if (previous.path != node.path || previous.dirId != node.dirId || previous.payload != node.payload)
                    deleteConflict(StorageFailureDetail.Delete.REPLACED)
                if (previous.version != null && previous.version != node.version)
                    deleteConflict(StorageFailureDetail.Delete.CHANGED)
            } else if (node.directory || (node.version != null && node.path == node.payload && originals.size < 16_384)) {
                originals[ref] = node
            }
        }
    }

    private fun CoroutineContext.deletion() = this[Deletion]?.takeIf { it.owner === this@CryptomatorStorageProvider }

    override suspend fun withDeletionScope(action: suspend () -> Unit) {
        val deletion = Deletion(this)
        try {
            withContext(deletion) { action() }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                synchronized(guard) {
                    deletion.originals.clear()
                    deletion.locks?.close()
                }
            }
        }
    }

    private fun checkAccess() {
        if (!acceptsOperations) throw StorageException(StorageError.DISCONNECTED, "Vault locked")
    }
    private inline fun <T> access(action: () -> T): T = synchronized(guard) {
        checkAccess()
        action().also { checkAccess() }
    }
    private suspend fun <T> io(action: () -> T): T = withContext(Dispatchers.IO) { access(action) }

    override suspend fun configContents() = io { volume.config }
    override suspend fun passwordConfig() = io { cryptomatorPasswordConfig(volume.config, volume.keyFileDigest) }
    fun adoptVerifiedRemoteConnection(candidate: CryptomatorStorageProvider) {
        require(candidate !== this && remoteBookmark != null && remoteBookmark.sameAs(requireNotNull(candidate.remoteBookmark)) &&
            store is RemoteVaultStore && candidate.store is RemoteVaultStore)
        store.adoptVerifiedConnection(candidate.store)
    }
    override suspend fun roots(): List<StorageRoot> =
        if (acceptsOperations) listOf(StorageRoot(root, vaultTitle, readOnly = !store.writable)) else emptyList()

    override suspend fun lockAll() = withContext(Dispatchers.IO) {
        closed = true
        rememberedTitle = null
        try {
            // Cancelling a pending HTTP read releases the thread holding the volume guard.
            if (backingDirectory == null) store.close()
        } finally {
            synchronized(guard) {
                try {
                    for (reader in readers.toList()) try { reader.close() } catch (_: java.io.IOException) { }
                    for (writer in writers.values) try { writer.abort() } catch (_: java.io.IOException) { }
                } finally {
                    readers.clear()
                    writers.clear()
                    createdFiles.clear()
                    locations.clear()
                    refs.clear()
                    nodes.clear()
                    volume.close()
                }
            }
        }
    }

    private fun missing(): Nothing = throw StorageException(StorageError.NOT_FOUND, "Vault item unavailable")

    private fun fresh(ref: NodeRef, folder: Boolean = false): CryptomatorNode {
        val path = ArrayDeque<NodeRef>()
        var at = ref
        while (at != root) {
            val location = locations[at] ?: missing()
            path.addFirst(at)
            at = location.parent
        }
        var node = volume.root
        val ancestors = mutableSetOf("")
        for (part in path) {
            val name = locations.getValue(part).name
            node = if (backingDirectory == null && (part != ref || folder)) volume.folderChild(node, name)
                else volume.child(node, name) ?: missing()
            if (node.dirId != null && !ancestors.add(requireNotNull(node.dirId)))
                throw StorageException(StorageError.IO, "Cyclic vault directory")
            nodes[part] = node
        }
        return node
    }

    private fun record(parent: NodeRef, node: CryptomatorNode): Entry {
        if (node.dirId != null) {
            var ancestor: NodeRef? = parent
            while (ancestor != null) {
                if (nodes[ancestor]?.dirId == node.dirId) throw StorageException(StorageError.IO, "Cyclic vault directory")
                ancestor = locations[ancestor]?.parent
            }
        }
        val ref = refFor(Child(parent, node.name))
        nodes[ref] = node
        return entry(ref, node)
    }

    private fun refFor(location: Child): NodeRef = refs.getOrPut(location) {
        NodeRef(id, UUID.randomUUID().toString()).also { locations[it] = location }
    }

    private fun entry(ref: NodeRef, node: CryptomatorNode): Entry {
        val name = if (ref == root) vaultTitle else node.name
        val capabilities = if (node.unavailable) emptySet() else buildSet {
            if (node.directory) add(Capability.LIST) else if (!node.link) add(Capability.READ)
            if (store.writable) {
                if (node.directory) {
                    add(Capability.CREATE)
                    add(if (store.atomicReplace) Capability.ATOMIC_REPLACE else Capability.REPLACE)
                } else if (!node.link) add(Capability.WRITE)
                if (ref != root) {
                    add(Capability.DELETE)
                    if (store.movable) add(Capability.RENAME)
                }
            }
        }
        return Entry(ref, name, node.directory, node.size, node.modified,
            if (node.directory) "vnd.android.document/directory" else URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream",
            capabilities, link = node.link, version = node.version)
    }

    override suspend fun stat(ref: NodeRef) = io { entry(ref, fresh(ref)) }
    override suspend fun parentOf(ref: NodeRef) = io { if (ref == root) null else (locations[ref] ?: missing()).parent }

    override fun list(parent: NodeRef, complete: Boolean) = listing(parent, complete, deleting = false)
    override fun listForDeletion(parent: Entry) = listing(parent.ref, complete = true, deleting = true)

    private fun listing(parent: NodeRef, complete: Boolean, deleting: Boolean) = flow {
        val caller = currentCoroutineContext()
        val deletion = if (deleting) caller.deletion() else null
        val browseRemote = backingDirectory == null && !complete
        val batches = access {
            deletion?.locks?.close()
            val directory = fresh(parent, folder = true)
            deletion?.remember(parent, directory)
            val rows = volume.listBatches(directory, browsing = !complete, browseRemote = browseRemote,
                deleting = deleting) { caller.ensureActive() }
                .map { batch -> batch.map { node ->
                    record(parent, node).also { deletion?.remember(it.ref, node) }
                } }
            // Deletion checks the entire listing before mutating, so it can report batches as they decode.
            if (browseRemote || deleting) rows.iterator() else rows.toList().iterator()
        }
        while (true) {
            val batch = access { if (batches.hasNext()) batches.next() else null } ?: break
            emit(batch)
        }
    }.flowOn(Dispatchers.IO).buffer(0)

    override suspend fun child(parent: NodeRef, name: String) = io {
        volume.child(fresh(parent, folder = true), name)?.let { record(parent, it) }
    }

    override suspend fun create(parent: NodeRef, name: String, directory: Boolean, mimeType: String) = io {
        val created = volume.create(fresh(parent, folder = true), name, directory)
        record(parent, created.node).also { if (!directory) createdFiles[it.ref] = created }
    }

    private fun under(candidate: NodeRef, ancestor: NodeRef): Boolean {
        var at = candidate
        while (at != ancestor) {
            if (at == root) return false
            at = (locations[at] ?: missing()).parent
        }
        return true
    }

    override suspend fun isDescendant(candidate: NodeRef, ancestor: NodeRef) = io {
        if (ancestor !in nodes || candidate !in nodes) missing()
        under(candidate, ancestor)
    }

    private fun requireMutable(ref: NodeRef) {
        if (ref == root) throw StorageException(StorageError.UNSUPPORTED, "Cannot change a vault root")
        if (writers.keys.any { under(it, ref) }) throw StorageException(StorageError.CONFLICT, "Vault file is being written",
            detail = StorageFailureDetail.Delete.BUSY)
    }

    private fun mutable(ref: NodeRef): CryptomatorNode {
        requireMutable(ref)
        return fresh(ref)
    }

    private fun move(ref: NodeRef, parent: NodeRef, name: String): Entry {
        val node = mutable(ref)
        if (under(parent, ref)) throw StorageException(StorageError.CONFLICT, "Cannot move a folder into itself")
        return record(parent, volume.rename(node, fresh(parent, folder = true), name)).also { createdFiles.remove(ref) }
    }

    override suspend fun rename(ref: NodeRef, name: String) = io { move(ref, (locations[ref] ?: missing()).parent, name) }
    override suspend fun relocate(ref: NodeRef, parent: NodeRef, name: String): Entry? = io {
        if (store.movable) move(ref, parent, name) else null
    }

    override suspend fun commit(staged: NodeRef, parent: NodeRef, name: String, replace: Entry?, onRetained: RetainedObjects?): Entry {
        if (replace == null) return io { move(staged, parent, name) }
        val backupName = if (store.atomicReplace) null else ".luna-replaced-${UUID.randomUUID()}.backup"
        val backup = backupName?.let { io { refFor(Child(parent, it)) } }
        if (backup != null) onRetained?.invoke(backup, "Reserved vault backup")
        var leftover: NodeRef? = null
        val published = io {
            val stage = mutable(staged)
            val folder = fresh(parent, folder = true)
            val current = volume.child(folder, name)
            if (current == null || current.version == null || current.version != replace.version ||
                refs[Child(parent, name)] != replace.ref || staged == replace.ref) {
                throw StorageException(StorageError.CONFLICT, "Destination changed")
            }
            if (current.directory || current.link || stage.directory || stage.link) {
                throw StorageException(StorageError.UNSUPPORTED, "Only regular files can be replaced")
            }
            if (backupName == null) {
                volume.replace(stage, current)
                try { volume.delete(stage) } catch (_: java.io.IOException) { leftover = staged }
                record(parent, volume.child(folder, name) ?: missing())
            } else {
                val previous = volume.rename(current, folder, backupName)
                if (previous.version != current.version) {
                    throw StorageException(StorageError.CONFLICT, "Destination changed. Inspect the vault backup.")
                }
                val result = try { volume.rename(stage, folder, name) } catch (error: StorageException) {
                    // A lost reply can mean publication succeeded. Restore only after a definite rejection.
                    if (error.reason in setOf(StorageError.CONFLICT, StorageError.PERMISSION, StorageError.NO_SPACE) &&
                        volume.child(folder, name) == null && volume.child(folder, backupName)?.version == previous.version) {
                        volume.rename(previous, folder, name)
                    }
                    throw error
                }
                try {
                    if (volume.child(folder, backupName)?.version == previous.version) volume.delete(previous)
                    else leftover = backup
                } catch (_: java.io.IOException) { leftover = backup }
                record(parent, result)
            }
        }
        leftover?.let { retained ->
            if (onRetained == null) throw StorageException(StorageError.IO, "Vault file published. Inspect the retained file.")
            onRetained(retained, "Vault file published. Previous or staged file retained.")
        }
        return published
    }

    override suspend fun delete(ref: NodeRef) = io {
        volume.delete(mutable(ref))
        createdFiles.remove(ref)
        Unit
    }

    override suspend fun statForDeletion(ref: NodeRef): Entry {
        val deletion = currentCoroutineContext().deletion()
        return io {
            deletion?.locks?.close()
            val node = mutable(ref)
            volume.checkDeletion(node)
            deletion?.remember(ref, node)
            val parent = locations.getValue(ref).parent
            deletion?.remember(parent, nodes.getValue(parent))
            entry(ref, node)
        }
    }

    override suspend fun deleteChecked(entry: Entry) {
        val caller = currentCoroutineContext()
        val deletion = caller.deletion()
        val ref = entry.ref
        io {
            requireMutable(ref)
            val original = deletion?.originals?.get(ref)
            val parent = locations.getValue(ref).parent
            val node = if (original != null && original.version != null && original.path == original.payload) {
                // All stores check the expected file version as part of delete. Re-resolve the
                // parent mapping, but don't fetch the same leaf metadata a second time.
                fresh(parent, folder = true)
                original
            } else fresh(ref)
            // Even without a strong file version, the containing directory ID must still match.
            deletion?.remember(parent, nodes.getValue(parent))
            volume.checkDeletion(node)
            deletion?.remember(ref, node)
            entry.requireSameForDeletion(entry(ref, node))
            caller.ensureActive()
            val locks = deletion?.locks
            if (locks != null && node.path == node.payload) {
                locks.withFileLock(node.path) {
                    caller.ensureActive()
                    volume.delete(node)
                }
            } else {
                locks?.close()
                caller.ensureActive()
                volume.delete(node)
            }
            deletion?.originals?.remove(ref)
            createdFiles.remove(ref)
        }
    }

    override suspend fun openWrite(ref: NodeRef): OutputStream = io {
        val node = fresh(ref)
        val created = createdFiles.remove(ref)
        if (created == null || !created.matches(node) || ref in writers) {
            throw StorageException(StorageError.CONFLICT, "Vault file changed before writing")
        }
        val sink = volume.write(created.node, requireNotNull(created.initialCiphertext))
        writers[ref] = sink
        object : OutputStream() {
            override fun write(b: Int) = access { sink.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) = access { sink.write(b, off, len) }
            override fun close() = synchronized(guard) {
                if (writers.remove(ref, sink)) {
                    if (!acceptsOperations) { sink.abort(); throw ClosedChannelException() }
                    sink.close()
                }
            }
        }
    }

    private inner class VaultReader(private val node: CryptomatorNode, private val budget: ReadBudget?) : InputStream() {
        private var input: CryptomatorInput? = null
        private var at = 0L
        @Volatile private var open = true

        fun isOpen() = open && acceptsOperations

        private fun checkOpen() {
            checkAccess()
            if (!open) throw ClosedChannelException()
        }

        fun openInput() = input ?: volume.read(node, at, budget).also { input = it }

        @Synchronized fun position(): Long { checkOpen(); return at }

        @Synchronized fun position(newPosition: Long) {
            checkOpen()
            require(newPosition >= 0)
            if (at != newPosition) input?.seek(newPosition)
            at = newPosition
        }

        override fun read(): Int {
            val byte = ByteArray(1)
            try { return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 0xff }
            finally { byte.fill(0) }
        }

        @Synchronized override fun read(bytes: ByteArray, off: Int, len: Int): Int {
            checkOpen()
            require(off >= 0 && len >= 0 && off <= bytes.size - len)
            if (len == 0) return 0
            val size = node.size
            if (size != null && (at > size || at == size && input != null)) return -1
            // Even an empty staged file must authenticate its header during verification.
            val source = openInput()
            if (at == size) return -1
            val n = source.read(bytes, off, len)
            checkOpen()
            if (n < 0 && size != null && at < size) throw StorageException(StorageError.IO, "Vault file changed while reading")
            if (n > 0) at += n
            return n
        }

        override fun close() {
            try {
                synchronized(this) {
                    open = false
                    input?.close()
                    input = null
                }
            } finally { synchronized(guard) { readers.remove(this) } }
        }
    }

    private fun readNode(ref: NodeRef, budget: ReadBudget?): CryptomatorNode {
        // A preview uses listing metadata so that opening its handle cannot spend unbudgeted bytes.
        val node = if (budget != null) nodes[ref] ?: missing() else fresh(ref)
        if (node.unavailable) invalidVault()
        if (node.directory || node.link) unsupportedVault()
        return node
    }

    private suspend fun channel(ref: NodeRef, budget: ReadBudget?): SeekableByteChannel? = io {
        val node = readNode(ref, budget)
        val size = node.size ?: return@io null
        val reader = VaultReader(node, budget).also { readers.add(it) }
        object : SeekableByteChannel {
            override fun isOpen() = reader.isOpen()
            override fun close() = reader.close()
            override fun position() = reader.position()
            override fun size(): Long {
                if (!isOpen) throw ClosedChannelException()
                return size
            }
            override fun position(newPosition: Long): SeekableByteChannel = apply { reader.position(newPosition) }
            override fun read(dst: ByteBuffer): Int {
                if (!isOpen) throw ClosedChannelException()
                if (dst.isReadOnly) throw java.nio.ReadOnlyBufferException()
                val count = minOf(dst.remaining(), 32768)
                if (dst.hasArray()) {
                    return reader.read(dst.array(), dst.arrayOffset() + dst.position(), count).also { if (it > 0) dst.position(dst.position() + it) }
                }
                val buffer = ByteArray(count)
                try { return reader.read(buffer).also { if (it > 0) dst.put(buffer, 0, it) } } finally { buffer.fill(0) }
            }
            override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()
            override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()
        }
    }

    override suspend fun openChannel(ref: NodeRef) = channel(ref, null)
    override suspend fun openChannel(ref: NodeRef, budget: ReadBudget) = channel(ref, budget)
    override suspend fun openRead(ref: NodeRef) = stream(ref, null)
    override suspend fun openRead(ref: NodeRef, budget: ReadBudget) = stream(ref, budget)

    private suspend fun stream(ref: NodeRef, budget: ReadBudget?): InputStream = io {
        VaultReader(readNode(ref, budget), budget).also {
            // Open speculative downloads on the first read, outside the shared vault guard.
            if (budget?.wholeFile != true) it.openInput()
            readers.add(it)
        }
    }
}
