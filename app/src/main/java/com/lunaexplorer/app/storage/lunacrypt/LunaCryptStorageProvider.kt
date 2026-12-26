package com.lunaexplorer.app.storage.lunacrypt

import com.lunaexplorer.app.debug.DebugLog
import com.lunaexplorer.app.storage.MountedFileVault
import com.lunaexplorer.app.storage.readVaultBytes
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.AtomicTreeDeletion
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationControl
import com.lunaexplorer.core.RetainedObjects
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageFailureDetail
import com.lunaexplorer.core.StorageRoot
import com.lunaexplorer.core.VAULT_PROVIDER_PREFIX
import com.lunaexplorer.core.requireSameForDeletion
import com.lunaexplorer.core.validateName
import java.io.ByteArrayInputStream
import java.io.File
import com.lunaexplorer.core.AbortableOutput
import com.lunaexplorer.core.StorageConcurrency
import com.lunaexplorer.core.StorageKind
import java.util.concurrent.ConcurrentHashMap
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.URLConnection
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

internal enum class LunaCryptCipher(internal val nativeCode: Int) {
    XCHACHA20_POLY1305(0), AES_256_GCM_SIV(1), CASCADE(2),
}

internal data class LunaCryptVaultDetails(
    val title: String,
    val path: String,
    val readOnly: Boolean,
    val cipher: LunaCryptCipher,
    val capacity: Long,
    val used: Long,
    val free: Long,
    val catalogCapacity: Long,
    val catalogUsed: Long,
    val chunkSize: Long,
    val entries: Long,
    val needsRepair: Boolean,
    val argon2id: LunaCryptArgon2id,
)

internal class LunaCryptStorageProvider private constructor(
    override val backingFile: File,
    private val readOnly: Boolean,
    private val cache: File,
    private var mount: Long,
    override val vaultSettingsId: String,
) : MountedFileVault, AtomicTreeDeletion {
    override val id = "$VAULT_PROVIDER_PREFIX${UUID.randomUUID()}"
    override val features = setOf(Feature.STABLE_KEYS, Feature.RANGE_READ)
    override val backingDirectory: File? = null
    override val configName: String? = null
    override val vaultKind = VaultKind.LUNACRYPT
    override val defaultVaultTitle = backingFile.name.ifEmpty { backingFile.path }
    @Volatile override var rememberedTitle: String? = null
    @Volatile override var accessAllowed: () -> Boolean = { true }
    @Volatile private var closing = false
    @Volatile private var unusable = false
    override val acceptsOperations: Boolean get() = !readOnly && accessible()

    private val guard = Any()
    private val root = NodeRef(id, "root")
    private val refs = mutableMapOf("" to root)
    private val paths = mutableMapOf(root.key to "")
    private val created = mutableMapOf<String, Long>()
    private val writers = ConcurrentHashMap<String, VaultWriter>()
    override fun concurrency(ref: NodeRef) = StorageConcurrency(vaultSettingsId, StorageKind.VAULT,
        null, read = true, write = !readOnly)

    override fun namesEqual(first: String, second: String): Boolean = NativeLunaCrypt.namesEqual(first, second)

    override suspend fun roots(): List<StorageRoot> =
        if (accessible()) listOf(StorageRoot(root, vaultTitle, readOnly = readOnly)) else emptyList()

    override suspend fun configContents(): ByteArray = fail(StorageError.UNSUPPORTED, "This vault has no separate configuration file")
    override suspend fun passwordConfig(): ByteArray = io { native { NativeLunaCrypt.passwordConfig(mount) } }

    suspend fun details(): LunaCryptVaultDetails = io {
        val values = native { NativeLunaCrypt.details(mount) }
        LunaCryptVaultDetails(
            title = vaultTitle,
            path = backingFile.path,
            readOnly = readOnly,
            cipher = LunaCryptCipher.entries.first { it.nativeCode.toLong() == values[8] },
            capacity = values[0],
            used = values[1],
            free = values[2],
            catalogCapacity = values[3],
            catalogUsed = values[4],
            chunkSize = values[5],
            entries = values[6],
            needsRepair = values[7] != 0L,
            argon2id = LunaCryptArgon2id(values[9].toInt(), values[10].toInt(), values[11].toInt()),
        )
    }

    override suspend fun lockAll() {
        closing = true
        withContext(NonCancellable + Dispatchers.IO) {
            synchronized(guard) {
                rememberedTitle = null
                writers.values.forEach { writer -> runCatching { writer.discard() } }
                writers.clear()
                created.clear()
                refs.clear()
                paths.clear()
                val handle = mount
                mount = 0L
                if (handle != 0L) native { NativeLunaCrypt.close(handle) }
            }
        }
    }

    override suspend fun stat(ref: NodeRef): Entry = io { entry(path(ref)) }

    override fun list(parent: NodeRef, complete: Boolean): Flow<List<Entry>> = flow {
        val items = access { native { NativeLunaCrypt.list(mount, path(parent)) } }
        for (start in items.indices step LIST_BATCH) {
            currentCoroutineContext().ensureActive()
            val end = minOf(start + LIST_BATCH, items.size)
            val batch = access { List(end - start) { toEntry(items[start + it]) } }
            emit(batch)
        }
    }.flowOn(Dispatchers.IO).buffer(0)

    override suspend fun child(parent: NodeRef, name: String): Entry? = io {
        val location = path(parent)
        requireDirectory(location)
        val exact = native { NativeLunaCrypt.stat(mount, join(location, name)) }
        val found = exact ?: native { NativeLunaCrypt.list(mount, location) }
            .firstOrNull { namesEqual(it.path.substringAfterLast('/'), name) }
        found?.let(::toEntry)
    }

    override suspend fun parentOf(ref: NodeRef): NodeRef? = io {
        path(ref).takeIf(String::isNotEmpty)?.let { refFor(parentPath(it)) }
    }

    override suspend fun isDescendant(candidate: NodeRef, ancestor: NodeRef): Boolean = io {
        within(path(candidate), path(ancestor))
    }

    override suspend fun availableBytes(parent: NodeRef): Long = io {
        requireDirectory(path(parent))
        native { NativeLunaCrypt.availableBytes(mount) }
    }

    override suspend fun create(parent: NodeRef, name: String, directory: Boolean, mimeType: String): Entry = io {
        checkWritable()
        validateName(name)
        val folder = path(parent)
        requireDirectory(folder)
        val target = join(folder, name)
        if (directory) native { NativeLunaCrypt.mkdir(mount, target) }
        else native { NativeLunaCrypt.addFile(mount, target, 0, ByteArrayInputStream(byteArrayOf())) }
        val item = requireEntry(target)
        if (!directory) created[target] = item.revision
        toEntry(item)
    }

    override suspend fun rename(ref: NodeRef, name: String): Entry = io {
        val source = mutablePath(ref)
        move(source, parentPath(source), name, null)
    }

    override suspend fun relocate(ref: NodeRef, parent: NodeRef, name: String): Entry = io {
        move(mutablePath(ref), path(parent), name, null)
    }

    override suspend fun commit(staged: NodeRef, parent: NodeRef, name: String, replace: Entry?, onRetained: RetainedObjects?): Entry = io {
        move(mutablePath(staged), path(parent), name, replace)
    }

    private fun move(source: String, parent: String, name: String, replace: Entry?): Entry {
        checkWritable()
        validateName(name)
        requireDirectory(parent)
        val target = join(parent, name)
        val staged = requireEntry(source)
        if (target == source) {
            if (replace != null) fail(StorageError.CONFLICT, "Cannot replace a vault item with itself")
            return toEntry(staged)
        }
        if (staged.directory && within(parent, source)) fail(StorageError.CONFLICT, "Cannot move a folder into itself")
        checkNoWriters(source)
        checkNoWriters(target)
        if (replace == null) native { NativeLunaCrypt.move(mount, source, target) }
        else {
            val revision = replace.version?.toLongOrNull()
            if (staged.directory || replace.directory || path(replace.ref) != target || revision == null || revision <= 0) {
                fail(StorageError.CONFLICT, "Vault replacement changed")
            }
            native { NativeLunaCrypt.publish(mount, source, staged.revision, target, revision) }
        }
        created.keys.removeAll { within(it, source) || it == target }
        return entry(target)
    }

    override suspend fun delete(ref: NodeRef) = remove(ref, null)

    override suspend fun deleteChecked(entry: Entry) = remove(entry.ref, entry)

    override suspend fun deletionGeneration(): Long = io {
        checkWritable()
        native { NativeLunaCrypt.details(mount)[12] }
    }

    override suspend fun deleteTreesChecked(roots: List<Entry>, generation: Long) {
        require(roots.isNotEmpty())
        val caller = currentCoroutineContext()
        fun checkActive() {
            caller.ensureActive()
            if (caller[OperationControl]?.cancelled == true) throw CancellationException("Vault deletion cancelled")
            checkWritable()
        }
        io {
            val selected = LinkedHashSet<String>()
            var length = roots.size.toLong() - 1
            for (root in roots) {
                checkActive()
                val location = mutablePath(root.ref)
                if ('\u0000' in location || !selected.add(location)) fail(StorageError.CONFLICT, "Invalid vault selection")
                checkNoWriters(location)
                root.requireSameForDeletion(entry(location))
                length += location.length
            }
            if (length > Int.MAX_VALUE) fail(StorageError.UNSUPPORTED, "Too many vault items selected")
            // One erasable buffer avoids a JNI local reference for every selected path.
            val packed = CharArray(length.toInt())
            try {
                var at = 0
                for (location in selected) {
                    location.toCharArray(packed, at)
                    at += location.length + 1
                }
                checkActive()
                native { NativeLunaCrypt.removeMany(mount, packed, selected.size, generation) }
            } finally { packed.fill('\u0000') }
            created.keys.removeAll { path ->
                generateSequence(path) { it.substringBeforeLast('/', "").ifEmpty { null } }.any { it in selected }
            }
        }
    }

    private suspend fun remove(ref: NodeRef, expected: Entry?) = io {
        checkWritable()
        val location = mutablePath(ref)
        checkNoWriters(location)
        expected?.requireSameForDeletion(entry(location))
        native(deleting = true) { NativeLunaCrypt.remove(mount, location) }
        created.remove(location)
        Unit
    }

    override suspend fun openRead(ref: NodeRef): InputStream = Channels.newInputStream(openChannel(ref))

    override suspend fun openChannel(ref: NodeRef): SeekableByteChannel = openResource {
        val item = requireEntry(path(ref))
        if (item.directory) fail(StorageError.UNSUPPORTED, "Cannot read a vault folder as a file")
        VaultReader(item, native { NativeLunaCrypt.openReader(mount, item.path) })
    }

    override suspend fun openWrite(ref: NodeRef): OutputStream {
        val caller = currentCoroutineContext()
        return openResource {
            checkWritable()
            val location = mutablePath(ref)
            val item = requireEntry(location)
            val revision = created[location]
            if (item.directory || item.size != 0L || revision == null || revision != item.revision || writers.containsKey(location)) {
                fail(StorageError.CONFLICT, "Only a newly created vault file can be written")
            }
            val maximum = native { NativeLunaCrypt.availableBytes(mount) }
            VaultWriter(location, revision, caller, maximum, LunaCryptWriteBuffer(cache)).also {
                created.remove(location)
                writers[location] = it
            }
        }
    }

    private inner class VaultReader(private val item: LunaCryptNativeEntry, private var reader: Long) : SeekableByteChannel {
        private val operation = OperationControl.current
        private var at = 0L
        override fun isOpen(): Boolean = synchronized(guard) { reader != 0L && accessible() }
        override fun close() = synchronized(guard) {
            val handle = reader
            reader = 0L
            if (handle != 0L && mount != 0L) native { NativeLunaCrypt.closeReader(handle) }
        }
        override fun size(): Long = readerAccess { item.size }
        override fun position(): Long = readerAccess { at }
        override fun position(newPosition: Long): SeekableByteChannel = readerAccess {
            require(newPosition >= 0)
            at = newPosition
            this
        }
        override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()
        override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()

        override fun read(dst: ByteBuffer): Int = readerAccess {
            if (!dst.hasRemaining()) return@readerAccess 0
            if (at >= item.size) return@readerAccess -1
            if (dst.isReadOnly) throw java.nio.ReadOnlyBufferException()
            val count = minOf(dst.remaining().toLong(), READ_BLOCK.toLong(), item.size - at).toInt()
            val read = if (dst.hasArray()) {
                readInto(dst.array(), dst.arrayOffset() + dst.position(), count).also {
                    if (it > 0) dst.position(dst.position() + it)
                }
            } else {
                val buffer = ByteArray(count)
                try { readInto(buffer, 0, count).also { if (it > 0) dst.put(buffer, 0, it) } } finally { buffer.fill(0) }
            }
            if (read <= 0) fail(StorageError.IO, "Vault file ended before its recorded size")
            at += read
            read
        }

        private fun readInto(buffer: ByteArray, offset: Int, length: Int): Int =
            readVaultBytes(buffer, offset, ::checkAccess) { nativeRead(buffer, offset, length) }

        private fun nativeRead(buffer: ByteArray, offset: Int, length: Int): Int = native {
            try { NativeLunaCrypt.readerRead(reader, at, buffer, offset, length) }
            catch (failure: LunaCryptNativeException) {
                if (failure.code != LunaCryptNativeException.READ_REVOKED) throw failure
                val current = NativeLunaCrypt.stat(mount, item.path)
                if (current?.revision != item.revision) fail(StorageError.CONFLICT, "Vault file changed while reading")
                val next = NativeLunaCrypt.openReader(mount, item.path)
                val old = reader
                reader = next
                NativeLunaCrypt.closeReader(old)
                NativeLunaCrypt.readerRead(reader, at, buffer, offset, length)
            }
        }

        private fun checkAccess() {
            if (reader == 0L || !accessible()) throw ClosedChannelException()
            if (operation?.cancelled == true) throw CancellationException("Vault transfer cancelled")
        }

        private inline fun <T> readerAccess(block: () -> T): T = synchronized(guard) {
            checkAccess()
            block()
        }
    }

    private inner class VaultWriter(
        private val location: String,
        private val revision: Long,
        private val caller: CoroutineContext,
        private val maximum: Long,
        private val buffer: LunaCryptWriteBuffer,
    ) : OutputStream(), AbortableOutput {
        override fun write(b: Int) {
            val byte = byteArrayOf(b.toByte())
            try { write(byte, 0, 1) } finally { byte.fill(0) }
        }

        // Writers encrypt to independent scratch files. Only close enters the native
        // container. If both locks are needed, always take guard first (also in lockAll).
        override fun write(b: ByteArray, off: Int, len: Int) = synchronized(this) {
            if (writers[location] !== this) throw ClosedChannelException()
            try {
                checkActive()
                if (len.toLong() > maximum - buffer.size) fail(StorageError.NO_SPACE, "Vault does not have enough free space")
                buffer.write(b, off, len)
            } catch (failure: Throwable) {
                writers.remove(location, this)
                try { discard() } catch (closing: Exception) { failure.addSuppressed(closing) }
                throw failure
            }
        }

        override fun close() {
            synchronized(guard) {
                synchronized(this) {
                    if (!writers.remove(location, this)) return
                    buffer.use {
                        checkActive()
                        if (buffer.size > 0) save()
                    }
                }
            }
        }

        @Synchronized override fun abort() {
            if (writers.remove(location, this)) discard()
        }

        @Synchronized fun discard() = buffer.close()

        private fun checkActive() {
            caller.ensureActive()
            if (caller[OperationControl]?.cancelled == true) throw CancellationException("Vault transfer cancelled")
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            checkWritable()
        }

        private fun save() {
            val pending = join(parentPath(location), ".luna-write-${UUID.randomUUID()}.partial")
            var added = false
            try {
                buffer.input(::checkActive).use { input ->
                    native { NativeLunaCrypt.addFile(mount, pending, buffer.size, input) }
                }
                added = true
                val next = requireEntry(pending)
                checkActive()
                native { NativeLunaCrypt.publish(mount, pending, next.revision, location, revision) }
            } catch (failure: Exception) {
                if (added && accessible()) {
                    try { native { NativeLunaCrypt.remove(mount, pending) } }
                    catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
                }
                caller.ensureActive()
                throw failure
            }
        }
    }

    private fun path(ref: NodeRef): String = paths[ref.key]?.takeIf { ref.provider == id }
        ?: fail(StorageError.NOT_FOUND, "Vault item unavailable")

    private fun refFor(path: String): NodeRef = refs.getOrPut(path) {
        NodeRef(id, UUID.randomUUID().toString()).also { paths[it.key] = path }
    }

    private fun mutablePath(ref: NodeRef): String = path(ref).also {
        if (it.isEmpty()) fail(StorageError.UNSUPPORTED, "Cannot change a vault root")
    }

    private fun entry(path: String): Entry = if (path.isEmpty()) {
        Entry(root, vaultTitle, directory = true, mimeType = "vnd.android.document/directory", capabilities = capabilities(true, true))
    } else toEntry(requireEntry(path))

    private fun toEntry(item: LunaCryptNativeEntry): Entry {
        val name = item.path.substringAfterLast('/')
        val mime = if (item.directory) "vnd.android.document/directory"
            else URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream"
        return Entry(refFor(item.path), name, item.directory, size = item.size.takeUnless { item.directory },
            mimeType = mime, capabilities = capabilities(item.directory, false),
            version = item.revision.takeIf { it > 0 }?.toString())
    }

    private fun capabilities(directory: Boolean, root: Boolean): Set<Capability> = buildSet {
        add(if (directory) Capability.LIST else Capability.READ)
        if (!readOnly) {
            if (directory) addAll(listOf(Capability.CREATE, Capability.ATOMIC_REPLACE)) else add(Capability.WRITE)
            if (!root) addAll(listOf(Capability.RENAME, Capability.DELETE))
        }
    }

    private fun requireDirectory(path: String) {
        if (path.isNotEmpty() && !requireEntry(path).directory) fail(StorageError.CONFLICT, "Vault destination is not a folder")
    }

    private fun requireEntry(path: String): LunaCryptNativeEntry = native { NativeLunaCrypt.stat(mount, path) }
        ?: fail(StorageError.NOT_FOUND, "Vault item unavailable")

    private fun checkNoWriters(path: String) {
        if (writers.keys.any { within(it, path) }) throw StorageException(StorageError.CONFLICT, "Vault file is being written",
            detail = StorageFailureDetail.Delete.BUSY)
    }

    private fun checkWritable() {
        if (!accessible()) fail(StorageError.DISCONNECTED, "Vault locked or unavailable")
        if (readOnly) fail(StorageError.UNSUPPORTED, "Vault is read-only")
    }

    private fun accessible(): Boolean = !closing && !unusable && accessAllowed()

    private inline fun <T> access(block: () -> T): T = synchronized(guard) {
        if (!accessible()) fail(StorageError.DISCONNECTED, "Vault locked or unavailable")
        val result = block()
        if (!accessible()) {
            if (result is ByteArray) result.fill(0)
            fail(StorageError.DISCONNECTED, "Vault locked or unavailable")
        }
        result
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { access(block) }

    private suspend fun <T : AutoCloseable> openResource(open: () -> T): T {
        var resource: T? = null
        return try { io { open().also { resource = it } } }
        catch (failure: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                try { resource?.let { if (it is AbortableOutput) it.abort() else it.close() } }
                catch (closing: Exception) { if (closing !== failure) failure.addSuppressed(closing) }
            }
            throw failure
        }
    }

    private inline fun <T> native(deleting: Boolean = false, block: () -> T): T = try { block() }
        catch (failure: LunaCryptNativeException) {
            if (deleting && failure.code == LunaCryptNativeException.CONFLICT) {
                throw StorageException(StorageError.CONFLICT, "Folder not empty", failure, detail = StorageFailureDetail.Delete.NOT_EMPTY)
            }
            if (failure.code == LunaCryptNativeException.COMMIT_UNCERTAIN || failure.code == LunaCryptNativeException.UNAVAILABLE) {
                unusable = true
            }
            throw failure.storageFailure()
        }

    companion object {
        private const val LIST_BATCH = 128
        private const val READ_BLOCK = 128 * 1024
        internal suspend fun open(backing: File, password: ByteArray, creation: LunaCryptCreation?,
            readOnly: Boolean, cache: File, expectedConfigDigest: ByteArray? = null): LunaCryptStorageProvider {
            var provider: LunaCryptStorageProvider? = null
            return try {
                withContext(Dispatchers.IO) {
                    val settingsId = lunaCryptSettingsId(backing)
                    val mount = try {
                        if (creation == null) NativeLunaCrypt.open(backing.path, password, readOnly, expectedConfigDigest)
                        else {
                            require(!readOnly)
                            val argon2id = creation.argon2id
                            NativeLunaCrypt.create(backing.path, password, creation.capacity, creation.chunkSize,
                                creation.cipher.nativeCode, creation.catalogCapacity ?: 0, creation.fill,
                                argon2id.memoryKiB, argon2id.passes, argon2id.lanes)
                        }
                    } catch (failure: LunaCryptNativeException) {
                        val action = if (creation == null) "Open" else "Create"
                        DebugLog.w("LunaCrypt") {
                            "$action failed · ${failure.phase?.description ?: "vault setup"} · code ${failure.code}" +
                                if (failure.errno != 0) " · errno ${failure.errno}" else ""
                        }
                        throw failure.storageFailure(creating = creation != null)
                    }
                    LunaCryptStorageProvider(backing, readOnly, cache, mount, settingsId).also { provider = it }
                }
            } catch (failure: Throwable) {
                try { provider?.lockAll() } catch (closing: Exception) { failure.addSuppressed(closing) }
                throw failure
            } finally { password.fill(0) }
        }
    }
}

private fun parentPath(path: String): String = path.substringBeforeLast('/', "")
private fun join(parent: String, name: String): String = if (parent.isEmpty()) name else "$parent/$name"
private fun within(path: String, parent: String): Boolean = parent.isEmpty() || path == parent || path.startsWith("$parent/")
private fun fail(reason: StorageError, message: String): Nothing = throw StorageException(reason, message)

internal fun lunaCryptSettingsId(backing: File): String = "lunacrypt:${RememberedVault.digest(backing.canonicalPath.encodeToByteArray())}"

private fun LunaCryptNativeException.storageFailure(creating: Boolean = false): StorageException {
    val (reason, message) = when (code) {
        LunaCryptNativeException.INVALID -> StorageError.INVALID_NAME to "Invalid LunaCrypt path or vault parameters"
        LunaCryptNativeException.NOT_FOUND -> StorageError.NOT_FOUND to when (phase) {
            LunaCryptMountPhase.DESTINATION, LunaCryptMountPhase.CREATE_FILE -> "Vault destination is unavailable"
            LunaCryptMountPhase.OPEN -> "Vault file is unavailable"
            else -> "Vault item unavailable"
        }
        LunaCryptNativeException.CONFLICT -> StorageError.CONFLICT to "Vault item already exists, changed, or is in use"
        LunaCryptNativeException.READ_ONLY -> StorageError.UNSUPPORTED to "Vault is read-only"
        LunaCryptNativeException.CORRUPT -> StorageError.IO to "Vault data is damaged or unsupported"
        LunaCryptNativeException.AUTHENTICATION -> StorageError.AUTH to "Cannot unlock vault"
        LunaCryptNativeException.CREDENTIAL_CHANGED -> StorageError.AUTH to "Vault configuration changed. Enter the vault password."
        LunaCryptNativeException.KDF -> StorageError.UNSUPPORTED to "This device cannot use the vault’s Argon2id settings"
        LunaCryptNativeException.UNAVAILABLE -> StorageError.DISCONNECTED to "Vault unavailable. Lock and reopen it."
        LunaCryptNativeException.COMMIT_UNCERTAIN -> StorageError.IO to
            if (creating) "The vault file may have been created. Check the destination before retrying."
            else "Vault change may have been saved. Lock and reopen the vault to check."
        LunaCryptNativeException.READ_REVOKED -> StorageError.CONFLICT to "Vault file changed while reading"
        LunaCryptNativeException.NO_SPACE -> StorageError.NO_SPACE to
            if (creating) "Not enough space on the destination storage" else "Vault is full or has insufficient contiguous space"
        LunaCryptNativeException.PERMISSION -> StorageError.PERMISSION to "Access to the vault file or folder was denied"
        LunaCryptNativeException.BACKING_UNSUPPORTED -> StorageError.UNSUPPORTED to when (phase) {
            LunaCryptMountPhase.LOCK -> "This storage cannot lock the vault file"
            LunaCryptMountPhase.SIZE -> "This storage does not support the requested vault size"
            LunaCryptMountPhase.PUBLISH -> "This storage cannot publish the vault file safely"
            else -> "This storage does not support the file access LunaCrypt needs"
        }
        LunaCryptNativeException.CREATE_FAILED -> StorageError.IO to
            "Could not ${phase?.description ?: "finish creating the vault"}. An incomplete file may remain at the destination."
        LunaCryptNativeException.LOCKED_KEY -> StorageError.UNSUPPORTED to "Could not protect the vault key in memory"
        LunaCryptNativeException.BACKING_BUSY -> StorageError.CONFLICT to "The vault file is in use"
        else -> StorageError.IO to (phase?.let { "Could not ${it.description}" } ?: "LunaCrypt storage operation failed")
    }
    return StorageException(reason, message, this, detail = if (!creating && code == LunaCryptNativeException.COMMIT_UNCERTAIN)
        StorageFailureDetail.UncertainVaultCommit else null)
}
