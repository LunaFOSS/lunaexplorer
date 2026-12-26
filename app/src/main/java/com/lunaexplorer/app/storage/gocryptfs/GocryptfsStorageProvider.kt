package com.lunaexplorer.app.storage.gocryptfs

import com.lunaexplorer.core.VAULT_PROVIDER_PREFIX
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.CheckedDeletion
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.Feature
import com.lunaexplorer.app.storage.MountedFileVault
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.openRemoteHandle
import com.lunaexplorer.app.storage.readVaultBytes
import com.lunaexplorer.core.AbortableOutput
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationControl
import com.lunaexplorer.core.RetainedObjects
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageCall
import com.lunaexplorer.core.StorageErrno
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageFailureDetail
import com.lunaexplorer.core.StorageRoot
import com.lunaexplorer.core.requireSameForDeletion
import com.lunaexplorer.core.validateName
import com.lunaexplorer.core.StorageConcurrency
import com.lunaexplorer.core.StorageKind
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URLConnection
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

class GocryptfsStorageProvider : MountedFileVault, CheckedDeletion {
    override val configName = "gocryptfs.conf"
    override val vaultKind = VaultKind.GOCRYPTFS
    override val defaultVaultTitle get() = backingDirectory?.let { it.name.ifEmpty { it.path } }.orEmpty()
    @Volatile override var rememberedTitle: String? = null
    override val id = "${VAULT_PROVIDER_PREFIX}${UUID.randomUUID()}"
    override val features = setOf(Feature.RANGE_READ, Feature.STABLE_KEYS, Feature.UNGUARDED_REPLACE)
    @Volatile override var backingDirectory: File? = null
        private set
    @Volatile override var vaultSettingsId: String? = null
        private set
    @Volatile override var accessAllowed: () -> Boolean = { true }
    override val acceptsOperations: Boolean get() = backingDirectory != null && accessAllowed()
    private var fileRename: Boolean? = null
    private var folderRename: Boolean? = null
    // File data uses independently locked native handles. Mount lifetime, the handle
    // table and name mutations stay exclusive, with waiting lock requests taking priority.
    private val guard = ReentrantReadWriteLock(true)
    override fun concurrency(ref: NodeRef) = StorageConcurrency(vaultSettingsId ?: id,
        StorageKind.VAULT, null, read = true, write = true)
    private val root = NodeRef(id, "root")
    private val refByPath = mutableMapOf<String, NodeRef>()
    private val pathByKey = mutableMapOf<String, String>()
    private val handles = mutableMapOf<Long, NodeRef?>()
    private var mount = 0L
    private var used = false

    suspend fun unlock(directory: File, password: ByteArray, create: Boolean = false): NodeRef = try {
        withContext(Dispatchers.IO) {
            guard.write {
                check(!used)
                val dir = directory.canonicalFile
                if (!dir.isDirectory) fail(StorageError.NOT_FOUND, "Vault folder unavailable")
                val result = NativeVolume.mount(dir.path.vaultBytes(), password, create)
                if (result == -13L) fail(StorageError.AUTH, "Cannot unlock vault")
                mount = checked(result, StorageCall.OPEN)
                val config = NativeVolume.configContents(mount)
                try { vaultSettingsId = gocryptfsSettingsId(MessageDigest.getInstance("SHA-256").digest(config)) }
                finally { config.fill(0) }
                if (NativeVolume.knownRename(mount)) {
                    fileRename = true
                    folderRename = true
                }
                used = true
                backingDirectory = dir
                refByPath["/"] = root
                pathByKey[root.key] = "/"
                root
            }
        }
    } finally {
        password.fill(0)
    }

    suspend fun lock(ref: NodeRef) {
        require(ref.provider == id)
        lockAll()
    }

    override suspend fun lockAll() = withContext(NonCancellable + Dispatchers.IO) {
        guard.write {
            rememberedTitle = null
            if (mount != 0L) {
                handles.keys.forEach { NativeVolume.close(it, false) }
                handles.clear()
                NativeVolume.lock(mount)
                mount = 0
            }
            backingDirectory = null
            vaultSettingsId = null
            refByPath.clear()
            pathByKey.clear()
        }
    }

    override suspend fun roots(): List<StorageRoot> =
        if (acceptsOperations) listOf(StorageRoot(root, vaultTitle)) else emptyList()

    private fun checkAccess() {
        if (mount == 0L || !accessAllowed()) fail(StorageError.DISCONNECTED, "Vault locked")
    }

    private inline fun <T> access(block: () -> T): T = guard.write {
        checkAccess()
        block()
    }

    private inline fun <T> dataAccess(block: () -> T): T = guard.read {
        checkAccess()
        block()
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) {
        access {
            val result = block()
            try { checkAccess() }
            catch (failure: Throwable) {
                when (result) {
                    is AbortableOutput -> result.abort()
                    is Closeable -> result.close()
                    is ByteArray -> result.fill(0)
                }
                throw failure
            }
            result
        }
    }

    private suspend fun <T : Closeable> openResource(block: () -> T): T = openRemoteHandle { io(block) }

    private fun OperationControl?.checkTransfer() {
        if (this?.cancelled == true) throw CancellationException("Vault transfer cancelled")
    }

    internal suspend fun verifyPassword(password: ByteArray) {
        try {
            io {
                val result = NativeVolume.verifyPassword(mount, password)
                if (result == -13L) fail(StorageError.AUTH, "Cannot unlock vault")
                if (result == -116L) fail(StorageError.CONFLICT, "Vault configuration changed. Lock and reopen the vault.")
                checked(result, StorageCall.OPEN)
            }
        } finally { password.fill(0) }
    }

    override suspend fun configContents(): ByteArray = io { NativeVolume.configContents(mount) }

    private fun path(ref: NodeRef): String = pathByKey[ref.key]?.takeIf { ref.provider == id }
        ?: fail(StorageError.NOT_FOUND, "Vault item unavailable")

    private fun ref(path: String): NodeRef = refByPath.getOrPut(path) {
        NodeRef(id, UUID.randomUUID().toString()).also { pathByKey[it.key] = path }
    }

    private fun parentPath(path: String): String = path.substringBeforeLast('/').ifEmpty { "/" }

    private fun childPath(parent: String, name: String): String = if (parent == "/") "/$name" else "$parent/$name"

    private fun mutablePath(ref: NodeRef): String = path(ref).also {
        if (it == "/") fail(StorageError.UNSUPPORTED, "Cannot change a vault root")
    }

    private fun entry(path: String, newlyCreated: Boolean = false): Entry {
        val attrs = LongArray(7)
        checked(NativeVolume.stat(mount, path.vaultBytes(), attrs), StorageCall.STAT)
        val mode = attrs[0].toInt() and 0xf000
        val directory = mode == 0x4000
        val name = if (path == "/") vaultTitle else path.substringAfterLast('/')
        val caps = buildSet {
            if (directory) {
                addAll(listOf(Capability.LIST, Capability.CREATE))
                if (fileRename == true) add(Capability.ATOMIC_REPLACE)
            }
            if (mode == 0x8000) addAll(listOf(Capability.READ, Capability.WRITE))
            if (path != "/") {
                add(Capability.DELETE)
                // Stage only on confirmed storage. An explicit rename can establish support.
                val supported = if (directory) folderRename else fileRename
                if (supported == true || (!newlyCreated && supported == null)) add(Capability.RENAME)
            }
        }
        return Entry(ref(path), name, directory, attrs[1].takeIf { mode == 0x8000 },
            attrs[3] * 1000L + attrs[4] / 1_000_000,
            if (directory) "vnd.android.document/directory" else URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream",
            caps, link = mode == 0xa000, version = attrs.joinToString("."))
    }

    override suspend fun stat(ref: NodeRef): Entry = io { entry(path(ref)) }

    override suspend fun child(parent: NodeRef, name: String): Entry? = io {
        if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\u0000' in name) return@io null
        try { entry(childPath(path(parent), name)) } catch (e: StorageException) {
            if (e.reason == StorageError.NOT_FOUND) null else throw e
        }
    }

    override suspend fun parentOf(ref: NodeRef): NodeRef? = io {
        path(ref).takeIf { it != "/" }?.let { ref(parentPath(it)) }
    }

    override fun list(parent: NodeRef, complete: Boolean): Flow<List<Entry>> = flow {
        val (parentPath, handle) = access {
            val location = path(parent)
            val h = checked(NativeVolume.openDirectory(mount, location.vaultBytes()), StorageCall.LIST)
            handles[h] = null
            location to h
        }
        // Each native page contains up to 128 UTF-8 names of at most 255 bytes plus a terminator.
        val raw = ByteArray(128 * 256)
        try {
            while (true) {
                val count = access {
                    if (handle !in handles) throw ClosedChannelException()
                    checked(NativeVolume.readDirectory(handle, raw), StorageCall.LIST).toInt()
                }
                if (count == 0) break
                val batch = ArrayList<Entry>()
                var start = 0
                for (i in 0 until count - 1) {
                    if (raw[i] != 0.toByte()) continue
                    val name = raw.decodeToString(start, i)
                    start = i + 1
                    val item = try { access { entry(childPath(parentPath, name)) } } catch (e: StorageException) {
                        if (!complete && e.reason == StorageError.NOT_FOUND) null else throw e
                    }
                    if (item != null) batch.add(item)
                }
                if (batch.isNotEmpty()) {
                    access { Unit }
                    emit(batch)
                }
            }
        } finally { raw.fill(0); close(handle) }
    }.flowOn(Dispatchers.IO).buffer(0)

    override suspend fun create(parent: NodeRef, name: String, directory: Boolean, mimeType: String): Entry = io {
        validateName(name)
        val target = childPath(path(parent), name)
        checked(NativeVolume.create(mount, target.vaultBytes(), directory), StorageCall.CREATE)
        entry(target, newlyCreated = true)
    }

    override suspend fun rename(ref: NodeRef, name: String): Entry = io {
        val old = mutablePath(ref)
        move(old, parentPath(old), name, null)
    }

    override suspend fun relocate(ref: NodeRef, parent: NodeRef, name: String): Entry = io {
        move(mutablePath(ref), path(parent), name, null)
    }

    override suspend fun commit(staged: NodeRef, parent: NodeRef, name: String, replace: Entry?, onRetained: RetainedObjects?): Entry = io {
        move(mutablePath(staged), path(parent), name, replace)
    }

    private fun move(source: String, parent: String, name: String, replace: Entry?): Entry {
        validateName(name)
        val dest = childPath(parent, name)
        if (dest == source) return entry(source)
        if (handles.values.any { ref ->
                val file = ref?.let(::path) ?: return@any false
                file == source || file == dest || file.startsWith("$source/") || file.startsWith("$dest/")
            }) throw StorageException(StorageError.CONFLICT, "Vault file is being written", detail = StorageFailureDetail.Delete.BUSY)
        val directory = entry(source).directory
        if (directory && (parent == source || parent.startsWith("$source/"))) {
            fail(StorageError.CONFLICT, "Cannot move a folder into itself")
        }
        if (replace != null && (replace.directory || directory || path(replace.ref) != dest ||
                entry(dest).version != replace.version)) fail(StorageError.CONFLICT, "Destination changed")
        val result = NativeVolume.rename(mount, source.vaultBytes(), dest.vaultBytes(), replace != null)
        if (replace == null && (result == -95L || result == -38L)) {
            if (directory) folderRename = false else fileRename = false
            fail(StorageError.UNSUPPORTED, "This storage cannot rename a vault item without replacing another")
        }
        checked(result, StorageCall.RENAME)
        if (replace == null) {
            if (directory) folderRename = true else fileRename = true
        }
        return try { entry(dest) } catch (e: StorageException) {
            throw StorageException(StorageError.IO, "Cannot read the published vault item", e)
        }
    }

    override suspend fun delete(ref: NodeRef) = remove(ref, null)

    override suspend fun deleteChecked(entry: Entry) = remove(entry.ref, entry)

    private suspend fun remove(ref: NodeRef, expected: Entry?) = io {
        val path = mutablePath(ref)
        if (ref in handles.values) throw StorageException(StorageError.CONFLICT, "Vault file is being written",
            detail = StorageFailureDetail.Delete.BUSY)
        val current = entry(path)
        expected?.requireSameForDeletion(current)
        checked(NativeVolume.remove(mount, path.vaultBytes(), current.directory), StorageCall.DELETE)
        Unit
    }

    override suspend fun isDescendant(candidate: NodeRef, ancestor: NodeRef): Boolean = io {
        val a = path(ancestor)
        val c = path(candidate)
        c == a || a == "/" || c.startsWith("$a/")
    }

    override suspend fun availableBytes(parent: NodeRef): Long? = io { backingDirectory?.usableSpace?.takeIf { it > 0 } }

    private fun open(ref: NodeRef, write: Boolean): Pair<Long, Long> {
        if (write && ref in handles.values) fail(StorageError.CONFLICT, "Vault file is being written")
        val size = LongArray(1)
        val h = checked(NativeVolume.open(mount, path(ref).vaultBytes(), write, size), StorageCall.OPEN)
        handles[h] = ref.takeIf { write }
        return h to size[0]
    }

    private fun close(handle: Long, sync: Boolean = true) = guard.write {
        if (handle in handles) checked(NativeVolume.close(handle, handles.remove(handle) != null && sync), StorageCall.CLOSE)
        Unit
    }

    override suspend fun openChannel(ref: NodeRef): SeekableByteChannel = openResource {
        val operation = OperationControl.current
        operation.checkTransfer()
        val (h, size) = open(ref, false)
        object : SeekableByteChannel {
            private var at = 0L
            private var open = true
            override fun isOpen(): Boolean = guard.write { open && h in handles && accessAllowed() }
            override fun close() { guard.write { open = false; close(h) } }
            override fun size(): Long = access { checkOpen(); size }
            override fun position(): Long = access { checkOpen(); at }
            override fun position(newPosition: Long): SeekableByteChannel = access {
                checkOpen()
                require(newPosition >= 0)
                at = newPosition
                this
            }
            override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()
            override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()
            @Synchronized override fun read(dst: ByteBuffer): Int = dataAccess {
                checkOpen()
                if (!dst.hasRemaining()) return@dataAccess 0
                if (at >= size) return@dataAccess -1
                if (dst.isReadOnly) throw java.nio.ReadOnlyBufferException()
                val n = minOf(dst.remaining().toLong(), BLOCK.toLong(), size - at).toInt()
                fun readInto(bytes: ByteArray, offset: Int) = readVaultBytes(bytes, offset, {
                    checkAccess()
                    operation.checkTransfer()
                }) {
                    checked(NativeVolume.transfer(h, bytes, offset, n, at, false), StorageCall.READ).toInt()
                }
                val count = if (dst.hasArray()) {
                    val read = readInto(dst.array(), dst.arrayOffset() + dst.position())
                    dst.position(dst.position() + read)
                    read
                } else {
                    val buf = ByteArray(n)
                    try { readInto(buf, 0).also { dst.put(buf, 0, it) } } finally { buf.fill(0) }
                }
                if (count == 0) fail(StorageError.IO, "Vault file changed while reading")
                at += count
                count
            }
            private fun checkOpen() {
                if (!open || h !in handles) throw ClosedChannelException()
                operation.checkTransfer()
            }
        }
    }

    override suspend fun openRead(ref: NodeRef): InputStream = Channels.newInputStream(openChannel(ref))

    override suspend fun openWrite(ref: NodeRef): OutputStream = openResource {
        val operation = OperationControl.current
        operation.checkTransfer()
        val (h, _) = open(ref, true)
        object : OutputStream(), AbortableOutput {
            private var at = 0L
            override fun write(b: Int) {
                val byte = byteArrayOf(b.toByte())
                try { write(byte, 0, 1) } finally { byte.fill(0) }
            }
            @Synchronized override fun write(b: ByteArray, off: Int, len: Int) {
                require(off >= 0 && len >= 0 && off <= b.size - len)
                var done = 0
                while (done < len) {
                    operation.checkTransfer()
                    val count = dataAccess {
                        if (h !in handles) throw ClosedChannelException()
                        val n = minOf(BLOCK, len - done)
                        checked(NativeVolume.transfer(h, b, off + done, n, at, true), StorageCall.WRITE)
                            .toInt().also { checkAccess() }
                    }
                    if (count <= 0) fail(StorageError.IO, "Cannot write vault file")
                    done += count
                    at += count
                }
            }
            override fun close() = close(h)
            override fun abort() = close(h, sync = false)
        }
    }

    private companion object { const val BLOCK = 128 * 1024 }
}

internal fun gocryptfsConfigDigest(backing: File): ByteArray =
    ByteArray(32).also { checked(NativeVolume.configDigest(backing.path.vaultBytes(), it), StorageCall.READ) }

internal fun gocryptfsSettingsId(digest: ByteArray): String = "gocryptfs:${digest.toHexString()}"

private fun String.vaultBytes(): ByteArray = try { encodeToByteArray(throwOnInvalidSequence = true) }
    catch (_: java.nio.charset.CharacterCodingException) { fail(StorageError.INVALID_NAME, "Invalid vault filename") }

private fun fail(reason: StorageError, text: String): Nothing = throw StorageException(reason, text)

private fun checked(result: Long, call: StorageCall): Long {
    if (result >= 0) return result
    val reason = when (-result) {
        2L, 20L -> StorageError.NOT_FOUND
        1L, 13L, 30L -> StorageError.PERMISSION
        11L, 16L, 17L, 39L -> StorageError.CONFLICT
        28L -> StorageError.NO_SPACE
        38L, 95L -> StorageError.UNSUPPORTED
        else -> StorageError.IO
    }
    val detail = if (call == StorageCall.DELETE) when (-result) {
        16L -> StorageFailureDetail.Delete.BUSY
        39L -> StorageFailureDetail.Delete.NOT_EMPTY
        else -> null
    } else null
    throw StorageException(reason, "Vault operation failed (${-result})", errno = StorageErrno(call, (-result).toInt()),
        detail = detail)
}

internal object NativeVolume {
    init { System.loadLibrary("luna_vault") }
    external fun mount(path: ByteArray, password: ByteArray, create: Boolean): Long
    external fun verifyPassword(volume: Long, password: ByteArray): Long
    external fun lock(volume: Long)
    external fun knownRename(volume: Long): Boolean
    external fun configContents(volume: Long): ByteArray
    external fun configDigest(path: ByteArray, digest: ByteArray): Long
    external fun stat(volume: Long, path: ByteArray, attrs: LongArray): Long
    external fun openDirectory(volume: Long, path: ByteArray): Long
    external fun readDirectory(handle: Long, bytes: ByteArray): Long
    external fun create(volume: Long, path: ByteArray, directory: Boolean): Long
    external fun remove(volume: Long, path: ByteArray, directory: Boolean): Long
    external fun rename(volume: Long, path: ByteArray, target: ByteArray, replace: Boolean): Long
    external fun open(volume: Long, path: ByteArray, write: Boolean, size: LongArray): Long
    external fun transfer(handle: Long, bytes: ByteArray, start: Int, length: Int, offset: Long, write: Boolean): Long
    external fun close(handle: Long, write: Boolean): Long
}
