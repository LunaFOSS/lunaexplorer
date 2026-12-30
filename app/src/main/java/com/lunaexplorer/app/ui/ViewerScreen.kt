@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lunaexplorer.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Screenshot
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.ViewerKind
import com.lunaexplorer.app.model.ExplorerAction
import com.lunaexplorer.app.model.ExplorerSurface
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first

internal suspend fun BrowserViewModel.awaitViewerClose(ref: NodeRef) {
    if (ref.isVaultEntry) unlockedFileVaults.first { ref.provider !in it } else awaitCancellation()
}

@Composable
fun ViewerScreen(entry: Entry, kind: ViewerKind, viewModel: BrowserViewModel, initialPage: Int = 0, onDismiss: () -> Unit) {
    if (kind == ViewerKind.CHECKSUM_MANIFEST) {
        ChecksumManifestViewer(entry, viewModel, onDismiss)
        return
    }
    if (kind == ViewerKind.PSD) {
        PsdViewer(entry, viewModel, onDismiss)
        return
    }
    // Editors own their dialog so Android Back and toolbar Close share the unsaved-changes guard.
    if (kind == ViewerKind.TEXT || kind == ViewerKind.CODE) {
        val showTree: ((Entry) -> Unit)? = if (isJson(entry.name, entry.mimeType)) {
            { current -> viewModel.showOverlay(Overlay.Viewer(current, ViewerKind.JSON)) }
        } else null
        TextEditor(entry, viewModel, onDismiss, code = kind == ViewerKind.CODE, onShowTree = showTree)
        return
    }
    if (kind == ViewerKind.DATABASE) {
        SqliteScreen(entry, viewModel, onDismiss)
        return
    }
    var pdfFullScreen by remember(entry.ref, kind) {
        mutableStateOf((kind == ViewerKind.PDF || kind == ViewerKind.DOCUMENT && documentExtension(entry) == "pdf") &&
            viewModel.state.value.preferences.pdfFullScreen)
    }
    var pdfFindOpen by remember(entry.ref, kind) { mutableStateOf(false) }
    var pdfEditorOpen by remember(entry.ref, kind) { mutableStateOf(false) }
    // decorFitsSystemWindows = false for every kind: a fitted dialog window leaves the browser showing
    // around a full-screen video, and Compose applies these window flags only when the dialog is created.
    Dialog(onDismissRequest = {
        when {
            pdfEditorOpen -> Unit
            pdfFindOpen -> pdfFindOpen = false
            pdfFullScreen -> pdfFullScreen = false
            else -> onDismiss()
        }
    }, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
        securePolicy = LocalVaultScreenshots.current.dialog(entry.ref.takeIf { it.isVaultEntry }?.provider),
    )) {
        PrivateVaultContent(entry.ref.isVaultEntry) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column {
                if (entry.ref.isVaultEntry) VaultViewerLabel(entry.ref.provider,
                    protectedVideo = kind == ViewerKind.MEDIA && entry.mimeType.startsWith("video/"))
                when (kind) {
                    ViewerKind.IMAGE -> ImageGallery(entry, viewModel, onDismiss)
                    ViewerKind.MEDIA -> RichMediaViewer(entry, viewModel, onDismiss)
                    ViewerKind.JSON -> JsonViewer(entry, viewModel, onDismiss, onShowSource = { current, source ->
                        val text = if (isJson(current.name, current.mimeType)) current else current.copy(mimeType = "application/json")
                        viewModel.showOverlay(Overlay.Viewer(text, source))
                    })
                    ViewerKind.MARKDOWN, ViewerKind.RTF -> RichTextDocumentViewer(entry, kind, viewModel, onDismiss)
                    ViewerKind.PDF, ViewerKind.DOCUMENT -> DocumentViewer(entry, viewModel, onDismiss, asPdf = kind == ViewerKind.PDF,
                        initialPage = initialPage,
                        fullScreen = pdfFullScreen, onFullScreenChange = {
                            if (it) pdfFindOpen = false
                            pdfFullScreen = it
                        }, findOpen = pdfFindOpen, onFindChange = { pdfFindOpen = it }, editorOpen = pdfEditorOpen,
                        onEditorChange = { open ->
                            pdfFindOpen = false
                            pdfFullScreen = false
                            pdfEditorOpen = open
                        })
                    ViewerKind.HEX -> HexViewer(entry, viewModel, onDismiss)
                    ViewerKind.PSD, ViewerKind.TEXT, ViewerKind.CODE, ViewerKind.DATABASE, ViewerKind.CHECKSUM_MANIFEST,
                    ViewerKind.NONE -> Unit
                }
            }
        }
        }
    }
}

@Composable
internal fun VaultViewerLabel(vaultId: String, protectedVideo: Boolean = false) {
    Surface(color = MaterialTheme.colorScheme.tertiaryContainer) {
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Outlined.Lock, null, Modifier.size(14.dp))
            Text("Vault", style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.weight(1f))
            VaultScreenshotStatus(vaultId, protectedVideo = protectedVideo)
        }
    }
}

@Composable
internal fun VaultScreenshotStatus(vaultId: String, modifier: Modifier = Modifier, protectedVideo: Boolean = false) {
    if (LocalVaultWindowPolicy.current == SecureFlagPolicy.SecureOn ||
        LocalVaultScreenshots.current.dialog(vaultId) == SecureFlagPolicy.SecureOn) return
    Surface(modifier, color = MaterialTheme.colorScheme.tertiaryContainer) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Outlined.Screenshot, null, Modifier.size(16.dp))
            Text(if (protectedVideo) "Screenshots allowed · Video hidden" else "Screenshots allowed",
                style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
internal fun ViewerBar(
    title: String,
    onDismiss: () -> Unit,
    entry: Entry? = null,
    viewModel: BrowserViewModel? = null,
    subtitle: String? = null,
    fileActionsEnabled: Boolean = true,
    closeOnRename: Boolean = false,
    preserveInputFocus: Boolean = false,
    subtitleColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onOverlayVisibilityChange: (Boolean) -> Unit = {},
    menuItems: @Composable (dismissMenu: () -> Unit) -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(Modifier.fillMaxWidth()
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
        .height(56.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onDismiss) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Close") }
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            ScrollingText(title, style = MaterialTheme.typography.titleMedium)
            subtitle?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = subtitleColor, maxLines = 1)
            }
        }
        actions()
        if (entry != null && viewModel != null) {
            key(entry.ref) {
                ViewerOverflow(entry, viewModel, onDismiss, fileActionsEnabled, closeOnRename, preserveInputFocus,
                    onOverlayVisibilityChange, menuItems)
            }
        }
    }
}

@Composable
private fun ViewerOverflow(
    entry: Entry,
    viewModel: BrowserViewModel,
    onDismiss: () -> Unit,
    enabled: Boolean,
    closeOnRename: Boolean,
    preserveInputFocus: Boolean,
    onOverlayVisibilityChange: (Boolean) -> Unit,
    menuItems: @Composable (dismissMenu: () -> Unit) -> Unit,
) {
    val lockbox = entry.ref.isVaultEntry && viewModel.isLockbox(entry.ref.provider)
    if (entry.ref.isVaultEntry) {
        val unlocked by viewModel.unlockedFileVaults.collectAsState()
        if (entry.ref.provider !in unlocked || entry.directory || Capability.READ !in entry.capabilities) return
    }
    val selection = remember(entry, lockbox) {
        SelectionCapabilities(listOf(entry), allowTransfer = viewModel.canTransferFromViewer(entry),
            writable = !lockbox || viewModel.canSetLockboxTags(entry.ref.provider))
    }
    var menu by remember { mutableStateOf(false) }
    var menuFocusable by remember { mutableStateOf(true) }
    val inputMode = LocalInputModeManager.current
    var dialog by remember { mutableStateOf<ExplorerAction?>(null) }
    var deleting by remember { mutableStateOf<List<Entry>?>(null) }
    var savingCopy by remember { mutableStateOf(false) }
    val subtitle = remember(entry.name) { isSubtitleFile(entry.name) }
    val overlayOpen = menu || dialog != null || deleting != null || savingCopy
    DisposableEffect(overlayOpen) {
        onOverlayVisibilityChange(overlayOpen)
        onDispose { onOverlayVisibilityChange(false) }
    }

    fun transfer(move: Boolean) {
        if (!viewModel.canTransferFromViewer(entry)) return
        if (lockbox) viewModel.operations.copyLockboxEntries(selection.entries, move)
        else viewModel.operations.copyViewerEntry(entry, move)
        onDismiss()
    }

    BackHandler(enabled = menu && preserveInputFocus) { menu = false }
    Box {
        IconButton(onClick = {
            // A touch popup can leave the editor window focused and avoid relayout on IME changes.
            menuFocusable = !preserveInputFocus || inputMode.inputMode == InputMode.Keyboard
            menu = true
        }, enabled = enabled) { Icon(Icons.Outlined.MoreVert, "More") }
        FastDropdownMenu(expanded = menu, onDismissRequest = { menu = false }, focusable = menuFocusable) {
            menuItems { menu = false }
            if (viewModel.canSaveIncoming(entry)) {
                DropdownMenuItem(text = { Text("Save as…") },
                    leadingIcon = { Icon(Icons.Outlined.Save, null) },
                    onClick = { menu = false; viewModel.requestIncomingSave(entry) })
            } else if (subtitle) {
                DropdownMenuItem(text = { Text("Save as…") },
                    leadingIcon = { Icon(Icons.Outlined.Save, null) },
                    onClick = { menu = false; savingCopy = true })
            }
            val browser by viewModel.state.collectAsState()
            val surface = ExplorerSurface.VIEWER_MENU
            for (id in browser.preferences.explorerMenus.actions(surface)) {
                val item = selection.fileAction(id, surface, viewModel,
                    transfer = ::transfer, share = { viewModel.shareFromViewer(entry) },
                    delete = { deleting = selection.entries.also { viewModel.requestDelete(it, viewer = true) } },
                    dialog = { dialog = it }) ?: continue
                FileMenuItem(item) { menu = false }
            }
        }
    }

    dialog?.let { action ->
        FileActionDialog(action, selection.entries, viewModel, dismiss = { dialog = null },
            canRename = { !lockbox || viewModel.canSetLockboxTags(entry.ref.provider) },
            onRenamed = { if (closeOnRename || lockbox) onDismiss() })
    }
    if (savingCopy) {
        val state by viewModel.state.collectAsState()
        SaveToFolderDialog(viewModel, entry.name, state.preferences.showHidden, state.session.skipVaultTransferWarning,
            onDismiss = { savingCopy = false }, failureMessage = "The subtitle could not be saved",
            sourceVault = entry.ref.provider.takeIf { entry.ref.isVaultEntry }, sourceRefs = listOf(entry.ref)) { folder, name, confirmed ->
            viewModel.files.saveSubtitleFile(entry, folder, name, confirmed)
        }
    }
    deleting?.let { target ->
        val state by viewModel.state.collectAsState()
        // A gallery refresh can dispose this viewer while its confirmation is open.
        DisposableEffect(target) {
            onDispose {
                if (viewModel.state.value.deleteCheck?.entries === target) viewModel.cancelDeleteCheck()
            }
        }
        if (state.deleteCheck?.entries === target) DeleteDialog(state, viewModel, onDismiss = { deleting = null },
            onDeleted = { deleting = null; onDismiss() })
    }
}
