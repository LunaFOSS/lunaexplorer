package com.lunaexplorer.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.HideImage
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.lunaexplorer.app.model.Bookmark
import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.model.Location
import com.lunaexplorer.app.storage.NetworkDocumentRoot
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.RootKind
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageRoot
import com.lunaexplorer.core.isVaultEntry
import com.lunaexplorer.core.validateName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun FolderChooser(viewModel: BrowserViewModel, showHidden: Boolean, onDismiss: () -> Unit, onChoose: (String) -> Unit) {
    FolderChooserContent(viewModel, showHidden, onDismiss, pathsOnly = true, onChoose = { _, path -> path?.let(onChoose) })
}

@Composable
internal fun LocalVaultFolderChooser(viewModel: BrowserViewModel, kind: VaultKind, showHidden: Boolean, onDismiss: () -> Unit,
    existingOnly: Boolean = false, onChoose: (Entry) -> Unit) {
    FolderChooserContent(viewModel, showHidden, onDismiss, pathsOnly = true, vaultKind = kind, existingOnly = existingOnly,
        onChoose = { entry, _ -> entry?.let(onChoose) })
}

@Composable
internal fun LocalVaultFileChooser(viewModel: BrowserViewModel, showHidden: Boolean, opening: Boolean,
    onDismiss: () -> Unit, onChoose: (Entry) -> Unit) {
    FolderChooserContent(viewModel, showHidden, onDismiss, pathsOnly = false, localContainer = true,
        onChoose = { entry, _ -> entry?.let(onChoose) }, onChooseLunaCryptFile = onChoose.takeIf { opening })
}

internal enum class LocalVaultFolder(val message: String, val action: FileVaultAction? = null, val kind: VaultKind? = null) {
    GOCRYPTFS("gocryptfs vault", FileVaultAction.UNLOCK, VaultKind.GOCRYPTFS),
    CRYPTOMATOR("Cryptomator vault", FileVaultAction.CRYPTOMATOR_UNLOCK, VaultKind.CRYPTOMATOR),
    EMPTY("Empty folder", FileVaultAction.CREATE),
    NOT_EMPTY("Folder must be empty to create a vault"),
    READ_ONLY("Folder is read-only"),
    INDIRECT("Luna needs direct access to this folder"),
    UNREADABLE("This folder could not be read"),
    MISSING_KEY("Missing masterkey.cryptomator", kind = VaultKind.CRYPTOMATOR),
    MISSING_CONFIG("Missing vault.cryptomator", kind = VaultKind.CRYPTOMATOR);

    fun selectableFor(requested: VaultKind, existingOnly: Boolean = false) =
        action == FileVaultAction.CREATE && !existingOnly || action != null && kind == requested

    fun description(requested: VaultKind, existingOnly: Boolean = false) = when {
        existingOnly && kind == null -> "Choose an existing ${requested.formatName} vault"
        this == EMPTY -> "$message · create a ${requested.formatName} vault"
        kind != null && kind != requested -> "$message · ${requested.formatName} required"
        else -> message
    }
}

@Composable
internal fun FolderDestinationChooser(viewModel: BrowserViewModel, showHidden: Boolean, onDismiss: () -> Unit,
    sourceVault: String? = null, deviceOnly: Boolean = false,
    saveFavorites: List<Bookmark> = emptyList(),
    sameFolder: Location? = null, onOverwrite: (() -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
    onChoose: (Entry, String) -> Unit) {
    FolderChooserContent(viewModel, showHidden, onDismiss, pathsOnly = false, sourceVault = sourceVault,
        deviceOnly = deviceOnly, saveFavorites = saveFavorites, sameFolder = sameFolder, onOverwrite = onOverwrite, footer = footer,
        onChoose = { entry, path ->
            if (entry != null && path != null) onChoose(entry, path)
        })
}

@Composable
internal fun ReadableFolderChooser(viewModel: BrowserViewModel, showHidden: Boolean, onDismiss: () -> Unit,
    roots: List<StorageRoot>? = null, serving: Boolean = false, onChoose: (NodeRef, String) -> Unit) {
    FolderChooserContent(viewModel, showHidden, onDismiss, pathsOnly = false, readableRoots = roots,
        serving = serving, onChooseReadable = onChoose)
}

@Composable
internal fun ReadableFileChooser(viewModel: BrowserViewModel, showHidden: Boolean, onDismiss: () -> Unit,
    onChoose: (Entry, String) -> Unit) {
    FolderChooserContent(viewModel, showHidden, onDismiss, pathsOnly = false, onChooseReadableFile = onChoose)
}

@Composable
internal fun VaultImportChooser(viewModel: BrowserViewModel, showHidden: Boolean, destination: NodeRef,
    onDismiss: () -> Unit, onImport: (List<Entry>) -> Unit) {
    var showThumbnails by remember(destination) { mutableStateOf(viewModel.state.value.preferences.thumbnails) }
    CompositionLocalProvider(LocalThumbnails provides viewModel.thumbnails.takeIf { showThumbnails }) {
        FolderChooserContent(viewModel, showHidden, onDismiss, pathsOnly = false, importDestination = destination,
            onToggleThumbnails = { showThumbnails = !showThumbnails }, onImport = onImport)
    }
}

@Composable
private fun ImportPreviews(entries: List<Entry>, list: LazyListState, sizePx: Int) {
    val loader = LocalThumbnails.current ?: return
    if (!LocalVaultThumbnailsVisible.current || entries.isEmpty()) return
    LaunchedEffect(entries, list, loader, sizePx) {
        fun nearby(): IntProgression? {
            val visible = list.layoutInfo.visibleItemsInfo
            return when {
                list.isScrollInProgress || visible.isEmpty() -> null
                list.lastScrolledBackward -> (visible.first().index - 1) downTo (visible.first().index - 4)
                else -> (visible.last().index + 1)..(visible.last().index + 4)
            }
        }
        // Scrolling can bring the in-flight picture on screen. Let that decode finish for the visible row.
        snapshotFlow { nearby() }.conflate().collect { next ->
            if (next == null) return@collect
            delay(100)
            for (index in next) {
                if (next != nearby()) break
                loader.preloadLocalPicture(entries.getOrNull(index) ?: break, sizePx)
            }
        }
    }
}

private data class PickedImport(val entry: Entry, val ancestors: List<NodeRef>)
private val Entry.canImport get() = (if (directory) Capability.LIST else Capability.READ) in capabilities

@Composable
private fun FolderChooserContent(
    viewModel: BrowserViewModel,
    showHidden: Boolean,
    onDismiss: () -> Unit,
    pathsOnly: Boolean,
    vaultKind: VaultKind? = null,
    existingOnly: Boolean = false,
    onChoose: (Entry?, String?) -> Unit = { _, _ -> },
    sourceVault: String? = null,
    deviceOnly: Boolean = false,
    importDestination: NodeRef? = null,
    onToggleThumbnails: () -> Unit = {},
    onImport: (List<Entry>) -> Unit = {},
    readableRoots: List<StorageRoot>? = null,
    serving: Boolean = false,
    onChooseReadable: ((NodeRef, String) -> Unit)? = null,
    onChooseReadableFile: ((Entry, String) -> Unit)? = null,
    localContainer: Boolean = false,
    onChooseLunaCryptFile: ((Entry) -> Unit)? = null,
    saveFavorites: List<Bookmark> = emptyList(),
    sameFolder: Location? = null,
    onOverwrite: (() -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
) {
    // The way down from a storage; empty at the list of storages.
    var trail by remember { mutableStateOf(emptyList<Pair<NodeRef, String>>()) }
    val here = trail.lastOrNull()?.first
    var rows by remember(here) { mutableStateOf<List<Entry>?>(null) }
    var failure by remember(here) { mutableStateOf<String?>(null) }
    var needsCredentials by remember(here) { mutableStateOf(false) }
    var unlocking by remember(here) { mutableStateOf(false) }
    var retry by remember(here) { mutableIntStateOf(0) }
    val authenticate = LocalUnlockCredentialVault.current
    val scope = rememberCoroutineScope()
    var path by remember(here) { mutableStateOf<String?>(null) }
    var destination by remember(here) { mutableStateOf<Entry?>(null) }
    var favorite by remember(here) { mutableStateOf<Bookmark?>(null) }
    var favoriteFailure by remember(here) { mutableStateOf<String?>(null) }
    var naming by remember(here) { mutableStateOf(false) }
    var inspectingBacking by remember(here) { mutableStateOf(false) }
    var backingError by remember(here) { mutableStateOf<String?>(null) }
    var vaultFolder by remember(here, vaultKind) { mutableStateOf<LocalVaultFolder?>(null) }
    val localVault = vaultKind != null
    val choosingFile = onChooseLunaCryptFile != null
    val readable = onChooseReadable != null || onChooseReadableFile != null
    val filesOnly = choosingFile || onChooseReadableFile != null
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val browser by viewModel.state.collectAsState()
    val remoteFolder = here?.takeIf { serving && !viewModel.isLocalFolder(it) }
    val canServe = remoteFolder == null || NetworkDocumentRoot.resolve(browser, remoteFolder) != null
    fun destinationAllowed(root: StorageRoot): Boolean = when {
        sourceVault != null -> root.ref.provider in unlocked && root.ref.provider != sourceVault
        deviceOnly -> root.kind != RootKind.NETWORK && !root.ref.isVaultEntry
        else -> true
    }
    val sameFolderTrail = sameFolder?.crumbs?.takeIf { crumbs ->
        val root = crumbs.firstOrNull()?.ref ?: return@takeIf false
        browser.roots.any { it.ref == root && !it.hidden && destinationAllowed(it) } &&
            crumbs.none { it.ref.isVaultEntry && it.ref.provider !in unlocked }
    }?.map { it.ref to it.name }
    val importing = importDestination != null
    var selected by remember(importDestination) { mutableStateOf(emptyMap<NodeRef, PickedImport>()) }
    val ancestors = remember(trail) { trail.map { it.first } }
    val insideSelection = ancestors.any { it in selected }
    fun addSelection(entries: List<Entry>) {
        val folders = entries.asSequence().filter { it.directory }.map { it.ref }.toSet()
        val kept = if (folders.isEmpty()) selected else selected.filterValues { picked -> picked.ancestors.none { it in folders } }
        selected = kept + entries.associate { it.ref to PickedImport(it, ancestors) }
    }
    fun select(entry: Entry, checked: Boolean) {
        if (checked) addSelection(listOf(entry)) else selected = selected - entry.ref
    }
    val vault = here?.isVaultEntry == true
    if (readable && here != null && vault && here.provider !in unlocked) {
        LaunchedEffect(here) { onDismiss() }
        return
    }
    ProtectDialogOverview(localVault || localContainer || vault && LocalVaultScreenshots.current.block)

    LaunchedEffect(here, favorite) {
        val requested = favorite ?: return@LaunchedEffect
        val unavailable = "Cannot save to ${requested.title}"
        try {
            check(requested in saveFavorites) { unavailable }
            val location = checkNotNull(viewModel.bookmarks.saveLocation(requested)) { unavailable }
            val folder = checkNotNull(viewModel.files.folderForSaving(location.ref)) { unavailable }
            if (here == null && favorite == requested) {
                onChoose(folder, viewModel.files.shownPathOf(folder.ref) ?: location.crumbs.joinToString(" / ") { it.name })
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ensureActive()
            if (favorite == requested) favoriteFailure = unavailable
        } finally {
            if (favorite == requested) favorite = null
        }
    }

    LaunchedEffect(here, unlocked, showHidden, vaultKind, deviceOnly, readableRoots, localContainer, filesOnly, retry) {
        rows = null; failure = null; path = null; destination = null; vaultFolder = null
        needsCredentials = false
        if (sourceVault != null && sourceVault !in unlocked) {
            onDismiss()
            return@LaunchedEffect
        }
        if (importing) selected = selected.filterKeys { !it.isVaultEntry || it.provider in unlocked }
        if (here != null && vault && here.provider !in unlocked) {
            trail = emptyList()
            return@LaunchedEffect
        }
        try {
            if (here == null) {
                val roots = when {
                    serving -> viewModel.state.value.roots.filter {
                        !it.hidden && (viewModel.isLocalFolder(it.ref) ||
                            it.kind == RootKind.NETWORK && it.ref.provider in NetworkDocumentRoot.providers)
                    }
                    readable -> (readableRoots ?: viewModel.state.value.roots).filter {
                        !it.hidden && (!it.ref.isVaultEntry || it.ref.provider in unlocked)
                    }
                    localVault || localContainer -> viewModel.state.value.roots.filter {
                        !it.hidden && viewModel.isLocalFolder(it.ref) && (!localContainer || choosingFile || !it.readOnly)
                    }
                    pathsOnly -> viewModel.files.pathRoots()
                    importDestination != null -> viewModel.state.value.roots.filter {
                        !it.hidden && it.ref.provider != importDestination.provider && (!it.ref.isVaultEntry || it.ref.provider in unlocked)
                    }
                    else -> viewModel.files.destinationRoots().filter(::destinationAllowed)
                }
                rows = roots.map { Entry(it.ref, it.title, directory = true) }
            } else {
                path = if (remoteFolder != null) trail.joinToString("/") { it.second } else viewModel.files.shownPathOf(here)
                    ?: if (pathsOnly) null else trail.joinToString(" / ") { it.second }
                if (localVault) vaultFolder = viewModel.inspectLocalVaultFolder(here)
                val canCreateVaultFolder = !existingOnly && (vaultFolder == LocalVaultFolder.EMPTY || vaultFolder == LocalVaultFolder.NOT_EMPTY)
                if ((!pathsOnly && !importing && !filesOnly && !readable) || canCreateVaultFolder) {
                    destination = viewModel.files.folderForSaving(here)
                }
                rows = if (vaultFolder?.kind != null) emptyList()
                    else viewModel.files.chooserEntries(here, showHidden, includeFiles = importing || filesOnly)
                        .let { entries ->
                            if (remoteFolder != null) entries.filterNot { it.link }
                            else if (filesOnly) entries.filter { it.directory || !it.link && Capability.READ in it.capabilities }
                            else entries
                        }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ensureActive()
            rows = emptyList(); failure = error.message ?: "This folder could not be read"
            needsCredentials = (importing || readable) && here != null && !vault &&
                (error as? StorageException)?.reason == StorageError.AUTH && viewModel.vault.locked &&
                !viewModel.vault.isOpen && viewModel.files.overNetwork(here)
        }
    }

    fun unlock() {
        if (authenticate == null || unlocking) return
        val request = trail
        unlocking = true
        authenticate { proved ->
            scope.launch {
                if (trail !== request) return@launch
                try {
                    if (!proved) return@launch
                    val reason = withContext(Dispatchers.IO) { viewModel.vault.openOrWhy() }
                    if (trail !== request) return@launch
                    if (reason == null) retry++ else failure = reason
                } finally {
                    if (trail === request) unlocking = false
                }
            }
        }
    }

    fun chooseLunaCryptFile(entry: Entry) {
        val request = trail
        inspectingBacking = true
        backingError = null
        scope.launch {
            try {
                val direct = viewModel.canUseLunaCryptBacking(entry.ref)
                if (trail !== request) return@launch
                if (direct) onChooseLunaCryptFile?.invoke(entry)
                else backingError = "Choose a directly accessible vault file"
            } catch (error: Exception) {
                ensureActive()
                if (trail === request) backingError = error.message ?: "Could not read vault file"
            } finally {
                if (trail === request) inspectingBacking = false
            }
        }
    }

    val up = { if (naming) naming = false else if (trail.isEmpty()) onDismiss() else trail = trail.dropLast(1) }
    Dialog(onDismissRequest = up, properties = DialogProperties(usePlatformDefaultWidth = false,
        securePolicy = if (localVault || localContainer) SecureFlagPolicy.SecureOn
            else LocalVaultScreenshots.current.dialog(here?.takeIf { it.isVaultEntry }?.provider))) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding()) {
                if (here?.isVaultEntry == true) VaultViewerLabel(here.provider)
                Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    ToolIcon(Icons.AutoMirrored.Outlined.ArrowBack, if (trail.isEmpty()) "Back" else "Up", onClick = up)
                    Column(Modifier.padding(start = 8.dp).weight(1f)) {
                        Text(trail.lastOrNull()?.second ?: when {
                            importing -> "Import files and folders"
                            sourceVault != null -> "Move to vault"
                            vaultKind != null -> "Choose a ${vaultKind.formatName} folder"
                            choosingFile -> "Choose a LunaCrypt vault"
                            onChooseReadableFile != null -> "Choose a file"
                            else -> "Choose a folder"
                        }, style = MaterialTheme.typography.titleLarge,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        path?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.StartEllipsis)
                        }
                    }
                    if ((localVault || localContainer) && destination != null && failure == null && !naming) {
                        ToolIcon(Icons.Outlined.CreateNewFolder, "New folder", onClick = { naming = true })
                    }
                    if (importing && here != null) {
                        val importable = remember(rows) { rows.orEmpty().filter { it.canImport } }
                        ToolIcon(Icons.Outlined.SelectAll, "Select all",
                            enabled = !insideSelection && importable.any { it.ref !in selected }, onClick = { addSelection(importable) })
                        val enabled = LocalThumbnails.current != null
                        ToolIcon(if (enabled) Icons.Outlined.HideImage else Icons.Outlined.Image,
                            if (enabled) "Hide thumbnails" else "Show thumbnails", onClick = onToggleThumbnails)
                    }
                }
                backingError?.let { error ->
                    Text(error, Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.error)
                }
                if (naming && here != null) {
                    NewVaultFolder(viewModel.files, here, onCancel = { naming = false }) { entry ->
                        trail = trail + (entry.ref to entry.name)
                    }
                    return@Column
                }
                val previewSize = 40.dp
                val thumbPx = with(LocalDensity.current) { previewSize.roundToPx() }
                val showSelections = importing && here != null
                val listModifier = Modifier.weight(1f).fillMaxWidth()
                val pickerModifier = when {
                    onChooseReadable != null -> listModifier.testTag("readable-folder-chooser")
                    onChooseReadableFile != null -> listModifier.testTag("readable-file-chooser")
                    else -> listModifier
                }
                val list = rememberLazyListState()
                if (showSelections && !vault) ImportPreviews(rows.orEmpty(), list, thumbPx)
                LazyColumn(pickerModifier, state = list) {
                    if (sameFolderTrail != null && here != sameFolderTrail.last().first) item {
                        TextButton(onClick = {
                            favorite = null
                            trail = sameFolderTrail
                        }, modifier = Modifier.padding(horizontal = 8.dp)) { Text("Go to same folder") }
                    }
                    if (onOverwrite != null) item {
                        TextButton(onClick = {
                            favorite = null
                            onOverwrite()
                        }, modifier = Modifier.padding(horizontal = 8.dp)) { Text("Overwrite original") }
                    }
                    if (here == null && saveFavorites.isNotEmpty()) {
                        item {
                            Text("Favorites", Modifier.padding(start = 20.dp, top = 8.dp, bottom = 4.dp),
                                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        }
                        favoriteFailure?.let { note ->
                            item { Text(note, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.error) }
                        }
                        if (favorite != null) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) }
                        items(saveFavorites, key = { "save-favorite:${it.id}" }) { bookmark ->
                            val place = bookmark.destination as Destination.Place
                            val detail = place.path ?: place.location?.crumbs?.joinToString(" / ") { it.name }
                            LocationRow(bookmark.title, Icons.Outlined.BookmarkBorder, selected = favorite == bookmark, onClick = {
                                favoriteFailure = null
                                favorite = bookmark
                            }, detail = detail?.let { path ->
                                { Text(path, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                                    overflow = TextOverflow.StartEllipsis) }
                            })
                        }
                        item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
                    }
                    items(rows.orEmpty(), key = { it.ref.provider + it.ref.key }) { entry ->
                        val ref = entry.ref
                        val childVault = if (localVault && here != null) produceState<LocalVaultFolder?>(null, ref) {
                            value = viewModel.inspectLocalVaultFolder(ref)
                        }.value?.takeIf { it.kind != null } else null
                        val picked = insideSelection || ref in selected
                        val canSelect = !insideSelection && entry.canImport
                        val action = when {
                            entry.directory -> Modifier.clickable(role = Role.Button) { trail = trail + (ref to entry.name) }
                            choosingFile -> Modifier.clickable(enabled = !inspectingBacking, role = Role.Button) { chooseLunaCryptFile(entry) }
                            onChooseReadableFile != null -> Modifier.clickable(role = Role.Button) {
                                if (!ref.isVaultEntry || ref.provider in viewModel.unlockedFileVaults.value) {
                                    val folderPath = path ?: trail.joinToString(" / ") { it.second }
                                    val separator = if (folderPath.endsWith('/')) "" else "/"
                                    onChooseReadableFile(entry, "$folderPath$separator${entry.name}")
                                }
                            }
                            else -> Modifier.toggleable(picked, enabled = canSelect, role = Role.Checkbox) { select(entry, it) }
                        }
                        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).then(action)
                            .padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(if (showSelections) Modifier.size(previewSize) else Modifier, contentAlignment = Alignment.Center) {
                                if (entry.directory) {
                                    val icon = when {
                                        childVault != null -> Icons.Outlined.Lock
                                        here != null -> Icons.Outlined.Folder
                                        ref.isVaultEntry -> Icons.Outlined.Lock
                                        else -> Icons.Outlined.Storage
                                    }
                                    Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
                                } else if (filesOnly) {
                                    if (entry.isLunaCryptFile) Icon(Icons.Outlined.Lock, null, tint = MaterialTheme.colorScheme.primary)
                                    else Icon(fileKind(entry).icon, null, tint = fileColor(entry))
                                } else {
                                    val thumbnail = rememberThumbnail(entry, thumbPx)
                                    if (thumbnail == null) Icon(fileKind(entry).icon, null, tint = fileColor(entry))
                                    else Image(thumbnail, null, Modifier.fillMaxSize().clip(RoundedCornerShape(5.dp)).testTag("pickerThumbnail"),
                                        contentScale = ContentScale.Crop)
                                }
                            }
                            Spacer(Modifier.width(16.dp))
                            Column(Modifier.weight(1f)) {
                                Text(entry.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (serving && here == null) NetworkKind.entries.find { it.id == ref.provider }?.let {
                                    Text(it.title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                childVault?.let { Text(it.message, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            }
                            if (showSelections) {
                                Spacer(Modifier.width(8.dp))
                                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                    val checkbox = Modifier.testTag("pickerCheckbox")
                                    if (entry.directory) Checkbox(picked, onCheckedChange = { select(entry, it) }, enabled = canSelect,
                                        modifier = checkbox.semantics { contentDescription = "Select ${entry.name}" })
                                    else Checkbox(picked, onCheckedChange = null, enabled = canSelect, modifier = checkbox)
                                }
                            }
                        }
                    }
                    item {
                        val note = failure ?: when {
                            rows == null -> "Reading"
                            localVault && here != null -> null
                            here == null && sourceVault != null && rows.orEmpty().isEmpty() -> "Unlock another vault first."
                            rows.orEmpty().isEmpty() -> if (importing || filesOnly) "Empty" else "No folders in here"
                            else -> null
                        }
                        note?.let {
                            Text(it, Modifier.padding(horizontal = 20.dp, vertical = 16.dp), style = MaterialTheme.typography.bodyMedium,
                                color = if (failure != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (needsCredentials && authenticate != null) {
                            FilledTonalButton(onClick = ::unlock, enabled = !unlocking,
                                modifier = Modifier.padding(start = 20.dp)) { Text("Unlock") }
                        }
                    }
                }
                HorizontalDivider()
                if (vaultKind != null && here != null && failure == null) {
                    Text(vaultFolder?.description(vaultKind, existingOnly) ?: "Checking folder", Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!filesOnly) FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
                    if (here != null) footer?.invoke()
                    if (importing) {
                        TextButton(onClick = onDismiss) { Text("Cancel") }
                        FilledTonalButton(enabled = selected.isNotEmpty(), onClick = { onImport(selected.values.map { it.entry }) }) {
                            Text(if (selected.isEmpty()) "Import" else "Import (${selected.size})")
                        }
                    } else FilledTonalButton(enabled = when {
                        onChooseReadable != null -> here != null && path != null && rows != null && failure == null && canServe
                        vaultKind != null -> rows != null && failure == null && vaultFolder?.selectableFor(vaultKind, existingOnly) == true
                        pathsOnly -> path != null
                        else -> destination != null
                    },
                        onClick = {
                            if (onChooseReadable != null && here != null) {
                                if (!vault || here.provider in viewModel.unlockedFileVaults.value) {
                                    onChooseReadable(here, requireNotNull(path))
                                }
                            } else {
                                val folder = if (localVault && here != null) Entry(here, trail.last().second, directory = true) else destination
                                onChoose(folder, path)
                            }
                        }) { Text(when {
                            canServe -> "Choose this folder"
                            remoteFolder?.provider == "smb" -> "Choose a share"
                            remoteFolder?.provider == "b2" -> "Choose a bucket"
                            else -> "Folder unavailable"
                        }) }
                }
                Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
            }
        }
    }
}

@Composable
private fun NewVaultFolder(files: BrowserFiles, parent: NodeRef, onCancel: () -> Unit, onCreated: (Entry) -> Unit) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var creating by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val invalid = remember(name) { runCatching { validateName(name) }.exceptionOrNull()?.message }
    val error = failure ?: invalid?.takeIf { name.isNotEmpty() }
    Column(Modifier.fillMaxWidth().padding(16.dp)) {
        OutlinedTextField(name, onValueChange = { name = it; failure = null }, label = { Text("Folder name") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), enabled = !creating, isError = error != null,
            supportingText = { if (error != null) Text(error) })
        Row(Modifier.fillMaxWidth()) {
            TextButton(enabled = !creating, onClick = onCancel) { Text("Cancel") }
            Spacer(Modifier.weight(1f))
            FilledTonalButton(enabled = invalid == null && !creating, onClick = {
                creating = true
                scope.launch {
                    try {
                        onCreated(files.createPickerFolder(parent, name))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        ensureActive()
                        failure = e.message ?: "Could not create folder"
                    } finally {
                        creating = false
                    }
                }
            }) { Text(if (creating) "Creating" else "Create") }
        }
    }
}
