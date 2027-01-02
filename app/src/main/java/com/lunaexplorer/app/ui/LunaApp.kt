@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lunaexplorer.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.composed
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import com.lunaexplorer.app.storage.TemporaryCopies
import com.lunaexplorer.app.storage.OpenCandidate
import com.lunaexplorer.app.storage.ThumbnailLoader
import com.lunaexplorer.core.*
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import com.lunaexplorer.app.model.*
import kotlin.math.round

data class LunaActions(
    val grantFolder: (String?) -> Unit,
    val shareFiles: suspend (List<Entry>) -> String?,
    val openWith: (Entry, OpenCandidate, String) -> Unit,
    val shareReport: (String) -> Unit,
    val requestFullAccess: () -> Unit,
    val openSystemBrowser: (String?) -> Unit,
    val unlockVault: ((Boolean) -> Unit) -> Unit = { it(false) },
    val openSettings: () -> Unit = { },
    val requestNotifications: () -> Unit = { },
    val authenticateFileVault: suspend () -> Boolean = { false },
    val authenticateVaultHub: suspend () -> Boolean = authenticateFileVault,
    val filePicker: FilePickerActions? = null,
)

data class FilePickerActions(
    val allowMultiple: Boolean,
    val canPick: (Entry) -> Boolean,
    val isPicking: Boolean,
    val onCancel: () -> Unit,
)

internal val LocalPinching = compositionLocalOf { false }

internal val LocalThumbnails = staticCompositionLocalOf<ThumbnailLoader?> { null }
internal val LocalVaultThumbnailsVisible = compositionLocalOf { true }
internal val LocalVaultThumbnailLimits = compositionLocalOf<Map<String, Long>> { emptyMap() }
internal val LocalUnlockedVaults = staticCompositionLocalOf<StateFlow<Set<String>>?> { null }
internal val LocalAuthenticateFileVault = staticCompositionLocalOf<suspend () -> Boolean> { { false } }
internal val LocalUnlockCredentialVault = staticCompositionLocalOf<(((Boolean) -> Unit) -> Unit)?> { null }
internal val LocalThumbnailPercentages = compositionLocalOf<Map<ThumbnailContext, Int>> { emptyMap() }
internal val LocalNetworkThumbnails = compositionLocalOf<Map<String, NetworkThumbnails>> { emptyMap() }

@Composable
internal fun vaultSaveableState(privateContent: Boolean) =
    LocalSaveableStateRegistry provides if (privateContent) null else LocalSaveableStateRegistry.current

@Composable
fun LunaApp(viewModel: BrowserViewModel, actions: LunaActions,
    onScreenshotProtection: (secure: Boolean, protectRecents: Boolean) -> Unit = { _, _ -> }) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val exceptions by viewModel.vaultScreenshotExceptions.collectAsState()
    val privateContent = unlocked.isNotEmpty() || state.roots.any { it.ref.isVaultEntry } ||
        state.operations.any { it.conflictVaults.isNotEmpty() }
    val screenshots = VaultScreenshots(state.preferences.blockVaultScreenshots,
        state.screenshotVault?.takeIf { it in unlocked && it in exceptions }, state.screenshotVault, unlockedVaults = unlocked)
    val secureWindow = screenshots.secureBrowser(state)
    val protectRecents = secureWindow || screenshots.allowed != null && screenshots.protectRecents(state)
    SideEffect { onScreenshotProtection(secureWindow, protectRecents) }
    val vaultLimits = remember(viewModel, unlocked, state.preferences.vaultThumbnailsMaxMb, state.preferences.vaultThumbnailOverrides) {
        viewModel.mountedVaultSettings().mapValues { (_, vault) -> state.preferences.vaultThumbnailBytes(vault.id) }
    }
    val windowDensity = LocalDensity.current
    var pinching by remember { mutableStateOf(false) }
    var zoomShown by remember { mutableStateOf(false) }
    LaunchedEffect(pinching) { if (!pinching && zoomShown) { delay(ZOOM_LABEL_LINGER); zoomShown = false } }
    Box(Modifier.fillMaxSize().uiZoom(state.preferences.uiScale, onPinching = { pinching = it },
        onZooming = { zoomShown = true }) { scale ->
        viewModel.setPreferences(state.preferences.copy(uiScale = scale))
    }) {
        LunaTheme(state.preferences) {
            CompositionLocalProvider(
                LocalVaultScreenshots provides screenshots,
                LocalVaultWindowPolicy provides if (secureWindow) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
                LocalThumbnails provides viewModel.thumbnails.takeIf { state.preferences.thumbnails },
                LocalVaultThumbnailLimits provides vaultLimits,
                LocalUnlockedVaults provides viewModel.unlockedFileVaults,
                LocalAuthenticateFileVault provides actions.authenticateFileVault,
                LocalUnlockCredentialVault provides actions.unlockVault,
                LocalThumbnailPercentages provides state.preferences.thumbnailPercentages,
                LocalNetworkThumbnails provides state.preferences.networkThumbnails,
                LocalArchives provides viewModel.archives,
                LocalPinching provides pinching,
                LocalColorfulIcons provides state.preferences.colorfulIcons,
                LocalHiddenFade provides HiddenFade(
                    icon = 1f - state.preferences.hiddenIconFade / 100f,
                    text = 1f - state.preferences.hiddenTextFade / 100f,
                ),
            ) {
                PrivateVaultContent(privateContent) {
                    if (state.roots.none { it.ref.isVaultEntry && it.ref.provider !in unlocked }) {
                        LunaScaffold(state, viewModel, actions, windowDensity)
                    }
                }
                if (state.ready && LocalAppScreenLock.current?.canAccess != false && LocalPictureInPicture.current?.active != true) {
                    TemporaryCopyPrompt(viewModel.temporaryCopies)
                }
            }
            // At the window's density, so the label does not resize with the zoom it reports.
            CompositionLocalProvider(LocalDensity provides windowDensity) {
                AnimatedVisibility(zoomShown, Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 72.dp),
                    enter = fadeIn(), exit = fadeOut()) {
                    Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.inverseSurface,
                        contentColor = MaterialTheme.colorScheme.inverseOnSurface, shadowElevation = 4.dp) {
                        Text("${(state.preferences.uiScale * 100).roundToInt()}%",
                            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
    }
}

@Composable
internal fun TemporaryCopyPrompt(copies: TemporaryCopies) {
    val owner = remember { Any() }
    LifecycleStartEffect(copies) {
        copies.attach(owner)
        onStopOrDispose { copies.detach(owner) }
    }
    val question by copies.prompt.collectAsStateWithLifecycle()
    question?.let { request ->
        key(request) {
            AlertDialog(properties = vaultDialogProperties(), onDismissRequest = { copies.respond(request, false) },
                title = { Text("Allow temporary local copy?") },
                text = { Text(request.purpose) },
                confirmButton = { TextButton(onClick = { copies.respond(request, true) }) { Text("Allow once") } },
                dismissButton = { TextButton(onClick = { copies.respond(request, false) }) { Text("Cancel") } })
        }
    }
}

private const val ZOOM_LABEL_LINGER = 700L

@Composable
private fun LunaScaffold(
    state: BrowserState,
    viewModel: BrowserViewModel,
    actions: LunaActions,
    windowDensity: Density,
) {
    val picker = actions.filePicker
    var picked by remember(viewModel) { mutableStateOf(emptyMap<NodeRef, Entry>()) }
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    LaunchedEffect(unlocked) {
        picked = picked.filterKeys { !it.isVaultEntry || it.provider in unlocked }
    }
    fun pick(entry: Entry) {
        if (picker == null || picker.isPicking || !picker.canPick(entry)) return
        picked = when {
            entry.ref in picked -> picked - entry.ref
            picker.allowMultiple -> picked + (entry.ref to entry)
            else -> mapOf(entry.ref to entry)
        }
    }
    val scope = rememberCoroutineScope()
    val snackbars = remember { SnackbarHostState() }
    var filtering by rememberSaveable { mutableStateOf(false) }
    var moreSelectionActions by remember(state.tab?.id, state.screen, state.selected) { mutableStateOf(false) }
    val selectionDialogs = rememberSelectionActionDialogs(state)
    val procedureBack = remember(state.tab?.id, state.screen) { ProcedureScreenBack() }
    val show: (Overlay) -> Unit = viewModel::showOverlay
    val renameSelected = { show(if (state.selected.size > 1) Overlay.BatchRename else Overlay.Rename) }
    val selectedProperties = { show(Overlay.Properties(state.selectedEntries)) }
    val openSelectedAs: (Entry) -> Unit = { show(Overlay.Opening(it)) }
    val archiveSelected = { show(Overlay.Archive) }
    val extractSelected = { show(Overlay.Extract) }
    // Launched in the screen scope: a LaunchedEffect keyed on the tapped file would be cancelled
    // mid-lookup when the key is consumed.
    fun beginOpen(entry: Entry) {
        if (entry.isLunaCryptFile && viewModel.isLocalFolder(entry.ref)) {
            show(Overlay.OpenLunaCryptVault(entry))
            return
        }
        scope.launch {
            val remembered = runCatching { viewModel.openWith.defaultFor(entry) }.getOrNull()
            if (remembered == null) {
                show(Overlay.Opening(entry))
                return@launch
            }
            val kind = internalTargets(entry, viewModel.archives).firstOrNull { it.key == remembered.target }?.kind
            when {
                kind == ViewerKind.NONE -> viewModel.browseArchive(entry)
                kind != null -> viewModel.requireArchivePassword(entry) { show(Overlay.Viewer(entry, kind)) }
                else -> {
                    val parts = remembered.target.split('/', limit = 2)
                    if (parts.size == 2 && !entry.ref.isVaultEntry) {
                        viewModel.requireArchivePassword(entry) {
                            actions.openWith(entry, OpenCandidate(parts[0], parts[1], remembered.label, true),
                                remembered.mime.ifEmpty { entry.mimeType })
                        }
                    } else {
                        show(Overlay.Opening(entry))
                    }
                }
            }
        }
    }

    val currentActions by rememberUpdatedState(actions)
    var shareError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(viewModel) {
        viewModel.shareRequests.collect { entries ->
            currentActions.shareFiles(entries)?.let { error ->
                if (entries.any { it.ref.isVaultEntry }) shareError = error else viewModel.showMessage(error)
            }
        }
    }

    // The settings window covers this one and shows messages itself.
    val covered = when (state.overlay) {
        Overlay.Settings, Overlay.HomeSettings, Overlay.SidebarSettings, Overlay.VaultSettings, Overlay.CredentialSettings,
        Overlay.VirtualFolderSettings -> true
        else -> false
    }
    LaunchedEffect(state.message, covered) {
        if (covered) return@LaunchedEffect
        state.message?.let {
            snackbars.showSnackbar(it, withDismissAction = true, duration = SnackbarDuration.Long)
            viewModel.dismissMessage()
        }
    }
    val canGoBack = viewModel.canGoBack() || state.selected.isNotEmpty() || state.openingArchive != null ||
        (state.screen == Screen.BROWSER && state.searchActive)
    BackHandler(enabled = procedureBack.available || canGoBack || picker != null) {
        when {
            procedureBack.available -> procedureBack.action?.invoke()
            canGoBack -> viewModel.back()
            else -> picker?.onCancel?.invoke()
        }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // maxWidth is in zoomed dp; scale it back to physical dp for the tablet breakpoint.
            val wide = maxWidth * state.preferences.uiScale >= 840.dp
            val drawerState = key(wide) { rememberDrawerState(DrawerValue.Closed) }
            val locationsScroll = rememberLazyListState()
            LaunchedEffect(drawerState.currentValue) {
                if (drawerState.currentValue == DrawerValue.Closed) locationsScroll.scrollToItem(0)
            }
            val locations: @Composable () -> Unit = {
                LocationsPanel(state, viewModel, actions, locationsScroll,
                    onSettings = { show(Overlay.Settings) },
                    onQueue = { show(Overlay.Queue) },
                    onAddBookmark = { show(Overlay.AddBookmark(viewModel.bookmarks.proposal(state))) },
                    onRenameBookmark = { bookmark, list -> show(Overlay.EditBookmark(bookmark, list)) },
                    onNavigated = { scope.launch { drawerState.close() } })
            }
            val browser: @Composable () -> Unit = {
                Scaffold(
                    modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                    snackbarHost = { SnackbarHost(snackbars) },
                    topBar = {
                        Column {
                            PathBar(state, viewModel, wide,
                                onMenu = { scope.launch { drawerState.open() } },
                                onSearch = { show(Overlay.Search) },
                                onView = { show(Overlay.ViewOptions) },
                                onFilter = { filtering = true },
                                onPinPath = { show(Overlay.PinPath) },
                                onAddBookmarkPath = { show(Overlay.AddBookmark(viewModel.bookmarks.proposal(state))) },
                                onCreate = { show(Overlay.Create) },
                                onNewFile = { show(Overlay.NewFile) },
                                onProperties = { show(Overlay.Properties(listOfNotNull(state.directory))) },
                                onGoToPath = { show(Overlay.GoTo) },
                                onSystemBrowser = { actions.openSystemBrowser(state.directoryPath) },
                                onBack = if (procedureBack.available) ({ procedureBack.action?.invoke() }) else null,
                                selectionMenu = if (picker != null) null else { dismissMenu ->
                                    SelectionPopup(state, viewModel, dismissMenu, openSelectedAs, renameSelected,
                                        viewModel::requestDelete, selectedProperties, extractSelected,
                                        onMore = { moreSelectionActions = true }, onArchive = archiveSelected,
                                        dialogs = selectionDialogs)
                                }, pickingFiles = picker != null)
                            AnimatedVisibility(
                                visible = state.tabs.size > 1,
                                enter = expandVertically() + fadeIn(),
                                exit = shrinkVertically() + fadeOut(),
                            ) { TabsBar(state, viewModel, pickingFiles = picker != null) }
                            val virtual = state.view as? View.VirtualFolder
                            if (virtual != null && state.screen == Screen.BROWSER) {
                                VirtualFolderStrip(virtual, state, viewModel)
                            } else {
                                AnimatedVisibility(
                                    visible = state.searchActive && state.screen == Screen.BROWSER,
                                    enter = expandVertically() + fadeIn(),
                                    exit = shrinkVertically() + fadeOut(),
                                ) { SearchStrip(state, viewModel) }
                            }
                            // Holds the last value so the strip keeps its content during the exit animation.
                            val shownOpening = remember { arrayOfNulls<ArchiveOpening>(1) }
                            state.openingArchive?.let { shownOpening[0] = it }
                            AnimatedVisibility(
                                visible = state.openingArchive != null,
                                enter = expandVertically() + fadeIn(),
                                exit = shrinkVertically() + fadeOut(),
                            ) { shownOpening[0]?.let { ArchiveOpeningStrip(it, viewModel::cancelArchiveOpening) } }
                            AnimatedVisibility(
                                visible = filtering && state.screen == Screen.BROWSER,
                                enter = expandVertically() + fadeIn(),
                                exit = shrinkVertically() + fadeOut(),
                            ) { FilterStrip(state, viewModel) { filtering = false } }
                            val shownOperation = remember { arrayOfNulls<Triple<QueueItem, Int, Int>>(1) }
                            state.leadOperation?.let {
                                shownOperation[0] = Triple(it, state.operations.count { row -> row.status == "RUNNING" },
                                    state.operations.count { row -> row.status == "QUEUED" })
                            }
                            AnimatedVisibility(
                                visible = picker == null && state.leadOperation != null,
                                enter = expandVertically() + fadeIn(),
                                exit = shrinkVertically() + fadeOut(),
                            ) {
                                shownOperation[0]?.let { (operation, running, queued) ->
                                    OperationsStrip(operation, running, queued = queued, onQueue = { show(Overlay.Queue) },
                                        onDismiss = viewModel.operations::dismissInterruption)
                                }
                            }
                            Box(Modifier.fillMaxWidth().height(2.dp)) {
                                // The archive strip shows determinate progress for a sequential read.
                                val walking = state.openingArchive?.let { it.fromStart && (it.total ?: 0L) > 0L } == true
                                if (state.loading || state.searching || !state.ready || (state.openingArchive != null && !walking)) {
                                    LinearProgressIndicator(Modifier.fillMaxSize())
                                }
                            }
                        }
                    },
                    bottomBar = {
                        val bottom = WindowInsets.navigationBars.union(WindowInsets.displayCutout)
                        Column(Modifier.windowInsetsPadding(bottom.only(WindowInsetsSides.Bottom))) {
                            if (picker != null) {
                                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(onClick = picker.onCancel) { Text("Cancel") }
                                    Spacer(Modifier.weight(1f))
                                    if (picked.isNotEmpty()) {
                                        Text("${picked.size} selected", style = MaterialTheme.typography.labelLarge)
                                        Spacer(Modifier.width(12.dp))
                                    }
                                    Button(enabled = picked.isNotEmpty() && !picker.isPicking,
                                        onClick = { viewModel.shareEntries(picked.values.toList()) }) { Text("Open") }
                                }
                            }
                            AnimatedVisibility(
                                visible = picker == null && state.selected.isNotEmpty() && state.screen == Screen.BROWSER,
                                enter = expandVertically() + fadeIn(),
                                exit = shrinkVertically() + fadeOut(),
                            ) {
                                SelectionBar(state, viewModel,
                                    onRename = renameSelected,
                                    onDelete = viewModel::requestDelete,
                                    onProperties = selectedProperties,
                                    onOpenAs = openSelectedAs,
                                    onArchive = archiveSelected,
                                    onExtract = extractSelected,
                                    moreRequested = moreSelectionActions,
                                    onDismissMore = { moreSelectionActions = false }, dialogs = selectionDialogs)
                            }
                            AnimatedVisibility(
                                visible = picker == null && state.clipboard != null && state.screen == Screen.BROWSER,
                                enter = expandVertically() + fadeIn(),
                                exit = shrinkVertically() + fadeOut(),
                            ) {
                                state.clipboard?.let { ClipboardBar(it, state, viewModel) }
                            }
                        }
                    },
                ) { padding ->
                    Box(Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize()) {
                        when (state.screen) {
                            Screen.PROCEDURES -> key(state.tab?.id) {
                                ProcedureScreen(state, viewModel.procedures, viewModel.bookmarks, actions, procedureBack)
                            }
                            Screen.RECYCLE_BIN -> RecycleBinScreen(viewModel)
                            Screen.APPS -> AppsScreen(viewModel)
                            Screen.STORAGE -> StorageScreen(state.roots, viewModel, actions,
                                fullAccess = state.fullAccess, browsing = state.directoryPath)
                            Screen.HOME -> HomeScreen(state, viewModel,
                                onRenameBookmark = { bookmark, list -> show(Overlay.EditBookmark(bookmark, list)) },
                                onAddBookmark = { show(Overlay.AddBookmark(viewModel.bookmarks.proposal(state), BookmarkList.HOME)) },
                                pickingFiles = picker != null)
                            Screen.BROWSER -> BrowserContent(state, viewModel, actions,
                                onOpen = { beginOpen(it) },
                                onPackage = { entry ->
                                    viewModel.requireArchivePassword(entry) { show(Overlay.Package(entry)) }
                                }, pickedFiles = picked.keys, onPick = ::pick)
                        }
                    }
                }
            }
            // Replacing the browser's parent on rotation can leave its layout using the previous window's insets.
            ModalNavigationDrawer(
                drawerState = drawerState,
                gesturesEnabled = !wide,
                drawerContent = {
                    // Material measures the drawer width to distinguish its open and closed positions.
                    Box(Modifier.width(300.dp)) {
                        if (!wide) ModalDrawerSheet(Modifier.fillMaxWidth()) { locations() }
                    }
                },
            ) {
                Row(Modifier.fillMaxSize()) {
                    if (wide) {
                        Surface(Modifier.width(264.dp).fillMaxHeight(), color = MaterialTheme.colorScheme.surfaceContainerLow) { locations() }
                        VerticalDivider()
                    }
                    val side = if (wide) Modifier.consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Start)) else Modifier
                    Box(Modifier.weight(1f).then(side)) { browser() }
                }
            }
        }
    }

    val dismiss = viewModel::dismissOverlay
    // Dialogs use the unscaled window density: Compose recreates a dialog window when its density
    // changes, which would interrupt a UI-size slider mid-drag.
    CompositionLocalProvider(LocalDensity provides windowDensity) {
    if (picker == null) TerminalWorkspace(state, viewModel, actions)
    when (val overlay = state.overlay) {
        null, is Overlay.Terminal -> Unit
        Overlay.VaultHub -> VaultHubDialog(viewModel, authenticate = actions.authenticateVaultHub)
        is Overlay.ManageVaults -> VaultHubDialog(viewModel, overlay, actions.authenticateVaultHub)
        is Overlay.OpenLocalVault -> FileVaultDialog(overlay.folder, viewModel, kind = overlay.kind, dismiss = dismiss)
        is Overlay.OpenLunaCryptVault -> LunaCryptVaultDialog(overlay.file, viewModel, creating = false,
            rememberedTitle = overlay.rememberedTitle, dismiss = dismiss)
        is Overlay.CreateLunaCryptVault -> LunaCryptVaultDialog(overlay.folder, viewModel, creating = true, dismiss = dismiss)
        is Overlay.OpenBookmarkedVault -> FileVaultDialog(overlay.folder, viewModel, existingOnly = true,
            remembered = overlay.remembered, kind = overlay.kind, rememberedTitle = overlay.title, dismiss = dismiss)
        is Overlay.RemoteVaultLogin -> RemoteVaultLoginDialog(overlay, viewModel, dismiss)
        is Overlay.EditBookmark -> EditBookmarkDialog(overlay.bookmark, onDismiss = dismiss) { title, path ->
            viewModel.bookmarks.edit(overlay.bookmark, title, path, overlay.list)
            dismiss()
        }
        is Overlay.AddBookmark -> AddBookmarkDialog(overlay.proposal, overlay.list, viewModel,
            state.preferences.showHidden, onDismiss = dismiss) { title, destination, list ->
            val suggested = overlay.proposal.title.takeIf { destination.sameAs(overlay.proposal.destination) }
            when (destination) {
                is Destination.Vault -> viewModel.bookmarks.addVault(title, destination, list, suggested)
                is Destination.RemoteVault -> viewModel.bookmarks.addRemoteVault(title, destination, list, suggested)
                is Destination.Tool -> viewModel.bookmarks.addScreen(destination.screen, title, list)
                is Destination.Procedure -> viewModel.bookmarks.addProcedure(destination.procedureId, title, list)
                is Destination.Place ->
                    if (destination.path == null && destination.location != null) {
                        viewModel.bookmarks.addLocation(title, destination.location, destination.file, list)
                    } else viewModel.bookmarks.add(title, destination.path.orEmpty(), list)
            }
            dismiss()
        }
        is Overlay.Drop -> DropDialog(overlay.entries.size, overlay.title, canMove = overlay.entries.canMoveFiles,
            onDismiss = dismiss, verifyByDefault = state.session.verifyDrop ?: state.preferences.verifyTransfers) { move, keep, verify ->
            if (viewModel.state.value.overlay !== overlay) return@DropDialog
            if (keep) viewModel.rememberForSession(dropAction = if (move) DropAction.MOVE else DropAction.COPY, verifyDrop = verify)
            viewModel.dropInto(overlay.entries, overlay.destination, move, verify)
            dismiss()
        }
        Overlay.Create -> NameDialog("New folder", "Folder name", "Create", onDismiss = dismiss) {
            viewModel.operations.createFolder(it); dismiss()
        }
        Overlay.BatchRename -> BatchRenameDialog(
            entries = state.selectedEntries,
            existing = viewModel.namesInFolder(),
            includeExtension = state.preferences.renameIncludesExtension,
            verifyByDefault = viewModel.operations.renameVerification(state.selectedEntries),
            onRemember = { viewModel.setPreferences(viewModel.state.value.preferences.copy(renameIncludesExtension = it)) },
            onDismiss = dismiss,
        ) { steps, includeExtension, verify ->
            viewModel.batchRename(state.selectedEntries, steps, includeExtension, verify)
            dismiss()
        }
        Overlay.Rename -> state.selectedEntries.singleOrNull()?.let { entry ->
            RenameDialog(entry, includeExtension = state.preferences.renameIncludesExtension,
                verifyByDefault = viewModel.operations.renameVerification(listOf(entry)),
                onRemember = { viewModel.setPreferences(viewModel.state.value.preferences.copy(renameIncludesExtension = it)) },
                onDismiss = dismiss) { name, verify ->
                viewModel.operations.renameSelection(name, verify)
                dismiss()
            }
        }
        Overlay.Delete -> DeleteDialog(state, viewModel, dismiss)
        is Overlay.CompareFolders -> FolderComparisonDialog(overlay, viewModel, state.preferences.showHidden, dismiss)
        Overlay.NewFile -> NameDialog("New file", "File name", "Create",
            presets = DOT_FILES, onDismiss = dismiss) {
            viewModel.files.createTextFile(it); dismiss()
        }
        Overlay.Archive -> if (state.view is View.VirtualFolder) {
            VirtualFolderArchiveDialog(state, viewModel, dismiss)
        } else {
            ArchiveDialog(state.selectedEntries, onDismiss = dismiss,
                verifyByDefault = state.preferences.verifyTransfers) { name, options, deleteAfter, verify ->
                viewModel.operations.createArchive(state.selectedEntries, name, options, deleteAfter, verify = verify)
                dismiss()
            }
        }
        Overlay.Extract -> if (viewModel.insideArchive()) {
            LaunchedEffect(Unit) {
                viewModel.operations.copySelection(move = false)
                viewModel.showMessage(EXTRACT_DESTINATION_HINT)
                dismiss()
            }
        } else state.selectedEntries.singleOrNull()?.let { archive ->
            var eligible by remember(archive.ref) { mutableStateOf<Boolean?>(null) }
            LaunchedEffect(archive.ref) {
                eligible = viewModel.operations.canOverwriteFiles(listOf(archive.ref))
            }
            ExtractDialog(archive, onDismiss = dismiss, canExtractHere = state.view !is View.VirtualFolder,
                canOverwrite = eligible, verifyByDefault = state.preferences.verifyTransfers,
                overwriteByDefault = state.preferences.overwriteBeforeDelete) { plan, here ->
                if (here) viewModel.operations.extractArchive(archive, plan)
                else {
                    viewModel.operations.carryExtract(archive, plan)
                    viewModel.showMessage(EXTRACT_DESTINATION_HINT)
                }
                dismiss()
            }
        }
        Overlay.PinPath -> PinPathDialog(state.directoryPath.orEmpty(), onDismiss = dismiss) { path, label ->
            viewModel.pinPath(path, label); dismiss()
        }
        is Overlay.RunProcedure -> ChooseProcedureFolder(overlay.procedure, state, viewModel.procedures, onDismiss = dismiss)
        Overlay.GoTo -> GoToPathDialog(state.directoryPath.orEmpty(), onDismiss = dismiss) {
            viewModel.goTo(it); dismiss()
        }
        Overlay.Search -> SearchDialog(
            viewModel.searchScope(), viewModel.searchesText(), viewModel.searchesAnnotations(), onDismiss = dismiss,
        ) { query, type, min, max, after, regex, matchCase, text, tag, comment ->
            viewModel.search(query, type, min, max, after, regex, matchCase, text, tag, comment); dismiss()
        }
        Overlay.ViewOptions -> ViewOptionsSheet(
            preferences = state.folderPreferences,
            scopable = state.folderKey != null,
            startScoped = viewModel.folderHasOwnView(),
            onChange = viewModel::setViewOptions,
            onDismiss = dismiss,
        )
        Overlay.Settings, Overlay.HomeSettings, Overlay.SidebarSettings, Overlay.VaultSettings, Overlay.CredentialSettings,
        Overlay.VirtualFolderSettings -> SettingsScreen(state, viewModel, actions,
            initialPage = when (overlay) {
                Overlay.HomeSettings -> SettingsPage.HOME
                Overlay.SidebarSettings -> SettingsPage.SIDEBAR
                Overlay.VaultSettings -> SettingsPage.VAULTS
                Overlay.CredentialSettings -> SettingsPage.CREDENTIALS
                Overlay.VirtualFolderSettings -> SettingsPage.VIRTUAL_FOLDERS
                else -> null
            },
            onRecycleBin = { viewModel.showScreen(Screen.RECYCLE_BIN) }, onDismiss = dismiss)
        Overlay.Queue -> {
            DisposableEffect(viewModel) { onDispose(viewModel.operations::closeHistory) }
            var savingReport by rememberSaveable { mutableStateOf<String?>(null) }
            QueueDialog(state.operations,
                focusId = state.queueFocus, moreHistory = state.moreOperationHistory,
                onFocusHandled = viewModel.operations::clearQueueFocus,
                includeExtension = state.preferences.renameIncludesExtension,
                onRemember = {
                    viewModel.setPreferences(viewModel.state.value.preferences.copy(renameIncludesExtension = it))
                },
                onCancel = viewModel.operations::cancelOperation,
                onStopCleanup = viewModel.operations::stopCleanup,
                onConflict = viewModel.operations::resolveConflict,
                onInspect = { id -> viewModel.inspectOperation(id); dismiss() },
                onReport = actions.shareReport, onSaveReport = { savingReport = it },
                onRemoveHistory = viewModel.operations::deleteHistoryEntry,
                onClearHistory = viewModel.operations::clearHistory,
                onShowOlder = viewModel.operations::showOlderHistory,
                onDismiss = dismiss)
            savingReport?.let { id ->
                SaveToFolderDialog(viewModel, "LunaExplorer-operation-${id.take(8)}.txt",
                    state.preferences.showHidden, state.session.skipVaultTransferWarning,
                    onDismiss = { savingReport = null }, failureMessage = "The operation report could not be saved") { folder, name, confirmed ->
                    viewModel.files.saveOperationReport(id, folder, name, confirmed)
                }
            }
        }
        is Overlay.Overwrite -> OverwriteWarning(
            inVault = overlay.inVault,
            onDismiss = { show(Overlay.Queue) },
            onConfirm = { viewModel.operations.confirmOverwrite(overlay) },
        )
        is Overlay.Properties -> PropertiesScreen(overlay.entries, viewModel, dismiss)
        is Overlay.FileTags -> FileTagsDialog(overlay.entries, viewModel, dismiss)
        is Overlay.EditMediaMetadata -> MediaMetadataDialog(overlay.entries, viewModel, dismiss)
        is Overlay.ShareWithoutMetadata -> ShareWithoutMetadataDialog(overlay.entries, viewModel, dismiss)
        is Overlay.FileConversion -> FileConversionDialog(overlay.entry, overlay.reduce, viewModel, dismiss)
        is Overlay.VersionHistory -> VersionHistoryDialog(overlay, state, viewModel, dismiss)
        is Overlay.Viewer -> key(overlay.externalLaunch) {
            ViewerScreen(overlay.entry, overlay.kind, viewModel, overlay.initialPage, dismiss)
        }
        is Overlay.Package -> key(overlay.externalLaunch) {
            PackageSheet(overlay.entry, viewModel,
                onInstall = { show(Overlay.Install(overlay.entry)) },
                onBrowse = { dismiss(); viewModel.browseArchive(overlay.entry) },
                onManifest = { show(Overlay.Manifest(overlay.entry)) },
                onProperties = { show(Overlay.Properties(listOf(overlay.entry))) },
                onOpenWith = { show(Overlay.Opening(overlay.entry, overlay.externalLaunch)) },
                onDismiss = dismiss)
        }
        is Overlay.Install -> InstallDialog(overlay.entry, viewModel, dismiss)
        is Overlay.Manifest -> ManifestScreen(overlay.entry, viewModel, dismiss)
        is Overlay.Opening -> key(overlay.externalLaunch) {
            OpenSheet(
                overlay.entry, viewModel,
                onInternal = { kind ->
                    if (kind == ViewerKind.NONE) { dismiss(); viewModel.browseArchive(overlay.entry) }
                    else viewModel.requireArchivePassword(overlay.entry) {
                        show(Overlay.Viewer(overlay.entry, kind, externalLaunch = overlay.externalLaunch))
                    }
                },
                onExternal = { candidate, mime ->
                    dismiss()
                    viewModel.requireArchivePassword(overlay.entry) { actions.openWith(overlay.entry, candidate, mime) }
                },
                onDismiss = dismiss,
            )
        }
        is Overlay.ArchivePassword -> ArchivePasswordDialog(overlay.title, overlay.error, overlay.verifying,
            onUnlock = viewModel::unlockArchive, onDismiss = viewModel::dismissArchivePassword)
    }
    if (state.saveIncoming.isNotEmpty()) {
        key(state.saveIncoming) {
            IncomingSaveDialog(state.saveIncoming, viewModel, state.preferences.showHidden, state.session.skipVaultTransferWarning)
        }
    }
    val pendingVault by viewModel.operations.vaultPrompt.collectAsStateWithLifecycle()
    pendingVault?.let { VaultOperationDialog(it, state, viewModel.operations) }
    shareError?.let { message ->
        AlertDialog(properties = vaultDialogProperties(), onDismissRequest = { shareError = null },
            text = { Text(message) }, confirmButton = { TextButton(onClick = { shareError = null }) { Text("OK") } })
    }
    state.vaultShare?.let { entries ->
        var skip by remember(entries) { mutableStateOf(false) }
        AlertDialog(properties = vaultDialogProperties(), onDismissRequest = viewModel::dismissVaultShare,
            title = { Text(if (picker == null) "Share outside vault?" else "Open outside vault?") },
            text = {
                Column(Modifier.fastVerticalScroll(rememberScrollState())) {
                    Text(entries.singleOrNull()?.name ?: "${entries.size} files", maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (picker == null) {
                        Text(vaultShareWarning(entries.size))
                        SwitchRow("Skip share warnings this session", skip) { skip = it }
                    } else {
                        Text(if (entries.size == 1) "The requesting app can read and keep a copy of this file."
                            else "The requesting app can read and keep copies of these files.")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.confirmVaultShare(entries, skip) }) { Text(if (picker == null) "Share" else "Open") }
            },
            dismissButton = { TextButton(onClick = viewModel::dismissVaultShare) { Text("Cancel") } })
    }
    }

    if (picker == null && state.ready && !state.preferences.introSeen && !state.fullAccess) {
        AlertDialog(
            onDismissRequest = { viewModel.setPreferences(state.preferences.copy(introSeen = true)) },
            icon = { Icon(Icons.Outlined.FolderOpen, null) },
            title = { Text("Give Luna access to your files") },
            text = {
                Text(
                    "Android calls this all-files access. Without it Luna can only reach folders " +
                        "you add one at a time, and the device-wide views stay mostly empty.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.setPreferences(state.preferences.copy(introSeen = true))
                    actions.requestFullAccess()
                }) { Text("Grant access") }
            },
            dismissButton = {
                TextButton(onClick = {
                    viewModel.setPreferences(state.preferences.copy(introSeen = true))
                }) { Text("Not now") }
            },
        )
    }
}

/** Media-scanner marker files. Android defines .nomedia; the rest are gallery and player app conventions. */
private val DOT_FILES = listOf(
    ".nomedia", ".noimage", ".novideo", ".nomusic",
    ".nothumbnail", ".nopreview", ".nocache", ".nosearch",
)

/**
 * Two-finger UI zoom, consumed on the Initial pass so lists underneath never see it. Must sit above the
 * scaled theme: pointerInput restarts when its density changes, which would cancel the pinch in progress.
 */
private fun Modifier.uiZoom(
    current: Float,
    onPinching: (Boolean) -> Unit,
    onZooming: () -> Unit,
    onScale: (Float) -> Unit,
): Modifier = composed {
    val scale = rememberUpdatedState(current)
    val publish = rememberUpdatedState(onScale)
    val pinched = rememberUpdatedState(onPinching)
    val zooming = rememberUpdatedState(onZooming)
    pointerInput(Unit) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        var live = scale.value
        var pinching = false
        var twoDown = false
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val pointers = event.changes.count { it.pressed }
                if (pointers < 2) {
                    if (pointers == 0) break else continue
                }
                // Reported on the second finger, before any zoom is measurable, so pull-to-refresh is off in time.
                if (!twoDown) { twoDown = true; pinched.value(true) }
                event.changes.forEach { it.consume() }
                val zoom = event.calculateZoom()
                if (zoom == 1f && !pinching) continue
                // Reported even when the scale is pinned at a limit and publishes nothing.
                if (!pinching) { pinching = true; zooming.value() }
                live = (live * zoom).coerceIn(0.7f, 1.6f)
                // 0.05 steps: each change remeasures the whole tree.
                val stepped = round(live * 20f) / 20f
                if (stepped != scale.value) publish.value(stepped)
            }
        } finally {
            if (twoDown) pinched.value(false)
        }
    }
    }
}
