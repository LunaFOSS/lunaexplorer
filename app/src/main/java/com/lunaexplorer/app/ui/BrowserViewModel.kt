package com.lunaexplorer.app.ui

import android.app.Application
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lunaexplorer.app.AppGraph
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.appScreenLockSettings
import com.lunaexplorer.app.debug.DebugLog
import com.lunaexplorer.app.model.*
import com.lunaexplorer.app.storage.ShellAddressable
import com.lunaexplorer.app.storage.InstalledApp
import com.lunaexplorer.app.storage.LunaDocumentsProvider
import com.lunaexplorer.app.storage.MediaCategory
import com.lunaexplorer.app.storage.ThumbnailLoader
import com.lunaexplorer.app.storage.ViewerAdvertising
import com.lunaexplorer.app.storage.MountedFileVault
import com.lunaexplorer.app.storage.FileVaults
import com.lunaexplorer.app.storage.lockbox.LOCKBOX_HEAD
import com.lunaexplorer.app.storage.lockbox.LockboxCleanup
import com.lunaexplorer.app.storage.lockbox.LockboxStorageProvider
import com.lunaexplorer.app.storage.lockbox.lockboxPasswordConfig
import com.lunaexplorer.app.storage.lockbox.lockboxSettingsId
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptCreation
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptCreationOutcome
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptSizeConfirmation
import com.lunaexplorer.app.storage.lunacrypt.lunaCryptSettingsId
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.VaultLocked
import com.lunaexplorer.app.storage.VaultUnreadable
import com.lunaexplorer.app.storage.VirtualFolderMatch
import com.lunaexplorer.app.storage.cryptomator.KEY_FILE
import com.lunaexplorer.app.storage.cryptomator.RemoteVaultConnection
import com.lunaexplorer.app.storage.cryptomator.VAULT_FILE
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificate
import com.lunaexplorer.app.storage.webdav.WebDavTlsFailure
import com.lunaexplorer.app.storage.cryptomator.cryptomatorSettingsId
import com.lunaexplorer.app.storage.gocryptfs.gocryptfsConfigDigest
import com.lunaexplorer.app.storage.gocryptfs.gocryptfsSettingsId
import com.lunaexplorer.app.storage.shizuku.HelperState
import com.lunaexplorer.app.work.TransferVerification
import com.lunaexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

class BrowserViewModel(application: Application, private val graph: AppGraph,
    private val pickerLocationAllowed: ((NodeRef) -> Boolean)? = null) : AndroidViewModel(application) {
    private val _state = MutableStateFlow(BrowserState())
    val state = _state.asStateFlow()
    private val saves = Channel<BrowserState>(Channel.CONFLATED)
    private var browseJob: Job? = null
    private var bookmarkJob: Job? = null
    private var generation = 0L
    private var accessJob: Job? = null
    private var accessGeneration = 0L
    private var vaultNameGeneration = 0L
    private var allEntries = emptyList<Entry>()
    private val resolver = PathResolver(graph.providers) { _state.value.roots }
    private val virtualTasks = VirtualFolderTasks(graph, viewModelScope, { _state.value.virtualFolders.sources }, ::showMessage)
    val bookmarks = Bookmarks(_state, viewModelScope, resolver, graph.providers, ::persist, ::showMessage) {
        runCatching { application.dataDir.absolutePath }.getOrNull()
    }
    val vault = VaultAccess(_state, graph, ::persist, ::showMessage)
    val smb = SmbAccounts(_state, graph, vault, ::persist) { refreshAccess() }
    val b2 = B2Accounts(_state, graph, vault, viewModelScope, ::persist) { refreshAccess() }
    val servers = TransferAccounts(_state, graph, vault, viewModelScope, ::persist) { refreshAccess() }
    internal val webDav = WebDavAccounts(_state, graph, vault, ::persist) { refreshAccess() }
    val openWith = OpenWith(graph, viewModelScope)
    internal val temporaryCopies get() = graph.temporaryCopies
    val packages = Packages(application, graph, viewModelScope, resolver, ::showMessage) { loadDirectory(force = true) }
    val files = BrowserFiles(application, graph, viewModelScope, _state, resolver,
        // Drop the cached listing first, or the reload would reuse it within the freshness window.
        onChanged = { ref, preserve ->
            val showing = _state.value.view as? View.VirtualFolder
            if (ref != null) virtualTasks.fileChanged(ref, showing?.matches?.get(ref)?.parent)
            else _state.value.listingRef?.let(virtualTasks::invalidate)
            forgetCurrentListing()
            if (showing == null) loadDirectory(preserveSelection = preserve)
        }, ::showMessage)
    private var activeEditor: TextEditorSession? = null

    internal fun editorSession(entry: Entry, code: Boolean): TextEditorSession =
        sessionFor(entry.ref) { TextEditorSession.forFile(entry, files, viewModelScope, code) }

    internal fun manifestSession(entry: Entry): TextEditorSession {
        val key = ManifestOf(entry.ref)
        return sessionFor(key) {
            TextEditorSession.forText(key, "${entry.name} · manifest", viewModelScope, "This manifest could not be read") {
                packages.manifestOf(entry)
            }
        }
    }

    private fun sessionFor(key: Any, create: () -> TextEditorSession): TextEditorSession {
        activeEditor?.takeIf { it.key == key }?.let { return it }
        releaseEditor()
        return create().also { activeEditor = it }
    }

    private fun releaseEditor() {
        activeEditor?.close()
        activeEditor = null
    }

    val operations = BrowserOperations(graph, viewModelScope, _state, resolver, ::showMessage)
    private val folderComparison = FolderComparison(graph.providers)
    val procedures = Procedures(graph, viewModelScope, resolver, ::showMessage)
    val transfer = SettingsTransfer(application, graph, viewModelScope, _state, resolver, vault, smb, b2, servers, ::persist,
        ::showMessage, ::setPreferences, ::importVirtualFolders) { refreshAccess() }
    val archives: ArchiveEngine get() = graph.archives
    val tools = StorageTools(application, graph, viewModelScope, resolver, { _state.value.roots },
        delete = { operations.deleteEntries(it, _state.value.recycleBin) }, message = ::showMessage)

    internal suspend fun compareFolders(left: NodeRef, right: NodeRef, includeHidden: Boolean,
        verifyContents: Boolean): FolderComparisonResult = files.parallelReads {
        if (left.isVaultEntry || right.isVaultEntry) {
            DebugLog.duringVaultOperation { folderComparison.compare(left, right, includeHidden, verifyContents) }
        } else folderComparison.compare(left, right, includeHidden, verifyContents)
    }

    internal fun supportsVersionHistory(entry: Entry): Boolean =
        versionHistoryProvider(entry.ref)?.supportsVersionHistory(entry.ref, entry.directory) == true

    internal fun versionHistoryProvider(ref: NodeRef): StorageVersionHistory? =
        graph.providers.all.firstOrNull { it.id == ref.provider } as? StorageVersionHistory

    internal suspend fun restoreVersion(history: FileVersionHistory, version: StoredFileVersion, verify: Boolean) {
        val provider = requireNotNull(versionHistoryProvider(history.file)) { "Version history is unavailable" }
        val request = provider.restoreVersion(history, version)
        graph.queue.enqueue(request.copy(verify = verify), "Restore ${version.entry.name}")
    }

    internal suspend fun downloadVersion(version: StoredFileVersion, destination: NodeRef, name: String, confirmed: Boolean): String {
        validateName(name)
        require(!destination.isVaultEntry || confirmed) { "Confirm the transfer into the vault" }
        requireNotNull(files.folderForSaving(destination)) { "This folder is read-only" }
        val entry = version.entry
        val request = OperationRequest(type = OperationType.COPY, sources = listOf(entry.ref), destination = destination,
            name = name, expectedSources = listOf(ExpectedOperationSource(entry)), vaultConfirmed = confirmed)
        graph.queue.enqueue(request, "Download $name", userInitiated = true)
        return request.id
    }

    private var resortToken = 0L

    private val _shareRequests = MutableSharedFlow<List<Entry>>(extraBufferCapacity = 4)
    val shareRequests = _shareRequests.asSharedFlow()

    private var pendingReveal: NodeRef? = null
    private var dragOrigin: NodeRef? = null
    private var checkingDrop: Job? = null

    /** A tab's search or category query. Its job is separate from [browseJob], so it runs on under a folder or another tab. */
    private class FlatSession(val tabId: String, var view: View.Results) {
        var raw: List<Entry> = emptyList()
        var visible: List<Entry> = emptyList()
        var sections: List<SectionRun> = emptyList()
        var summary: String = view.summary
        var running: Boolean = true
        var job: Job? = null
        var showing: Boolean = true
        var parkedAt: Int? = null
        var error: String? = null
        var publishes = 0L
    }
    private val flats = HashMap<String, FlatSession>()
    private val flat: FlatSession? get() = flats[_state.value.activeTabId]

    private fun needsCreateCheck(entry: Entry): Boolean = entry.directory && !entry.canReceiveFiles &&
        graph.providers.hasFeature(entry.ref, Feature.DEFERRED_CREATE_CHECK)

    internal fun canTargetDrop(entry: Entry): Boolean = entry.canReceiveFiles || needsCreateCheck(entry)

    internal fun canDropOnTab(tab: BrowserTab): Boolean {
        val state = _state.value
        if (tab.screen != Screen.BROWSER || tab.virtualFolderId != null || flats[tab.id]?.showing == true ||
            state.tabs.none { it.id == tab.id && it.screen == Screen.BROWSER && it.location.ref == tab.location.ref }) return false
        if (tab.id == state.activeTabId) return state.dropHere?.ref == tab.location.ref
        val ref = tab.location.ref
        if (ref.isVaultEntry && !graph.fileVaults.allowsAccess(ref.provider)) return false
        if (state.roots.any { it.ref == ref && it.readOnly }) return false
        // Restored or evicted tabs have no listing. Check their actual folder when a drop lands.
        return cachedListing(ref)?.takeIf { System.nanoTime() - it.readAt < LISTING_FRESH_NANOS }
            ?.directory?.canReceiveFiles != false
    }

    /** Rows the sessions behind the front tab may hold between them. A test lowers it. */
    internal var backgroundRows = 400_000

    private fun liveIsFlat(session: FlatSession): Boolean = session.showing && _state.value.let { state ->
        state.activeTabId == session.tabId && flats[session.tabId] === session && when (val live = state.view) {
            is View.Search -> (session.view as? View.Search)
                ?.let { it.root == live.root && it.filter == live.filter } == true
            is View.Category -> (session.view as? View.Category)?.category == live.category
            is View.VirtualFolder -> (session.view as? View.VirtualFolder)?.id == live.id
            else -> false
        }
    }

    private fun endFlat(tabId: String) {
        flats.remove(tabId)?.let { it.job?.cancel(); it.running = false; it.showing = false }
    }

    private fun leaveFront() {
        // What comes next may be a saved listing, which never clears the refresh indicator.
        _state.update { if (it.refreshing) it.copy(refreshing = false) else it }
        val session = flat ?: return
        // resort() writes only the state, so the rows on screen are the ones to come back to.
        if (liveIsFlat(session)) { session.visible = _state.value.entries; session.sections = _state.value.sections }
        session.showing = false
    }

    private fun parkFlatView() {
        val tab = _state.value.tab ?: return
        val session = flat?.takeIf(::liveIsFlat) ?: return
        leaveFront()
        session.parkedAt = tab.index
    }

    private fun showFlat(session: FlatSession) {
        clearCrossingVault((session.view as? View.Search)?.root)
        browseJob?.cancel(); generation++
        session.showing = true
        allEntries = session.raw
        // Rows that arrived while away are not sorted yet; an empty list that is not busy reads as nothing found.
        val unsorted = session.visible.isEmpty() && session.raw.isNotEmpty()
        _state.update {
            // Extension chips are cleared because publishFlat ignores them for a presorted session.
            it.withVirtualTab((session.view as? View.VirtualFolder)?.id).copy(view = withSummary(session.view, session.summary), entries = session.visible,
                sections = session.sections, selected = emptySet(), extensions = emptySet(), loading = false,
                refreshing = false, searching = session.running || unsorted, error = session.error, errorReason = null)
        }
        viewModelScope.launch { publishFlat(session) }
    }

    private fun showFrontTab() {
        val session = flat
        val virtual = _state.value.tab?.virtualFolderId
        when {
            session == null && virtual != null && _state.value.screen == Screen.BROWSER -> startVirtualFolder(virtual)
            session == null || session.parkedAt != null -> loadDirectory()
            session.showing -> Unit
            else -> showFlat(session)
        }
    }

    private fun trimBackground() {
        while (true) {
            val behind = flats.values.filter { it.tabId != _state.value.activeTabId }
            if (behind.sumOf { it.raw.size } <= backgroundRows) return
            val largest = behind.filter { !it.running }.maxByOrNull { it.raw.size } ?: return
            endFlat(largest.tabId)
        }
    }

    private fun startFlat(view: View.Results, work: suspend CoroutineScope.(FlatSession) -> Unit) {
        clearCrossingVault((view as? View.Search)?.root)
        browseJob?.cancel()
        val tabId = _state.value.activeTabId
        endFlat(tabId)
        generation++
        allEntries = emptyList()
        val opened = _state.value.let {
            // A re-query of the view already showing keeps the screen it was first opened from.
            val requeried = when (view) {
                is View.Category -> (it.view as? View.Category)?.category == view.category
                is View.Search -> (it.view as? View.Search)?.root == view.root
                is View.VirtualFolder -> (it.view as? View.VirtualFolder)?.id == view.id
            }
            val origin = it.screen.takeIf { screen -> screen != Screen.BROWSER }
                ?: (it.view as? View.Results)?.from.takeIf { requeried }
            when (view) {
                is View.Category -> view.copy(from = origin)
                is View.Search -> view.copy(from = origin)
                is View.VirtualFolder -> view.copy(from = origin)
            }
        }
        val session = FlatSession(tabId, opened)
        flats[tabId] = session
        _state.update {
            it.withVirtualTab((opened as? View.VirtualFolder)?.id).copy(view = opened, searching = true, loading = false, entries = emptyList(),
                sections = emptyList(), selected = emptySet(), error = null, errorReason = null)
                .showing(Screen.BROWSER)
        }
        session.job = viewModelScope.launch {
            try { work(session) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                session.running = false
                session.error = readableError(error)
                if (liveIsFlat(session)) _state.update { it.copy(searching = false, error = session.error) }
            }
        }
    }

    private suspend fun deliver(session: FlatSession, raw: List<Entry>, summary: String, running: Boolean) {
        session.raw = raw
        session.summary = summary
        session.running = running
        // A session off screen only collects; showFlat sorts once when it is shown again.
        if (liveIsFlat(session)) publishFlat(session) else trimBackground()
    }

    private suspend fun publishFlat(session: FlatSession) {
        val raw = session.raw
        val mine = ++session.publishes
        val (visible, runs) = orderedRows(raw, presorted = session.view is View.Category) {
            mine == session.publishes && liveIsFlat(session)
        } ?: return
        // A newer publish has these rows or more; one whose tab was left sorted by the other tab's options.
        if (mine != session.publishes || !liveIsFlat(session)) return
        session.visible = visible
        session.sections = runs
        allEntries = raw
        _state.update {
            it.copy(entries = visible, sections = runs, searching = session.running,
                selected = if (session.view is View.VirtualFolder) it.selected.keptIn(visible) else it.selected,
                view = withSummary((session.view as? View.VirtualFolder) ?: it.view, session.summary))
        }
    }

    private fun withSummary(view: View?, summary: String): View? = when (view) {
        is View.Search -> view.copy(summary = summary)
        is View.Category -> view.copy(summary = summary)
        is View.VirtualFolder -> view.copy(summary = summary)
        else -> view
    }

    private fun BrowserState.withVirtualTab(id: String?): BrowserState =
        if (tab?.virtualFolderId == id) this else copy(tabs = tabs.map { tab ->
            if (tab.id == activeTabId) tab.copy(virtualFolderId = id) else tab
        })

    private companion object {
        const val BROWSE = "Browse"
        const val LISTING_FRESH_NANOS = 15_000_000_000L

        const val DELETE_REVEAL_MILLIS = 400L

        val PENDING_STATUSES = setOf("QUEUED", "RUNNING")
        val ATTENTION_STATUSES = setOf("CONFLICT", "PARTIAL", "FAILED", "INTERRUPTED")
        /** Providers whose PERMISSION errors get Luna's wording; for the rest the server's message is kept. */
        val PLATFORM_PROVIDERS = setOf("local", "saf")
    }

    private val listings = object : LinkedHashMap<NodeRef, CachedListing>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<NodeRef, CachedListing>?): Boolean {
            if (size > 8) return true
            var rows = 0
            values.forEach { rows += it.entries.size }
            return rows > 400_000 && size > 1
        }
    }

    private data class CachedListing(val directory: Entry, val path: String?, val folderKey: String?,
        val entries: List<Entry>, val readAt: Long, val closedToApps: Boolean)

    private fun cacheListing(ref: NodeRef, directory: Entry, path: String?, folderKey: String?, entries: List<Entry>, closedToApps: Boolean) {
        synchronized(listings) { listings[ref] = CachedListing(directory, path, folderKey, entries, System.nanoTime(), closedToApps) }
    }

    private fun cachedListing(ref: NodeRef): CachedListing? = synchronized(listings) { listings[ref] }

    private fun forgetListings(ref: NodeRef? = null) {
        synchronized(listings) { if (ref == null) listings.clear() else listings.remove(ref) }
    }

    private fun forgetCurrentListing() { _state.value.location?.ref?.let { forgetListings(it) } }

    val thumbnails: ThumbnailLoader get() = graph.thumbnails
    val unlockedFileVaults get() = graph.fileVaults.unlocked
    internal fun canPlayVault(provider: String): Boolean =
        provider in unlockedFileVaults.value && graph.fileVaults.withinAccessDeadline()
    val vaultScreenshotExceptions get() = graph.fileVaults.screenshotExceptions
    fun allowVaultScreenshots(id: String, allow: Boolean) = graph.fileVaults.allowScreenshots(id, allow)

    val debugLog: DebugLog get() = graph.debugLog

    fun setDebugLogging(on: Boolean) = graph.debugLog.setRecording(on, DebugLog.about(getApplication()))

    @Suppress("DEPRECATION")
    fun defaultLogFolder(): String =
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath

    fun defaultLogName(): String =
        "LunaExplorer-local-log-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}.txt"

    suspend fun saveDebugLog(folder: String, name: String): Result<String> {
        val file = name.trim()
        // Platform exceptions often carry only a path as their message; map them to readable ones.
        suspend fun <T> step(block: suspend () -> T): T = try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val reason = (error as? StorageException)?.reason ?: when {
                error is java.nio.file.NoSuchFileException -> StorageError.NOT_FOUND
                error is java.nio.file.AccessDeniedException -> StorageError.PERMISSION
                error.message.orEmpty().contains("No space left", ignoreCase = true) -> StorageError.NO_SPACE
                else -> StorageError.IO
            }
            throw StorageException(reason, when (reason) {
                StorageError.NOT_FOUND -> "No such folder"
                StorageError.PERMISSION -> "No write access to that folder"
                StorageError.NO_SPACE -> "Not enough space"
                StorageError.CONFLICT -> "$file is already there"
                else -> "Could not save: ${error.message}"
            }, error)
        }
        val saved = try {
            withContext(Dispatchers.IO) {
                validateName(file)
                val parent = graph.local.referenceTo(folder.trim())
                    ?: throw StorageException(StorageError.NOT_FOUND, "Luna cannot reach that folder")
                val provider = graph.providers.provider(parent)
                graph.providers.protectVaultBacking(parent)
                if (!step { provider.stat(parent) }.directory) throw StorageException(StorageError.UNSUPPORTED, "That is not a folder")
                if (step { provider.child(parent, file) } != null) throw StorageException(StorageError.CONFLICT, "$file is already there")
                val created = step { provider.create(parent, file, directory = false, mimeType = "text/plain") }
                val text = graph.debugLog.snapshot().text
                try {
                    step { provider.openWrite(created.ref).use { it.write(text.toByteArray()) } }
                } catch (failed: Throwable) {
                    withContext(NonCancellable) { runCatching { provider.delete(created.ref) } }
                    throw failed
                }
                parent to ((provider as? PathAddressable)?.shownPathOf(created.ref) ?: file)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return Result.failure(error)
        }
        forgetListings(saved.first)
        if (_state.value.location?.ref == saved.first) loadDirectory(preserveSelection = true, force = true)
        return Result.success(saved.second)
    }

    val trash: StateFlow<List<TrashedItem>> get() = graph.database.trash

    /** Volume discovery reads disk and crosses a binder, so it runs on [Dispatchers.IO]. */
    private suspend fun loadRoots(preferences: Preferences): List<StorageRoot> = withContext(Dispatchers.IO) {
        graph.appDataVisible = preferences.showAppData
        graph.refreshRoots(preferences.showDeviceRoot)
        graph.providers.roots()
    }.let { roots ->
        val mounts = graph.providers.all.filterIsInstance<MountedFileVault>().associateBy { it.id }
        roots.filter { pickerLocationAllowed?.invoke(it.ref) != false }
            .map { root -> mounts[root.ref.provider]?.let { root.copy(title = it.vaultTitle) } ?: root }
    }

    /** 0 as root, 2000 as the adb shell; null until the helper is up. */
    val helperUid: Int? get() = graph.shizuku.uid

    fun useShizuku() { if (Build.VERSION.SDK_INT >= 30) setPreferences(_state.value.preferences.copy(shizuku = true)) }

    fun allowShizuku() = graph.shizuku.requestPermission()

    fun retryShizuku() = graph.shizuku.retry()

    fun refreshAccess() {
        // Allowing Luna inside Shizuku's own app sends no word, so coming back is when to look.
        graph.shizuku.evaluate()
        accessJob?.cancel()
        val requested = ++accessGeneration
        accessJob = viewModelScope.launch {
            // Session restore enumerates roots and opens tabs itself.
            if (!_state.value.ready) return@launch
            val roots = try {
                loadRoots(_state.value.preferences)
            } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { return@launch }
            if (requested != accessGeneration) return@launch
            val available = roots.filter { !it.ref.isVaultEntry || graph.providers.all.any { provider -> provider.id == it.ref.provider } }
            val previous = _state.value.roots.map { it.ref }
            val hadAccess = _state.value.fullAccess
            val fullAccess = graph.hasFullAccess()
            // Newly granted access can widen listings, so drop the cache and force the reload.
            val opened = fullAccess && !hadAccess
            if (opened) forgetListings()
            _state.update { it.copy(roots = available, fullAccess = fullAccess) }
            when {
                _state.value.tabs.isEmpty() -> available.firstOrNull { !it.hidden }?.let { navigateRoot(it) }
                _state.value.searchActive -> if (opened) reload()
                else -> loadDirectory(preserveSelection = true, force = opened)
            }
            if (previous != available.map { it.ref } && !opened) {
                if (_state.value.searchActive && _state.value.view !is View.VirtualFolder) closeSearch(toOrigin = false)
                val front = _state.value.activeTabId
                flats.values.filter { it.parkedAt == null && it.tabId != front && it.view !is View.VirtualFolder }.forEach { endFlat(it.tabId) }
            }
        }
    }

    private var archiveJob: Job? = null
    /** Bumped by every opening and every cancel; a result from an older opening is ignored. */
    @Volatile private var archiveOpenings = 0L

    private class PasswordPrompt(val attempt: (String) -> Unit, val giveUp: () -> Unit)
    private var passwordPrompt: PasswordPrompt? = null
    private var unlockJob: Job? = null

    /** When opening fails for lack of a [password], [Overlay.ArchivePassword] asks for one and retries. */
    fun browseArchive(
        entry: Entry,
        password: String? = null,
        location: Location? = if (fromExternalOpen(entry)) null else (_state.value.view as? View.Folder)?.listingLocation,
    ) {
        if (entry.ref.isVaultEntry) {
            showMessage("Archive browsing is unavailable inside a vault")
            return
        }
        // A nested archive is read through its parent archive, so the parent's password comes first.
        if (password == null && entry.ref.provider == graph.insideArchives.id && graph.insideArchives.needsPassword(entry.ref)) {
            requireArchivePassword(entry) { browseArchive(entry, location = location) }
            return
        }
        cancelArchiveOpening()
        fun origin() = _state.value.let { listOf(it.activeTabId, it.location?.ref, it.screen, (it.view as? View.VirtualFolder)?.id) }
        val from = origin()
        val opening = ++archiveOpenings
        val started = System.nanoTime()
        val where = "${entry.ref.provider}:${entry.ref.key}"
        DebugLog.i(BROWSE) { "Opening archive $where (${entry.size ?: "unknown"} bytes)" }
        _state.update { it.copy(openingArchive = ArchiveOpening(entry.name)) }
        archiveJob = viewModelScope.launch {
            try {
                // A changed version makes the provider re-read an archive it has opened before.
                val version = "${entry.version}|${entry.size}|${entry.modified}"
                val root = graph.insideArchives.open(entry.ref, entry.name, version, password) { reading ->
                    _state.update { current ->
                        if (opening != archiveOpenings || current.openingArchive == null) current
                        else current.copy(openingArchive = ArchiveOpening(entry.name, reading.bytesRead, reading.total, reading.fromStart))
                    }
                }
                if (opening != archiveOpenings) return@launch
                DebugLog.i(BROWSE) { "Read the archive $where in ${DebugLog.millisSince(started)} ms" }
                archiveJob = null
                _state.update { it.copy(openingArchive = null) }
                if (password != null) settlePasswordPrompt(entry, error = null, dismiss = true)
                // Ignore the result if the tab, folder or screen changed during loading.
                if (origin() != from) return@launch
                if (fromExternalOpen(entry) || _state.value.view is View.VirtualFolder) parkFlatView()
                navigate(
                    if (location == null) Location(listOf(Crumb(root, entry.name)))
                    else Location(location.crumbs + Crumb(root, entry.name)),
                )
            } catch (cancelled: CancellationException) {
                DebugLog.i(BROWSE) { "Gave up on the archive $where after ${DebugLog.millisSince(started)} ms" }
                // Cancelling a retry leaves the password dialog open for another attempt.
                if (password != null) settlePasswordPrompt(entry, error = null)
                throw cancelled
            } catch (error: Exception) {
                DebugLog.w(BROWSE, error) { "Could not open the archive $where after ${DebugLog.millisSince(started)} ms: ${error.message}" }
                if (opening == archiveOpenings) {
                    archiveJob = null
                    _state.update { it.copy(openingArchive = null) }
                    when {
                        (error as? StorageException)?.reason != StorageError.AUTH -> {
                            settlePasswordPrompt(entry, error = null, dismiss = true)
                            showMessage(error.message ?: "This archive could not be opened")
                        }
                        password == null -> askArchivePassword(entry,
                            attempt = { typed -> browseArchive(entry, typed, location) },
                            giveUp = { cancelArchiveOpening() })
                        else -> settlePasswordPrompt(entry, error.message ?: "Wrong password")
                    }
                }
            }
        }
    }

    fun cancelArchiveOpening() {
        archiveOpenings++
        archiveJob?.cancel()
        archiveJob = null
        _state.update { if (it.openingArchive == null) it else it.copy(openingArchive = null) }
    }

    /** Runs [then] once [entry]'s archive is readable: at once, or after [Overlay.ArchivePassword] unlocks it. */
    fun requireArchivePassword(entry: Entry, then: () -> Unit) {
        if (entry.ref.provider != graph.insideArchives.id || !graph.insideArchives.needsPassword(entry.ref)) {
            then()
            return
        }
        askArchivePassword(entry,
            attempt = { password ->
                unlockJob?.cancel()
                unlockJob = viewModelScope.launch {
                    try {
                        withContext(Dispatchers.IO) { graph.insideArchives.unlock(entry.ref, password) }
                        settlePasswordPrompt(entry, error = null, dismiss = true)
                        then()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        settlePasswordPrompt(entry, error.message ?: "Wrong password")
                    }
                }
            },
            giveUp = { unlockJob?.cancel(); unlockJob = null })
    }

    fun requireArchivePassword(entries: List<Entry>, then: () -> Unit) {
        val locked = entries.firstOrNull {
            it.ref.provider == graph.insideArchives.id && graph.insideArchives.needsPassword(it.ref)
        }
        if (locked == null) then() else requireArchivePassword(locked) { requireArchivePassword(entries, then) }
    }

    fun unlockArchive(password: String) {
        val prompt = passwordPrompt ?: return
        val showing = _state.value.overlay as? Overlay.ArchivePassword ?: return
        if (showing.verifying || password.isEmpty()) return
        _state.update { it.copy(overlay = showing.copy(error = null, verifying = true)) }
        prompt.attempt(password)
    }

    fun dismissArchivePassword() {
        val prompt = passwordPrompt
        passwordPrompt = null
        if (_state.value.overlay is Overlay.ArchivePassword) showOverlay(null)
        prompt?.giveUp()
    }

    private fun askArchivePassword(entry: Entry, attempt: (String) -> Unit, giveUp: () -> Unit) {
        unlockJob?.cancel()
        unlockJob = null
        passwordPrompt = PasswordPrompt(attempt, giveUp)
        showOverlay(Overlay.ArchivePassword(entry, entry.name))
    }

    /** If the password dialog for [entry] is already gone, [error] goes to the snackbar instead. */
    private fun settlePasswordPrompt(entry: Entry, error: String?, dismiss: Boolean = false) {
        val showing = (_state.value.overlay as? Overlay.ArchivePassword)?.entry?.ref == entry.ref
        when {
            !showing -> error?.let(::showMessage)
            dismiss -> { passwordPrompt = null; showOverlay(null) }
            else -> _state.update { current ->
                val dialog = current.overlay as? Overlay.ArchivePassword
                if (dialog?.entry?.ref == entry.ref) current.copy(overlay = dialog.copy(error = error, verifying = false)) else current
            }
        }
    }

    private fun persist() { if (pickerLocationAllowed == null) saves.trySend(_state.value) }
    private fun rootLocation(root: StorageRoot) = Location(listOf(Crumb(root.ref, root.title)))

    fun isLocalFolder(ref: NodeRef) = ref.provider == graph.local.id

    internal val fileVaultPasswords get() = graph.fileVaultPasswords
    internal val remoteVaultCredentials get() = graph.remoteVaultCredentials
    internal val rememberedVaults get() = graph.rememberedVaults

    internal suspend fun localVaultFolder(path: String) = withContext(Dispatchers.IO) {
        require(File(path).isAbsolute) { "Invalid vault folder" }
        val ref = requireNotNull(graph.local.refFor(path)) { "Vault folder unavailable" }
        graph.providers.provider(ref).stat(ref).also { require(it.directory) { "Vault folder unavailable" } }
    }

    internal suspend fun localLunaCryptFile(path: String): Entry = withContext(Dispatchers.IO) {
        require(File(path).isAbsolute) { "Invalid vault file" }
        val ref = requireNotNull(graph.local.refFor(path)) { "Vault file unavailable" }
        require(canUseLunaCryptBacking(ref)) { "Vault file unavailable" }
        graph.providers.provider(ref).stat(ref)
    }

    internal suspend fun localVaultLocation(path: String): Location {
        val folder = localVaultFolder(path)
        return resolver.locate(path)?.location?.takeIf { it.ref == folder.ref }
            ?: Location(listOf(Crumb(folder.ref, folder.name)))
    }

    internal val webDavApprovals = state.map { it.webDavCertificates }.distinctUntilChanged().map { saved ->
        saved.toSortedMap().mapNotNull { (origin, der) -> WebDavCertificate.fromSaved(origin, der) }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(), emptyList())

    internal fun rememberWebDavApproval(certificate: WebDavCertificate) {
        _state.update { current ->
            val saved = current.webDavCertificates[certificate.origin]
            check(saved == null || saved == certificate.base64Der) { "A different WebDAV certificate is remembered for this server" }
            current.copy(webDavCertificates = current.webDavCertificates + (certificate.origin to certificate.base64Der))
        }
        applyWebDavTrust()
    }

    internal fun forgetWebDavApproval(certificate: WebDavCertificate) {
        _state.update { current ->
            if (current.webDavCertificates[certificate.origin] != certificate.base64Der) current
            else current.copy(webDavCertificates = current.webDavCertificates - certificate.origin)
        }
        applyWebDavTrust()
    }

    private fun applyWebDavTrust() {
        graph.applyWebDavCertificates(_state.value.webDavCertificates)
        synchronized(listings) { listings.keys.removeAll { it.provider == graph.webDav.id } }
        persist()
    }

    internal fun mountedVaultSettings(): Map<String, VaultThumbnailTarget> = graph.providers.all.mapNotNull { provider ->
        val vault = provider as? LocalVaultBacking ?: return@mapNotNull null
        val title = (vault as? MountedFileVault)?.vaultTitle ?: vault.backingPath?.name ?: return@mapNotNull null
        val id = vault.vaultSettingsId ?: return@mapNotNull null
        provider.id to VaultThumbnailTarget(id, title)
    }.toMap()

    internal suspend fun thumbnailVaultAt(path: String, containerFile: Boolean = false): VaultThumbnailTarget = withContext(Dispatchers.IO) {
        require(File(path).isAbsolute)
        val ref = requireNotNull(graph.local.refFor(path))
        if (containerFile) {
            require(canUseLunaCryptBacking(ref)) { "Vault file is unavailable" }
            val backing = File(requireNotNull(resolver.pathOf(ref)))
            return@withContext VaultThumbnailTarget(lunaCryptSettingsId(backing), backing.name)
        }
        val backing = fileVaultBacking(ref)
        val id = when (fileVaultAction(ref)) {
            FileVaultAction.CRYPTOMATOR_UNLOCK -> cryptomatorSettingsId(backing)
            FileVaultAction.LOCKBOX_UNLOCK -> lockboxPasswordConfig(backing).let { config ->
                try { lockboxSettingsId(config) } finally { config.fill(0) }
            }
            FileVaultAction.UNLOCK -> gocryptfsSettingsId(gocryptfsConfigDigest(backing))
            else -> error("Vault configuration missing")
        }
        VaultThumbnailTarget(id, backing.name.ifEmpty { backing.path })
    }
    internal fun fileVaultConfigName(id: String) = graph.fileVaults.configName(id)
    internal fun isLockbox(id: String) = graph.fileVaults.lockbox(id) != null
    internal fun lockboxWriteKey(id: String) = graph.fileVaults.lockbox(id)?.let { it.vaultKind.lockboxWriteKey(it.rememberedVaultId) }
    internal fun canSetLockboxTags(id: String) = graph.fileVaults.lockbox(id)?.writable == true
    internal suspend fun readLockboxTags(ref: NodeRef) = withLockbox(ref.provider) { tags(ref) }
    internal suspend fun writeLockboxTags(ref: NodeRef, tags: List<String>, expected: List<String>): Entry {
        val updated = withLockbox(ref.provider) { setTags(ref, tags, expected) }
        if (state.value.directory?.ref?.provider == ref.provider) refresh()
        return updated
    }
    internal suspend fun lockboxFolders(id: String) = withLockbox(id) { folders() }

    internal suspend fun editLockboxFiles(id: String, files: List<Entry>, destination: String?, flatten: Boolean,
        tagMode: CatalogTagMode?, tags: List<String>, delete: Boolean) {
        require(canSetLockboxTags(id) && files.isNotEmpty() && files.all { it.ref.provider == id })
        val request = withContext(Dispatchers.Default) {
            val edit = VaultCatalogEdit(destination, flatten, tagMode, tags.toList(), delete)
            OperationRequest(type = OperationType.CATALOG_EDIT, sources = files.map { it.ref },
                expectedSources = files.map(::ExpectedOperationSource), catalogEdit = edit, verify = false, vaultConfirmed = true)
        }
        try {
            graph.queue.enqueue(request, "Vault operation")
            val row = graph.database.queue.map { rows -> rows.firstOrNull { it.id == request.id } }
                .first { it == null || it.status !in setOf("QUEUED", "RUNNING") }
            if (row?.status == "FAILED" && isLockbox(id)) request.catalogEdit?.failure?.let { throw it }
            check(row?.status == "SUCCEEDED" && isLockbox(id))
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { graph.queue.cancel(request.id) }
            throw cancelled
        }
        if (state.value.directory?.ref?.provider == id) refresh()
    }

    internal suspend fun verifyLockbox(id: String) = withLockbox(id) { verifyCatalog() }
    internal suspend fun saveLockboxCheckpoint(id: String, folder: Entry, name: String) = withLockbox(id) {
        checkpoint(operations.checkedLocalOutput(folder, name))
    }

    internal suspend fun extractLockboxFolder(id: String, path: String, folder: Entry, name: String,
        generation: Long, verify: Boolean) = withLockbox(id) {
        val destination = File(operations.checkedLocalOutput(folder, name))
        require(!Files.exists(destination.toPath(), NOFOLLOW_LINKS))
        val source = folderEntry(path)
        graph.queue.enqueue(OperationRequest(type = OperationType.EXPORT_TREE, sources = listOf(source.ref), name = name,
            vaultExport = VaultTreeExport(ExpectedOperationSource(folder), generation), verify = verify,
            expectedSources = listOf(ExpectedOperationSource(source)), destination = folder.ref, vaultConfirmed = true),
            "Vault operation")
    }

    internal suspend fun pruneLockbox(id: String, password: ByteArray?, pin: Entry?, confirmed: LockboxCleanup?) =
        try {
            withLockbox(id) { cleanup(password, pin?.let { operations.checkedLocalPath(it) }, confirmed) }
        } finally { password?.fill(0) }

    internal suspend fun changeLockboxPassword(id: String, current: ByteArray, replacement: ByteArray) {
        try {
            withContext(Dispatchers.IO) {
                val mount = checkNotNull(graph.fileVaults.lockbox(id))
                mount.changePassword(current, replacement) {
                    graph.fileVaults.lock(id)
                    try {
                        mount.backingDirectory?.let { fileVaultPasswords.forgetAt(it.path, VaultKind.LOCKBOX_LOCAL) }
                        mount.remoteBookmark?.let { remoteVaultCredentials.forget(it.vaultId) }
                    } catch (_: Exception) {
                        showMessage("Password changed. Could not remove the saved sign-in.")
                    }
                }
            }
        } finally {
            current.fill(0)
            replacement.fill(0)
        }
    }

    internal fun lockboxVersion(id: String) = graph.fileVaults.lockbox(id)?.catalogVersion
    internal suspend fun lockboxCatalog(id: String) = withLockbox(id) { catalog() }
    internal suspend fun browseLockbox(id: String, query: String, minTags: Int, maxTags: Int?) =
        withLockbox(id) { browse(query, minTags, maxTags) }

    private suspend fun <T> withLockbox(id: String, block: suspend LockboxStorageProvider.() -> T) =
        withContext(Dispatchers.IO) {
            val mount = checkNotNull(graph.fileVaults.lockbox(id))
            val result = mount.block()
            ensureActive()
            check(graph.fileVaults.lockbox(id) === mount)
            result
        }

    internal fun hasLunaCryptDetails(id: String) = graph.fileVaults.hasLunaCryptDetails(id)
    internal suspend fun lunaCryptDetails(id: String) = graph.fileVaults.lunaCryptDetails(id)
    internal suspend fun fileVaultPasswordConfig(id: String) = graph.fileVaults.passwordConfig(id)
    internal suspend fun fileVaultConfig(id: String) = graph.fileVaults.configContents(id)

    internal suspend fun enterOpenFileVault(folder: NodeRef): Boolean {
        val opened = graph.fileVaults.openedRoot(fileVaultBacking(folder)) ?: return false
        navigateRoot(opened)
        return true
    }

    internal suspend fun fileVaultBacking(folder: NodeRef): File = withContext(Dispatchers.IO) {
        require(isLocalFolder(folder)) { "Choose a local folder" }
        File(requireNotNull(resolver.pathOf(folder)) { "Choose a directly accessible folder" })
    }

    internal suspend fun fileVaultAction(folder: NodeRef) = inspectLocalVaultFolder(folder).action

    internal suspend fun inspectLocalVaultFolder(folder: NodeRef): LocalVaultFolder = withContext(Dispatchers.IO) {
        if (!isLocalFolder(folder)) return@withContext LocalVaultFolder.INDIRECT
        val directory = resolver.pathOf(folder)?.let { File(it).toPath() } ?: return@withContext LocalVaultFolder.INDIRECT
        try {
            val config = directory.resolve(VAULT_FILE)
            val key = directory.resolve(KEY_FILE)
            when {
                directory.toFile().canonicalFile.toPath() != directory -> LocalVaultFolder.INDIRECT
                Files.isRegularFile(directory.resolve("gocryptfs.conf"), NOFOLLOW_LINKS) -> LocalVaultFolder.GOCRYPTFS
                Files.isRegularFile(config, NOFOLLOW_LINKS) -> if (Files.isRegularFile(key, NOFOLLOW_LINKS))
                    LocalVaultFolder.CRYPTOMATOR else LocalVaultFolder.MISSING_KEY
                Files.isRegularFile(key, NOFOLLOW_LINKS) -> LocalVaultFolder.MISSING_CONFIG
                Files.isRegularFile(directory.resolve(LOCKBOX_HEAD), NOFOLLOW_LINKS) -> LocalVaultFolder.LOCKBOX
                else -> Files.newDirectoryStream(directory).use {
                    when {
                        it.iterator().hasNext() -> LocalVaultFolder.NOT_EMPTY
                        Files.isWritable(directory) -> LocalVaultFolder.EMPTY
                        else -> LocalVaultFolder.READ_ONLY
                    }
                }
            }
        } catch (_: IOException) { LocalVaultFolder.UNREADABLE }
        catch (_: java.nio.file.DirectoryIteratorException) { LocalVaultFolder.UNREADABLE }
        catch (_: SecurityException) { LocalVaultFolder.UNREADABLE }
    }

    suspend fun openFileVault(folder: NodeRef, password: ByteArray, create: Boolean, kind: VaultKind = VaultKind.GOCRYPTFS,
        acceptConfig: ((ByteArray) -> Boolean)? = null, verifyExisting: Boolean = false,
        rememberedTitle: String? = null, writable: Boolean = false, cipher: Int = 1, checkpoint: Entry? = null,
        verified: suspend (File, String) -> Unit = { _, _ -> }) {
        var opening: StorageRoot? = null
        try {
            val backing = fileVaultBacking(folder)
            val opened = when (kind) {
                VaultKind.LOCKBOX_LOCAL -> graph.fileVaults.openLocalLockbox(backing, lunaCryptCache, password,
                    create, writable, cipher, verifyExisting, acceptConfig,
                    checkpoint?.let { withContext(Dispatchers.IO) { operations.checkedLocalPath(it) } })
                VaultKind.GOCRYPTFS, VaultKind.CRYPTOMATOR -> graph.fileVaults.open(backing, password, create,
                    kind == VaultKind.CRYPTOMATOR, verifyExisting, acceptConfig)
                else -> error("Expected a local vault folder")
            }
            val root = opened.root
            if (opened.newlyOpened) opening = root
            if (opened.newlyOpened || verifyExisting) verified(backing, root.ref.provider)
            enterVault(root, rememberedTitle)
            opening = null
        } finally {
            password.fill(0)
            opening?.let { graph.fileVaults.lock(it.ref.provider) }
        }
    }

    internal suspend fun testLocalVault(directory: File, password: ByteArray, kind: VaultKind): ByteArray =
        when (kind) {
            VaultKind.LOCKBOX_LOCAL -> graph.fileVaults.testLocalLockbox(directory, lunaCryptCache, password)
            VaultKind.GOCRYPTFS, VaultKind.CRYPTOMATOR ->
                graph.fileVaults.testLocal(directory, password, kind == VaultKind.CRYPTOMATOR)
            else -> {
                password.fill(0)
                error("Expected a local vault folder")
            }
        }

    internal suspend fun canUseLunaCryptBacking(ref: NodeRef): Boolean = withContext(Dispatchers.IO) {
        findLunaCryptBacking(ref) != null
    }

    private fun findLunaCryptBacking(ref: NodeRef): File? {
        if (!isLocalFolder(ref)) return null
        return resolver.pathOf(ref)?.let(::File)?.takeIf { Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
    }

    internal suspend fun lunaCryptVaultBacking(ref: NodeRef): File = withContext(Dispatchers.IO) {
        requireNotNull(findLunaCryptBacking(ref)) { "Choose a directly accessible vault file" }.canonicalFile
    }

    internal suspend fun enterOpenLunaCryptVault(backing: File): Boolean {
        val root = graph.fileVaults.openedRoot(backing) ?: return false
        enterVault(root, null)
        return true
    }

    internal suspend fun rememberLunaCryptVault(file: File, title: String) = withContext(Dispatchers.IO) {
        rememberedVaults.enroll(RememberedVault(VaultKind.LUNACRYPT, title.ifEmpty { file.name }, "", path = file.path))
    }

    internal suspend fun saveLunaCryptPassword(file: File, title: String, mount: String, password: ByteArray) {
        withMountedVaultConfig(mount) { config ->
            val digest = RememberedVault.digest(config)
            val location = RememberedVault(VaultKind.LUNACRYPT, title.ifEmpty { file.name }, digest, path = file.path)
            rememberedVaults.enroll(location) { fileVaultPasswords.saveLunaCrypt(file, digest.hexToByteArray(), password) }
        }
    }

    internal suspend fun testLunaCryptVault(file: File, password: ByteArray, expectedConfigDigest: ByteArray?): ByteArray =
        graph.fileVaults.testLunaCrypt(file, lunaCryptCache, password, expectedConfigDigest)

    internal suspend fun openLunaCryptVault(file: NodeRef, password: ByteArray, readOnly: Boolean,
        rememberedTitle: String? = null, expectedConfigDigest: ByteArray? = null,
        afterOpened: suspend (File, String) -> Unit = { _, _ -> }) {
        try {
            val backing = lunaCryptVaultBacking(file)
            val opened = graph.fileVaults.openLunaCrypt(backing, lunaCryptCache, password, readOnly, expectedConfigDigest)
            enterLunaCryptVault(opened, rememberedTitle, afterOpened)
        } finally { password.fill(0) }
    }

    internal suspend fun createLunaCryptVault(folder: NodeRef, name: String, password: ByteArray, creation: LunaCryptCreation,
        confirmedLarge: Boolean = false, afterOpened: suspend (File, String) -> Unit = { _, _ -> }): LunaCryptCreationOutcome {
        try {
            validateName(name)
            val backing = withContext(Dispatchers.IO) {
                val directory = fileVaultBacking(folder)
                require(Files.isDirectory(directory.toPath())) { "Choose a local folder" }
                graph.providers.protectVaultBacking(folder)
                val file = File(directory, name)
                require(!Files.exists(file.toPath(), NOFOLLOW_LINKS)) { "A file with that name already exists" }
                file
            }
            val opened = graph.fileVaults.createLunaCrypt(backing, lunaCryptCache, password, creation, confirmedLarge) {
                graph.providers.provider(folder).availableBytes(folder)
            }
            enterLunaCryptVault(opened, null, afterOpened)
            return LunaCryptCreationOutcome.CREATED
        } catch (_: LunaCryptSizeConfirmation) {
            currentCoroutineContext().ensureActive()
            return LunaCryptCreationOutcome.CONFIRM_SIZE
        } finally { password.fill(0) }
    }

    private val lunaCryptCache get() = File(getApplication<Application>().cacheDir, "lunacrypt")

    private suspend fun enterLunaCryptVault(opened: FileVaults.Opened, rememberedTitle: String?, afterOpened: suspend (File, String) -> Unit) {
        val backing = try {
            val mounted = graph.providers.provider(opened.root.ref) as MountedFileVault
            val file = requireNotNull(mounted.backingFile)
            enterVault(opened.root, rememberedTitle)
            file
        } catch (failure: Throwable) {
            if (opened.newlyOpened) graph.fileVaults.lock(opened.root.ref.provider)
            throw failure
        }
        afterOpened(backing, opened.root.ref.provider)
    }

    private val remoteVaultCache get() = File(getApplication<Application>().cacheDir, "cryptomator")

    private suspend fun approvedVaultConnection(connection: RemoteVaultConnection) =
        withContext(Dispatchers.Default) {
            val approvals = _state.value.webDavCertificates
            when (connection) {
                is RemoteVaultConnection.WebDav -> connection.withRememberedApproval(approvals)
                is RemoteVaultConnection.Lockbox -> connection.withRememberedApproval(approvals)
                is RemoteVaultConnection.S3 -> connection
            }
        }

    internal suspend fun testRemoteVault(connection: RemoteVaultConnection, password: ByteArray): ByteArray = try {
        graph.fileVaults.testRemote(approvedVaultConnection(connection), remoteVaultCache, password)
    } finally { password.fill(0) }

    internal suspend fun openRemoteFileVault(connection: RemoteVaultConnection, password: ByteArray, create: Boolean,
        acceptConfig: ((ByteArray) -> Boolean)? = null, verifyExisting: Boolean = false, rememberedTitle: String? = null,
        checkpoint: Entry? = null, verified: suspend (String) -> Unit = {}) {
        val opened = try {
            graph.fileVaults.openRemote(approvedVaultConnection(connection), remoteVaultCache, password, create,
                verifyExisting = verifyExisting, acceptConfig = acceptConfig,
                checkpoint = checkpoint?.let { withContext(Dispatchers.IO) { operations.checkedLocalPath(it) } })
        } finally { password.fill(0) }
        try {
            if (opened.newlyOpened || verifyExisting) verified(opened.root.ref.provider)
            enterVault(opened.root, rememberedTitle)
        } catch (error: Throwable) {
            if (opened.newlyOpened) graph.fileVaults.lock(opened.root.ref.provider)
            throw error
        }
    }

    private suspend fun enterVault(root: StorageRoot, rememberedTitle: String?) {
        val mount = graph.providers.provider(root.ref) as MountedFileVault
        val generation = vaultNameGeneration
        val destination = mount.remoteBookmark ?: mount.backingPath?.let { Destination.Vault(it.path, mount.backingFile != null) }
        val fallback = rememberedTitle ?: mount.rememberedTitle ?: destination?.let(bookmarks::knownVaultTitle)
        val name = withContext(Dispatchers.IO) {
            try { mount.rememberedVaultId?.let(rememberedVaults::titleOf) }
            catch (_: VaultLocked) { fallback }
            catch (_: VaultUnreadable) { fallback }
            catch (_: IOException) { fallback }
        }
        currentCoroutineContext().ensureActive()
        check(root.ref.provider in unlockedFileVaults.value) { "Vault locked" }
        if (generation == vaultNameGeneration) mount.rememberedTitle = name
        val named = root.copy(title = mount.vaultTitle)
        accessJob?.cancel()
        accessGeneration++
        _state.update { state -> state.copy(roots = state.roots.filterNot { it.ref == root.ref } + named) }
        navigateRoot(named)
    }

    private fun applyVaultNames(locations: List<RememberedVault>) {
        vaultNameGeneration++
        val byId = locations.associate { it.id to it.title }
        val mounts = graph.providers.all.filterIsInstance<MountedFileVault>()
        for (mount in mounts) mount.rememberedTitle = byId[mount.rememberedVaultId]
        val titles = mounts.associate { it.id to it.vaultTitle }
        _state.update { it.withMountedVaultNames(titles) }
        bookmarks.applyVaultNames(locations)
    }

    fun lockFileVaults(id: String) = graph.fileVaults.lock(id)

    private fun discardFileVault(id: String) {
        if (incomingDrop?.destination?.provider == id) dismissIncomingSave()
        val state = _state.value
        fun closed(ref: NodeRef) = ref.provider == id
        fun privateLocation(location: Location) = location.crumbs.any { closed(it.ref) }
        fun retained(bookmark: Bookmark) =
            (bookmark.destination as? Destination.Place)?.location?.let(::privateLocation) != true
        val config = state.virtualFolders.withoutVaultDefinitions(::closed)
        val affectedVirtual = state.virtualFolders.folders.filter { it.vaultRefs.any(::closed) }.mapTo(HashSet()) { it.id }
        val remainingVirtual = config.folders.mapTo(HashSet()) { it.id }
        operations.closeVault(id)
        accessJob?.cancel()
        accessGeneration++
        val leaving = state.location?.ref?.let(::closed) == true || state.listingRef?.let(::closed) == true ||
            (state.view as? View.Search)?.root?.let(::closed) == true || state.entries.any { closed(it.ref) } ||
            (state.view as? View.VirtualFolder)?.id in affectedVirtual
        if (leaving) {
            browseJob?.cancel()
            generation++
            allEntries = emptyList()
            cancelArchiveOpening()
        }
        if (leaving || state.deleteCheck?.entries?.any { closed(it.ref) } == true) cancelDeleteCheck()
        val closeOverlay = state.overlay.referencesFile(leaving, state.clipboard, ::closed)
        if (closeOverlay) releaseEditor()
        if (pendingReveal?.let(::closed) == true) pendingReveal = null
        if (dragOrigin?.let(::closed) == true) dragOrigin = null
        checkingDrop?.cancel()
        if (playbackResume?.ref?.let(::closed) == true) playbackResume = null
        synchronized(listings) { listings.keys.removeAll(::closed) }
        val roots = state.roots.filterNot { closed(it.ref) }
        val tabs = state.tabs.mapNotNull { it.withoutLocations(::privateLocation) }
            .map { tab -> if (tab.virtualFolderId in affectedVirtual && tab.virtualFolderId !in remainingVirtual)
                tab.copy(virtualFolderId = null) else tab }
            .ifEmpty { roots.firstOrNull { !it.hidden }?.let { listOf(BrowserTab(history = listOf(rootLocation(it)))) }.orEmpty() }
        val active = tabs.firstOrNull { it.id == state.activeTabId } ?: tabs.firstOrNull()
        for (session in flats.values.toList()) {
            val history = state.tabs.firstOrNull { it.id == session.tabId }?.history.orEmpty()
            val parked = session.parkedAt
            if (tabs.none { it.id == session.tabId } || (session.view as? View.Search)?.root?.let(::closed) == true ||
                (session.view as? View.VirtualFolder)?.id in affectedVirtual ||
                parked?.let { history.getOrNull(it)?.let(::privateLocation) } == true) {
                endFlat(session.tabId)
            } else if (parked != null) {
                session.parkedAt = history.take(parked).count { !privateLocation(it) }
            }
        }
        _state.update {
            val current = if (leaving) it.copy(view = null, entries = emptyList(), selected = emptySet(),
                sections = emptyList(), filter = "", extensions = emptySet(), searching = false, loading = false,
                refreshing = false, error = null, errorReason = null, message = null) else it
            current.copy(roots = roots, tabs = tabs, activeTabId = active?.id.orEmpty(),
                virtualFolders = config,
                recent = it.recent.filterNot(::privateLocation), bookmarks = it.bookmarks.filter(::retained),
                homeBookmarks = it.homeBookmarks.filter(::retained), overlay = it.overlay.takeUnless { closeOverlay },
                clipboard = it.clipboard?.takeUnless { clip -> clip.entries.any { closed(it.ref) } },
                vaultShare = it.vaultShare?.takeUnless { entries -> entries.any { entry -> closed(entry.ref) } },
                screen = active?.screen ?: Screen.HOME, backStack = active?.backStack.orEmpty())
        }
        virtualTasks.configure(state.virtualFolders.sources, config.sources)
        if (leaving) showFrontTab()
        persist()
    }
    fun showMessage(message: String) { _state.update { it.copy(message = message) } }
    fun dismissMessage() { _state.update { it.copy(message = null) } }
    fun navigateRoot(root: StorageRoot) = navigate(rootLocation(root))

    internal val virtualIndexRevision get() = graph.virtualIndex.revision
    internal val fileAnnotations get() = graph.annotations

    internal suspend fun virtualSourceStatuses() = graph.virtualIndex.statuses(_state.value.virtualFolders.sources)

    internal suspend fun virtualSourceFailures(ref: NodeRef) = graph.virtualIndex.failures(ref)

    internal fun isVirtualSourceNetwork(ref: NodeRef): Boolean = graph.virtualIndex.requiresExplicitRefresh(ref)

    internal fun refreshVirtualSource(ref: NodeRef) = virtualTasks.refresh(setOf(ref))

    internal fun openVirtualFolderSettings(id: String? = null) {
        showOverlay(Overlay.VirtualFolderSettings)
        _state.update { it.copy(virtualFolderEditorId = id) }
    }

    internal fun setVirtualFolderPinned(id: String, list: BookmarkList, pinned: Boolean) {
        val config = _state.value.virtualFolders
        setVirtualFolders(config.copy(folders = config.folders.map { folder ->
            if (folder.id != id) folder else when (list) {
                BookmarkList.HOME -> folder.copy(pinHome = pinned)
                BookmarkList.SIDEBAR -> folder.copy(pinSidebar = pinned)
            }
        }))
    }

    private fun importVirtualFolders(config: VirtualFolderConfig) {
        val live = _state.value.virtualFolders
        val persistent = live.persistent().folders.associateBy { it.id }
        val session = live.folders.filter { persistent[it.id] != it }.associateBy { it.id }
        setVirtualFolders(config.copy(
            sources = config.sources + live.sources.filter { it.ref.isVaultEntry },
            folders = (config.folders.associateBy { it.id } + session).values.toList(),
        ))
    }

    internal fun setVirtualFolders(config: VirtualFolderConfig) {
        config.validate()
        val old = _state.value.virtualFolders
        val oldById = old.folders.associateBy { it.id }
        val protected = config.copy(folders = config.folders.map { folder ->
            folder.copy(vaultDependencies = (folder.vaultRefs + oldById[folder.id]?.vaultRefs.orEmpty()).toSet())
        })
        val available = protected.withoutVaultDefinitions { it.isVaultEntry && !graph.fileVaults.allowsAccess(it.provider) }
        val safe = available.copy(sources = available.sources.map { source ->
            if (isVirtualSourceNetwork(source.ref)) source.copy(fullText = false, ocr = false, periodic = false) else source
        })
        if (old == safe) return
        val ids = safe.folders.mapTo(HashSet()) { it.id }
        val active = _state.value.view as? View.VirtualFolder
        flats.values.filter { (it.view as? View.VirtualFolder)?.id?.let { id -> id !in ids } == true }
            .map { it.tabId }.forEach(::endFlat)
        _state.update { state -> state.copy(virtualFolders = safe,
            tabs = state.tabs.map { tab -> if (tab.virtualFolderId == null || tab.virtualFolderId in ids) tab
                else tab.copy(virtualFolderId = null) }) }
        virtualTasks.configure(old.sources, safe.sources)
        if (active != null && active.id !in ids) closeSearch()
        persist()
    }

    internal fun openVirtualFolder(id: String) {
        if (_state.value.virtualFolders.folders.none { it.id == id }) return
        cancelArchiveOpening()
        if (_state.value.overlay != null) dismissOverlay()
        startVirtualFolder(id)
        persist()
    }

    private fun startVirtualFolder(id: String) {
        val initial = _state.value.virtualFolders.folders.find { it.id == id } ?: return
        _state.update { it.copy(filter = "", extensions = emptySet()) }
        startFlat(View.VirtualFolder(id, initial.title)) { session ->
            val configuration = state.map { it.virtualFolders to it.preferences.showHidden }.distinctUntilChanged()
            combine(configuration, graph.virtualIndex.revision, graph.annotations.revision) { config, indexing, annotations ->
                val usesTags = config.first.folders.find { it.id == id }?.rule?.usesTags() == true
                Triple(config, indexing, annotations.takeIf { usesTags })
            }.distinctUntilChanged().collect { (settings, _, annotationRevision) ->
                val (config, showHidden) = settings
                val definition = config.folders.find { it.id == id } ?: return@collect
                val annotations = if (annotationRevision != null) graph.annotations.snapshot() else emptyMap()
                val result = graph.virtualIndex.query(config.sources, definition, includeHidden = showHidden, annotations = annotations)
                if (flats[session.tabId] !== session || _state.value.virtualFolders != config ||
                    _state.value.preferences.showHidden != showHidden ||
                    (annotationRevision != null && annotationRevision != graph.annotations.revision.value) ||
                    definition.vaultRefs.any { it.provider !in unlockedFileVaults.value }) return@collect
                val summary = "${result.matches.size} found" + if (result.limited) " · limit reached" else ""
                val current = session.view as View.VirtualFolder
                session.view = current.copy(title = definition.title, matches = result.matches.associateBy { it.entry.ref },
                    sources = result.sources, summary = summary)
                deliver(session, result.matches.map { it.entry }, summary, running = false)
            }
        }
    }

    fun navigate(location: Location) {
        if (pickerLocationAllowed?.invoke(location.ref) == false) {
            showMessage("Choose a file stored on this device")
            return
        }
        if (location.ref.isVaultEntry && graph.providers.all.none { it.id == location.ref.provider }) return
        clearCrossingVault(location.ref)
        cancelArchiveOpening()
        val state = _state.value
        val current = state.tab ?: BrowserTab(history = listOf(location))
        val entering = state.screen != Screen.BROWSER
        val moved = if (location == current.location && current.virtualFolderId == null) current else current.navigate(location)
        // Entering from another screen sets a new history floor so Back returns to that screen.
        val updated = if (entering) moved.copy(floor = moved.index, virtualFolderId = null) else moved.copy(virtualFolderId = null)
        // Results opened with no tab belong to none, so the first tab ends them.
        if (state.tab == null) endFlat(state.activeTabId)
        flat?.let { session ->
            val parkedAt = session.parkedAt ?: return@let
            // The history trim shifts every index. Covered results that Back can no longer reach end.
            val at = if (moved === current) parkedAt else parkedAt - (current.index + 1 - moved.index)
            if (at < updated.floor || at >= updated.index) endFlat(session.tabId) else session.parkedAt = at
        }
        _state.update {
            val opening = if (entering && it.listingRef != location.ref) {
                it.copy(entries = emptyList(), sections = emptyList(), selected = emptySet(),
                    view = View.Folder(location.ref), loading = true, refreshing = false,
                    error = null, errorReason = null, searching = false, extensions = emptySet())
            } else it
            opening.copy(tabs = if (it.tabs.isEmpty()) listOf(updated) else it.tabs.map { tab -> if (tab.id == current.id) updated else tab },
                activeTabId = current.id,
                recent = (listOf(location) + it.recent.filter { old -> old.ref != location.ref }).take(RECENT_LOCATION_LIMIT))
                // Push the source screen even if BROWSER is already in the back stack: opening a result is a
                // forward step.
                .showing(Screen.BROWSER, if (entering) it.backStack + it.screen else it.backStack)
        }
        loadDirectory(); persist()
    }

    fun openFolder(entry: Entry, location: Location? = (_state.value.view as? View.Folder)?.listingLocation) {
        if (!entry.directory) return
        val match = (_state.value.view as? View.VirtualFolder)?.matches?.get(entry.ref)
        if (match != null) { openMatchedLocation(match, containing = false); return }
        if (_state.value.location == null) return
        parkFlatView()
        // Retained rows still belong to their displayed location while another folder loads.
        navigate(Location(location?.crumbs.orEmpty() + Crumb(entry.ref, entry.name)))
    }

    private fun openStartFolder(path: String) {
        viewModelScope.launch {
            val located = resolver.locate(path) ?: return@launch
            navigate(located.location)
            _state.update { state ->
                val tab = state.tab ?: return@update state
                state.copy(tabs = state.tabs.map { if (it.id == tab.id) it.copy(floor = it.index) else it })
            }
        }
    }

    private fun showUnreachable(what: String) = showMessage("No storage Luna can reach contains $what")

    fun goTo(path: String) {
        viewModelScope.launch {
            val located = resolver.locate(path)
            if (located == null) showUnreachable(path) else navigate(located.location)
        }
    }

    fun exploreAppFiles(app: InstalledApp) {
        val path = app.sourceDir?.let { File(it).parent } ?: run {
            showMessage("This app has no installation folder"); return
        }
        viewModelScope.launch {
            var located = resolver.locate(path)
            if (located == null && !_state.value.preferences.showDeviceRoot) {
                val preferences = _state.value.preferences.copy(showDeviceRoot = true)
                _state.update { it.copy(preferences = preferences) }
                persist()
                val roots = loadRoots(preferences)
                _state.update { it.copy(roots = roots) }
                located = resolver.locate(path)
            }
            if (located == null) showUnreachable(path) else navigate(located.location)
        }
    }

    private suspend fun revealPath(path: String): Boolean {
        val parent = path.trimEnd('/').substringBeforeLast('/', "").ifEmpty { "/" }
        val located = resolver.locate(parent)?.location ?: return false
        pendingReveal = resolver.refFor(path) ?: return false
        navigate(located)
        return true
    }

    fun openBookmark(bookmark: Bookmark, showVaultDirectory: Boolean = false) {
        bookmarkJob?.cancel()
        val place = when (val destination = bookmark.destination) {
            is Destination.RemoteVault -> {
                bookmarkJob = viewModelScope.launch {
                    val from = state.value
                    val opened = graph.fileVaults.openedRemoteRoot(destination.vaultId)
                    val now = state.value
                    if (now.activeTabId != from.activeTabId || now.location != from.location || now.overlay != from.overlay) return@launch
                    if (opened != null) navigateRoot(opened)
                    else showOverlay(Overlay.RemoteVaultLogin(destination))
                }
                return
            }
            is Destination.Vault -> {
                bookmarkJob = viewModelScope.launch { openBookmarkedVault(destination, showVaultDirectory) }
                return
            }
            is Destination.Tool -> { showScreen(destination.screen); return }
            is Destination.Procedure -> {
                val from = state.value
                bookmarkJob = viewModelScope.launch {
                    try {
                        val procedure = requireNotNull(graph.procedures.get(destination.procedureId)) { "Stored procedure not found" }
                        if (procedure.steps.requiresCurrentFolder) {
                            val now = state.value
                            if (now.activeTabId == from.activeTabId && now.location == from.location && now.overlay == from.overlay) {
                                showOverlay(Overlay.RunProcedure(procedure))
                            }
                        } else procedures.run(procedure)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        ensureActive()
                        showMessage(error.message ?: "Could not run the procedure")
                    }
                }
                return
            }
            is Destination.Place -> destination
        }
        bookmarkJob = viewModelScope.launch {
            if (place.file) {
                val path = place.path
                if (path != null && revealPath(path)) return@launch
                // Without a path, the saved breadcrumbs minus the last one give the parent folder.
                val location = place.location
                if (path == null && location != null && location.crumbs.size > 1) {
                    pendingReveal = location.ref
                    navigate(Location(location.crumbs.dropLast(1)))
                    return@launch
                }
            }
            // A saved location can go stale when roots change; fall back to resolving the path again.
            val direct = place.location?.takeIf { place.path == null || resolver.resolves(it) }
            val located = direct ?: place.path?.let { path -> resolver.locate(path)?.location }
            if (located == null) {
                showMessage("Luna cannot reach ${place.path ?: bookmark.title}")
                return@launch
            }
            navigate(located)
        }
    }

    private suspend fun openBookmarkedVault(destination: Destination.Vault, showDirectory: Boolean) {
        val from = _state.value
        fun stillHere() = _state.value.let {
            it.activeTabId == from.activeTabId && it.location == from.location && it.screen == from.screen && it.overlay == from.overlay
        }
        try {
            val backing = File(destination.backingPath)
            require(backing.isAbsolute)
            if (showDirectory) {
                if (destination.containerFile) {
                    val location = resolver.locate(requireNotNull(backing.parent))?.location ?: error("Vault folder is unavailable")
                    val ref = resolver.refFor(backing.path) ?: error("Vault is unavailable")
                    if (stillHere()) {
                        pendingReveal = ref
                        navigate(location)
                    }
                } else {
                    val location = localVaultLocation(destination.backingPath)
                    if (stillHere()) navigate(location)
                }
                return
            }
            val opened = graph.fileVaults.openedRoot(backing)
            if (!stillHere()) return
            if (opened != null) { navigateRoot(opened); return }
            val entry = if (destination.containerFile) localLunaCryptFile(destination.backingPath) else withContext(Dispatchers.IO) {
                val ref = requireNotNull(graph.local.refFor(destination.backingPath))
                require(fileVaultAction(ref) in setOf(FileVaultAction.UNLOCK, FileVaultAction.CRYPTOMATOR_UNLOCK,
                    FileVaultAction.LOCKBOX_UNLOCK))
                graph.providers.provider(ref).stat(ref)
            }
            if (stillHere()) showOverlay(if (destination.containerFile) Overlay.OpenLunaCryptVault(entry) else Overlay.OpenBookmarkedVault(entry))
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (stillHere()) showMessage("Bookmarked vault is unavailable")
        }
    }

    fun breadcrumb(index: Int) { _state.value.location?.let { if (index in it.crumbs.indices) navigate(Location(it.crumbs.take(index + 1))) } }

    private val toolSelections = linkedMapOf<Any, () -> Unit>()

    /** Tool cards register a clear action so Back clears their selection first; null unregisters. */
    internal fun registerToolSelection(owner: Any, clear: (() -> Unit)?) {
        if (clear == null) toolSelections.remove(owner) else toolSelections[owner] = clear
        _state.update { it.copy(toolSelectionActive = toolSelections.isNotEmpty()) }
    }

    fun back() {
        val state = _state.value
        if (state.openingArchive != null) { cancelArchiveOpening(); return }
        if (toolSelections.isNotEmpty()) {
            val clear = toolSelections.values.toList()
            toolSelections.clear()
            _state.update { it.copy(toolSelectionActive = false) }
            clear.forEach { it() }
            return
        }
        if (state.selected.isNotEmpty()) { clearSelection(); return }
        if (state.screen == Screen.BROWSER && state.searchActive) { closeSearch(); return }
        if (state.inBrowserHistory) { changeHistory(-1); return }
        val previous = state.backStack.lastOrNull() ?: return
        releaseEditor()
        _state.update {
            it.showing(previous, it.backStack.dropLast(1)).copy(selected = emptySet(), overlay = null)
        }
    }

    fun canGoBack(): Boolean = _state.value.let {
        it.toolSelectionActive || it.selected.isNotEmpty() || it.openingArchive != null ||
            (it.screen == Screen.BROWSER && it.searchActive) || it.inBrowserHistory || it.backStack.isNotEmpty()
    }

    fun forward() = changeHistory(1)

    private fun changeHistory(delta: Int) {
        val tab = _state.value.tab ?: return
        val index = tab.index + delta
        if (index !in tab.history.indices) return
        cancelArchiveOpening()
        _state.update { it.copy(tabs = it.tabs.map { t -> if (t.id == tab.id) t.copy(index = index) else t }) }
        // Back reached the history entry whose results were parked; restore them instead of loading.
        val resume = flat?.takeIf { it.parkedAt == index }
        if (resume != null) {
            resume.parkedAt = null
            showFlat(resume)
            persist()
            return
        }
        loadDirectory(); persist()
    }

    fun newTab() {
        val state = _state.value
        if (state.tabs.size >= 12) { showMessage("Up to 12 tabs are supported"); return }
        val source = state.tab ?: return
        cancelArchiveOpening()
        leaveFront()
        val tab = if (state.preferences.inheritTabHistory) {
            BrowserTab(history = source.history, index = source.index, floor = source.floor,
                backStack = state.backStackFor(Screen.BROWSER))
        } else BrowserTab(history = listOf(source.location))
        _state.update { it.copy(tabs = it.tabs + tab, activeTabId = tab.id,
            screen = tab.screen, backStack = tab.backStack) }
        trimBackground()
        loadDirectory(); persist()
    }

    fun selectTab(id: String) {
        val incoming = _state.value.tabs.firstOrNull { it.id == id } ?: return
        if (id != _state.value.activeTabId) { cancelArchiveOpening(); leaveFront() }
        _state.update { it.copy(activeTabId = id, screen = incoming.screen, backStack = incoming.backStack) }
        trimBackground()
        showFrontTab(); persist()
    }

    fun closeTab(id: String) {
        val tabs = _state.value.tabs
        if (tabs.size <= 1) { showMessage("Keep at least one tab open"); return }
        val index = tabs.indexOfFirst { it.id == id }
        val remaining = tabs.filter { it.id != id }
        if (id == _state.value.activeTabId) { cancelArchiveOpening(); leaveFront() }
        if (index >= 0) endFlat(id)
        _state.update {
            if (it.activeTabId != id) it.copy(tabs = remaining) else {
                val next = remaining[(index - 1).coerceAtLeast(0)]
                it.copy(tabs = remaining, activeTabId = next.id,
                    screen = next.screen, backStack = next.backStack)
            }
        }
        showFrontTab(); persist()
    }

    /** The user asking for the folder as it is now: a provider that keeps saved listings forgets this one first. */
    fun refresh() { reload(fresh = true) }

    /** Opens what is on screen again as if for the first time, so a saved listing still serves. For after an unlock. */
    fun reopen() = reload()

    internal suspend fun reviewWebDavFolder(ref: NodeRef, review: suspend (WebDavCertificate) -> WebDavCertificate?) {
        val tab = _state.value.activeTabId
        val token = generation
        fun stillCurrent() = _state.value.let {
            generation == token && it.activeTabId == tab && it.screen == Screen.BROWSER &&
                it.view is View.Folder && it.location?.ref == ref && it.webDavReview == ref
        }
        if (!stillCurrent()) return
        val connected = webDav.probe(ref) { certificate ->
            if (stillCurrent()) review(certificate)?.takeIf { stillCurrent() } else null
        }
        if (connected && stillCurrent()) reopen()
    }

    private fun reload(fresh: Boolean = false) {
        when (val view = _state.value.view) {
            is View.Search -> if (fresh) searchAfresh(view) else runSearch(view.root, view.filter.withHiddenSetting())
            is View.Category -> showCategory(view.category)
            is View.VirtualFolder -> if (fresh) refreshVirtualFolder(view.id) else startVirtualFolder(view.id)
            else -> loadDirectory(preserveSelection = true, force = true, fresh = fresh)
        }
    }

    private fun refreshVirtualFolder(id: String) {
        if (_state.value.refreshing) return
        val roots = _state.value.virtualFolders.folders.find { it.id == id }?.roots ?: return
        if (flat?.job?.isActive != true) startVirtualFolder(id)
        _state.update { it.copy(refreshing = true) }
        virtualTasks.refresh(roots.toSet()) {
            _state.update { state ->
                if ((state.view as? View.VirtualFolder)?.id == id) state.copy(refreshing = false) else state
            }
        }
    }

    /** A search walks saved listings too, so everything saved under its root is forgotten first. */
    private fun searchAfresh(view: View.Search) {
        val session = flat ?: return
        viewModelScope.launch {
            try { (graph.providers.provider(view.root) as? CachedListings)?.forget(view.root, below = true) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { DebugLog.w(BROWSE, error) { "Could not forget saved listings: ${error.message}" } }
            if (liveIsFlat(session)) runSearch(view.root, view.filter.withHiddenSetting(), preferIndex = false)
        }
    }

    /** Results that sat behind another tab missed a change of the setting, so a rerun reads it again. */
    private fun SearchFilter.withHiddenSetting() = copy(includeHidden = _state.value.preferences.showHidden)

    private fun folderView(state: BrowserState, ref: NodeRef): View.Folder =
        (state.view as? View.Folder)?.takeIf { it.ref == ref }
            ?: View.Folder(ref, listingRef = state.listingRef,
                listingLocation = (state.view as? View.Folder)?.listingLocation)

    fun pullToRefresh() {
        if (_state.value.view is View.VirtualFolder) { refresh(); return }
        _state.update { it.copy(refreshing = true) }
        forgetCurrentListing()
        refresh()
    }

    private fun clearCrossingVault(next: NodeRef?) {
        val previous = when (val view = _state.value.view) {
            is View.Search -> view.root
            is View.VirtualFolder -> view.sources.firstOrNull { it.ref.isVaultEntry }?.ref
                ?: view.matches.keys.firstOrNull { it.isVaultEntry }
            is View.Folder -> view.listingRef ?: view.ref
            else -> null
        }
        if (previous?.provider == next?.provider || (previous?.isVaultEntry != true && next?.isVaultEntry != true)) return
        allEntries = emptyList()
        _state.update { it.copy(view = null, entries = emptyList(), sections = emptyList(), selected = emptySet(),
            filter = "", extensions = emptySet(), error = null, message = null) }
    }

    private fun loadDirectory(preserveSelection: Boolean = false, force: Boolean = false, fresh: Boolean = false) {
        _state.update {
            val state = it.withVirtualTab(null).copy(webDavReview = null)
            if (state.view is View.VirtualFolder) state.copy(view = null, entries = emptyList(), sections = emptyList(),
                selected = emptySet(), filter = "", extensions = emptySet(), searching = false) else state
        }
        // A query whose results are parked for Back keeps running; any other is unreachable now.
        flat?.let { session -> if (session.parkedAt == null) endFlat(session.tabId) else session.showing = false }
        browseJob?.cancel()
        val token = ++generation
        val location = _state.value.location ?: run {
            _state.update { it.copy(view = null, entries = emptyList(), sections = emptyList(), selected = emptySet(),
                searching = false, loading = false, refreshing = false) }
            return
        }
        val ref = location.ref
        allEntries = emptyList()
        clearCrossingVault(ref)

        // Show cached rows immediately and re-read unless the cache is still fresh.
        val cached = if (force) null else cachedListing(ref)
        if (cached != null) {
            allEntries = cached.entries
            _state.update { it.copy(view = folderView(it, ref).copy(directory = cached.directory,
                path = cached.path, folderKey = cached.folderKey, closedToApps = cached.closedToApps)) }
            viewModelScope.launch {
                val (sorted, runs) = orderedRows(cached.entries) {
                    token == generation && allEntries === cached.entries
                } ?: return@launch
                if (token != generation) return@launch
                val reveal = pendingReveal?.takeIf { want -> sorted.any { it.ref == want } }
                if (reveal != null) pendingReveal = null
                _state.update {
                    it.copy(view = folderView(it, ref).copy(listingRef = ref, listingLocation = location),
                        entries = sorted, sections = runs, loading = false, error = null, errorReason = null,
                        selected = reveal?.let { want -> setOf(want) }
                            ?: if (preserveSelection) it.selected else emptySet(),
                        searching = false, extensions = emptySet())
                }
            }
            if (System.nanoTime() - cached.readAt < LISTING_FRESH_NANOS) {
                if (!ref.isVaultEntry) DebugLog.d(BROWSE) { "Showed ${ref.provider}:${ref.key} from a listing read moments ago" }
                return
            }
        }
        // The previous rows stay until new ones arrive, which avoids an empty frame.
        if (cached == null) {
            _state.update { it.copy(loading = true, error = null, errorReason = null,
                selected = if (preserveSelection) it.selected else emptySet(),
                view = View.Folder(ref, listingRef = it.listingRef,
                    listingLocation = (it.view as? View.Folder)?.listingLocation),
                searching = false, extensions = emptySet()) }
        } else {
            _state.update { it.copy(loading = true) }
        }
        browseJob = viewModelScope.launch {
            val started = System.nanoTime()
            val where = "${ref.provider}:${ref.key}"
            if (!ref.isVaultEntry) DebugLog.d(BROWSE) { "Opening $where" + if (cached != null) " (the remembered listing is shown meanwhile)" else "" }
            try {
                val provider = graph.providers.provider(ref)
                if (fresh) (provider as? CachedListings)?.forget(ref)
                val folder = withContext(Dispatchers.IO) { provider.stat(ref) }
                if (!folder.directory) throw StorageException(StorageError.NOT_FOUND, "This location is no longer a folder")
                if (!ref.isVaultEntry) DebugLog.d(BROWSE) { "Found $where in ${DebugLog.millisSince(started)} ms; listing it" }
                val path = withContext(Dispatchers.IO) { (provider as? PathAddressable)?.shownPathOf(ref) }
                val closed = withContext(Dispatchers.IO) { graph.closedToApps(ref) }
                // Folder overrides are keyed by path, or by ref where the provider declares STABLE_KEYS.
                val key = if (ref.isVaultEntry) null else path ?: ref.takeIf { Feature.STABLE_KEYS in provider.features }?.let { "${it.provider}:${it.key}" }
                if (token == generation) _state.update { it.copy(view = folderView(it, ref).copy(directory = folder, path = path, folderKey = key, closedToApps = closed)) }
                val accumulated = ArrayList<Entry>(1024)
                var lastPublished = 0L
                var lastPublishedSize = 0
                val prefix = if (cached == null && provider is BrowserListing) EntryOrdering.Prefix() else null
                val batches = (provider as? BrowserListing)?.listForBrowser(ref) ?: provider.list(ref)
                batches.collect { batch ->
                    ensureActive()
                    accumulated.addAll(batch)
                    // Bound the cost of rebuilding visible rows. Keep cached rows until the full replacement is ready.
                    if (cached == null && System.nanoTime() - lastPublished > 150_000_000L &&
                        accumulated.size >= lastPublishedSize + (lastPublishedSize / 2).coerceAtLeast(256)) {
                        publishEntries(accumulated, location, token, prefix)
                        lastPublished = System.nanoTime()
                        lastPublishedSize = accumulated.size
                    }
                }
                if (prefix == null || !prefix.covers(accumulated.size, _state.value.entryOrdering)) {
                    publishEntries(accumulated, location, token, prefix)
                }
                if (token == generation) cacheListing(ref, folder, path, key, accumulated.toList(), closed)
                if (!ref.isVaultEntry) DebugLog.i(BROWSE) { "Listed $where: ${accumulated.size} items in ${DebugLog.millisSince(started)} ms" }
                if (token == generation) _state.update { it.copy(loading = false, refreshing = false) }
            } catch (cancelled: CancellationException) {
                if (!ref.isVaultEntry) DebugLog.d(BROWSE) { "Stopped opening $where after ${DebugLog.millisSince(started)} ms" }
                throw cancelled
            } catch (error: Exception) {
                if (!ref.isVaultEntry) DebugLog.w(BROWSE, error) {
                    "Could not open $where after ${DebugLog.millisSince(started)} ms: " +
                        "${(error as? StorageException)?.reason ?: error.javaClass.simpleName} · ${error.message}"
                }
                forgetListings(ref)
                // A folder that would not open still has a place, which the empty states go by.
                val (shown, closed) = withContext(Dispatchers.IO) {
                    runCatching { (graph.providers.provider(ref) as? PathAddressable)?.shownPathOf(ref) }.getOrNull() to
                        runCatching { graph.closedToApps(ref) }.getOrDefault(false)
                }
                if (token == generation) _state.update {
                    it.copy(loading = false, refreshing = false, entries = emptyList(), sections = emptyList(),
                        view = folderView(it, ref).let { view -> view.copy(listingRef = ref, listingLocation = location,
                            path = view.path ?: shown, closedToApps = closed) },
                        error = readableError(error, network = ref.provider !in PLATFORM_PROVIDERS),
                        errorReason = (error as? StorageException)?.reason,
                        webDavReview = ref.takeIf { it.provider == graph.webDav.id && error.cause is WebDavTlsFailure })
                }
            }
        }
    }

    private suspend fun publishEntries(entries: List<Entry>, location: Location, token: Long, prefix: EntryOrdering.Prefix?) {
        if (token != generation) return
        allEntries = entries.toList()
        val (visible, runs) = orderedRows(allEntries, prefix = prefix) { token == generation } ?: return
        if (token != generation) return
        val reveal = pendingReveal?.takeIf { want -> visible.any { it.ref == want } }
        if (reveal != null) pendingReveal = null
        _state.update {
            it.copy(entries = visible, sections = runs,
                view = (it.view as? View.Folder)?.copy(listingRef = location.ref, listingLocation = location) ?: it.view,
                selected = reveal?.let { ref -> setOf(ref) } ?: it.selected.keptIn(visible))
        }
    }

    private fun Set<NodeRef>.keptIn(entries: List<Entry>): Set<NodeRef> =
        if (isEmpty()) this else intersect(entries.mapTo(HashSet(entries.size * 2)) { it.ref })

    fun toggleExtension(extension: String) {
        val current = _state.value.extensions
        setExtensions(if (extension in current) current - extension else current + extension)
    }

    fun clearExtensions() { if (_state.value.extensions.isNotEmpty()) setExtensions(emptySet()) }

    fun setExtensions(extensions: Set<String>) {
        if (_state.value.extensions == extensions) return
        _state.update { it.copy(extensions = extensions) }
        resort()
    }

    fun setFilter(text: String) {
        if (_state.value.filter == text) return
        _state.update { it.copy(filter = text) }
        resort()
    }

    /** A newer resort or any navigation makes a running one discard its result. */
    private fun resort() {
        val token = generation
        val mine = ++resortToken
        val entries = allEntries
        viewModelScope.launch {
            val (sorted, runs) = orderedRows(entries) {
                token == generation && mine == resortToken && allEntries === entries
            } ?: return@launch
            if (token == generation && mine == resortToken) _state.update {
                it.copy(entries = sorted, sections = runs, selected = it.selected.keptIn(sorted))
            }
        }
    }

    private suspend fun orderedRows(
        entries: List<Entry>,
        presorted: Boolean = false,
        prefix: EntryOrdering.Prefix? = null,
        current: () -> Boolean,
    ): Pair<List<Entry>, List<SectionRun>>? {
        while (current()) {
            val state = _state.value
            val order = state.entryOrdering
            val ordered = withContext(Dispatchers.Default) {
                order.rows(entries, presorted, category = state.view is View.Category, prefix = prefix)
            }
            if (!current()) return null
            if (order == _state.value.entryOrdering) return ordered
        }
        return null
    }

    fun setViewOptions(updated: Preferences, thisFolderOnly: Boolean) {
        val key = _state.value.folderKey
        val base = _state.value.preferences
        val virtual = _state.value.view as? View.VirtualFolder
        if (virtual != null) {
            val config = _state.value.virtualFolders
            setVirtualFolders(config.copy(folders = config.folders.map { folder ->
                if (folder.id == virtual.id) folder.copy(sort = updated.sort, descending = updated.descending,
                    sections = updated.sections) else folder
            }))
            setPreferences(base.copy(view = updated.view, showHidden = updated.showHidden,
                thumbnails = updated.thumbnails, gridCell = updated.gridCell))
            resort()
            return
        }
        if (thisFolderOnly && key != null) {
            val own = FolderView(updated.view, updated.sort, updated.descending)
            _state.update { state ->
                // Reinsert the override last so eviction removes the least recently set entry.
                val kept = (state.folderViews - key) + (key to own)
                state.copy(folderViews = if (kept.size <= FOLDER_VIEW_LIMIT) kept
                    else kept.entries.drop(kept.size - FOLDER_VIEW_LIMIT).associate { it.key to it.value })
            }
            // These options stay global even when layout and ordering are saved for one folder.
            setPreferences(base.copy(showHidden = updated.showHidden, thumbnails = updated.thumbnails,
                gridCell = updated.gridCell, sections = updated.sections))
        } else {
            if (key != null) _state.update { it.copy(folderViews = it.folderViews - key) }
            setPreferences(updated)
        }
        resort()
    }

    fun setFolderView(key: String, own: FolderView) = changeFolderViews(key) { it + (key to own) }

    fun forgetFolderView(key: String) = changeFolderViews(key) { it - key }

    fun forgetFolderViews() = changeFolderViews(null) { emptyMap() }

    private fun changeFolderViews(key: String?, change: (Map<String, FolderView>) -> Map<String, FolderView>) {
        _state.update { it.copy(folderViews = change(it.folderViews)) }
        persist()
        if (key == null || key == _state.value.folderKey) resort()
    }

    fun folderHasOwnView(): Boolean = _state.value.folderKey?.let { it in _state.value.folderViews } ?: false

    private var documentsProviderApplied: Boolean? = null

    // Serialize component read-compare-set calls so an older write cannot overwrite the latest preference.
    private val componentWrites = Channel<() -> Unit>(Channel.UNLIMITED).also { writes ->
        viewModelScope.launch(Dispatchers.IO) { for (write in writes) runCatching { write() } }
    }

    private fun applyToGraph(preferences: Preferences) {
        graph.temporaryCopies.update(preferences.temporaryCopies)
        graph.appScreenLockSettings.value = preferences.appScreenLockSettings
        graph.thumbnails.setVaultThumbnailBudget(if (preferences.thumbnails) preferences.vaultThumbnailCacheBytes else 0)
        graph.media.ignoreDotFiles = preferences.ignoreDotFiles
        graph.media.includeNomedia = preferences.includeNomedia
        graph.media.categoryExtras = preferences.categoryExtras
        graph.shizuku.setEnabled(preferences.shizuku && Build.VERSION.SDK_INT >= 30)
        val enabled = preferences.documentsProvider
        if (documentsProviderApplied != enabled) {
            documentsProviderApplied = enabled
            componentWrites.trySend { LunaDocumentsProvider.setEnabled(getApplication(), enabled) }
        }
    }

    private fun advertiseViewers(preferences: Preferences) {
        componentWrites.trySend {
            try { ViewerAdvertising.apply(getApplication(), preferences.openWithLuna, preferences.offerSaveFiles, preferences.offerSoundPicker) }
            catch (error: Exception) { DebugLog.w(BROWSE, error) { "Could not update Open with Luna: ${error.message}" } }
        }
    }

    private var externalOpen: Job? = null
    private var externalLaunch = 0L
    private var externalEntry: Entry? = null
    private var externalSource: NodeRef? = null
    @Volatile private var incomingDrop: IncomingDrop? = null

    private class IncomingDrop(val destination: NodeRef, release: () -> Unit) {
        private val grant = AtomicReference<(() -> Unit)?>(release)
        var loading: Job? = null
        fun release() { grant.getAndSet(null)?.invoke() }
    }

    private fun loadExternal(failureMessage: String, load: suspend () -> Unit) {
        externalOpen?.cancel()
        cancelArchiveOpening()
        dismissArchivePassword()
        externalEntry = null
        externalSource = null
        dismissIncomingSave()
        externalOpen = viewModelScope.launch {
            try {
                load()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                showMessage(error.message ?: failureMessage)
            }
        }
    }

    fun openExternal(uri: Uri, declaredType: String?, save: Boolean = false) = loadExternal("Luna could not open this file") {
        val (entry, incoming) = withContext(Dispatchers.IO) {
            val ref = graph.incoming.referenceTo(uri, declaredType)
            val local = uri.path?.takeIf { !save && uri.scheme == "file" && File(it).canRead() }
                ?.let(graph.local::referenceTo)?.takeUnless(graph::closedToApps)
            val metadata = if (local != null) graph.providers.provider(local).stat(local)
                else graph.incoming.metadata(ref, checkReadable = !save)
            metadata to ref
        }
        val declared = declaredType?.takeIf { it.contains('/') && !it.endsWith("/*") }
        val typed = if (declared != null && entry.mimeType == "application/octet-stream") entry.copy(mimeType = declared) else entry
        externalEntry = typed.takeUnless { it.directory }
        externalSource = incoming
        val launch = ++externalLaunch
        when {
            save -> {
                require(!typed.directory) { "Choose a file to save" }
                requestIncomingSave(typed)
            }
            packages.isPackage(typed) -> showOverlay(Overlay.Package(typed, launch))
            opensAsArchive(typed, graph.archives) -> {
                if (_state.value.overlay != null && activeEditor?.changed != true) dismissOverlay()
                browseArchive(typed, location = null)
            }
            else -> when (val kind = viewerFor(typed)) {
                ViewerKind.NONE -> showOverlay(Overlay.Opening(typed, launch))
                else -> showOverlay(Overlay.Viewer(typed, kind, externalLaunch = launch))
            }
        }
    }

    internal fun openShared(uris: List<Uri>, declaredType: String?) = loadExternal("Luna could not open the shared files") {
        val entries = incomingEntries(uris, declaredType)
        _state.update { it.copy(saveIncoming = entries) }
    }

    private suspend fun incomingEntries(uris: List<Uri>, declaredType: String?) = withContext(Dispatchers.IO) {
        require(uris.isNotEmpty()) { "No shared files" }
        uris.map { uri ->
            ensureActive()
            val ref = graph.incoming.referenceTo(uri, declaredType)
            graph.incoming.metadata(ref, checkReadable = false).also { entry ->
                require(!entry.directory && entry.mimeType != android.provider.DocumentsContract.Document.MIME_TYPE_DIR &&
                    entry.mimeType != "inode/directory") {
                    "Choose files to save"
                }
            }
        }
    }

    internal fun importDrop(uris: List<Uri>, destination: NodeRef, release: () -> Unit) {
        if (pickerLocationAllowed != null || incomingDrop != null || externalOpen?.isActive == true ||
            _state.value.saveIncoming.isNotEmpty()) {
            release()
            return
        }
        val drop = IncomingDrop(destination, release)
        incomingDrop = drop
        val job = viewModelScope.launch {
            try {
                require(uris.all { it.scheme == "content" && !it.authority.isNullOrEmpty() }) { "Choose files to save" }
                check(!destination.isVaultEntry || graph.fileVaults.allowsAccess(destination.provider)) { "Vault locked" }
                val folder = requireNotNull(files.folderForSaving(destination)) { "This folder is read-only" }
                val label = files.shownPathOf(destination) ?: folder.name
                val entries = incomingEntries(uris, null)
                ensureActive()
                check(!destination.isVaultEntry || graph.fileVaults.allowsAccess(destination.provider)) { "Vault locked" }
                if (incomingDrop === drop) {
                    _state.update { it.copy(saveIncoming = entries, incomingDropDestination = folder to label) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                if (incomingDrop === drop) {
                    incomingDrop = null
                    drop.release()
                    showMessage(when (error) {
                        is IllegalArgumentException -> "Choose readable files and a writable folder"
                        else -> "Could not open the dropped files or destination"
                    })
                }
            }
        }
        drop.loading = job
        job.invokeOnCompletion { if (it != null) drop.release() }
    }

    // A file URI can resolve to the same local file as a row in the previous listing.
    private fun fromExternalOpen(entry: Entry) = entry.ref.provider == graph.incoming.id || entry === externalEntry

    internal fun canTransferFromViewer(entry: Entry) =
        !fromExternalOpen(entry) && entry.ref.provider != graph.insideArchives.id &&
            (!entry.ref.isVaultEntry || graph.fileVaults.allowsAccess(entry.ref.provider))

    internal fun canSaveIncoming(entry: Entry): Boolean = entry == externalEntry && fromExternalOpen(entry)

    internal fun requestIncomingSave(entry: Entry) {
        if (canSaveIncoming(entry)) _state.update { it.copy(saveIncoming = listOf(entry)) }
    }

    internal fun dismissIncomingSave() {
        val drop = incomingDrop
        incomingDrop = null
        _state.update { it.copy(saveIncoming = emptyList(), incomingDropDestination = null) }
        drop?.loading?.cancel()
        drop?.release()
    }

    override fun onCleared() {
        incomingDrop?.release()
        super.onCleared()
    }

    internal suspend fun saveIncoming(entries: List<Entry>, folder: NodeRef, names: List<String>, vaultConfirmed: Boolean): String {
        val drop = incomingDrop
        require(entries.isNotEmpty() && entries == _state.value.saveIncoming && entries.size == names.size &&
            (drop == null || drop.destination == folder)) {
            "Open the shared files again"
        }
        names.forEach(::validateName)
        val sources = entries.zip(names) { entry, name ->
            entry.copy(ref = if (drop == null && canSaveIncoming(entry)) requireNotNull(externalSource) else entry.ref, name = name)
        }
        withContext(Dispatchers.IO) { files.checkSaveDestination(folder, null, vaultConfirmed) }
        val vault = folder.provider.takeIf { folder.isVaultEntry }
        // The vault input already holds the chosen name for this unlock session.
        val name = names.singleOrNull().takeIf { vault == null }
        val verify = currentCoroutineContext()[TransferVerification]?.enabled ?: _state.value.preferences.verifyTransfers
        val request = OperationRequest(type = OperationType.COPY, destination = folder, name = name, vaultConfirmed = vaultConfirmed,
            retryVaults = setOfNotNull(vault), verify = verify)
        val title = if (vault != null) "Vault operation" else if (name != null) "Save $name" else "Save ${names.size} files"
        val enqueue: suspend (List<ExpectedOperationSource>) -> Unit = { staged ->
            currentCoroutineContext().ensureActive()
            check(drop == null || incomingDrop === drop) { "Drop cancelled" }
            check(vault == null || graph.fileVaults.allowsAccess(vault)) { "Vault locked" }
            try {
                graph.queue.enqueue(request.copy(sources = staged.map { it.ref }, expectedSources = staged), title, userInitiated = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (graph.database.request(request.id) == null) throw error
            }
        }
        if (vault != null) {
            val prefs = _state.value.preferences
            graph.vaultIncomingInputs.withQueuedCopies(sources, vault, graph.database::pendingSources, verify,
                minOf(2, prefs.localTransfers, prefs.vaultTransfers), enqueue)
        } else {
            graph.incoming.withQueuedCopies(sources, graph.database::pendingSources, verify,
                minOf(2, _state.value.preferences.localTransfers), enqueue)
        }
        drop?.release()
        return request.id
    }

    fun setPreferences(preferences: Preferences) {
        val previous = _state.value.preferences
        if (previous.vaultThumbnailsMaxMb != preferences.vaultThumbnailsMaxMb ||
            previous.vaultThumbnailOverrides != preferences.vaultThumbnailOverrides ||
            previous.networkThumbnails != preferences.networkThumbnails) graph.thumbnails.clearVaultThumbnails()
        _state.update { it.copy(preferences = preferences) }; persist()
        // Turning it on is the moment to ask Shizuku; afterwards the Storage access page has the button.
        if (pickerLocationAllowed == null) {
            if (!previous.shizuku && preferences.shizuku && Build.VERSION.SDK_INT >= 30) graph.shizuku.setEnabled(true, ask = true)
            applyToGraph(preferences)
            if (previous.openWithLuna != preferences.openWithLuna || previous.offerSaveFiles != preferences.offerSaveFiles ||
                previous.offerSoundPicker != preferences.offerSoundPicker) advertiseViewers(preferences)
        }
        // Update the index before it builds the next query.
        if (previous.showDeviceRoot != preferences.showDeviceRoot ||
            previous.showAppData != preferences.showAppData) { refreshAccess(); return }
        // Only a category in view: startFlat brings the browser to the front, which a category parked
        // behind another screen must not do from inside Settings.
        if (_state.value.view is View.Category && _state.value.screen == Screen.BROWSER &&
            (previous.ignoreDotFiles != preferences.ignoreDotFiles || previous.includeNomedia != preferences.includeNomedia)) {
            reload(); return
        }
        if (previous.showHidden != preferences.showHidden && _state.value.searchActive) {
            _state.update { s -> s.copy(view = (s.view as? View.Search)?.let { it.copy(filter = it.filter.copy(includeHidden = preferences.showHidden)) } ?: s.view) }
            reload()
        } else if (previous.entryOrdering() != preferences.entryOrdering()) {
            resort()
        }
    }

    fun toggleSelection(ref: NodeRef) { _state.update { it.copy(selected = if (ref in it.selected) it.selected - ref else it.selected + ref) } }
    fun selectAll() = select { true }
    fun selectAllFiles() = select { !it.directory }
    fun selectAllFolders() = select { it.directory }
    private fun select(match: (Entry) -> Boolean) {
        _state.update { it.copy(selected = it.entries.filter(match).map { e -> e.ref }.toSet()) }
    }

    fun invertSelection() { _state.update { it.copy(selected = it.entries.map { e -> e.ref }.toSet() - it.selected) } }
    fun fillSelection() {
        _state.update { state ->
            val first = state.entries.indexOfFirst { it.ref in state.selected }
            val last = state.entries.indexOfLast { it.ref in state.selected }
            if (first < 0 || first == last) state
            else state.copy(selected = state.selected + state.entries.subList(first, last + 1).map { it.ref })
        }
    }
    fun clearSelection() { _state.update { it.copy(selected = emptySet()) } }

    private var deleteJob: Job? = null

    /**
     * Asks first when confirmation is on, the selection holds a volume's Android folder, or its size reaches
     * the large-deletion warning. Measure folders automatically only when the warning needs a total.
     */
    fun requestDelete() = requestDelete(_state.value.selectedEntries, alwaysAsk = false)

    fun requestDelete(entries: List<Entry>, alwaysAsk: Boolean = true, overwrite: Boolean = false, viewer: Boolean = false) {
        val state = _state.value
        if (entries.isEmpty()) return
        deleteJob?.cancel()
        val folders = entries.filter { it.directory }
        val check = DeleteCheck(entries, measuring = folders.isNotEmpty(),
            // Null turns the size warning off; the Android-folder guard still applies.
            threshold = state.preferences.takeIf { it.warnLargeDelete }
                ?.let { DeleteGuard.thresholdBytes(it.largeDeleteGb) },
            versioned = operations.keepsVersions(entries), overwriteRequested = overwrite, viewer = viewer)
        _state.update { it.copy(deleteCheck = check) }
        if (alwaysAsk || state.confirmDelete || check.large || (check.versioned && state.versionedDelete == VersionedDelete.ASK) ||
            (entries.any { it.ref.isVaultEntry } && !state.session.skipVaultDeleteWarning)) askDelete()
        deleteJob = viewModelScope.launch {
            // The guard canonicalises paths, which touches the filesystem.
            val androidPaths = try {
                withContext(Dispatchers.IO) {
                    DeleteGuard.androidFolders(entries, resolver::shownPathOf, DeleteGuard.volumePaths(state.roots, resolver::shownPathOf))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (entries.none { it.ref.isVaultEntry }) DebugLog.w(BROWSE, error) {
                    "Could not check the selection for Android folders: ${error.message}"
                }
                emptyList()
            }
            // Set guardKnown even when the lookup failed: the dialog refuses to confirm until it is set.
            updateDeleteCheck { it.copy(androidPaths = androidPaths, guardKnown = true) }
            if (androidPaths.isNotEmpty()) askDelete()
            if (folders.isEmpty() || check.threshold == null) { finishDeleteCheck(); return@launch }
            val reveal = launch { delay(DELETE_REVEAL_MILLIS); askDelete() }
            try {
                measureDeleteFolders(check)
            } finally {
                reveal.cancel()
            }
            finishDeleteCheck()
        }
    }

    internal fun measureDeleteSelection() {
        val check = _state.value.deleteCheck ?: return
        if (!check.guardKnown || check.measuring || check.threshold != null) return
        updateDeleteCheck { it.copy(measuring = true) }
        deleteJob = viewModelScope.launch {
            measureDeleteFolders(check)
            updateDeleteCheck { it.copy(measuring = false) }
        }
    }

    private suspend fun measureDeleteFolders(check: DeleteCheck) {
        try {
            files.measure(check.entries.filter { it.directory }.map { it.ref }).collect { totals ->
                updateDeleteCheck { it.copy(totals = totals) }
                if (_state.value.deleteCheck?.large == true) askDelete()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (check.entries.none { it.ref.isVaultEntry }) DebugLog.w(BROWSE, error) {
                "Could not measure the selection before deleting: ${error.message}"
            }
        }
    }

    private fun updateDeleteCheck(change: (DeleteCheck) -> DeleteCheck) {
        _state.update { state -> state.deleteCheck?.let { state.copy(deleteCheck = change(it)) } ?: state }
    }

    private fun askDelete() {
        val state = _state.value
        if (state.deleteCheck?.viewer == false && state.overlay != Overlay.Delete) showOverlay(Overlay.Delete)
    }

    private fun finishDeleteCheck() {
        updateDeleteCheck { it.copy(measuring = false) }
        val check = _state.value.deleteCheck ?: return
        if (check.viewer || _state.value.overlay == Overlay.Delete) return
        if (check.guarded) askDelete()
        else deleteChecked(_state.value.recycleBin, keepVersions = _state.value.versionedDelete == VersionedDelete.HIDE)
    }

    /** [keepVersions] only matters where old versions are kept, and there [toBin] does not. */
    fun deleteChecked(toBin: Boolean, keepVersions: Boolean = false, overwrite: Boolean = false, skipVaultWarning: Boolean = false) {
        val entries = _state.value.deleteCheck?.entries ?: _state.value.selectedEntries
        cancelDeleteCheck()
        if (skipVaultWarning) _state.update { it.copy(session = it.session.copy(skipVaultDeleteWarning = true)) }
        operations.deleteEntries(entries, toBin, keepVersions, overwrite, vaultConfirmed = true)
    }

    /** Read at the tap, not at composition: a guard can arrive between the last frame and the press. */
    fun guardsDeletion(): Boolean = _state.value.deleteCheck?.guarded == true

    fun cancelDeleteCheck() {
        deleteJob?.cancel()
        deleteJob = null
        _state.update { if (it.deleteCheck == null) it else it.copy(deleteCheck = null) }
    }

    fun shareFromViewer(entry: Entry) {
        if (!entry.ref.isVaultEntry) _state.update { it.copy(selected = setOf(entry.ref)) }
        shareEntries(listOf(entry))
    }

    internal fun shareEntries(entries: List<Entry>) {
        val selection = entries.toList()
        if (selection.isEmpty() || selection.any { it.directory || Capability.READ !in it.capabilities }) return
        requireArchivePassword(selection) {
            if (!vaultsAvailableForShare(selection)) return@requireArchivePassword
            if (selection.any { it.ref.isVaultEntry } && !_state.value.session.skipVaultShareWarning) {
                _state.update { it.copy(vaultShare = selection) }
            } else _shareRequests.tryEmit(selection)
        }
    }

    private fun vaultsAvailableForShare(entries: List<Entry>) =
        entries.none { it.ref.isVaultEntry && it.ref.provider !in unlockedFileVaults.value }

    internal fun dismissVaultShare() { _state.update { it.copy(vaultShare = null) } }

    internal fun confirmVaultShare(entries: List<Entry>, skip: Boolean) {
        val pending = _state.value.vaultShare ?: return
        if (pending != entries || !vaultsAvailableForShare(pending)) return
        _state.update { it.copy(vaultShare = null, session = it.session.copy(skipVaultShareWarning = skip)) }
        _shareRequests.tryEmit(pending)
    }

    fun siblingsOf(entry: Entry, predicate: (Entry) -> Boolean): List<Entry> {
        if (fromExternalOpen(entry)) return listOf(entry)
        val shown = _state.value.entries.filter { !it.directory && predicate(it) }
        return if (shown.any { it.ref == entry.ref }) shown else listOf(entry)
    }

    private var playbackResume: PlaybackResume? = null

    // The ViewModel retains playback position across Activity recreation while saved instance state is unavailable.
    internal fun rememberPlayback(resume: PlaybackResume) { playbackResume = resume }

    internal fun takePlayback(ref: NodeRef): PlaybackResume? {
        val saved = playbackResume ?: return null
        playbackResume = null
        return saved.takeIf { it.ref == ref }
    }

    fun rememberForSession(
        confirmDelete: Boolean? = null,
        recycleBin: Boolean? = null,
        dropAction: DropAction? = null,
        versionedDelete: VersionedDelete? = null,
        skipVaultTransferWarning: Boolean? = null,
        verifyDrop: Boolean? = null,
    ) {
        _state.update {
            it.copy(session = it.session.copy(
                confirmDelete = confirmDelete ?: it.session.confirmDelete,
                recycleBin = recycleBin ?: it.session.recycleBin,
                dropAction = dropAction ?: it.session.dropAction,
                verifyDrop = verifyDrop ?: it.session.verifyDrop,
                versionedDelete = versionedDelete ?: it.session.versionedDelete,
                skipVaultTransferWarning = skipVaultTransferWarning ?: it.session.skipVaultTransferWarning,
            ))
        }
    }

    fun beginDrag(entry: Entry): List<Entry> {
        checkingDrop?.cancel()
        val state = _state.value
        val selected = if (entry.ref in state.selected) state.selected else state.selected + entry.ref
        val entries = state.entries.filter { it.ref in selected }
        // A disappearing vault row must never turn a mixed drag into a public one.
        if (entries.size != selected.size || entries.none { it.ref == entry.ref }) return emptyList()
        if (selected !== state.selected) _state.update { it.copy(selected = selected) }
        val virtual = state.view as? View.VirtualFolder
        dragOrigin = if (virtual == null) state.listingRef else entries
            .map { virtual.matches[it.ref]?.parent }.distinct().singleOrNull()
        return entries
    }

    internal fun dropOnto(entries: List<Entry>, destination: NodeRef, title: String): Job? {
        val sources = entries.filter { it.ref != destination }
        if (sources.isEmpty()) { showMessage("A folder cannot be dropped into itself"); return null }
        if (destination == dragOrigin) { showMessage("Already in this folder"); return null }
        val state = _state.value
        if (state.overlay != null || pickerLocationAllowed != null) return null
        if (destination.isVaultEntry && !graph.fileVaults.allowsAccess(destination.provider) ||
            sources.any { it.ref.isVaultEntry && !graph.fileVaults.allowsAccess(it.ref.provider) }) return null
        val action = state.dropAction
        val verify = state.session.verifyDrop
        return withDropTarget(sources, destination) {
            if (action == DropAction.ASK || action == DropAction.MOVE && !sources.canMoveFiles) {
                showOverlay(Overlay.Drop(sources, destination, title))
            } else {
                submitDrop(sources, destination, action == DropAction.MOVE, verify)
            }
        }
    }

    fun dropInto(entries: List<Entry>, destination: NodeRef, move: Boolean, verify: Boolean? = null) {
        if (entries.isEmpty()) return
        if (move && !entries.canMoveFiles) { showMessage("These items cannot be moved"); return }
        withDropTarget(entries, destination) { submitDrop(entries, destination, move, verify) }
    }

    private fun withDropTarget(entries: List<Entry>, destination: NodeRef, ready: () -> Unit): Job? {
        checkingDrop?.cancel()
        if (!entries.canCopyFiles) { showMessage("These items cannot be copied"); return null }
        if (operations.rejectsVaultArchiveEdit(destination, entries.any { it.ref.isVaultEntry })) return null
        val ids = entries.mapTo(mutableSetOf(destination.provider)) { it.ref.provider }
        val providers = graph.providers.all.filter { it.id in ids }
        fun available(): Boolean {
            val current = graph.providers.all
            return providers.size == ids.size && providers.all { provider ->
                current.any { it === provider } &&
                    (provider !is MountedFileVault || graph.fileVaults.allowsAccess(provider.id))
            }
        }
        if (!available()) { showMessage("Storage is no longer available"); return null }
        val state = _state.value
        val known = state.directory?.takeIf { it.ref == destination }
            ?: state.entries.firstOrNull { it.ref == destination }?.takeUnless(::needsCreateCheck)
        if (known != null) {
            if (known.canReceiveFiles) ready() else showMessage("This folder is read-only")
            return null
        }
        val answer = state.overlay as? Overlay.Drop
        if (answer?.destination == destination && entries === answer.entries) {
            // The destination was checked before offering this exact selection.
            ready()
            return null
        }
        val token = generation
        val tabId = state.activeTabId
        val screen = state.screen
        val targetTab = state.tabs.firstOrNull { it.location.ref == destination }?.id
        return viewModelScope.launch {
            val writable = try {
                files.folderForSaving(destination) != null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            ensureActive()
            val current = _state.value
            if (generation != token || current.activeTabId != tabId || current.screen != screen ||
                current.overlay != null || current.vaultShare != null || current.deleteCheck != null ||
                current.saveIncoming.isNotEmpty() || operations.vaultPrompt.value != null || !available()) return@launch
            if (targetTab != null && current.tabs.none { it.id == targetTab && it.location.ref == destination }) return@launch
            when (writable) {
                null -> showMessage("Could not open the destination folder")
                false -> showMessage("This folder is read-only")
                true -> ready()
            }
        }.also { checkingDrop = it }
    }

    private fun submitDrop(entries: List<Entry>, destination: NodeRef, move: Boolean, verify: Boolean?) {
        operations.submit(OperationRequest(
            type = if (move) OperationType.MOVE else OperationType.COPY,
            sources = entries.map { it.ref }, destination = destination, verify = verify,
            conflictPolicy = ConflictPolicy.ASK,
            expectedSources = operations.guardedSources(entries),
        ), "${if (move) "Move" else "Copy"} ${entries.size} item(s)", allowImportOptions = entries.canMoveFiles)
    }

    fun inspectOperation(id: String) {
        viewModelScope.launch {
            val destination = graph.database.request(id)?.destination
            if (destination == null) { showMessage("Browse the original folder to inspect what remains"); return@launch }
            try {
                val entry = withContext(Dispatchers.IO) { graph.providers.provider(destination).stat(destination) }
                setPreferences(_state.value.preferences.copy(showHidden = true))
                val previous = (_state.value.tabs.flatMap { it.history } + _state.value.recent).find { it.ref == destination }
                navigate(previous ?: Location(listOf(Crumb(destination, entry.name))))
                showMessage("Hidden files are visible; review any .luna- items before deleting them")
            } catch (error: Exception) { showMessage(readableError(error)) }
        }
    }

    fun search(
        query: String,
        type: String,
        minBytes: Long?,
        maxBytes: Long?,
        modifiedAfter: Long?,
        regex: Boolean = false,
        caseSensitive: Boolean = false,
        text: String = "",
        tag: String = "",
        comment: String = "",
    ) {
        if (minBytes != null && minBytes < 0 || maxBytes != null && maxBytes < 0 || minBytes != null && maxBytes != null && minBytes > maxBytes) {
            showMessage("Use a nonnegative size range with minimum at or below maximum"); return
        }
        val root = searchRoot() ?: run { showMessage("There is no storage to search yet"); return }
        val filter = runCatching {
            SearchFilter(
                query = query,
                type = when (type) { "FILE" -> SearchType.FILES; "FOLDER" -> SearchType.FOLDERS; else -> SearchType.ANY },
                minSize = minBytes, maxSize = maxBytes, modifiedAfter = modifiedAfter,
                includeHidden = _state.value.preferences.showHidden,
                regex = regex, caseSensitive = caseSensitive, text = text, tag = tag, comment = comment,
            )
        }.getOrElse { showMessage(it.message ?: "That search could not be built"); return }
        runSearch(root, filter)
    }

    /** Whether a search from here can look inside files: not across a network, where each would have to come down it. */
    fun searchesText(): Boolean = searchRoot()?.let { root ->
        runCatching { Feature.NETWORK !in graph.providers.provider(root).features }.getOrDefault(false)
    } ?: false

    internal fun searchesAnnotations(): Boolean = searchRoot()?.let(graph.annotations::canAnnotate) == true

    private fun searchRoot(): NodeRef? = _state.value.let { state ->
        if (state.screen == Screen.BROWSER) state.location?.ref else state.defaultSearchRoot()?.ref
    }

    fun searchScope(): String = _state.value.let { state ->
        if (state.screen == Screen.BROWSER) state.location?.title ?: "this folder"
        else state.defaultSearchRoot()?.title ?: "storage"
    }

    private fun BrowserState.defaultSearchRoot(): StorageRoot? =
        roots.firstOrNull { it.kind == RootKind.INTERNAL } ?: roots.firstOrNull { !it.hidden }

    private fun runSearch(root: NodeRef, filter: SearchFilter, preferIndex: Boolean = true) {
        startFlat(View.Search(root, filter)) { session ->
            val annotations = if (filter.usesAnnotations) graph.annotations.snapshot() else emptyMap()
            val indexed = if (preferIndex) try {
                graph.virtualIndex.indexedSearch(_state.value.virtualFolders.sources, root, filter, annotations)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                null
            } else null
            if (indexed != null) {
                if (liveIsFlat(session)) _state.update { it.copy(refreshing = false) }
                val summary = "${indexed.size} found" + if (indexed.size >= filter.maxResults) " · limit reached" else ""
                deliver(session, indexed, summary, running = false)
                return@startFlat
            }
            val results = mutableListOf<Entry>()
            var issues = 0
            channelFlow {
                files.parallelReads { graph.search.search(root, filter, annotations).collect { send(it) } }
            }.collect { event ->
                ensureActive()
                when (event) {
                    is SearchEvent.Batch -> {
                        results.addAll(event.entries)
                        deliver(session, results.toList(), "${results.size} found", running = true)
                    }
                    is SearchEvent.Issue -> issues++
                    is SearchEvent.Complete -> {
                        // Only the session on screen may clear the refresh indicator.
                        if (liveIsFlat(session)) _state.update { it.copy(refreshing = false) }
                        deliver(session, results.toList(),
                            "${event.matches} found" +
                                (if (event.truncated) " · limit reached" else "") +
                                (if (issues > 0) " · $issues skipped" else ""),
                            running = false)
                    }
                }
            }
        }
    }

    fun showCategory(category: MediaCategory) {
        val view = View.Category(category, "Reading ${category.label.lowercase()}", graph.media.coverageNote())
        startFlat(view) { session ->
            val found = ArrayList<Entry>(4096)
            var lastPublished = 0
            graph.media.query(category).collect { batch ->
                ensureActive()
                found.addAll(batch.entries)
                val summary = buildString {
                    append("${category.label}: ${"%,d".format(found.size)}")
                    if (batch.skipped > 0) append(" · ${batch.skipped} unreachable")
                    if (!batch.complete) append(" · reading")
                }
                // Publish on completion or after 25% growth, to limit recompositions.
                if (batch.complete || found.size >= lastPublished * 5 / 4 + 256) {
                    deliver(session, found.toList(), summary, running = !batch.complete)
                    lastPublished = found.size
                } else {
                    session.summary = summary
                }
            }
        }
    }

    /** Reruns the query: a re-sort cannot drop files the old query admitted. */
    fun removeCategoryExtra(category: MediaCategory, extension: String) {
        val preferences = _state.value.preferences
        val extras = preferences.categoryExtras[category.name].orEmpty()
        if (extension !in extras) return
        // setPreferences updates the index's extras, so it has to come before the query.
        setPreferences(preferences.copy(
            categoryExtras = preferences.categoryExtras + (category.name to (extras - extension))))
        setExtensions(_state.value.extensions - extension)
        showCategory(category)
        showMessage("Removed $extension from ${category.label}")
    }

    /** Every name in the listing, filtered-out rows included, for batch-rename collision checks. */
    fun namesInFolder(): Set<String> = allEntries.mapTo(HashSet()) { it.name }

    /**
     * [includeExtension] must match the preview the user saw. Names that collide with another source go
     * through a temporary name so swaps work; a failed entry does not stop the rest.
     */
    fun batchRename(entries: List<Entry>, steps: List<RenameStep>, includeExtension: Boolean, verify: Boolean? = null) {
        val verifyCopies = verify ?: _state.value.preferences.verifyTransfers
        viewModelScope.launch {
            val previews = BatchRename.preview(entries, steps, namesInFolder(), keepExtension = !includeExtension)
            val plan = BatchRename.plan(previews)
            if (plan.isEmpty()) { showMessage("Nothing to rename"); return@launch }

            var renamed = 0
            var annotationUpdateFailed = false
            val failures = mutableListOf<String>()
            withContext(Dispatchers.IO) {
                suspend fun updateAnnotations(before: Entry, after: Entry) {
                    try {
                        graph.annotations.sourceChanged(before.ref, after.ref, subtree = before.directory && !before.link)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        ensureActive()
                        annotationUpdateFailed = true
                    }
                }

                // Rename inside one StorageRun so DeferredWrites providers (archives) apply everything in a
                // single rewrite instead of one per rename.
                val batched = graph.providers.all.filterIsInstance<DeferredWrites>()
                val run = StorageRun(verify = verifyCopies)
                var settled = false
                try {
                    withContext(run) {
                        val staged = mutableListOf<Pair<Entry, String>>()
                        for (action in plan) {
                            try {
                                graph.providers.protectVaultBacking(action.entry.ref, includesChildren = action.entry.directory)
                                val provider = graph.providers.provider(action.entry.ref)
                                if (action.viaTemporary) {
                                    val temporary = ".luna-rename-${UUID.randomUUID()}"
                                    val moved = provider.rename(action.entry.ref, temporary)
                                    staged += moved to action.target
                                    updateAnnotations(action.entry, moved)
                                } else {
                                    val moved = provider.rename(action.entry.ref, action.target)
                                    renamed++
                                    updateAnnotations(action.entry, moved)
                                }
                            } catch (error: Exception) {
                                ensureActive()
                                failures += if (action.entry.ref.isVaultEntry) "Vault rename failed" else "${action.entry.name}: ${error.message ?: "failed"}"
                            }
                        }
                        for ((stagedEntry, target) in staged) {
                            val ref = stagedEntry.ref
                            try {
                                graph.providers.protectVaultBacking(ref, includesChildren = true)
                                val moved = graph.providers.provider(ref).rename(ref, target)
                                renamed++
                                updateAnnotations(stagedEntry, moved)
                            } catch (error: Exception) {
                                ensureActive()
                                failures += if (ref.isVaultEntry) "Vault rename failed" else "$target: ${error.message ?: "failed"}"
                            }
                        }
                    }
                    for (writer in batched) {
                        try {
                            writer.flush(run)
                        } catch (error: Exception) {
                            ensureActive()
                            // The flush is one rewrite, so its failure means no rename landed.
                            failures += error.message ?: "Could not save the new names"
                            renamed = 0
                        }
                    }
                    settled = true
                } finally {
                    if (!settled) {
                        withContext(NonCancellable) {
                            batched.forEach { runCatching { it.discardPending(run) } }
                        }
                    }
                }
            }
            forgetListings()
            loadDirectory(force = true)
            val report = when {
                failures.isEmpty() -> "Renamed $renamed items"
                renamed == 0 -> "Nothing renamed. ${failures.first()}"
                else -> "Renamed $renamed, ${failures.size} failed. ${failures.first()}"
            }
            showMessage(if (annotationUpdateFailed) "$report · Could not update some tags or comments" else report)
        }
    }

    internal fun terminalNeedsCredentials(ref: NodeRef): Boolean =
        (graph.providers.provider(ref) as? ShellAddressable)?.supportsShell == true

    internal fun canOpenTerminalHere(): Boolean {
        val ref = _state.value.directory?.ref ?: return false
        val provider = graph.providers.provider(ref)
        return (provider as? ShellAddressable)?.supportsShell == true ||
            (provider as? PathAddressable)?.pathOf(ref) != null
    }

    internal suspend fun terminalContext(request: Overlay.Terminal): TerminalContext? = withContext(Dispatchers.IO) {
        val ref = request.directory ?: return@withContext null
        val provider = graph.providers.provider(ref)
        val shell = (provider as? ShellAddressable)?.shellLocation(ref)
        val path = shell?.path ?: (provider as? PathAddressable)?.pathOf(ref)
            ?: error("No shell path for this folder")
        val paths = request.entries.map { entry ->
            require(entry.ref.provider == ref.provider) { "Files belong to another storage" }
            if (shell != null) {
                val location = (provider as ShellAddressable).shellLocation(entry.ref)
                require(location?.accountId == shell.accountId) { "Files belong to another server" }
                requireNotNull(location).path
            } else (provider as? PathAddressable)?.pathOf(entry.ref) ?: error("No shell path for this file")
        }
        TerminalContext(shell?.accountId, path, paths)
    }

    fun insideArchive(): Boolean = _state.value.let { it.view !is View.VirtualFolder && it.location?.ref?.provider == graph.insideArchives.id }

    fun runInBackground(block: suspend () -> Unit) { viewModelScope.launch { block() } }

    private val revealed = mutableSetOf<String>()
    /** Set when an outcome arrived under another overlay; the queue opens when that overlay closes. */
    private var revealQueue = false

    private fun revealOperation(item: QueueItem) {
        revealed.retainAll(_state.value.operations.mapTo(mutableSetOf()) { it.id })
        if (!revealed.add(item.id)) return
        when (_state.value.overlay) {
            Overlay.Queue -> Unit
            null -> showOverlay(Overlay.Queue)
            else -> {
                revealQueue = true
                showMessage("${item.title}: ${item.status.lowercase().replace('_', ' ')}")
            }
        }
    }

    fun showOverlay(overlay: Overlay?) {
        val target = if (overlay == null && revealQueue) Overlay.Queue else overlay
        if (target == Overlay.Queue) revealQueue = false
        val kept = when (target) {
            is Overlay.Viewer -> target.entry.ref.takeIf { target.kind == ViewerKind.TEXT || target.kind == ViewerKind.CODE }
            is Overlay.Manifest -> ManifestOf(target.entry.ref)
            else -> null
        }
        if (kept == null || kept != activeEditor?.key) releaseEditor()
        // Any other overlay abandons the pending delete check. Both steps of a guarded deletion are
        // Overlay.Delete, so the second step keeps it.
        if (target !is Overlay.Delete) cancelDeleteCheck()
        _state.update { it.copy(overlay = target,
            queueFocus = it.queueFocus.takeIf { target == Overlay.Queue },
            virtualFolderEditorId = it.virtualFolderEditorId.takeIf { target == Overlay.VirtualFolderSettings }) }
    }

    fun dismissOverlay() = showOverlay(null)

    fun showScreen(screen: Screen) {
        if (screen != _state.value.screen) {
            cancelArchiveOpening()
            releaseEditor()
            // The overlay is cleared below, so a pending check must not reopen its dialog over the new screen.
            cancelDeleteCheck()
            revealQueue = false
        }
        _state.update {
            if (screen == it.screen) it
            else it.showing(screen).copy(selected = emptySet(), overlay = null)
        }
    }

    fun setAppDataBookmark(on: Boolean) {
        setPreferences(_state.value.preferences.copy(showAppData = on))
        bookmarks.setAppData(on)
    }

    fun resetSettings() {
        val previous = _state.value.preferences
        _state.update {
            it.copy(
                folderViews = emptyMap(),
                session = SessionChoices(),
                bookmarks = it.bookmarks.filterNot { mark -> bookmarks.isSwitchBookmark(mark) },
                homeBookmarks = it.homeBookmarks.filterNot { mark -> bookmarks.isSwitchBookmark(mark) },
            )
        }
        // Through setPreferences so roots, the index and ordering follow.
        setPreferences(Preferences(introSeen = previous.introSeen))
        graph.debugLog.setRecording(false)
        showMessage("Settings are back to their defaults")
    }

    fun canPinShortcut() = _state.value.location?.ref?.isVaultEntry != true && graph.shortcuts.canPin()

    fun pinCurrentFolder() {
        val path = _state.value.directoryPath
        if (path.isNullOrBlank()) { showMessage("This location has no path to pin"); return }
        pinPath(path, _state.value.location?.title.orEmpty())
    }

    fun pinPath(path: String, label: String) {
        if (path.isBlank()) { showMessage("Enter a path to pin"); return }
        val name = label.ifBlank { path.trimEnd('/').substringAfterLast('/').ifBlank { path } }
        if (graph.shortcuts.pinFolder(path, name)) showMessage("Ask your launcher to place the shortcut")
        else showMessage("This launcher does not accept pinned shortcuts")
    }

    private fun publishShortcuts(recentLocations: List<Location>) {
        val recent = recentLocations.mapNotNull { location ->
            val ref = location.crumbs.lastOrNull()?.ref ?: return@mapNotNull null
            if (ref.isVaultEntry) return@mapNotNull null
            val path = resolver.shownPathOf(ref) ?: return@mapNotNull null
            path to location.title
        }
        if (recent.isNotEmpty()) graph.shortcuts.publishRecent(recent)
    }

    fun reveal(path: String) {
        viewModelScope.launch {
            if (!revealPath(path)) showUnreachable(path)
        }
    }

    fun revealEntry(entry: Entry) {
        val match = (_state.value.view as? View.VirtualFolder)?.matches?.get(entry.ref)
        if (match != null) { openMatchedLocation(match, containing = true); return }
        val tabId = _state.value.activeTabId
        viewModelScope.launch {
            val located = withContext(Dispatchers.IO) {
                try { resolver.crumbsTo(entry.ref) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { ensureActive(); null }
            }
            // Parking and navigating act on the front tab, which has to be the one that asked.
            if (_state.value.activeTabId != tabId || entry.ref.isVaultEntry && entry.ref.provider !in unlockedFileVaults.value) return@launch
            if (located == null) showUnreachable(if (entry.ref.isVaultEntry) "this vault file" else entry.name)
            else {
                // Select through pendingReveal once the listing arrives; loading clears the selection.
                parkFlatView()
                pendingReveal = entry.ref
                navigate(located)
            }
        }
    }

    private fun openMatchedLocation(match: VirtualFolderMatch, containing: Boolean) {
        val session = flat ?: return
        viewModelScope.launch {
            val parent = withContext(Dispatchers.IO) {
                try { resolver.crumbsTo(match.entry.ref)?.takeIf { it.ref == match.parent } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { ensureActive(); null }
            } ?: Location(listOf(Crumb(match.parent, match.location.substringAfterLast('/').ifEmpty { "Folder" })))
            if (!liveIsFlat(session) || match.entry.ref.isVaultEntry && match.entry.ref.provider !in unlockedFileVaults.value) return@launch
            parkFlatView()
            if (containing) {
                pendingReveal = match.entry.ref
                navigate(parent)
            } else navigate(Location(parent.crumbs + Crumb(match.entry.ref, match.entry.name)))
        }
    }

    fun cancelSearch() {
        val summary = "${_state.value.entries.size} found · stopped"
        flat?.let { it.job?.cancel(); it.running = false; if (liveIsFlat(it)) it.summary = summary }
        browseJob?.cancel(); generation++
        _state.update { it.copy(searching = false, view = withSummary(it.view, summary)) }
    }

    /**
     * [toOrigin] returns to the screen the results were opened from. Pass false when a storage change, not
     * the user, closes the results.
     */
    fun closeSearch(toOrigin: Boolean = true) {
        val origin = (_state.value.view as? View.Results)?.from
        endFlat(_state.value.activeTabId)
        loadDirectory()
        if (toOrigin && origin != null) {
            _state.update { it.showing(origin).copy(selected = emptySet(), overlay = null) }
        }
    }

    fun grantFolder(uri: Uri, flags: Int) {
        viewModelScope.launch {
            try {
                graph.saf.takeGrant(uri, flags)
                val roots = loadRoots(_state.value.preferences)
                _state.update { it.copy(roots = roots) }
                val root = graph.saf.rootForTree(uri)
                navigateRoot(roots.find { it.ref == root.ref } ?: root)
            } catch (error: Exception) { showMessage("Folder access could not be saved: ${error.message}") }
        }
    }

    fun forgetRoot(root: StorageRoot) {
        viewModelScope.launch {
            try {
                graph.providers.provider(root.ref).forgetRoot(root)
                _state.update { it.copy(roots = it.roots - root) }
                reload()
            } catch (error: Exception) { showMessage(readableError(error)) }
        }
    }

    private fun readableError(error: Exception, network: Boolean = false): String = when ((error as? StorageException)?.reason) {
        StorageError.PERMISSION -> if (network) error.message ?: "The server refused"
            else "Android does not allow Luna to read this folder."
        StorageError.AUTH -> error.message ?: "This storage needs you to sign in again."
        StorageError.DISCONNECTED -> "This storage is disconnected. Reconnect it, then refresh."
        StorageError.OFFLINE -> "This storage cannot be reached. Check the connection, then refresh."
        StorageError.TIMEOUT -> "This storage did not answer in time. Try again."
        StorageError.RATE_LIMITED -> "This storage asked Luna to slow down. Try again shortly."
        StorageError.NOT_FOUND -> "This location no longer exists."
        else -> error.message ?: "This folder could not be read."
    }

    // Startup can resume immediately, so all fields must be initialized before launching it.
    init {
        viewModelScope.launch { rememberedVaults.changes.collect(::applyVaultNames) }
        viewModelScope.launch { bookmarks.observeVaultBookmarks(rememberedVaults) }
        viewModelScope.launch {
            state.map { it.screenshotVault }.distinctUntilChanged().collect { active ->
                for (id in vaultScreenshotExceptions.value) if (id != active) allowVaultScreenshots(id, false)
            }
        }
        viewModelScope.launch {
            var known = unlockedFileVaults.value
            unlockedFileVaults.collect { unlocked ->
                val stale = _state.value.roots.mapNotNull { root ->
                    root.ref.provider.takeIf { root.ref.isVaultEntry && it !in unlocked }
                }
                ((known - unlocked) + stale).forEach(::discardFileVault)
                known = unlocked
            }
        }
        viewModelScope.launch {
            var published: List<Location>? = null
            var served: List<ServedFolder>? = null
            for (snapshot in saves) {
                try { graph.database.saveSession(snapshot) }
                catch (error: Exception) { showMessage("Could not save this session: ${error.message}") }
                if (snapshot.recent != published) {
                    published = snapshot.recent
                    withContext(Dispatchers.IO) { runCatching { publishShortcuts(snapshot.recent) } }
                }
                // Pickers read the served folders from the saved session, so tell them after the save.
                val roots = LunaDocumentsProvider.publishedFolders(snapshot)
                if (roots != served) {
                    served = roots
                    withContext(Dispatchers.IO) { runCatching { LunaDocumentsProvider.rootsChanged(getApplication()) } }
                }
            }
        }
        viewModelScope.launch {
            var sessionError: String? = null
            val restored = try {
                graph.prepareForWork()
                graph.database.loadSession()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) {
                ensureActive()
                sessionError = "Saved navigation could not be restored: ${e.message}"; null
            }
            val initial = restored ?: BrowserState()
            val picking = pickerLocationAllowed != null
            getApplication<LunaApplication>().configureStartupEmojiFont(initial.preferences.requestEmojiFontOnStartup)
            // Accounts must be in place before their roots are enumerated.
            if (!picking) graph.restoreAccounts(initial)
            val roots = try { loadRoots(initial.preferences) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                sessionError = "Storage could not be loaded: ${error.message}"
                emptyList()
            }
            val tabs = (if (picking) emptyList() else initial.tabs).ifEmpty {
                roots.firstOrNull { !picking || !it.hidden }?.let { listOf(BrowserTab(history = listOf(rootLocation(it)))) }.orEmpty()
            }
            _state.value = initial.copy(ready = false, roots = roots, tabs = tabs,
                activeTabId = initial.activeTabId.takeIf { id -> tabs.any { it.id == id } } ?: tabs.firstOrNull()?.id.orEmpty(),
                fullAccess = graph.hasFullAccess(), message = sessionError)
                .showing(when {
                    picking -> Screen.HOME
                    initial.preferences.startPath.isNotBlank() -> Screen.BROWSER
                    else -> initial.preferences.startScreen
                }, emptyList())
            if (picking) {
                _state.update { it.copy(ready = true) }
                launch { graph.shizuku.state.collect { helper -> _state.update { it.copy(helper = helper) } } }
                return@launch
            }
            // Apply restored preferences before the index builds a query.
            applyToGraph(initial.preferences)
            advertiseViewers(initial.preferences)
            smb.apply()
            b2.apply()
            servers.apply()
            webDav.apply()
            if (!initial.vaultLocked) withContext(Dispatchers.IO) { vault.open() }
            // Catch failures here so the refresh and the collectors below still run.
            try {
                graph.database.refreshQueue()
                graph.database.refreshTrash()
                graph.queue.reconnect()
                graph.procedures.refresh()
                graph.procedureScheduler.synchronize()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { showMessage("Background work could not be restored: ${error.message}") }
            if (_state.value.screen == Screen.BROWSER && _state.value.tab?.virtualFolderId != null) showFrontTab() else reload()
            initial.preferences.startPath.takeIf { it.isNotBlank() }?.let { openStartFolder(it) }
            _state.update { it.copy(ready = true) }
            virtualTasks.configure(emptyList(), _state.value.virtualFolders.sources, restored = true)
            launch { for (folders in graph.virtualFolderChanges) folders.forEach(virtualTasks::invalidate) }
            graph.providers.all.forEach { provider -> launch { provider.notices.collect { showMessage(it) } } }
            launch { graph.database.trash.collect { items -> _state.update { it.copy(trashCount = items.size) } } }
            launch { graph.database.moreOperationHistory.collect { more -> _state.update { it.copy(moreOperationHistory = more) } } }
            launch {
                graph.shizuku.state.collect { helper ->
                    val before = _state.value.helper
                    _state.update { it.copy(helper = helper) }
                    // What Android/data and Android/obb show depends on who is asked.
                    if ((before == HelperState.READY) != (helper == HelperState.READY)) {
                        forgetListings()
                        graph.thumbnails.forgetFailures()
                        if (_state.value.view is View.Folder) loadDirectory(preserveSelection = true, force = true)
                    }
                }
            }
            var queueObserved = false
            graph.database.queue.collect { operations ->
                val old = _state.value.operations.associate { it.id to it.status }
                val firstKnownHistory = operations.indexOfFirst {
                    it.isHistoryEntry && (it.status != "INTERRUPTED" || it.interruptionDismissed) && old[it.id] == it.status
                }
                val finished = operations.filterIndexed { index, item ->
                    item.status !in PENDING_STATUSES && old[item.id] != item.status &&
                        (old.containsKey(item.id) || queueObserved && (firstKnownHistory == -1 || index < firstKnownHistory))
                }
                _state.update { it.copy(operations = operations) }
                finished.firstOrNull { it.status in ATTENTION_STATUSES }?.let(::revealOperation)
                if (finished.isNotEmpty()) {
                    // The operation may have changed folders that are not on screen.
                    forgetListings()
                    if (!_state.value.searchActive) loadDirectory(force = true)
                }
                queueObserved = true
            }
        }
    }
}
