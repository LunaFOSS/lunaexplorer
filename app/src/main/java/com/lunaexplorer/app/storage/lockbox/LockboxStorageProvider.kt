package com.lunaexplorer.app.storage.lockbox

import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.storage.MountedFileVault
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptWriteBuffer
import com.lunaexplorer.app.storage.openStorageHandle
import com.lunaexplorer.app.storage.storageHost
import com.lunaexplorer.core.*
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl

// Native calls can use worker threads, so check the owner of the current vault
// transaction (not a worker thread-local) at every transport boundary.
private class GuardedStore(val transport: LockboxStore) : LockboxStore by transport {
    @Volatile var check: () -> Unit = {}
    private val closed = java.util.concurrent.atomic.AtomicBoolean()
    override fun close() {
        if (closed.compareAndSet(false, true)) transport.close()
    }
    override fun prepareCreate() { check(); transport.prepareCreate() }
    override fun prepareUpdate() { check(); transport.prepareUpdate() }
    override fun read(name: String, limit: Int): ByteArray { check(); return transport.read(name, limit) }
    override fun head(limit: Int): Array<ByteArray> { check(); return transport.head(limit) }
    override fun create(name: String, bytes: ByteArray) { check(); transport.create(name, bytes) }
    override fun publish(expected: ByteArray?, bytes: ByteArray): ByteArray {
        check()
        return transport.publish(expected, bytes)
    }

    override fun listObjects(limit: Int): ByteArray { check(); return transport.listObjects(limit) }
    override fun prepareCleanup() { check(); transport.prepareCleanup() }
    override fun deleteObject(name: String, identity: ByteArray) { check(); transport.deleteObject(name, identity) }

    fun <T> during(operation: OperationControl?, active: () -> Unit, action: () -> T): T {
        val token = Any()
        var running = true
        val registration = operation?.onCancelIo {
            // A callback already dispatched at teardown must not interrupt the next caller.
            synchronized(token) { if (running) transport.cancel() }
        }
        check = active
        try {
            active()
            return action()
        } finally {
            synchronized(token) { running = false }
            registration?.close()
            check = {}
        }
    }
}

internal class LockboxStorageProvider private constructor(
    private val store: GuardedStore,
    private val native: NativeLockbox,
    override val defaultVaultTitle: String,
    override val remoteBookmark: Destination.RemoteVault?,
    override val backingDirectory: File?,
    private val cache: File,
) : MountedFileVault, TaggedTreeImport, EditableVaultCatalog, VaultTreeExporter, BudgetedReads, CopyWithMetadata {
    override val id = "$VAULT_PROVIDER_PREFIX${UUID.randomUUID()}"
    override val features = buildSet {
        add(Feature.STABLE_KEYS)
        add(Feature.RANGE_READ)
        if (remoteBookmark != null) add(Feature.NETWORK)
    }
    override val configName: String? = null
    override val vaultKind = remoteBookmark?.kind ?: VaultKind.LOCKBOX_LOCAL
    // The wrapped-key fingerprint is independent of transport, user and catalog revision.
    override val vaultSettingsId = native.passwordConfig().let { digest ->
        try { lockboxSettingsId(digest) } finally { digest.fill(0) }
    }
    @Volatile override var rememberedTitle: String? = null
    @Volatile override var accessAllowed: () -> Boolean = { true }
    @Volatile private var closed = false
    @Volatile private var unusable = false
    @Volatile var onInvalidated: () -> Unit = {}
    val writable = store.writable
    val formatVersion = native.formatVersion()
    override val acceptsOperations get() = !closed && !unusable && accessAllowed()

    // All paths share a single authoritative head. Serialize changes even
    // between unrelated subtrees while allowing other mounts to make progress.
    private val concurrency = StorageConcurrency(vaultSettingsId, StorageKind.VAULT, path = null,
        server = remoteBookmark?.let {
            storageHost(if (vaultKind == VaultKind.LOCKBOX_SMB) SmbLockboxStore.host(it.endpoint) else it.endpoint.toHttpUrl().host)
        })
    override fun concurrency(ref: NodeRef) = concurrency

    private val guard = Any()
    private val rootRef = NodeRef(id, "root")
    private val root = Node(null, "", null).apply { ref = rootRef }
    private val nodes = mutableMapOf(rootRef to root)
    private val writers = mutableMapOf<NodeRef, Writer>()
    private val readers = mutableSetOf<Reader>()
    private val revision = MutableStateFlow(0L)
    val catalogVersion: StateFlow<Long> = revision.asStateFlow()
    private var generation: Long
        get() = revision.value
        set(value) { revision.value = value }

    override suspend fun roots(): List<StorageRoot> =
        if (acceptsOperations) listOf(StorageRoot(rootRef, vaultTitle, readOnly = !writable)) else emptyList()

    override suspend fun configContents(): ByteArray = fail(StorageError.UNSUPPORTED, "No separate configuration file")
    override suspend fun passwordConfig(): ByteArray = io { native.passwordConfig() }

    override suspend fun lockAll() {
        closed = true
        rememberedTitle = null
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { store.cancel() }
            // Also deny the race between the final access check and a new request.
            runCatching { store.close() }
            synchronized(guard) { release() }
        }
    }

    private fun release() {
        rememberedTitle = null
        readers.toList().forEach { it.close() }
        writers.values.toList().forEach { runCatching { it.abort() } }
        root.children.clear()
        nodes.clear()
        native.close()
    }

    private fun checkActive(operation: OperationControl?, caller: CoroutineContext?) {
        caller?.ensureActive()
        if (operation?.cancelled == true) throw CancellationException("Operation cancelled")
        if (!acceptsOperations) fail(StorageError.DISCONNECTED, "Vault locked. Reopen the vault")
    }

    private fun <T> access(operation: OperationControl? = OperationControl.current,
        caller: CoroutineContext? = null, action: () -> T): T = synchronized(guard) {
        fun active() = checkActive(operation, caller)
        store.during(operation, ::active) {
            try {
                val value = action()
                try { active() } catch (failure: Throwable) {
                    when (value) {
                        is ByteArray -> value.fill(0)
                        is Writer -> value.abort()
                        is Reader -> value.close()
                    }
                    throw failure
                }
                value
            } catch (failure: LockboxException) {
                if (failure.code == LockboxException.CLEANUP) unusable = true
                if (failure.code == LockboxException.COMMIT_UNCERTAIN) {
                    unusable = true
                    throw StorageException(StorageError.IO, "Vault save outcome unknown. Reopen and check before retrying",
                        detail = StorageFailureDetail.UncertainVaultCommit)
                }
                if (runCatching { native.checkOpen() }.isFailure) unusable = true
                caller?.ensureActive()
                if (operation?.cancelled == true) throw CancellationException("Operation cancelled")
                val reason = when (failure.code) {
                    LockboxException.NOT_FOUND -> StorageError.NOT_FOUND
                    LockboxException.CONFLICT -> StorageError.CONFLICT
                    LockboxException.READ_ONLY -> StorageError.UNSUPPORTED
                    LockboxException.CLOSED -> StorageError.DISCONNECTED
                    LockboxException.INVALID -> StorageError.INVALID_NAME
                    LockboxException.AUTHENTICATION -> StorageError.AUTH
                    LockboxException.UNAVAILABLE -> StorageError.OFFLINE
                    else -> StorageError.IO
                }
                fail(reason, failure.message ?: "Vault operation failed")
            } catch (failure: CancellationException) {
                if (runCatching { native.checkOpen() }.isFailure) unusable = true
                throw failure
            } finally {
                if (unusable) {
                    // Revoke grants, playback, thumbnails and the UI as on a manual lock.
                    try { onInvalidated() } finally { runCatching { release() } }
                }
            }
        }
    }

    private suspend fun <T> io(action: () -> T): T = withContext(Dispatchers.IO) {
        access(caller = currentCoroutineContext(), action = action)
    }

    private fun checkWritable() {
        if (!writable) fail(StorageError.UNSUPPORTED, "Vault is read-only")
    }

    // Only session-local opaque IDs leave this index. Paths and tags are never
    // placed in node keys, operation reports, filenames on disk or settings.
    private class Node(var parent: Node?, var name: String, var size: Long?) {
        val directory get() = size == null
        private val contents = if (directory) linkedMapOf<String, Node>() else null
        val children get() = requireNotNull(contents)
        var marker: String? = null
        var ref: NodeRef? = null
        var modified: Long? = null
        var version = 0L
        var created = false
        var pending = false

        fun path(): String {
            val parts = ArrayDeque<String>()
            var at: Node? = this
            while (at != null && at.parent != null) {
                parts.addFirst(at.name)
                at = at.parent
            }
            return parts.joinToString("/")
        }

        fun physicalPath(): String? = when {
            pending -> null
            !directory -> path()
            else -> marker?.let { join(path(), it) }
        }

        fun within(ancestor: Node): Boolean = generateSequence(this) { it.parent }.any { it === ancestor }
    }

    private fun load() {
        for (file in native.files()) {
            store.check()
            root.indexFile(file.path, file.size, detectMarker = true)?.modified = file.modified
        }
    }

    private fun Node.indexFile(path: String, size: Long, detectMarker: Boolean): Node? {
        val parts = path.split('/')
        var parent = this
        for (i in 0 until parts.lastIndex) {
            val name = parts[i]
            parent = parent.children.getOrPut(name) { Node(parent, name, null) }
            if (!parent.directory) throw LockboxException(LockboxException.CORRUPT)
        }
        val name = parts.last()
        if (name in parent.children) throw LockboxException(LockboxException.CORRUPT)
        if (detectMarker && parent !== root && size == 0L && isMarker(name) { native.tags(path) }) {
            if (parent.marker != null) throw LockboxException(LockboxException.CONFLICT)
            parent.marker = name
            return null
        }
        return Node(parent, name, size).also { parent.children[name] = it }
    }

    private fun Node.reference() = ref ?: NodeRef(id, UUID.randomUUID().toString()).also {
        ref = it
        nodes[it] = this
    }

    private val fileCapabilities = buildSet {
        add(Capability.READ)
        if (writable) addAll(listOf(Capability.WRITE, Capability.RENAME, Capability.DELETE))
    }

    private fun Node.entry(): Entry {
        val mime = if (directory) "vnd.android.document/directory"
            else mimeTypeForFileName(name)
        val capabilities = if (!directory) fileCapabilities else buildSet {
            add(Capability.LIST)
            if (writable) {
                addAll(listOf(Capability.CREATE, Capability.ATOMIC_REPLACE))
                if (parent != null) addAll(listOf(Capability.RENAME, Capability.DELETE))
            }
        }
        return Entry(reference(), if (parent == null) vaultTitle else name, directory, size = size, modified = modified,
            mimeType = mime, capabilities = capabilities, version = version.toString())
    }

    private fun node(ref: NodeRef) = nodes[ref] ?: fail(StorageError.NOT_FOUND, "Vault item no longer available")
    private fun folder(ref: NodeRef) = node(ref).also {
        if (!it.directory) fail(StorageError.UNSUPPORTED, "Expected a folder")
    }
    private fun file(ref: NodeRef) = node(ref).also {
        if (it.directory) fail(StorageError.UNSUPPORTED, "Expected a file")
        if (it.pending) busy()
    }

    override suspend fun stat(ref: NodeRef): Entry = io {
        val item = node(ref)
        // A move rechecks its published destination before deleting the source.
        // Cached listings alone cannot detect another writer replacing the head.
        if (item !== root && !item.pending) {
            try { native.checkCurrent() }
            catch (error: LockboxException) {
                if (error.code == LockboxException.CONFLICT) unusable = true
                throw error
            } catch (_: com.lunaexplorer.app.storage.cryptomator.WebDavCertificateException) {
                fail(StorageError.DISCONNECTED, "WebDAV certificate changed. Reopen the vault")
            }
        }
        item.entry()
    }

    // Deletion compares the revision again in the conditional head publication.
    override suspend fun statForDeletion(ref: NodeRef): Entry = io { node(ref).entry() }

    override fun list(parent: NodeRef, complete: Boolean): Flow<List<Entry>> = flow {
        val refs = io { folder(parent).children.values.map { store.check(); it.reference() } }
        for (offset in refs.indices step 128) {
            val batch = refs.subList(offset, minOf(offset + 128, refs.size))
            // Emit in the collector's context. A flowOn handoff can suspend
            // with a batch of plaintext names until after the vault locks.
            val entries = io { batch.map { node(it).entry() } }
            checkActive(OperationControl.current, currentCoroutineContext())
            emit(entries)
        }
    }

    override suspend fun child(parent: NodeRef, name: String): Entry? = io { folder(parent).children[name]?.entry() }
    override suspend fun parentOf(ref: NodeRef): NodeRef? = io { node(ref).parent?.reference() }
    override suspend fun isDescendant(candidate: NodeRef, ancestor: NodeRef) = io { node(candidate).within(node(ancestor)) }

    suspend fun tags(ref: NodeRef): List<String> = io { native.tags(file(ref).path()) }

    suspend fun setTags(ref: NodeRef, tags: List<String>, expected: List<String>? = null) = io {
        checkWritable()
        val item = file(ref)
        if (ref in writers) busy()
        if (expected != null && native.tags(item.path()) != expected) conflict()
        if (item.size == 0L && isMarker(item.name) { tags.distinct() }) conflict()
        native.setTags(item.path(), tags)
        item.version = ++generation
        item.created = false
        item.entry()
    }

    // Native counts cover physical files, including the exact marker objects
    // verified when the directory index was built. Other files can legitimately
    // use the same tags, so subtract one occurrence per matched marker only.
    private fun MutableMap<String, Int>.excludeMarker(name: String) {
        val key = MARKER_TAG + name.removePrefix(MARKER_NAME)
        val count = this[key] ?: throw LockboxException(LockboxException.CORRUPT)
        if (count == 1) remove(key) else this[key] = count - 1
    }

    suspend fun catalog(): LockboxCatalog = io {
        val counts = linkedMapOf<String, Int>()
        var tagged = native.scan(null, 0, null, counts, store.check) { throw LockboxException(LockboxException.CORRUPT) }
        var files = 0
        var folders = 0
        var bytes = 0L
        val queue = ArrayDeque<Node>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            for (item in queue.removeFirst().children.values) {
                store.check()
                if (item.directory) {
                    folders++
                    queue.add(item)
                    item.marker?.let { counts.excludeMarker(it); tagged-- }
                } else if (!item.pending) {
                    files++
                    val size = requireNotNull(item.size)
                    if (Long.MAX_VALUE - bytes < size) throw LockboxException(LockboxException.TOO_LARGE)
                    bytes += size
                }
            }
        }
        LockboxCatalog(vaultTitle, vaultKind, formatVersion, native.cipher(), writable, files, folders, bytes, tagged, counts)
    }

    suspend fun browse(query: String, minTags: Int = 0, maxTags: Int? = null): LockboxMatches = io {
        val counts = linkedMapOf<String, Int>()
        val files = ArrayList<Pair<String, Entry>>()
        val markers = ArrayList<String>()
        native.scan(query, minTags, maxTags, counts, store.check) { path ->
            var parent = root
            var start = 0
            while (true) {
                val slash = path.indexOf('/', start)
                if (slash < 0) break
                parent = parent.children[path.substring(start, slash)] ?: throw LockboxException(LockboxException.CORRUPT)
                start = slash + 1
            }
            val name = path.substring(start)
            if (name == parent.marker) {
                markers.add(name)
            } else {
                val item = parent.children[name] ?: throw LockboxException(LockboxException.CORRUPT)
                if (item.directory || item.pending) throw LockboxException(LockboxException.CORRUPT)
                files.add(path to item.entry())
            }
        }
        for (marker in markers) {
            store.check()
            counts.excludeMarker(marker)
        }
        LockboxMatches(files, counts)
    }

    suspend fun searchTags(query: String): List<Pair<String, Entry>> = browse(query).files

    suspend fun verifyCatalog() = io {
        native.checkCurrent()
        native.verify()
        native.checkCurrent()
    }

    suspend fun checkpoint(destination: String? = null): Long = io {
        native.checkCurrent()
        native.checkpoint(destination)
    }

    suspend fun changePassword(current: ByteArray, replacement: ByteArray, changed: () -> Unit) {
        var committed = false
        try {
            io {
                checkWritable()
                if (writers.isNotEmpty()) busy()
                native.changePassword(current, replacement)
                committed = true
            }
        } finally {
            current.fill(0)
            replacement.fill(0)
            if (committed) changed()
        }
    }

    suspend fun cleanup(password: ByteArray?, pin: String? = null, confirmed: LockboxCleanup? = null): LockboxCleanup = try {
        io {
            if (confirmed != null) {
                checkWritable()
                require(!pin.isNullOrEmpty())
            }
            if (writers.isNotEmpty() || readers.isNotEmpty()) busy()
            native.checkCurrent()
            val local = store.transport as? LocalLockboxStore
            if (local == null) {
                val result = native.prune(null, null, pin, confirmed, store.check)
                if (confirmed != null) {
                    // Remote cleanup advances the head, but leaves every catalog entry unchanged.
                    native.verify()
                    native.checkCurrent()
                }
                result
            } else {
                try {
                    local.maintenance { identity ->
                        store.check()
                        native.prune(requireNotNull(backingDirectory).path, password, pin, confirmed, store.check, identity)
                    }
                } finally {
                    try { native.checkCurrent() } catch (error: Throwable) {
                        unusable = true
                        throw error
                    }
                }
            }
        }
    } finally { password?.fill(0) }

    override suspend fun extractTree(source: NodeRef, generation: Long, destination: String, verify: Boolean,
        progress: (Long) -> Unit) = io {
        if (generation != this.generation) conflict()
        if (writers.isNotEmpty() || nodes.values.any { it.pending }) busy()
        native.checkCurrent()
        native.extractTree(folder(source).path(), destination, verify, store.check, progress)
    }

    suspend fun folderEntry(path: String): Entry = io {
        var item = root
        if (path.isNotEmpty()) for (part in path.split('/')) item = item.children[part]?.takeIf { it.directory } ?: conflict()
        item.entry()
    }

    suspend fun folders(): List<String> = io {
        buildList {
            val queue = ArrayDeque<Node>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                store.check()
                val folder = queue.removeFirst()
                add(folder.path())
                folder.children.values.filterTo(queue) { it.directory }
            }
        }.sorted()
    }

    override suspend fun editCatalog(sources: List<ExpectedOperationSource>, edit: VaultCatalogEdit) = io {
        checkWritable()
        if (sources.isEmpty() || writers.isNotEmpty() || nodes.values.any { it.pending }) busy()
        val selected = LinkedHashMap<Node, String?>()
        val changes = LinkedHashMap<String, String?>()
        val destinations = HashSet<String>()
        var units = 8L * 1024 * 1024 - edit.tags.sumOf { it.length.toLong() + 1 }
        val labels = edit.tags.toSet()
        for (expected in sources) {
            store.check()
            val item = file(expected.ref)
            if (expected.version == null || !expected.matches(item.entry()) || item in selected) conflict()
            val path = item.path()
            val target = when {
                edit.delete -> null
                edit.destination == null -> path
                else -> join(requireNotNull(edit.destination), if (edit.flatten) item.name else path)
            }
            units -= path.length + target.orEmpty().length + 2L
            if (units < 0) throw LockboxException(LockboxException.TOO_LARGE)
            if (target != null) {
                if (!destinations.add(target)) conflict()
                if (target != path) {
                    var parent = root
                    for (part in target.split('/')) {
                        if (parent.marker == part) conflict()
                        parent = parent.children[part] ?: break
                        if (!parent.directory) conflict()
                    }
                    if (parent.path() == target) conflict()
                }
                if (item.size == 0L && isMarker(item.name) {
                    val old = native.tags(path).toSet()
                    when (edit.mode) {
                        CatalogTagMode.ADD -> old + labels
                        CatalogTagMode.REMOVE -> old - labels
                        CatalogTagMode.REPLACE -> labels
                        null -> old
                    }.toList()
                }) conflict()
            }
            changes[path] = target
            selected[item] = target
        }
        native.editFiles(changes, edit.mode, edit.tags, edit.delete)
        // Update the session index only after the one conditional catalog commit.
        val stamp = generation + 1
        for ((item, target) in selected) {
            if (target != item.path()) item.parent!!.children.remove(item.name)
        }
        for ((item, target) in selected) {
            if (target == null) {
                item.ref?.let { nodes.remove(it) }
                item.ref = null
            } else if (target != item.path()) {
                var parent = root
                for (part in target.split('/').dropLast(1)) {
                    parent = parent.children.getOrPut(part) { Node(parent, part, null) }
                }
                item.parent = parent
                parent.children[item.name] = item
            }
            item.version = stamp
            item.created = false
        }
        generation = stamp
    }

    private fun <T> importing(action: () -> T): T = try {
        action()
    } catch (failure: LockboxManifestException) {
        throw StorageException(StorageError.INVALID_NAME, "Invalid tag manifest",
            detail = StorageFailureDetail.InvalidTagManifest(failure.line, failure.missing, failure.tooLarge))
    }

    suspend fun previewTaggedTree(source: String, manifest: String?, parent: NodeRef, finalName: String,
        options: TagImportOptions): TagImportReport = io {
        val container = folder(parent)
        checkName(container, finalName)
        if (finalName in container.children) conflict()
        val path = join(container.path(), finalName)
        importing { native.importTagged(source, manifest, path, path, options, dryRun = true, verify = false, store.check) }
    }

    suspend fun importTags(manifest: String, parent: NodeRef, options: TagImportOptions, dryRun: Boolean,
        expectedVersion: Long? = null): TagImportReport = io {
        if (!dryRun) checkWritable()
        if (expectedVersion != null && expectedVersion != generation) conflict()
        if (!dryRun && writers.isNotEmpty()) busy()
        val container = folder(parent)
        val report = importing {
            native.importTagged(null, manifest, container.path(), "", options, dryRun, verify = false, store.check)
        }
        if (!dryRun && report.matched > 0) {
            val stamp = generation + 1
            val queue = ArrayDeque<Node>()
            queue.add(container)
            while (queue.isNotEmpty()) {
                for (child in queue.removeFirst().children.values) {
                    if (child.directory) queue.add(child) else if (!child.pending) child.version = stamp
                }
            }
            generation = stamp
        }
        report
    }

    suspend fun exportTags(destination: String): Int = io { native.exportTags(destination, store.check) }

    override suspend fun stageTaggedTree(source: String, manifest: String?, parent: NodeRef, stageName: String, finalName: String,
        options: TagImportOptions, progress: (OperationCounts, Long, Long) -> Unit,
        onHash: ((NodeRef, Long, ByteArray) -> Unit)?,
        onStaged: (TaggedTreeImport.Stage) -> Unit) = io {
        checkWritable()
        val container = folder(parent)
        checkName(container, stageName)
        checkName(container, finalName)
        if (stageName in container.children || finalName in container.children) conflict()
        val stage = Node(container, stageName, if (options.singleFile) 0L else null)
        var totalFiles: Int? = null
        var totalBytes = 0L
        val hashed = mutableListOf<Node>()
        val report = importing {
            native.importTagged(source, manifest, stage.path(), join(container.path(), finalName), options, dryRun = false,
                verify = onHash != null, check = store.check, progress = { files, bytes ->
                    if (totalFiles == null) {
                        totalFiles = files
                        totalBytes = bytes
                        progress(OperationCounts(0, files, files = true), 0L, bytes)
                    } else progress(OperationCounts(files, totalFiles, files = true), bytes, totalBytes)
                }) { path, size, modified, digest ->
                val item = if (options.singleFile) stage.apply { this.size = size }
                    else checkNotNull(stage.indexFile(path, size, detectMarker = false))
                item.modified = modified
                if (onHash != null) {
                    val ref = NodeRef(id, UUID.randomUUID().toString())
                    item.ref = ref
                    hashed.add(item)
                    onHash(ref, size, checkNotNull(digest))
                }
            }
        }
        if (report.files > 0) {
            for (item in hashed) nodes[checkNotNull(item.ref)] = item
            container.children[stageName] = stage
            stage.version = ++generation
            onStaged(TaggedTreeImport.Stage(stage.entry(), generation, report.files))
        }
    }

    override suspend fun publishTaggedTree(stage: TaggedTreeImport.Stage, parent: NodeRef, name: String): Entry = io {
        val item = node(stage.root.ref)
        val container = folder(parent)
        if (stage.generation != generation || item.parent !== container || item.name != stage.root.name) conflict()
        move(item, container, name, null)
    }

    override suspend fun create(parent: NodeRef, name: String, directory: Boolean, mimeType: String): Entry {
        // OperationEngine immediately writes a newly reserved file. Avoid
        // publishing and then replacing an intermediate zero-length file.
        val reserve = !directory && currentCoroutineContext()[StorageRun] != null
        return io {
            checkWritable()
            val container = folder(parent)
            checkName(container, name)
            if (name in container.children) conflict()
            val item = Node(container, name, if (directory) null else 0L)
            val path = item.path()
            when {
                directory -> item.marker = addMarker(path)
                reserve -> item.pending = true
                else -> native.add(path, 0, ByteArrayInputStream(byteArrayOf()))
            }
            item.created = !directory
            item.version = ++generation
            container.children[name] = item
            item.entry()
        }
    }

    // Lockbox's catalog contains only files. Use both a random name and a
    // matching private tag, inside the encrypted catalog, for explicit folders.
    private fun addMarker(path: String): String {
        val token = UUID.randomUUID()
        val name = "$MARKER_NAME$token"
        native.add(join(path, name), 0, ByteArrayInputStream(byteArrayOf()), listOf("$MARKER_TAG$token"))
        return name
    }

    override fun taggedImportName(stem: String, keepBothSuffix: String): String {
        if (keepBothSuffix.isEmpty()) return stem.also(::validateComponent)
        val bytes = stem.toByteArray()
        var end = minOf(bytes.size, MAX_COMPONENT_BYTES - keepBothSuffix.toByteArray().size)
        // Stop at a UTF-8 boundary, even for a name composed entirely of supplementary characters.
        while (end in 1 until bytes.size && (bytes[end].toInt() and 0xc0) == 0x80) end--
        if (end <= 0) fail(StorageError.INVALID_NAME, "Choose a shorter name")
        return (bytes.decodeToString(endIndex = end) + keepBothSuffix).also(::validateComponent)
    }

    private fun checkName(parent: Node, name: String) {
        validateComponent(name)
        if (parent.marker == name) conflict()
    }

    override suspend fun rename(ref: NodeRef, name: String) = io {
        val source = node(ref)
        move(source, source.parent ?: conflict(), name, null)
    }
    override suspend fun relocate(ref: NodeRef, parent: NodeRef, name: String) = io {
        move(node(ref), folder(parent), name, null)
    }
    override suspend fun commit(staged: NodeRef, parent: NodeRef, name: String, replace: Entry?,
        onRetained: RetainedObjects?) = io { move(node(staged), folder(parent), name, replace) }

    private fun collect(roots: Collection<Node>): Set<Node> {
        val result = linkedSetOf<Node>()
        val queue = ArrayDeque(roots)
        while (queue.isNotEmpty()) {
            store.check()
            val item = queue.removeFirst()
            if (item === root) conflict()
            if (item.ref in writers) busy()
            if (result.add(item) && item.directory) queue.addAll(item.children.values)
        }
        return result
    }

    private fun invalidate(items: Collection<Node>) {
        for (item in items) {
            item.ref?.let { nodes.remove(it) }
            item.ref = null
            item.created = false
        }
    }

    private fun move(source: Node, parent: Node, name: String, replace: Entry?): Entry {
        checkWritable()
        checkName(parent, name)
        val previous = source.parent ?: conflict()
        if (parent.within(source)) conflict()
        val target = parent.children[name]
        if (target === source && replace == null) return source.entry()
        if (target != null) {
            if (target === source || replace == null || target.directory || source.directory ||
                replace.ref != target.ref || replace.version == null || !ExpectedOperationSource(replace).matches(target.entry())) conflict()
            if (target.ref in writers || target.pending) busy()
        } else if (replace != null) conflict()
        val moving = collect(listOf(source))
        if (moving.any { it.pending }) busy()
        val oldPath = source.path()
        val newPath = join(parent.path(), name)
        val changes = linkedMapOf<String, String?>()
        for (item in moving) {
            val path = item.physicalPath() ?: continue
            changes[path] = newPath + path.substring(oldPath.length)
        }
        val targetTags = if (target != null) native.tags(newPath) else emptyList()
        val stagedTags = if (targetTags.isEmpty()) emptyList() else native.tags(oldPath)
        val retained = (stagedTags + targetTags).distinct()
        if (source.size == 0L && parent !== root && isMarker(name) { retained.ifEmpty { native.tags(oldPath) } }) conflict()
        if (target != null) {
            // Only modify the unpublished staging object. Its replacement and
            // the removal of the old object share one conditional head update.
            if (retained != stagedTags) {
                if (source.size == 0L && isMarker(source.name) { retained }) conflict()
                native.setTags(oldPath, retained)
                source.version = ++generation
                source.created = false
            }
            changes[newPath] = null
        }
        if (changes.isEmpty()) source.marker = addMarker(newPath) else native.edit(changes)
        previous.children.remove(source.name)
        invalidate(moving)
        if (target != null) {
            target.size = source.size
            target.modified = source.modified
            target.version = ++generation
            target.created = false
            return target.entry()
        }
        source.name = name
        source.parent = parent
        source.version = ++generation
        parent.children[name] = source
        return source.entry()
    }

    override suspend fun delete(ref: NodeRef) = io { remove(node(ref), null) }
    override suspend fun deleteChecked(entry: Entry) = io { remove(node(entry.ref), entry) }

    private fun remove(item: Node, expected: Entry?) {
        checkWritable()
        if (item.directory && item.children.isNotEmpty()) throw StorageException(StorageError.CONFLICT, "Folder not empty",
            detail = StorageFailureDetail.Delete.NOT_EMPTY)
        val selected = collect(listOf(item))
        expected?.requireSameForDeletion(item.entry())
        erase(selected, selected)
    }

    override suspend fun deletionGeneration() = io { checkWritable(); generation }

    override suspend fun deleteTreesChecked(roots: List<Entry>, generation: Long) = io {
        checkWritable()
        if (generation != this.generation || roots.isEmpty()) conflict()
        val selected = roots.map { requested ->
            node(requested.ref).also { requested.requireSameForDeletion(it.entry()) }
        }
        val all = collect(selected)
        if (all.any { it.pending }) busy()
        erase(selected, all)
    }

    private fun erase(selected: Collection<Node>, all: Collection<Node>) {
        val changes = linkedMapOf<String, String?>()
        for (item in all) {
            store.check()
            item.physicalPath()?.let { changes[it] = null }
        }
        if (changes.isNotEmpty()) native.edit(changes)
        for (item in selected) item.parent?.children?.remove(item.name)
        invalidate(all)
        generation++
    }

    override suspend fun openWrite(ref: NodeRef): OutputStream = writer(ref, null)

    override suspend fun openCopy(source: Entry, staged: NodeRef): OutputStream =
        writer(staged, ExpectedOperationSource(source))

    private suspend fun writer(ref: NodeRef, source: ExpectedOperationSource?): OutputStream {
        val caller = currentCoroutineContext()
        return openStorageHandle {
            access(caller = caller) {
                checkWritable()
                val item = node(ref)
                if (item.directory || !item.created || item.size != 0L || ref in writers) conflict()
                Writer(ref, caller, source).also {
                    item.created = false
                    writers[ref] = it
                }
            }
        }
    }

    // The Rust importer requires the exact size up front. Until close, stage
    // bytes in the same encrypted, unlinked scratch file used by Luna vaults.
    private inner class Writer(private val ref: NodeRef, private val caller: CoroutineContext,
        private val source: ExpectedOperationSource?) : OutputStream(), AbortableOutput {
        private val operation = caller[OperationControl]
        private val buffer = LunaCryptWriteBuffer(cache)

        override fun write(b: Int) {
            val one = byteArrayOf(b.toByte())
            try { write(one) } finally { one.fill(0) }
        }

        override fun write(b: ByteArray, off: Int, len: Int) = synchronized(guard) {
            if (writers[ref] !== this) throw ClosedChannelException()
            try {
                checkActive(operation, caller)
                buffer.write(b, off, len)
                checkActive(operation, caller)
            } catch (failure: Throwable) {
                abort()
                throw failure
            }
        }

        override fun abort() {
            synchronized(guard) {
                if (writers[ref] === this) {
                    writers.remove(ref)
                    buffer.close()
                }
            }
        }

        override fun close() {
            synchronized(guard) {
                if (writers[ref] !== this) return
                try {
                    access(operation, caller) {
                        val item = node(ref)
                        val path = item.path()
                        if (item.pending || buffer.size != 0L || source != null) {
                            val tags = source?.let { expected ->
                                val original = file(expected.ref)
                                if (expected.version == null || !expected.matches(original.entry())) conflict()
                                native.tags(original.path())
                            }.orEmpty()
                            if (buffer.size == 0L && item.parent !== root && isMarker(item.name) { tags }) conflict()
                            val stage = if (item.pending) path else ".luna-write-${UUID.randomUUID()}.partial"
                            buffer.input { checkActive(operation, caller) }.use { native.add(stage, buffer.size, it, tags, source?.modified) }
                            if (!item.pending) {
                                try {
                                    native.edit(mapOf(path to null, stage to path))
                                } catch (failure: Throwable) {
                                    // The first publication is durable. Never guess whether
                                    // the second went through or clean up unconditionally.
                                    unusable = true
                                    throw failure
                                }
                            }
                        }
                        item.pending = false
                        item.size = buffer.size
                        item.modified = source?.modified
                        item.version = ++generation
                    }
                } finally { abort() }
            }
        }
    }

    override suspend fun openRead(ref: NodeRef): InputStream = Channels.newInputStream(openChannel(ref))
    override suspend fun openRead(ref: NodeRef, budget: ReadBudget): InputStream = Channels.newInputStream(openChannel(ref, budget))
    override suspend fun openChannel(ref: NodeRef): SeekableByteChannel = reader(ref, null)
    override suspend fun openChannel(ref: NodeRef, budget: ReadBudget): SeekableByteChannel = reader(ref, budget)

    private suspend fun reader(ref: NodeRef, budget: ReadBudget?): SeekableByteChannel = openStorageHandle {
        access(caller = currentCoroutineContext()) {
            val item = file(ref)
            Reader(ref, item.version, requireNotNull(item.size), budget, OperationControl.current).also { readers.add(it) }
        }
    }

    private inner class Reader(
        private val ref: NodeRef, private val version: Long, private val length: Long,
        private val budget: ReadBudget?, private val operation: OperationControl?,
    ) : SeekableByteChannel {
        private var at = 0L
        private var start = -1L
        private var chunk = byteArrayOf()

        override fun close() {
            synchronized(guard) {
                readers.remove(this)
                chunk.fill(0)
                chunk = byteArrayOf()
                start = -1L
            }
        }

        override fun isOpen() = synchronized(guard) {
            this in readers && acceptsOperations && operation?.cancelled != true && nodes[ref]?.version == version
        }

        private fun <T> checked(block: () -> T) = synchronized(guard) {
            if (!isOpen) throw ClosedChannelException()
            block()
        }

        override fun size() = checked { length }
        override fun position() = checked { at }
        override fun position(newPosition: Long): SeekableByteChannel = checked {
            require(newPosition >= 0)
            at = newPosition
            this
        }
        override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()
        override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()

        // Any range read fetches and authenticates a full Lockbox chunk. Charge
        // its ciphertext once, then serve small reads and seeks out of RAM.
        private fun fill(base: Long) {
            val count = minOf(CHUNK.toLong(), length - base).toInt()
            val charge = count + native.chunkOverhead()
            start = -1L
            chunk.fill(0)
            if (chunk.size < count) chunk = ByteArray(count)
            fun fetch(allowed: Int): Int {
                if (allowed < charge) throw ReadBudgetExceeded(requireNotNull(budget).max)
                if (native.read(node(ref).path(), base, chunk, 0, count) != count) {
                    fail(StorageError.IO, "Incomplete vault read")
                }
                return charge
            }
            try {
                budget?.read(charge, ::fetch) ?: fetch(charge)
                store.check()
                start = base
            } catch (failure: Throwable) {
                chunk.fill(0)
                throw failure
            }
        }

        override fun read(dst: ByteBuffer): Int = checked {
            val before = dst.position()
            try {
                access(operation ?: OperationControl.current) {
                    budget?.checkCancelled()
                    if (!dst.hasRemaining()) return@access 0
                    if (at >= length) return@access -1
                    val base = at - at % CHUNK
                    if (base != start) fill(base)
                    val offset = (at - base).toInt()
                    val count = minOf(dst.remaining(), CHUNK - offset, (length - at).coerceAtMost(CHUNK.toLong()).toInt())
                    dst.put(chunk, offset, count)
                    at += count
                    count
                }
            } catch (failure: Throwable) {
                // Revocation can race a copy into either a direct or heap buffer.
                for (index in before until dst.position()) dst.put(index, 0.toByte())
                dst.position(before)
                throw failure
            }
        }
    }

    companion object {
        private const val CHUNK = 1024 * 1024
        private const val MAX_COMPONENT_BYTES = 1024

        // Catalog names use '/' as their only separator. They never address the local filesystem.
        fun validateComponent(name: String) {
            if (name.isEmpty() || name == "." || name == ".." || '/' in name || name.equals(LOCKBOX_HEAD, true) ||
                name.any(Char::isISOControl) || name.length > MAX_COMPONENT_BYTES ||
                name.toByteArray().let { it.size > MAX_COMPONENT_BYTES || it.decodeToString() != name }) {
                fail(StorageError.INVALID_NAME, "Invalid LunaLockbox name")
            }
        }

        private const val MARKER_NAME = ".luna-directory-"
        private const val MARKER_TAG = "luna-directory:"

        private fun join(parent: String, name: String) = if (parent.isEmpty()) name else "$parent/$name"

        private fun isMarker(name: String, tags: () -> List<String>): Boolean {
            if (!name.startsWith(MARKER_NAME)) return false
            val token = name.removePrefix(MARKER_NAME)
            if (runCatching { UUID.fromString(token).toString() }.getOrNull() != token) return false
            return tags().singleOrNull() == "$MARKER_TAG$token"
        }

        private fun fail(reason: StorageError, message: String): Nothing = throw StorageException(reason, message)
        private fun conflict(): Nothing = fail(StorageError.CONFLICT, "Vault item changed or already exists")
        private fun busy(): Nothing = throw StorageException(StorageError.CONFLICT, "Vault item in use",
            detail = StorageFailureDetail.Delete.BUSY)

        fun open(store: LockboxStore, password: ByteArray, create: Boolean, title: String,
            bookmark: Destination.RemoteVault, cache: File, cipher: Int = 1, checkpoint: String? = null): LockboxStorageProvider =
            mount(store, password, create, title, bookmark, null, cache, cipher, checkpoint)

        fun openLocal(directory: File, cache: File, password: ByteArray, create: Boolean, writable: Boolean,
            cipher: Int = 1, checkpoint: String? = null): LockboxStorageProvider = try {
            mount(LocalLockboxStore(directory, writable), password, create, directory.name.ifEmpty { directory.path },
                null, directory, cache, cipher, checkpoint)
        } finally { password.fill(0) }

        private fun mount(store: LockboxStore, password: ByteArray, create: Boolean, title: String,
            bookmark: Destination.RemoteVault?, directory: File?, cache: File, cipher: Int, checkpoint: String?): LockboxStorageProvider {
            val guarded = GuardedStore(store)
            val operation = OperationControl.current
            var opened: NativeLockbox? = null
            try {
                val native = NativeLockbox(guarded).also { opened = it }
                fun active() {
                    if (operation?.cancelled == true) throw CancellationException("Vault opening cancelled")
                }
                return guarded.during(operation, ::active) {
                    native.open(password, create, cipher, checkpoint)
                    active()
                    LockboxStorageProvider(guarded, native, title, bookmark, directory, cache).also {
                        it.load()
                        active()
                    }
                }
            } catch (failure: Throwable) {
                runCatching { opened?.close() ?: guarded.close() }
                throw failure
            } finally { password.fill(0) }
        }
    }
}
