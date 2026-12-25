package com.lunaexplorer.app.storage

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import com.lunaexplorer.app.AppGraph
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.R
import com.lunaexplorer.app.debug.DebugLog
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.ServedFolder
import com.lunaexplorer.core.KeepVersions
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.validateName
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.PathAddressable
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.protectVaultBacking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

// Binder entry points read saved roots without the UI and block on providers off the main thread.
class LunaDocumentsProvider : DocumentsProvider() {
    private val thread by lazy { HandlerThread("luna-documents").apply { start() } }
    private val handler by lazy { Handler(thread.looper) }
    @Volatile private var served: Served? = null

    private class Served(val generation: Long, val loadedAt: Long, val roots: List<ServedRoot>)
    private class ServedRoot(val folder: ServedFolder, val provider: StorageProvider, val ref: NodeRef,
        val network: NetworkDocumentRoot? = null) {
        val id = network?.identity ?: rootId(folder.path)
        val title = folder.name.ifBlank { titleOf(folder.path) }
        val writable = !folder.readOnly && network?.canWrite != false
        fun documentId(item: NodeRef): String = if (network == null) idOf(item) else networkId(id, item)

        fun canWriteDirectly(item: NodeRef): Boolean = writable &&
            (network != null || (provider as PathAddressable).pathOf(item) != null)

        fun containsLocal(item: NodeRef): Boolean {
            if (network != null || ref.provider != item.provider) return false
            if (ref == item) return true
            return try { runBlocking { provider.isDescendant(item, ref) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: StorageException) {
                if (error.reason != StorageError.NOT_FOUND) throw error
                false
            }
        }

        // Android can query all root documents while building the picker, before a server is chosen.
        fun description(): Entry = Entry(ref, title, directory = true,
            capabilities = if (writable) setOf(Capability.LIST, Capability.CREATE) else setOf(Capability.LIST))
    }

    private inner class Located(val root: ServedRoot, val ref: NodeRef) {
        val provider get() = root.provider
        val network get() = root.network
        var authorized: (() -> Boolean)? = null
            private set

        suspend fun stat(graph: AppGraph, writing: Boolean = false): Entry {
            val scope = network ?: return provider.stat(ref)
            graph.prepareForWork()
            scope.checkAccess(graph)
            authorized = networkAccess(scope, graph, writing)
            return scope.verify(provider, ref).also { checkAccess() }
        }

        fun checkAccess() {
            if (authorized?.invoke() == false) throw FileNotFoundException("This document is no longer available")
        }

        fun requireWritable() {
            if (!root.writable) throw UnsupportedOperationException("This folder is served read-only")
        }

        fun requireName(name: String) {
            validateName(name)
            if (network?.acceptsName(name) == false) throw IllegalArgumentException("Invalid document name")
        }

        fun requireMutableItem() {
            requireWritable()
            if (ref == root.ref) throw UnsupportedOperationException("A served folder cannot be renamed or deleted")
        }
    }

    override fun onCreate(): Boolean = true

    private val authority: String get() = authority(requireNotNull(context))
    private fun graph(): AppGraph = (graphOverride ?: applicationGraph)(requireNotNull(context))

    /** Routes the legacy query overload to the Bundle overload the framework uses. */
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?, signal: CancellationSignal?): Cursor? =
        query(uri, projection, null as Bundle?, signal)

    override fun queryRoots(projection: Array<String>?): Cursor = guard {
        val cursor = MatrixCursor(projection ?: ROOT_COLUMNS)
        val roots = servedRoots()
        for (root in roots) {
            val local = root.network == null
            val entry = if (!local) root.description() else try { runBlocking { root.provider.stat(root.ref) } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { continue }
            if (!entry.directory) continue
            var flags = Root.FLAG_SUPPORTS_IS_CHILD
            if (Capability.CREATE in entry.capabilities && root.canWriteDirectly(root.ref) &&
                (!local || roots.none { !it.writable && it.containsLocal(root.ref) })) flags = flags or Root.FLAG_SUPPORTS_CREATE
            if (local) flags = flags or Root.FLAG_LOCAL_ONLY
            cursor.newRow()
                .add(Root.COLUMN_ROOT_ID, root.id)
                .add(Root.COLUMN_FLAGS, flags)
                .add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
                .add(Root.COLUMN_TITLE, root.title)
                .add(Root.COLUMN_SUMMARY, root.folder.path)
                .add(Root.COLUMN_DOCUMENT_ID, root.documentId(root.ref))
                .add(Root.COLUMN_AVAILABLE_BYTES, if (local) availableBytes(root) else null)
        }
        cursor
    }

    private fun availableBytes(root: ServedRoot): Long? = try { runBlocking { root.provider.availableBytes(root.ref) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }

    private fun describe(item: Located): Entry =
        if (item.network != null && item.ref == item.root.ref) item.root.description()
        else runBlocking { item.stat(graph()) }

    override fun queryDocument(documentId: String, projection: Array<String>?): Cursor = guard {
        val item = locate(documentId)
        val entry = describe(item)
        MatrixCursor(projection ?: DOCUMENT_COLUMNS).also { row(it, item.root, entry) }
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<String>?, sortOrder: String?): Cursor = guard {
        val item = locate(parentDocumentId)
        val provider = item.provider
        val network = item.network
        val cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        val flags = projection == null || Document.COLUMN_FLAGS in projection
        val nested = if (network == null && flags && item.root.writable)
            servedRoots().filter { it.network == null }.associateBy { it.ref } else emptyMap()
        val uri = DocumentsContract.buildChildDocumentsUri(authority, parentDocumentId)
        val resolver = requireNotNull(context).contentResolver
        cursor.setNotificationUri(resolver, uri)
        try {
            runBlocking {
                if (network != null && !item.stat(graph()).directory) throw FileNotFoundException("Not a folder")
                val children = if (flags && provider is DocumentListing) provider.listDocuments(item.ref) else provider.list(item.ref)
                children.collect { batch ->
                    for (entry in batch) {
                        if (network != null && (entry.link || entry.ref == item.ref || !network.contains(item.ref, entry.ref))) continue
                        row(cursor, nested[entry.ref] ?: item.root, entry)
                    }
                }
                item.checkAccess()
            }
            cursor
        } catch (cancelled: CancellationException) {
            cursor.close()
            throw cancelled
        } catch (failure: Exception) {
            cursor.close()
            if (network == null || failure is FileNotFoundException) throw failure
            val message = if (failure is StorageException && failure.reason == StorageError.AUTH)
                "Unlock the credential vault or check the connection in Luna Explorer"
            else "Could not open this folder. Check the connection in Luna Explorer."
            MatrixCursor(projection ?: DOCUMENT_COLUMNS).apply {
                setNotificationUri(resolver, uri)
                extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, message) }
            }
        }
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean = try {
        val parent = locate(parentDocumentId)
        val child = locate(documentId)
        parent.provider === child.provider && if (parent.network != null) {
            parent.root.id == child.root.id && parent.network!!.contains(parent.ref, child.ref)
        } else runBlocking { parent.provider.isDescendant(child.ref, parent.ref) }
    } catch (cancelled: CancellationException) { throw cancelled }
      catch (_: Exception) { false }

    override fun getDocumentType(documentId: String): String = guard { mimeOf(describe(locate(documentId))) }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor = guard {
        signal?.throwIfCanceled()
        val item = locate(documentId)
        val graph = graph()
        val ref = item.ref
        if (mode !in FILE_MODES) throw IllegalArgumentException("Invalid document mode")
        val writing = mode != "r"
        if (writing) item.requireWritable()
        val entry = blocking(signal) { item.stat(graph, writing) }
        if (entry.directory) throw FileNotFoundException("${entry.name} is a folder")
        if (writing) graph.providers.protectVaultBacking(ref)
        val network = item.network
        val context = requireNotNull(context)
        if (writing && network != null) {
            if (!RemoteDocumentWrites.canWrite(entry)) throw UnsupportedOperationException("This file is read-only")
            return blocking(signal) {
                RemoteDocumentWrites.open(context, graph, entry, mode, item.root.id, handler, item::checkAccess)
            }
        }
        val path = (item.provider as? PathAddressable)?.pathOf(ref)
        if (path != null) {
            if (writing && Capability.WRITE !in entry.capabilities) throw FileNotFoundException("${entry.name} cannot be written")
            signal?.throwIfCanceled()
            return ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.parseMode(mode))
        }
        if (writing) throw UnsupportedOperationException("Files on ${ref.provider} storage are served for reading only")
        if (Capability.READ !in entry.capabilities) throw FileNotFoundException("This file cannot be read")
        val caller = runCatching { callingPackage }.getOrNull() ?: "Another app"
        signal?.throwIfCanceled()
        val external = Binder.getCallingPid() != Process.myPid() && caller != context.packageName
        StreamProvider.openForReading(context, item.provider, ref, handler, caller, allowProxy = external,
            entry = entry, authorized = item.authorized)
    }

    private fun networkAccess(network: NetworkDocumentRoot, graph: AppGraph, writing: Boolean): () -> Boolean {
        val session = graph.vault.session
        var checked = -1L
        return {
            val current = generation.get()
            val credentials = !network.needsCredentials || graph.vault.open && graph.vault.session === session
            credentials && (checked == current || (network.matches(graph) && servedRoots().any {
                it.network?.identity == network.identity && (!writing || it.writable)
            }).also { if (it) checked = current })
        }
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String = guard {
        val item = locate(parentDocumentId)
        item.requireWritable()
        item.requireName(displayName)
        val graph = graph()
        graph.providers.protectVaultBacking(item.ref)
        val created = runBlocking {
            val parent = item.stat(graph, writing = true)
            if (!parent.directory || !item.root.canWriteDirectly(item.ref) || Capability.CREATE !in parent.capabilities)
                throw UnsupportedOperationException("This folder cannot accept files")
            item.provider.create(item.ref, displayName, directory = mimeType == Document.MIME_TYPE_DIR, mimeType = mimeType)
        }
        if (item.provider === graph.b2 && !created.directory) graph.b2.finishDocumentCreation(created.ref)
        childrenChanged(parentDocumentId)
        item.root.documentId(created.ref)
    }

    override fun deleteDocument(documentId: String) {
        guard {
            val item = locate(documentId)
            item.requireMutableItem()
            val graph = graph()
            graph.providers.protectVaultBacking(item.ref, includesChildren = true)
            val parent = runBlocking(KeepVersions()) {
                if (Capability.DELETE !in item.stat(graph, writing = true).capabilities) throw UnsupportedOperationException("Cannot delete this item")
                val parent = item.provider.parentOf(item.ref)
                item.checkAccess()
                item.provider.delete(item.ref)
                parent
            }
            parent?.let { childrenChanged(item.root.documentId(it)) }
        }
    }

    override fun renameDocument(documentId: String, displayName: String): String? = guard {
        val item = locate(documentId)
        item.requireMutableItem()
        item.requireName(displayName)
        val graph = graph()
        graph.providers.protectVaultBacking(item.ref, includesChildren = true)
        val renamed = runBlocking(KeepVersions()) {
            if (Capability.RENAME !in item.stat(graph, writing = true).capabilities) throw UnsupportedOperationException("Cannot rename this item")
            item.provider.rename(item.ref, displayName)
        }
        runBlocking { item.provider.parentOf(renamed.ref) }?.let { childrenChanged(item.root.documentId(it)) }
        item.root.documentId(renamed.ref).takeIf { it != documentId }
    }

    private fun servedRoots(): List<ServedRoot> {
        val now = System.nanoTime()
        val current = generation.get()
        served?.takeIf { it.generation == current && now - it.loadedAt < CACHE_NANOS }?.let { return it.roots }
        val graph = graph()
        val state = runBlocking { graph.database.loadSession() } ?: return emptyList()
        if (!state.preferences.documentsProvider) return emptyList()
        val local = graph.providers.all.firstOrNull { it.id == graph.local.id }
        val roots = state.preferences.servedFolders.distinctBy { it.identity }.mapNotNull { folder ->
            val remote = folder.remote
            if (remote != null) {
                val network = folder.resolveNetwork(state) ?: return@mapNotNull null
                ServedRoot(folder, graph.providers.provider(remote), remote, network)
            } else {
                val ref = (local as? PathAddressable)?.refFor(folder.path) ?: return@mapNotNull null
                ServedRoot(folder, local, ref)
            }
        }
        served = Served(current, now, roots)
        return roots
    }

    // Remote IDs include the served root, so nested tree grants never inherit a different root's rights.
    private fun locate(documentId: String): Located {
        val scoped = documentId.startsWith(NETWORK_PREFIX)
        val payload = if (scoped) documentId.removePrefix(NETWORK_PREFIX) else documentId
        val ref = refOf(if (scoped) payload.substringAfter(':', "") else payload)
        val roots = servedRoots()
        if (scoped) {
            val root = roots.firstOrNull { it.network?.identity == payload.substringBefore(':') }
            if (root?.network?.contains(ref) == true) return Located(root, ref)
        } else {
            // Old local IDs are shared between overlapping roots. Honor the stricter permission.
            val root = roots.firstOrNull { !it.writable && it.containsLocal(ref) }
                ?: roots.firstOrNull { it.network == null && it.ref == ref }
                ?: roots.firstOrNull { it.containsLocal(ref) }
            if (root != null) return Located(root, ref)
        }
        throw FileNotFoundException("This item is not in a folder Luna serves")
    }

    private fun row(cursor: MatrixCursor, root: ServedRoot, entry: Entry) {
        val capabilities = entry.capabilities
        val network = root.network
        var flags = 0
        if (root.writable) {
            if (entry.directory) {
                if (Capability.CREATE in capabilities && root.canWriteDirectly(entry.ref)) flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
            } else {
                val writable = if (network == null) Capability.WRITE in capabilities && root.canWriteDirectly(entry.ref)
                    else RemoteDocumentWrites.canWrite(entry)
                if (writable) flags = flags or Document.FLAG_SUPPORTS_WRITE
            }
            if (entry.ref != root.ref) {
                if (Capability.DELETE in capabilities) flags = flags or Document.FLAG_SUPPORTS_DELETE
                if (Capability.RENAME in capabilities) flags = flags or Document.FLAG_SUPPORTS_RENAME
            }
        }
        cursor.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, root.documentId(entry.ref))
            .add(Document.COLUMN_DISPLAY_NAME, entry.name)
            .add(Document.COLUMN_MIME_TYPE, mimeOf(entry))
            .add(Document.COLUMN_SIZE, entry.size)
            .add(Document.COLUMN_LAST_MODIFIED, entry.modified)
            .add(Document.COLUMN_FLAGS, flags)
    }

    private fun childrenChanged(parentId: String) {
        runCatching {
            context?.contentResolver?.notifyChange(DocumentsContract.buildChildDocumentsUri(authority, parentId), null)
        }
    }

    private fun <T> blocking(signal: CancellationSignal?, block: suspend () -> T): T = runBlocking {
        val job = coroutineContext.job
        signal?.setOnCancelListener { job.cancel() }
        try {
            signal?.throwIfCanceled()
            block()
        } finally {
            signal?.setOnCancelListener(null)
        }
    }

    /** Maps failures to exceptions the framework can carry across the binder; any other exception ends the process. */
    private inline fun <T> guard(block: () -> T): T = try { block() } catch (error: Exception) {
        throw when (error) {
            is CancellationException -> OperationCanceledException(error.message)
            is FileNotFoundException, is UnsupportedOperationException, is IllegalArgumentException,
            is IllegalStateException, is SecurityException, is OperationCanceledException -> error
            is StorageException ->
                if (error.reason == StorageError.UNSUPPORTED) UnsupportedOperationException(error.message, error)
                else FileNotFoundException(error.message)
            else -> {
                DebugLog.w(TAG, error) { "A document request failed: ${error.message}" }
                FileNotFoundException(error.message ?: error.javaClass.simpleName)
            }
        }
    }

    companion object {
        private const val NETWORK_PREFIX = "network:"
        private fun networkId(rootId: String, ref: NodeRef) = "$NETWORK_PREFIX$rootId:${idOf(ref)}"

        internal fun publishedFolders(state: BrowserState): List<ServedFolder> {
            if (!state.preferences.documentsProvider) return emptyList()
            return state.preferences.servedFolders.filter { it.remote == null || it.resolveNetwork(state) != null }
        }

        private fun ServedFolder.resolveNetwork(state: BrowserState): NetworkDocumentRoot? {
            val root = NetworkDocumentRoot.resolve(state, remote ?: return null) ?: return null
            return root.takeIf { networkIdentity == it.identity }
        }

        private fun NetworkDocumentRoot.checkAccess(graph: AppGraph) {
            if (!matches(graph)) throw FileNotFoundException("This connection has changed")
            if (needsCredentials && !graph.vault.open) {
                throw StorageException(StorageError.AUTH, "Unlock the credential vault in Luna Explorer")
            }
        }

        internal suspend fun verifyQueuedWrite(graph: AppGraph, request: OperationRequest) {
            val state = graph.database.loadSession()
            val target = requireNotNull(request.expectedReplacement).ref
            val parent = requireNotNull(request.destination)
            val network = state?.takeIf { it.preferences.documentsProvider }?.preferences?.servedFolders
                ?.asSequence()?.filterNot { it.readOnly }?.mapNotNull { it.resolveNetwork(state) }
                ?.firstOrNull { it.identity == request.documentRootId && it.canWrite && it.contains(parent, target) }
                ?: throw FileNotFoundException("This folder is no longer served for writing")
            network.checkAccess(graph)
            val provider = graph.providers.provider(target)
            val entry = network.verify(provider, target)
            if (!RemoteDocumentWrites.canWrite(entry) || provider.parentOf(target) != parent || entry.name != request.name) {
                throw FileNotFoundException("The shared document has changed")
            }
        }

        internal fun writeFinished(context: Context, request: OperationRequest) {
            val id = request.documentRootId ?: return
            val file = request.expectedReplacement?.ref ?: return
            val parent = request.destination ?: return
            val authority = authority(context)
            runCatching {
                context.contentResolver.notifyChange(DocumentsContract.buildDocumentUri(authority, networkId(id, file)), null)
                context.contentResolver.notifyChange(DocumentsContract.buildChildDocumentsUri(authority, networkId(id, parent)), null)
            }
        }

        private const val TAG = "Documents"
        private val FILE_MODES = setOf("r", "w", "wt", "wa", "rw", "rwt")
        private const val CACHE_NANOS = 2_000_000_000L
        private val ROOT_COLUMNS = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_FLAGS, Root.COLUMN_ICON, Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_AVAILABLE_BYTES)
        private val DOCUMENT_COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)
        private val generation = AtomicLong()
        private val applicationGraph: (Context) -> AppGraph = { (it.applicationContext as LunaApplication).graph }
        /** Test seam: replaces the application's graph. */
        internal var graphOverride: ((Context) -> AppGraph)? = null

        fun authority(context: Context): String = "${context.packageName}.documents"
        fun component(context: Context): ComponentName = ComponentName(context, LunaDocumentsProvider::class.java)

        /** Document id format: `providerId:urlSafeEncodedKey`. */
        internal fun idOf(ref: NodeRef): String = "${ref.provider}:${StreamProvider.encodeKey(ref.key)}"

        private fun refOf(documentId: String): NodeRef {
            val split = documentId.indexOf(':')
            if (split <= 0) throw FileNotFoundException("Not one of Luna's documents")
            val key = StreamProvider.decodeKey(documentId.substring(split + 1))
                ?: throw FileNotFoundException("Not one of Luna's documents")
            return NodeRef(documentId.substring(0, split), key)
        }

        private fun rootId(path: String): String =
            MessageDigest.getInstance("SHA-256").digest(path.toByteArray()).take(12).joinToString("") { "%02x".format(it) }

        internal fun titleOf(path: String): String = path.trimEnd('/').substringAfterLast('/').ifEmpty { path }

        private fun mimeOf(entry: Entry): String = if (entry.directory) Document.MIME_TYPE_DIR else entry.mimeType

        /** A binder call; run it off the main thread. */
        fun setEnabled(context: Context, enabled: Boolean) {
            context.packageManager.setComponentEnabledSetting(component(context),
                if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP)
        }

        /** Call after the session with the changed served list is saved: drops cached roots and makes pickers re-query. */
        fun rootsChanged(context: Context) {
            generation.incrementAndGet()
            context.contentResolver.notifyChange(DocumentsContract.buildRootsUri(authority(context)), null)
        }
    }
}
