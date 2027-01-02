package com.lunaexplorer.app.ui

import com.lunaexplorer.app.AppGraph
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.canCopyFiles
import com.lunaexplorer.app.model.canDeleteFiles
import com.lunaexplorer.app.model.canMoveFiles
import com.lunaexplorer.app.model.Clipboard
import com.lunaexplorer.app.model.ExtractPlan
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.Screen
import com.lunaexplorer.app.model.VersionedDelete
import com.lunaexplorer.app.model.View
import com.lunaexplorer.app.storage.lockbox.LockboxStorageProvider
import com.lunaexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.util.UUID

class BrowserOperations internal constructor(
    private val graph: AppGraph,
    private val scope: CoroutineScope,
    private val _state: MutableStateFlow<BrowserState>,
    private val resolver: PathResolver,
    private val showMessage: (String) -> Unit,
) {
    internal class VaultPrompt(
        val request: OperationRequest,
        val title: String,
        val secret: String,
        val onQueued: (OperationRequest) -> Unit,
        val importOptions: Boolean,
        val chooseImportMode: Boolean,
    )

    private val pendingVault = MutableStateFlow<VaultPrompt?>(null)
    internal val vaultPrompt = pendingVault.asStateFlow()

    internal fun canOverwrite(refs: List<NodeRef>): Boolean = refs.isNotEmpty() &&
        refs.all { runCatching { graph.providers.provider(it) is OverwriteDeletion }.getOrDefault(false) }

    internal fun canOverwriteEntries(entries: List<Entry>): Boolean =
        canOverwrite(entries.map { it.ref }) && entries.all { !it.link && Capability.DELETE in it.capabilities }

    internal suspend fun canOverwriteFiles(refs: List<NodeRef>): Boolean {
        if (!canOverwrite(refs)) return false
        return try {
            withContext(Dispatchers.IO) {
                if (refs.any(::isLiveDatabase)) return@withContext false
                val entries = refs.map { graph.providers.provider(it).stat(it) }
                canOverwriteEntries(entries) && entries.all { it.directory || Capability.WRITE in it.capabilities }
            }
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            false
        }
    }

    private fun isLiveDatabase(ref: NodeRef) = resolver.pathOf(ref)?.let(graph.database::isLiveDatabase) == true

    fun closeVault(providerId: String) {
        val prompt = pendingVault.value ?: return
        if (prompt.request.destination?.provider == providerId || prompt.request.sources.any { it.provider == providerId }) {
            pendingVault.compareAndSet(prompt, null)
        }
    }

    internal fun cancelVaultPrompt() { pendingVault.value = null }

    internal fun confirmVaultPrompt(prompt: VaultPrompt, move: Boolean, overwrite: Boolean,
        skipTransfer: Boolean, skipDelete: Boolean, verify: Boolean? = prompt.request.verify) {
        if (!pendingVault.compareAndSet(prompt, null)) return
        _state.update { state -> state.copy(session = state.session.copy(
            skipVaultTransferWarning = state.session.skipVaultTransferWarning || skipTransfer,
            skipVaultDeleteWarning = state.session.skipVaultDeleteWarning || skipDelete,
        )) }
        val request = if (prompt.importOptions || prompt.chooseImportMode) {
            val removeOriginals = prompt.importOptions && move
            prompt.request.copy(type = if (removeOriginals) OperationType.MOVE else OperationType.COPY,
                overwriteSource = removeOriginals && overwrite && canOverwrite(prompt.request.sources), vaultConfirmed = true)
        } else prompt.request.copy(vaultConfirmed = true)
        enqueue(request.copy(verify = verify), prompt.title, prompt.secret, prompt.onQueued,
            snapshotCopies = prompt.chooseImportMode && request.type == OperationType.COPY)
    }

    fun copySelection(move: Boolean) = copyEntries(_state.value.selectedEntries, move)

    internal fun copyViewerEntry(entry: Entry, move: Boolean) {
        if (entry.directory || entry.ref.provider == graph.incoming.id || entry.ref.provider == graph.insideArchives.id) return
        copyEntries(listOf(entry), move)
    }

    private val transfers = MutableSharedFlow<String>(extraBufferCapacity = 1)
    internal val lockboxTransfers = transfers.asSharedFlow()

    internal fun copyLockboxEntries(entries: List<Entry>, move: Boolean) {
        val id = entries.firstOrNull()?.ref?.provider ?: return
        if (entries.any { it.ref.provider != id || it.directory || it.version == null }) return
        copyEntries(entries, move, id)
    }

    private fun copyEntries(entries: List<Entry>, move: Boolean, lockbox: String? = null) {
        if (!entries.canCopyFiles || move && !entries.canDeleteFiles) return
        val vaults = entries.mapNotNullTo(mutableSetOf()) { entry -> entry.ref.provider.takeIf { entry.ref.isVaultEntry } }
        _state.update { state ->
            if (!vaults.all(graph.fileVaults::allowsAccess)) return
            if (lockbox != null && graph.fileVaults.lockbox(lockbox) == null) return
            val existing = state.clipboard?.takeIf { it.move == move && it.extract == null }
            val expected = guardedSources(entries, state.view)
            if (!vaults.all(graph.fileVaults::allowsAccess) || lockbox != null && expected.size != entries.size) return
            val combined = if (existing == null) Clipboard(entries, move, expectedSources = expected)
            else {
                val files = existing.entries.associateByTo(linkedMapOf()) { it.ref }
                val guards = existing.expectedSources.associateByTo(linkedMapOf()) { it.ref }
                val refreshed = expected.associateBy { it.ref }
                // Explicitly reselecting a guarded file refreshes the entry and its version together.
                guards.putAll(refreshed)
                for (entry in entries) if (entry.ref !in files || entry.ref in refreshed) files[entry.ref] = entry
                Clipboard(files.values.toList(), move, expectedSources = guards.values.toList(), verify = existing.verify)
            }
            state.copy(clipboard = combined, selected = emptySet())
        }
        if (lockbox != null) transfers.tryEmit(lockbox)
    }

    fun carryExtract(archive: Entry, plan: ExtractPlan) {
        _state.update {
            it.copy(clipboard = Clipboard(listOf(archive), move = false, extract = plan,
                expectedSources = guardedSources(listOf(archive), it.view)), selected = emptySet())
        }
    }

    fun clearClipboard() { _state.update { it.copy(clipboard = null) } }

    private fun clearPastedSelection(clipboard: Clipboard) {
        _state.update { if (it.clipboard?.entries === clipboard.entries) it.copy(clipboard = null) else it }
    }

    internal fun verifyClipboard(verify: Boolean) {
        _state.update { it.copy(clipboard = it.clipboard?.copy(verify = verify)) }
    }

    internal fun isExtraction(clipboard: Clipboard): Boolean = !clipboard.move &&
        (clipboard.extract != null || clipboard.entries.any { it.ref.provider == graph.insideArchives.id })

    /** [keep] retains a copied selection for another paste; a move always clears the clipboard. */
    fun paste(keep: Boolean = false) {
        val state = _state.value
        val clipboard = state.clipboard ?: return
        val destination = state.location?.ref ?: return
        if (state.dropHere?.ref != destination) {
            // Unlocking a protected archive can reload the same folder while the password dialog closes.
            val tab = state.activeTabId
            fun waiting(current: BrowserState) = current.loading && current.screen == Screen.BROWSER && current.error == null &&
                current.activeTabId == tab && (current.view as? View.Folder)?.ref == destination && current.clipboard === clipboard
            if (isExtraction(clipboard) && waiting(state)) scope.launch {
                val current = _state.first { !waiting(it) || it.dropHere != null }
                if (current.activeTabId == tab && current.dropHere?.ref == destination &&
                    current.location?.ref == destination && current.clipboard === clipboard) paste(keep)
            }
            return
        }
        val unpacking = clipboard.extract
        val verify = clipboard.verify ?: _state.value.preferences.verifyTransfers
        if (unpacking != null) {
            val archive = clipboard.entries.firstOrNull() ?: return
            submit(extractRequest(archive, unpacking.copy(verify = verify), destination, clipboard.expectedSources),
                "Extract ${archive.name} to ${_state.value.location?.title}", unpacking.password,
                onQueued = { clearPastedSelection(clipboard) },
            )
            return
        }
        scope.launch {
            val expected = clipboard.expectedSources.associateBy { it.ref }
            // Luna's own databases are live and use a write-ahead log; copy a consistent snapshot instead.
            val sources = try {
                clipboard.entries.map { entry ->
                    if (clipboard.move) entry.ref else {
                        val guard = expected[entry.ref]
                        if (guard != null && isLiveDatabase(entry.ref) && !guard.matches(graph.providers.provider(entry.ref).stat(entry.ref))) {
                            throw StorageException(StorageError.CONFLICT, "The source changed. Refresh the virtual folder and select it again.")
                        }
                        snapshotOfLiveDatabase(entry.ref, entry.name) ?: entry.ref
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                showMessage(error.message ?: "Could not prepare the files for copying")
                return@launch
            }
            val action = when {
                clipboard.move -> "Move"
                isExtraction(clipboard) -> "Extract"
                else -> "Copy"
            }
            submit(OperationRequest(type = if (clipboard.move) OperationType.MOVE else OperationType.COPY,
                sources = sources, destination = destination, verify = verify,
                expectedSources = sources.mapNotNull(expected::get)),
                "$action ${clipboard.entries.size} item(s) to ${_state.value.location?.title}",
                allowImportOptions = clipboard.entries.canMoveFiles && sources == clipboard.entries.map { it.ref },
                onQueued = { queued -> if (queued.type == OperationType.MOVE || !keep) clearPastedSelection(clipboard) })
        }
    }

    private suspend fun <T> withLockbox(id: String, action: suspend (LockboxStorageProvider) -> T): T =
        withContext(Dispatchers.IO) {
            val mount = checkNotNull(graph.fileVaults.lockbox(id))
            val result = action(mount)
            ensureActive()
            check(graph.fileVaults.lockbox(id) === mount)
            result
        }

    internal suspend fun checkedLocalPath(entry: Entry, includeChildren: Boolean = false): String {
        require(entry.ref.provider == graph.local.id && !entry.link)
        graph.providers.protectVaultBacking(entry.ref, includesChildren = includeChildren)
        val actual = graph.providers.provider(entry.ref).stat(entry.ref)
        if (!ExpectedOperationSource(entry).matches(actual)) throw StorageException(StorageError.CONFLICT, "Selection changed")
        require(entry.directory || Capability.READ in actual.capabilities)
        val path = requireNotNull(resolver.pathOf(entry.ref))
        require(!isLiveDatabase(entry.ref) && (!includeChildren || !graph.database.containsLiveDatabase(path)))
        return path
    }

    internal suspend fun previewLockboxImport(destination: NodeRef, source: Entry, manifest: Entry?,
        name: String, options: TagImportOptions) = withLockbox(destination.provider) { mount ->
        val sourcePath = checkedLocalPath(source, includeChildren = source.directory)
        val manifestPath = manifest?.let { checkedLocalPath(it) }
        mount.previewTaggedTree(sourcePath, manifestPath, destination, name, options)
    }

    internal suspend fun importLockboxTags(destination: NodeRef, manifest: Entry, options: TagImportOptions,
        applyVersion: Long? = null) = withLockbox(destination.provider) { mount ->
        val path = checkedLocalPath(manifest)
        mount.importTags(path, destination, options, dryRun = applyVersion == null, expectedVersion = applyVersion)
    }

    internal suspend fun exportLockboxTags(id: String, folder: Entry, name: String) = withLockbox(id) { mount ->
        mount.exportTags(checkedLocalOutput(folder, name))
    }

    internal suspend fun checkedLocalOutput(folder: Entry, name: String): String {
        validateName(name)
        require(folder.directory && Capability.CREATE in folder.capabilities)
        val directory = checkedLocalPath(folder)
        val target = File(directory, name)
        val ref = requireNotNull(resolver.refFor(target.path))
        require(ref.provider == graph.local.id && !isLiveDatabase(ref))
        graph.providers.protectVaultBacking(ref)
        return target.path
    }

    internal fun importIntoVault(destination: NodeRef, entries: List<Entry>, manifest: Entry? = null,
        options: TagImportOptions? = null, name: String? = null) {
        if (!destination.isVaultEntry || entries.isEmpty() || entries.any { it.ref.provider == destination.provider }) return
        val tagged = manifest != null || options != null
        if (tagged && (graph.fileVaults.lockbox(destination.provider)?.writable != true ||
            entries.singleOrNull()?.let { it.directory != (options?.singleFile == true) && !it.link &&
                it.ref.provider == graph.local.id } != true ||
            manifest != null && (manifest.ref.provider != graph.local.id || manifest.directory || manifest.link))) {
            showMessage("Select one local source and a separate tag manifest.")
            return
        }
        val request = OperationRequest(type = OperationType.COPY, sources = entries.map { it.ref }, destination = destination,
            expectedSources = if (tagged) entries.map(::ExpectedOperationSource) else emptyList(), name = name,
            tagManifest = manifest?.let(::ExpectedOperationSource), tagImportOptions = options)
        scope.launch {
            try {
                if (manifest != null) {
                    val separate = withContext(Dispatchers.IO) {
                        val source = resolver.pathOf(entries.single().ref) ?: return@withContext false
                        val path = resolver.pathOf(manifest.ref) ?: return@withContext false
                        !isLiveDatabase(manifest.ref) &&
                            !File(path).canonicalFile.toPath().startsWith(File(source).canonicalFile.toPath())
                    }
                    if (!separate) {
                        showMessage("Choose a local tag manifest outside the source folder.")
                        return@launch
                    }
                }
                val canMove = withContext(Dispatchers.IO) {
                    if (entries.any { tagged && isLiveDatabase(it.ref) ||
                            it.directory && resolver.pathOf(it.ref)?.let(graph.database::containsLiveDatabase) == true }) {
                        return@withContext null
                    }
                    !tagged && entries.all { Capability.DELETE in it.capabilities && !isLiveDatabase(it.ref) }
                }
                val state = _state.value
                if (state.screen != Screen.BROWSER || (state.view as? View.Folder)?.ref != destination ||
                    !request.vaultProviders.all(graph.fileVaults::allowsAccess)) return@launch
                if (canMove == null) {
                    showMessage("Select Luna’s live databases individually to copy a consistent snapshot.")
                    return@launch
                }
                submit(request, "Vault import", allowImportOptions = canMove, chooseImportMode = true)
            } catch (error: Exception) { ensureActive(); showMessage("Could not prepare the vault import") }
        }
    }

    private suspend fun snapshotOfLiveDatabase(ref: NodeRef, name: String? = null): NodeRef? {
        val path = resolver.pathOf(ref) ?: return null
        if (!graph.database.isLiveDatabase(path)) return null
        graph.temporaryCopies.requireCopy("Luna needs a consistent local snapshot to copy a live database.")
        val copy = graph.database.snapshot(path, name ?: File(path).name) ?: return null
        return resolver.refFor(copy.absolutePath) ?: run {
            withContext(Dispatchers.IO) { copy.parentFile?.deleteRecursively() }
            throw StorageException(StorageError.IO, "Could not access the database snapshot for copying")
        }
    }

    internal fun renameVerification(entries: List<Entry>): Boolean? =
        _state.value.preferences.verifyTransfers.takeIf {
            graph.providers.all.any { provider ->
                Feature.PREFIX_FOLDERS in provider.features && entries.any { it.ref.provider == provider.id }
            }
        }

    fun renameEntry(entry: Entry, name: String, verify: Boolean? = null) {
        val state = _state.value
        val virtual = state.view as? View.VirtualFolder
        val lockbox = entry.ref.isVaultEntry && graph.fileVaults.lockbox(entry.ref.provider) != null
        fun queue(parent: NodeRef?) {
            val expected = if (lockbox || virtual != null) listOf(ExpectedOperationSource(entry)) else emptyList()
            submit(OperationRequest(type = OperationType.RENAME, sources = listOf(entry.ref),
                destination = parent, name = name, expectedSources = expected, verify = verify),
                if (entry.ref.isVaultEntry) "Vault operation" else "Rename ${entry.name} to $name")
        }
        val folder = state.view as? View.Folder
        val parent = virtual?.matches?.get(entry.ref)?.parent ?: folder?.listingRef?.takeIf {
            !lockbox && state.entries.any { row -> row.ref == entry.ref }
        }
        if (parent != null) return queue(parent)
        // A viewer or filtered gallery can show a file outside the current listing.
        scope.launch {
            try {
                val resolved = if (lockbox) withLockbox(entry.ref.provider) { requireNotNull(it.parentOf(entry.ref)) }
                    else withContext(Dispatchers.IO) { graph.providers.provider(entry.ref).parentOf(entry.ref) }
                ensureActive()
                if (!entry.ref.isVaultEntry || graph.fileVaults.allowsAccess(entry.ref.provider)) queue(resolved)
            } catch (_: Exception) {
                ensureActive()
                showMessage("Could not find the containing folder")
            }
        }
    }

    /** From a viewer, which asks only whether. Nothing but a standing choice to delete every version destroys one. */
    fun deleteEntry(entry: Entry) = deleteEntries(listOf(entry), _state.value.recycleBin,
        keepVersions = _state.value.versionedDelete != VersionedDelete.PURGE)

    fun createFolder(name: String) {
        if (_state.value.view is View.VirtualFolder) return
        val destination = _state.value.location?.ref ?: return
        submit(OperationRequest(type = OperationType.CREATE_FOLDER, destination = destination, name = name), "Create folder $name")
    }

    /** The password goes to the queue separately from the request and is never persisted or logged. */
    fun createArchive(sources: List<Entry>, name: String, options: ArchiveOptions, deleteAfter: Boolean = false,
        destination: NodeRef? = null, verify: Boolean? = null) {
        if (sources.isEmpty()) return
        val target = destination ?: _state.value.takeUnless { it.view is View.VirtualFolder }?.location?.ref ?: return
        submit(OperationRequest(type = OperationType.CREATE_ARCHIVE, sources = sources.map { it.ref },
            destination = target, name = name, archive = options.spec(), deleteAfterArchive = deleteAfter,
            expectedSources = guardedSources(sources), verify = verify),
            "Create archive $name", options.password)
    }

    private fun extractRequest(archive: Entry, plan: ExtractPlan, destination: NodeRef,
        expectedSources: List<ExpectedOperationSource> = emptyList()) =
        OperationRequest(type = OperationType.EXTRACT_ARCHIVE, sources = listOf(archive.ref),
            destination = destination, name = plan.intoFolder, archive = ArchiveSpec(needsPassword = plan.password.isNotEmpty()),
            deleteAfterArchive = plan.deleteAfter, archiveKeepBoth = plan.keepBoth, verify = plan.verify,
            overwriteSource = plan.deleteAfter && plan.overwriteSource, expectedSources = expectedSources)

    fun extractArchive(archive: Entry, plan: ExtractPlan) {
        if (_state.value.view is View.VirtualFolder) return
        val destination = _state.value.location?.ref ?: return
        submit(extractRequest(archive, plan, destination), "Extract ${archive.name}", plan.password)
    }

    fun renameSelection(name: String, verify: Boolean? = null) {
        val entry = _state.value.selectedEntries.singleOrNull() ?: return
        if (_state.value.searchActive && _state.value.view !is View.VirtualFolder) {
            showMessage("Open the containing folder before renaming a search result"); return
        }
        renameEntry(entry, name, verify)
    }

    internal fun keepsVersions(entries: List<Entry>): Boolean = entries.isNotEmpty() && entries.all { entry ->
        runCatching { Feature.VERSIONED in graph.providers.provider(entry.ref).features }.getOrDefault(false)
    }

    /** With [toBin], entries move to a bin on their own storage, so recycling is a rename rather than a copy. */
    internal fun deleteEntries(entries: List<Entry>, toBin: Boolean, keepVersions: Boolean = false,
        overwrite: Boolean = false, vaultConfirmed: Boolean = false,
        virtual: View.VirtualFolder? = _state.value.view as? View.VirtualFolder) {
        if (entries.isEmpty()) return
        if (entries.any { it.ref.isVaultEntry }) {
            val (vault, others) = entries.partition { it.ref.isVaultEntry }
            submit(OperationRequest(type = OperationType.DELETE, sources = vault.map { it.ref }, vaultConfirmed = vaultConfirmed,
                expectedSources = vault.map(::ExpectedOperationSource)), "Delete ${vault.size} vault item(s)",
                onQueued = { deleteEntries(others, toBin, keepVersions, overwrite, virtual = virtual) })
            return
        }
        // Archives have no recycle bin: deleting members is always permanent.
        val insideArchive = entries.all { it.ref.provider == graph.insideArchives.id }
        // Nor does versioned storage: hiding is its recoverable delete, and a bin there would be a copy of every file.
        val versioned = keepsVersions(entries)
        if (overwrite || !toBin || insideArchive || versioned) {
            val hide = versioned && keepVersions
            submit(OperationRequest(type = OperationType.DELETE, sources = entries.map { it.ref }, keepVersions = hide,
                overwriteSource = overwrite, expectedSources = entries.map(::ExpectedOperationSource)),
                "${if (hide) "Hide" else "Delete"} ${entries.size} item(s)")
            return
        }
        val shown = _state.value.location?.ref.takeIf { virtual == null }
        _state.update { it.copy(selected = emptySet()) }
        scope.launch {
            val byBin = LinkedHashMap<NodeRef, MutableList<Entry>>()
            val homeless = mutableListOf<Entry>()
            for (entry in entries) {
                val bin = try {
                    graph.recycleBin.folderFor(entry.ref)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    ensureActive()
                    null
                }
                if (bin == null) homeless += entry else byBin.getOrPut(bin.ref) { mutableListOf() } += entry
            }
            for ((bin, items) in byBin) {
                val request = OperationRequest(type = OperationType.MOVE, sources = items.map { it.ref },
                    destination = bin, conflictPolicy = ConflictPolicy.KEEP_BOTH, expectedSources = guardedSources(items, virtual))
                val now = System.currentTimeMillis()
                graph.database.stageTrash(request.id, items.map { entry ->
                    // Search results, categories and the storage tools list entries from many folders,
                    // so the folder on screen is only a fallback.
                    val parent = virtual?.matches?.get(entry.ref)?.parent ?: try {
                        graph.providers.provider(entry.ref).parentOf(entry.ref)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        ensureActive()
                        null
                    }
                    TrashedItem(
                        id = UUID.randomUUID().toString(), name = entry.name, ref = entry.ref,
                        originalParent = parent ?: shown ?: bin, originalName = entry.name,
                        originalPath = resolver.shownPathOf(entry.ref), directory = entry.directory,
                        size = entry.size, deletedAt = now,
                    )
                })
                try { graph.queue.enqueue(request, "Recycle ${items.size} item(s)") }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { ensureActive(); showMessage("Could not queue: ${error.message}") }
            }
            if (homeless.isNotEmpty()) {
                showMessage("${homeless.size} item(s) have no recycle bin on their storage. Delete permanently to remove them.")
            }
        }
    }

    internal fun guardedSources(entries: List<Entry>, view: View? = _state.value.view): List<ExpectedOperationSource> {
        if (view is View.VirtualFolder) return entries.map(::ExpectedOperationSource)
        val catalog = mutableMapOf<String, Boolean>()
        return entries.mapNotNull { entry ->
            val id = entry.ref.provider
            if (entry.ref.isVaultEntry && catalog.getOrPut(id) { graph.fileVaults.lockbox(id) != null }) {
                ExpectedOperationSource(entry)
            } else null
        }
    }

    internal suspend fun checkComparisonCopy(request: OperationRequest) = withContext(Dispatchers.IO) {
        val targets = request.folderCopyTargets.mapNotNull { it.existing?.ref }
        if ((request.sources + targets).any(::isLiveDatabase)) {
            throw StorageException(StorageError.UNSUPPORTED, "Use Copy to save a consistent snapshot of Luna’s live database.")
        }
        if (request.destination?.provider == graph.insideArchives.id && request.sources.any { it.isVaultEntry }) {
            throw StorageException(StorageError.UNSUPPORTED, "Editing this archive requires a plaintext temporary file. Create a new archive instead.")
        }
    }

    fun restoreFromBin(items: List<TrashedItem>) {
        if (items.isEmpty()) return
        scope.launch {
            // Each item goes back under its own original name, so each is its own request.
            for (item in items) {
                val request = OperationRequest(type = OperationType.MOVE, sources = listOf(item.ref),
                    destination = item.originalParent, name = item.originalName)
                try { graph.queue.enqueue(request, "Restore ${item.originalName}") }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { ensureActive(); showMessage("Could not queue: ${error.message}") }
            }
        }
    }

    fun emptyBin(items: List<TrashedItem>, overwrite: Boolean = false) {
        if (items.isEmpty()) return
        submit(OperationRequest(type = OperationType.DELETE, sources = items.map { it.ref }, overwriteSource = overwrite),
            "Empty recycle bin (${items.size})")
    }

    fun pruneBin() {
        scope.launch {
            val stale = withContext(Dispatchers.IO) {
                graph.database.trash.value.filter { item ->
                    try {
                        graph.providers.provider(item.ref).stat(item.ref)
                        false
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        ensureActive()
                        error is StorageException && error.reason == StorageError.NOT_FOUND
                    }
                }
            }
            if (stale.isNotEmpty()) graph.database.forgetTrash(stale.map { it.id })
        }
    }

    internal fun rejectsVaultArchiveEdit(destination: NodeRef?, fromVault: Boolean): Boolean {
        if (destination?.provider != graph.insideArchives.id || !fromVault) return false
        showMessage("Editing this archive requires a plaintext temporary file. Create a new archive instead.")
        return true
    }

    internal fun submit(request: OperationRequest, title: String, secret: String = "",
        allowImportOptions: Boolean = true, chooseImportMode: Boolean = false, onQueued: (OperationRequest) -> Unit = {}) {
        if (request.type in setOf(OperationType.COPY, OperationType.MOVE, OperationType.CREATE_ARCHIVE, OperationType.EXTRACT_ARCHIVE) &&
            rejectsVaultArchiveEdit(request.destination, request.sources.any { it.isVaultEntry })) return
        val session = _state.value.session
        val transfer = request.vaultTransfer
        val importOptions = allowImportOptions && request.destination?.isVaultEntry == true &&
            request.type in setOf(OperationType.COPY, OperationType.MOVE) &&
            (chooseImportMode || (transfer == VaultTransfer.INTO && request.sources.none { it.isVaultEntry }))
        val ask = chooseImportMode || transfer.warning(session.skipVaultTransferWarning) != null ||
            (request.deletesVaultItems && !session.skipVaultDeleteWarning) ||
            (importOptions && request.type == OperationType.MOVE)
        if (!request.vaultConfirmed && ask) {
            pendingVault.value = VaultPrompt(request, title, secret, onQueued, importOptions, chooseImportMode)
            return
        }
        enqueue(if (request.involvesVault) request.copy(vaultConfirmed = true) else request, title, secret, onQueued)
    }

    private fun enqueue(request: OperationRequest, title: String, secret: String, onQueued: (OperationRequest) -> Unit,
        snapshotCopies: Boolean = false) {
        _state.update { it.copy(selected = emptySet()) }
        // A delete was answered for in its dialog. A move or rename is not asked about, so its old name
        // loses its versions only under a standing choice to delete them.
        val asked = if (request.type == OperationType.DELETE) request
            else request.copy(keepVersions = _state.value.versionedDelete != VersionedDelete.PURGE)
        scope.launch {
            try {
                val prepared = if (snapshotCopies) asked.copy(sources = withContext(Dispatchers.IO) {
                    asked.sources.map { snapshotOfLiveDatabase(it) ?: it }
                }) else asked
                graph.queue.enqueue(prepared, title, secret, userInitiated = true)
                onQueued(prepared)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                ensureActive()
                showMessage(if (request.involvesVault) "Could not queue vault operation" else "Could not queue operation: ${error.message}")
            }
        }
    }

    fun cancelOperation(id: String) { scope.launch { graph.queue.cancel(id) } }
    fun stopCleanup(id: String) { graph.queue.stopCleanup(id) }

    internal fun deleteHistoryEntry(id: String) {
        scope.launch {
            try { graph.database.deleteHistoryEntry(id) }
            catch (_: Exception) { ensureActive(); showMessage("Could not remove the operation from history") }
        }
    }

    internal fun clearHistory() {
        scope.launch {
            try { graph.database.clearHistory() }
            catch (_: Exception) { ensureActive(); showMessage("Could not clear operation history") }
        }
    }

    internal fun showOlderHistory() {
        scope.launch {
            try { graph.database.showOlderHistory() }
            catch (_: Exception) { ensureActive(); showMessage("Could not load operation history") }
        }
    }

    internal fun closeHistory() {
        scope.launch {
            try { graph.database.closeHistory() }
            catch (_: Exception) { ensureActive() }
        }
    }

    internal fun dismissInterruption(id: String) {
        scope.launch {
            try { graph.database.dismissInterruption(id) }
            catch (_: Exception) { ensureActive(); showMessage("Could not dismiss the interrupted operation") }
        }
    }

    fun resolveConflict(id: String, policy: ConflictPolicy, name: String? = null) {
        resolveConflict(id, policy, name, confirmed = false)
    }

    fun clearQueueFocus(id: String) {
        _state.update { if (it.queueFocus == id) it.copy(queueFocus = null) else it }
    }

    fun confirmOverwrite(confirmation: Overlay.Overwrite) {
        if (_state.value.overlay != confirmation) return
        _state.update { it.copy(overlay = Overlay.Queue) }
        resolveConflict(confirmation.operationId, confirmation.policy, null, confirmed = true)
    }

    private fun resolveConflict(id: String, policy: ConflictPolicy, name: String?, confirmed: Boolean) {
        val overlay = _state.value.overlay
        scope.launch {
            try {
                if (!confirmed && name == null && (policy == ConflictPolicy.REPLACE || policy == ConflictPolicy.MERGE)) {
                    val request = graph.database.request(id) ?: return@launch
                    val destinations = request.destination?.let(::listOf) ?: request.sources
                    if (destinations.any { Feature.UNGUARDED_REPLACE in graph.providers.provider(it).features }) {
                        _state.update {
                            if (it.overlay == overlay) it.copy(overlay = Overlay.Overwrite(id, policy, inVault = destinations.any { ref -> ref.isVaultEntry })) else it
                        }
                        return@launch
                    }
                }
                val retry = graph.queue.resolveConflict(id, policy, name) ?: return@launch
                if (overlay == Overlay.Queue) {
                    _state.update { if (it.overlay == Overlay.Queue) it.copy(queueFocus = retry) else it }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { ensureActive(); showMessage("Could not resolve conflict: ${error.message}") }
        }
    }
}
