@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lunaexplorer.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lunaexplorer.core.*
import kotlinx.coroutines.flow.first
import com.lunaexplorer.app.model.*
import com.lunaexplorer.app.storage.VaultKind

@Composable
internal fun PathBar(
    state: BrowserState,
    viewModel: BrowserViewModel,
    wide: Boolean,
    onMenu: () -> Unit,
    onSearch: () -> Unit,
    onView: () -> Unit,
    onFilter: () -> Unit,
    onPinPath: () -> Unit,
    onAddBookmarkPath: () -> Unit,
    onCreate: () -> Unit,
    onNewFile: () -> Unit,
    onProperties: () -> Unit,
    onGoToPath: () -> Unit,
    onSystemBrowser: () -> Unit,
    onBack: (() -> Unit)? = null,
    selectionMenu: (@Composable (dismiss: () -> Unit) -> Unit)? = null,
    pickingFiles: Boolean = false,
) {
    var vaultFolder by remember { mutableStateOf<Pair<Entry, VaultKind>?>(null) }
    vaultFolder?.let { (entry, kind) ->
        FileVaultDialog(entry, viewModel, kind = kind) { vaultFolder = null }
    }
    var configId by remember { mutableStateOf<String?>(null) }
    configId?.let { VaultConfigDialog(it, viewModel) { configId = null } }
    var detailsId by remember { mutableStateOf<String?>(null) }
    detailsId?.let { LunaCryptVaultDetailsDialog(it, viewModel) { detailsId = null } }
    var thumbnailVault by remember { mutableStateOf<String?>(null) }
    thumbnailVault?.let { VaultThumbnailDialog(it, viewModel) { thumbnailVault = null } }
    val tab = state.tab
    val browsing = state.screen == Screen.BROWSER
    val folder = browsing && state.view is View.Folder
    val category = (state.view as? View.Category)?.category
    val search = state.view as? View.Search
    val virtual = (state.view as? View.VirtualFolder)?.takeIf { browsing }
    val volume = if (virtual != null) null else search?.root ?: state.location?.ref
    val vault = volume?.takeIf { browsing && category == null && it.isVaultEntry }
    var lockboxPage by remember(state.activeTabId, vault) { mutableStateOf<LockboxPage?>(null) }
    if (vault != null) when (lockboxPage) {
        LockboxPage.DETAILS -> LockboxDetailsDialog(vault.provider, viewModel,
            browseTags = { lockboxPage = LockboxPage.DETAIL_TAGS }) { lockboxPage = null }
        LockboxPage.IMPORT_TAGS -> LockboxImportDialog(vault, viewModel, state.preferences.showHidden,
            onDismiss = { lockboxPage = null })
        LockboxPage.EXPORT_TAGS -> LockboxExportTagsDialog(vault.provider, viewModel, state.preferences.showHidden) {
            lockboxPage = null
        }
        LockboxPage.DETAIL_TAGS -> LockboxSearchDialog(vault.provider, viewModel, startWithTags = true,
            onReveal = { lockboxPage = null }) { lockboxPage = LockboxPage.DETAILS }
        LockboxPage.SEARCH, LockboxPage.TAGS ->
            LockboxSearchDialog(vault.provider, viewModel, startWithTags = lockboxPage == LockboxPage.TAGS) { lockboxPage = null }
        null -> Unit
    }
    val selection = if (browsing && selectionMenu != null) state.selected else emptySet()
    var pathMenu by remember(state.activeTabId, state.screen, state.location?.ref, search?.filter, category, virtual?.id) { mutableStateOf(false) }
    var importing by remember(state.activeTabId, vault, folder) { mutableStateOf(false) }
    if (importing && vault != null && folder) {
        val unlocked by viewModel.unlockedFileVaults.collectAsState()
        var source by remember(vault) { mutableStateOf<Entry?>(null) }
        var attachment by remember(vault) { mutableStateOf<Entry?>(null) }
        if (vault.provider !in unlocked) LaunchedEffect(vault) { importing = false }
        else {
            VaultImportChooser(viewModel, state.preferences.showHidden, vault, onDismiss = { importing = false },
                allowTagManifest = viewModel.canSetLockboxTags(vault.provider),
                onTagOptions = { source = it; attachment = null }) { files, manifest ->
                if (manifest != null) {
                    source = files.single()
                    attachment = manifest
                } else {
                    importing = false
                    viewModel.operations.importIntoVault(vault, files)
                }
            }
            source?.let { entry ->
                LockboxImportDialog(vault, viewModel, state.preferences.showHidden, entry, attachment,
                    onDismiss = { source = null }, onImport = { importing = false })
            }
        }
    }
    val crumbs = state.location?.crumbs.orEmpty()
    val scroll = rememberScrollState()
    LaunchedEffect(crumbs) {
        // maxValue is Int.MAX_VALUE until the row has been measured.
        snapshotFlow { scroll.maxValue }.first { it != Int.MAX_VALUE }
        scroll.animateScrollTo(scroll.maxValue)
    }

    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow)) {
        Row(
            Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                .height(52.dp).padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!wide) {
                BadgedBox(badge = { if (!pickingFiles && state.activeOperations > 0) Badge { Text(state.activeOperations.toString()) } }) {
                    ToolIcon(Icons.Outlined.Menu, "Locations", onClick = onMenu)
                }
            }
            ToolIcon(Icons.AutoMirrored.Outlined.ArrowBack, "Back",
                enabled = onBack != null || viewModel.canGoBack(),
                onClick = onBack ?: { viewModel.back() })

            val tool = state.screen.takeIf { it != Screen.BROWSER }
            if (vault != null) {
                Icon(Icons.Outlined.Lock, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Text("Vault", Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary)
            }
            Row(Modifier.weight(1f).fastHorizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) {
                when {
                    tool != null -> Text(tool.title, Modifier.padding(horizontal = 8.dp),
                        style = MaterialTheme.typography.titleMedium)
                    category != null -> Text(category.label, Modifier.padding(horizontal = 8.dp),
                        style = MaterialTheme.typography.titleMedium)
                    virtual != null -> Text(virtual.title, Modifier.padding(horizontal = 8.dp),
                        style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    crumbs.isEmpty() -> Text("Luna", Modifier.padding(horizontal = 8.dp),
                        style = MaterialTheme.typography.titleMedium)
                }
                if (tool == null && category == null && virtual == null) crumbs.forEachIndexed { index, crumb ->
                    if (index > 0) {
                        Icon(Icons.Outlined.ChevronRight, null, Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    val last = index == crumbs.lastIndex
                    Box(
                        Modifier.heightIn(min = 44.dp).combinedClickable(
                            onClick = { viewModel.breadcrumb(index) },
                            onLongClick = { pathMenu = true },
                            onLongClickLabel = "Path actions",
                            role = Role.Button,
                        ).padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(crumb.name, maxLines = 1,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (last) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (last) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            if (!pickingFiles && state.screen == Screen.BROWSER && virtual == null && state.entries.isNotEmpty() && !state.loading) {
                Text(state.entries.size.toString(), Modifier.padding(horizontal = 6.dp),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            Box {
                // Empty anchor at the end of the bar, so the path menu does not open over the crumbs.
                FastDropdownMenu(expanded = pathMenu, onDismissRequest = { pathMenu = false }) {
                    val copy = rememberCopyText()
                    val shown = state.directoryPath ?: crumbs.joinToString("/") { it.name }
                    if (!pickingFiles) DropdownMenuItem(text = { Text("Copy path") },
                        leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) },
                        onClick = { pathMenu = false; copy(shown) })
                    DropdownMenuItem(text = { Text("Go to path") },
                        leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                        onClick = { pathMenu = false; onGoToPath() })
                    if (!pickingFiles) DropdownMenuItem(text = { Text("Bookmark a path") },
                        leadingIcon = { Icon(Icons.Outlined.BookmarkAdd, null) },
                        onClick = { pathMenu = false; onAddBookmarkPath() })
                    if (!pickingFiles && viewModel.canPinShortcut()) {
                        DropdownMenuItem(text = { Text("Pin a path to home screen") },
                            leadingIcon = { Icon(Icons.Outlined.PushPin, null) },
                            onClick = { pathMenu = false; onPinPath() })
                    }
                    if (!pickingFiles && state.directory != null) DropdownMenuItem(text = { Text("Properties") },
                        leadingIcon = { Icon(Icons.Outlined.Info, null) },
                        onClick = { pathMenu = false; onProperties() })
                }
            }
            val searchable = when (state.screen) {
                Screen.BROWSER -> Capability.LIST in state.directory?.capabilities.orEmpty()
                Screen.HOME -> state.roots.any { !it.hidden }
                else -> false
            }
            if (!pickingFiles && state.screen == Screen.HOME) {
                ToolIcon(Icons.Outlined.Tune, "Customize Home screen") { viewModel.showOverlay(Overlay.HomeSettings) }
            }
            if (virtual != null) {
                ToolIcon(Icons.Outlined.FilterAlt, "Filter files", onClick = onFilter)
            } else {
                ToolIcon(Icons.Outlined.Search,
                    if (state.screen == Screen.HOME) "Search storage" else "Search this folder",
                    enabled = searchable, onClick = onSearch)
            }
            key(state.activeTabId, state.screen, volume, folder, search?.filter, category, virtual?.id, selection) {
                var menu by remember { mutableStateOf(false) }
                var choosingProcedure by remember { mutableStateOf(false) }
                var selectedProcedure by remember { mutableStateOf<StoredProcedure?>(null) }
                val procedureFolder = if (pickingFiles || selection.isNotEmpty()) null else state.procedureFolder
                val saved = if (procedureFolder != null && (menu || choosingProcedure))
                    viewModel.procedures.saved.collectAsState().value else emptyList()
                val shortcuts = remember(saved) { saved.filter { it.showInFolderMenu } }
                val label = when {
                    selection.isNotEmpty() -> "Selection actions"
                    virtual != null -> "Virtual folder actions"
                    browsing && state.searchActive -> "Results actions"
                    browsing -> "Folder actions"
                    else -> "Page actions"
                }
                Box {
                    ToolIcon(Icons.Outlined.MoreVert, label, onClick = { menu = true })
                    val dismiss = { menu = false }
                    if (menu) FastDropdownMenu(expanded = true, onDismissRequest = dismiss) {
                        val lockable = vault?.takeUnless { pickingFiles }
                        if (lockable != null) PathMenuItem(PathMenuAction(ExplorerAction.LOCK_VAULT) {
                            viewModel.lockFileVaults(lockable.provider)
                        }, dismiss)
                        if (selection.isNotEmpty()) {
                            selectionMenu?.invoke(dismiss)
                        } else {
                            val menus = state.preferences.explorerMenus
                            val menuActions = menus.actions(ExplorerSurface.LOCATION_MENU)
                            val configured = if (!pickingFiles) menuActions else menuActions.filter { it in filePickerPathActions }
                            val directory = state.directory.takeIf { folder && it?.ref == volume }
                            val vaultBookmark = volume?.takeIf { it.isVaultEntry }?.let(viewModel.bookmarks::vaultProposal)
                            val path = state.directoryPath
                            val hasRows = state.entries.isNotEmpty() && (!folder || state.listingRef == volume)
                            val canCreate = Capability.CREATE in directory?.capabilities.orEmpty()
                            val create = buildList {
                                if (canCreate) {
                                    add(PathMenuAction(ExplorerAction.NEW_FOLDER, onClick = onCreate))
                                    add(PathMenuAction(ExplorerAction.NEW_FILE, onClick = onNewFile))
                                    if (vault != null) add(PathMenuAction(ExplorerAction.IMPORT_VAULT) {
                                        importing = true
                                    })
                                }
                            }
                            val listing = buildList {
                                if (browsing) {
                                    if (hasRows || state.filter.isNotEmpty()) add(PathMenuAction(ExplorerAction.FILTER,
                                        label = if (folder) "Filter this folder" else "Filter files", onClick = onFilter))
                                    add(PathMenuAction(ExplorerAction.VIEW_SORT, onClick = onView))
                                    if (folder) {
                                        val hidden = state.preferences.showHidden
                                        add(PathMenuAction(ExplorerAction.HIDDEN_FILES,
                                            icon = if (hidden) Icons.Outlined.VisibilityOff else ExplorerAction.HIDDEN_FILES.actionIcon,
                                            label = if (hidden) "Hide hidden files" else "Show hidden files") {
                                            viewModel.setPreferences(state.preferences.copy(showHidden = !hidden))
                                        })
                                    }
                                    if (hasRows) add(PathMenuAction(ExplorerAction.SELECT_ALL, onClick = viewModel::selectAll))
                                    if (state.view != null || state.location != null) {
                                        add(PathMenuAction(ExplorerAction.REFRESH, onClick = viewModel::refresh))
                                    }
                                }
                            }
                            val navigation = buildList {
                                if (browsing && tab != null && tab.index < tab.history.lastIndex) {
                                    add(PathMenuAction(ExplorerAction.FORWARD, onClick = viewModel::forward))
                                }
                                if (folder || !browsing) {
                                    val rootBookmark = state.proposesVaultRoot && vaultBookmark != null
                                    val legacy = ExplorerSurface.LOCATION_MENU in menus.layouts
                                    val action = if (rootBookmark && !legacy) ExplorerAction.BOOKMARK_VAULT else ExplorerAction.BOOKMARK
                                    add(PathMenuAction(action, label = if (rootBookmark) "Bookmark vault" else "Bookmark",
                                        onClick = onAddBookmarkPath))
                                }
                                if (folder && !path.isNullOrBlank() && viewModel.canPinShortcut()) {
                                    add(PathMenuAction(ExplorerAction.PIN_HOME, onClick = viewModel::pinCurrentFolder))
                                }
                                if (state.location != null) add(PathMenuAction(ExplorerAction.NEW_TAB, onClick = viewModel::newTab))
                            }
                            val tools = buildList {
                                if (directory != null) {
                                    add(PathMenuAction(ExplorerAction.PROPERTIES, onClick = onProperties))
                                    if (!directory.link && Capability.LIST in directory.capabilities) {
                                        add(PathMenuAction(ExplorerAction.COMPARE_FOLDERS) {
                                            val title = path ?: state.location?.crumbs?.joinToString(" / ") { it.name } ?: directory.name
                                            viewModel.showOverlay(Overlay.CompareFolders(directory.ref, title))
                                        })
                                    }
                                    if (shortcuts.isNotEmpty()) add(PathMenuAction(ExplorerAction.STORED_PROCEDURES) {
                                        choosingProcedure = true
                                    })
                                    if (viewModel.supportsVersionHistory(directory)) {
                                        add(PathMenuAction(ExplorerAction.RECOVER_HIDDEN_FILES) {
                                            viewModel.showOverlay(Overlay.VersionHistory(directory.ref, directory.name, hiddenFiles = true))
                                        })
                                    }
                                    if (vault == null && path != null) add(PathMenuAction(ExplorerAction.SYSTEM_FILES, onClick = onSystemBrowser))
                                    if (viewModel.canOpenTerminalHere()) add(PathMenuAction(ExplorerAction.TERMINAL_HERE) {
                                        viewModel.showOverlay(Overlay.Terminal(directory.ref, state.selectedEntries))
                                    })
                                } else if (!browsing) {
                                    add(PathMenuAction(ExplorerAction.TERMINAL) { viewModel.showOverlay(Overlay.Terminal()) })
                                }
                            }
                            val vaultActions = if (folder && vault != null) {
                                val exceptions by viewModel.vaultScreenshotExceptions.collectAsState()
                                val allowed = vault.provider in exceptions
                                buildList {
                                    val lockbox = viewModel.isLockbox(vault.provider)
                                    if (lockbox) {
                                        add(PathMenuAction(ExplorerAction.SEARCH_LOCKBOX_TAGS) { lockboxPage = LockboxPage.SEARCH })
                                        if (canCreate && viewModel.canSetLockboxTags(vault.provider)) {
                                            add(PathMenuAction(ExplorerAction.IMPORT_LOCKBOX_TAGS) { lockboxPage = LockboxPage.IMPORT_TAGS })
                                        }
                                        add(PathMenuAction(ExplorerAction.EXPORT_LOCKBOX_TAGS) { lockboxPage = LockboxPage.EXPORT_TAGS })
                                    }
                                    add(PathMenuAction(ExplorerAction.VAULT_THUMBNAILS) { thumbnailVault = vault.provider })
                                    if (lockbox) {
                                        add(PathMenuAction(ExplorerAction.VAULT_CONFIG, label = "Vault details") { lockboxPage = LockboxPage.DETAILS })
                                    } else if (viewModel.hasLunaCryptDetails(vault.provider)) {
                                        add(PathMenuAction(ExplorerAction.VAULT_CONFIG, label = "Vault details") { detailsId = vault.provider })
                                    } else if (viewModel.fileVaultConfigName(vault.provider) != null) {
                                        add(PathMenuAction(ExplorerAction.VAULT_CONFIG) { configId = vault.provider })
                                    }
                                    if (state.preferences.blockVaultScreenshots) add(PathMenuAction(ExplorerAction.VAULT_SCREENSHOTS,
                                        label = if (allowed) "Block screenshots again" else "Allow screenshots temporarily") {
                                        viewModel.allowVaultScreenshots(vault.provider, !allowed)
                                    })
                                    if (!state.proposesVaultRoot && vaultBookmark != null) add(PathMenuAction(ExplorerAction.BOOKMARK_VAULT) { viewModel.showOverlay(Overlay.AddBookmark(vaultBookmark)) })
                                }
                            } else if (menu && directory != null && !directory.link && viewModel.isLocalFolder(directory.ref) &&
                                folderVaultActions.keys.any { it in configured }) {
                                val detected by produceState<LocalVaultFolder?>(null, directory, state.refreshing) {
                                    value = viewModel.inspectLocalVaultFolder(directory.ref)
                                }
                                buildList {
                                    for ((action, kind) in folderVaultActions) {
                                        if (detected?.selectableFor(kind, existingOnly = pickingFiles) == true) {
                                            add(PathMenuAction(action) { vaultFolder = directory to kind })
                                        }
                                    }
                                }
                            } else emptyList()
                            if (!pickingFiles && virtual != null) {
                                state.virtualFolders.folders.firstOrNull { it.id == virtual.id }?.let {
                                    VirtualFolderActions(it, viewModel, dismiss)
                                    HorizontalDivider()
                                }
                            }
                            val available = (create + listing + navigation + tools + vaultActions).associateBy { it.id }
                            val visible = available.filterKeys { it in configured }
                            if (visible.isEmpty() && lockable == null && (pickingFiles || virtual == null)) {
                                DropdownMenuItem(text = { Text("No actions here") }, enabled = false, onClick = {})
                            }
                            ExplorerPopupSections(menus, ExplorerSurface.LOCATION_MENU, visible) { PathMenuItem(it, dismiss) }
                        }
                    }
                    if (procedureFolder != null && choosingProcedure) {
                        FastDropdownMenu(expanded = true, onDismissRequest = { choosingProcedure = false }) {
                            DropdownMenuItem(text = { Text(ExplorerAction.STORED_PROCEDURES.label) },
                                leadingIcon = { Icon(Icons.AutoMirrored.Outlined.ArrowBack, null) },
                                onClick = { choosingProcedure = false; menu = true })
                            HorizontalDivider()
                            for (procedure in shortcuts) {
                                DropdownMenuItem(text = { Text(procedure.name) }, onClick = {
                                    choosingProcedure = false
                                    selectedProcedure = procedure
                                })
                            }
                        }
                    }
                }
                selectedProcedure?.let { procedure ->
                    if (procedureFolder != null) {
                        val title = state.directoryPath ?: crumbs.joinToString(" / ") { it.name }.ifEmpty { procedureFolder.name }
                        FolderProcedureRun(procedure, procedureFolder.ref, title, viewModel.procedures) { selectedProcedure = null }
                    }
                }
            }
        }
        if (!pickingFiles && vault != null && viewModel.isLockbox(vault.provider)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).fastHorizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalButton(onClick = { lockboxPage = LockboxPage.SEARCH }) {
                        Icon(Icons.Outlined.Search, null, Modifier.size(18.dp))
                        Text("Search tags", Modifier.padding(start = 6.dp))
                    }
                    TextButton(onClick = { lockboxPage = LockboxPage.TAGS }) {
                        Icon(ExplorerAction.LOCKBOX_TAGS.actionIcon, null, Modifier.size(18.dp))
                        Text("Tag list", Modifier.padding(start = 6.dp))
                    }
                }
                ToolIcon(Icons.Outlined.Info, "Vault details") { lockboxPage = LockboxPage.DETAILS }
            }
        }
        if (vault != null) VaultScreenshotStatus(vault.provider, Modifier.fillMaxWidth())
    }
}

private val folderVaultActions = mapOf(
    ExplorerAction.GOCRYPTFS_VAULT to VaultKind.GOCRYPTFS,
    ExplorerAction.CRYPTOMATOR_VAULT to VaultKind.CRYPTOMATOR,
    ExplorerAction.LOCKBOX_VAULT to VaultKind.LOCKBOX_LOCAL,
)

private val filePickerPathActions = setOf(
    ExplorerAction.FILTER, ExplorerAction.VIEW_SORT, ExplorerAction.HIDDEN_FILES, ExplorerAction.REFRESH,
    ExplorerAction.FORWARD, ExplorerAction.NEW_TAB,
) + folderVaultActions.keys

private enum class LockboxPage { DETAILS, DETAIL_TAGS, SEARCH, TAGS, IMPORT_TAGS, EXPORT_TAGS }

private data class PathMenuAction(
    val id: ExplorerAction,
    val icon: ImageVector = id.actionIcon,
    val label: String = id.label,
    val onClick: () -> Unit,
)

@Composable
private fun PathMenuItem(action: PathMenuAction, dismiss: () -> Unit) {
    DropdownMenuItem(text = { Text(action.label) }, leadingIcon = { Icon(action.icon, null) },
        trailingIcon = if (action.id == ExplorerAction.STORED_PROCEDURES) {
            { Icon(Icons.Outlined.ChevronRight, null) }
        } else null,
        onClick = { dismiss(); action.onClick() })
}

@Composable
internal fun TabsBar(state: BrowserState, viewModel: BrowserViewModel, pickingFiles: Boolean = false) {
    val screenshots = LocalVaultScreenshots.current
    val drops = rememberBrowserDrops(viewModel)
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).fastHorizontalScroll(rememberScrollState())) {
                state.tabs.forEach { tab ->
                    val active = tab.id == state.activeTabId
                    val virtual = state.virtualFolders.folders.firstOrNull { it.id == tab.virtualFolderId }
                    val title = tab.screen.title.ifEmpty {
                        virtual?.let { screenshots.virtualTitle(it, active && (state.view as? View.VirtualFolder)?.id == it.id) }
                            ?: screenshots.concealedTitle(tab.location, state.roots) ?: tab.location.title
                    }
                    val droppable = !pickingFiles && viewModel.canDropOnTab(tab)
                    var hovered by remember(tab.id) { mutableStateOf(false) }
                    val target = rememberDropTarget(onHover = { hovered = it }) { event ->
                        if (!droppable || !viewModel.canDropOnTab(tab)) false
                        else drops.drop(event, tab.location.ref, tab.location.title)
                    }
                    SpringLoad(hovered && !active) { viewModel.selectTab(tab.id) }
                    Surface(onClick = { viewModel.selectTab(tab.id) },
                        color = when {
                            hovered -> MaterialTheme.colorScheme.tertiaryContainer
                            active -> MaterialTheme.colorScheme.surface
                            else -> MaterialTheme.colorScheme.surfaceContainerLow
                        },
                        modifier = Modifier.widthIn(min = 92.dp, max = 190.dp).semantics { selected = active }
                            .then(if (droppable) Modifier.lunaDropTarget(target) else Modifier)) {
                        Column {
                            Row(Modifier.height(48.dp).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (tab.screen == Screen.BROWSER && virtual != null) {
                                    Icon(Icons.Outlined.FolderSpecial, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                                    Spacer(Modifier.width(4.dp))
                                } else if (tab.screen == Screen.BROWSER && tab.location.ref.isVaultEntry) {
                                    Icon(Icons.Outlined.Lock, "Vault", Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                                    Spacer(Modifier.width(4.dp))
                                }
                                Text(title, Modifier.weight(1f, fill = false), maxLines = 1,
                                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge,
                                    color = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                                ToolIcon(Icons.Outlined.Close, "Close $title",
                                    onClick = { viewModel.closeTab(tab.id) })
                            }
                            Box(Modifier.height(2.dp).fillMaxWidth()
                                .background(if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerLow))
                        }
                    }
                }
            }
            ToolIcon(Icons.Outlined.Add, "New tab", onClick = viewModel::newTab)
        }
    }
}
