@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lunaexplorer.app.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Screenshot
import androidx.compose.material.icons.outlined.Share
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
import com.lunaexplorer.app.storage.isPsd
import com.lunaexplorer.app.storage.metadataFormat
import com.lunaexplorer.app.storage.isSvg
import com.lunaexplorer.core.ArchiveEngine
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first

internal suspend fun BrowserViewModel.awaitViewerClose(ref: NodeRef) {
    if (ref.isVaultEntry) unlockedFileVaults.first { ref.provider !in it } else awaitCancellation()
}

fun viewerFor(entry: Entry): ViewerKind = when {
    entry.directory || Capability.READ !in entry.capabilities -> ViewerKind.NONE
    isChecksumManifest(entry.name) -> ViewerKind.CHECKSUM_MANIFEST
    looksLikeDatabase(entry) && !entry.ref.isVaultEntry -> ViewerKind.DATABASE
    documentExtension(entry) == "pdf" && (!entry.ref.isVaultEntry || Build.VERSION.SDK_INT >= 30) -> ViewerKind.PDF
    documentExtension(entry) != null && !entry.ref.isVaultEntry -> ViewerKind.DOCUMENT
    isMarkdown(entry.name, entry.mimeType) -> ViewerKind.MARKDOWN
    isRtf(entry.name, entry.mimeType) -> ViewerKind.RTF
    isJson(entry.name, entry.mimeType) -> ViewerKind.JSON
    isPsd(entry) -> ViewerKind.PSD
    entry.mimeType.startsWith("image/") || isSvg(entry) || isEditablePhoto(entry) -> ViewerKind.IMAGE
    entry.mimeType.startsWith("audio/") || entry.mimeType.startsWith("video/") -> ViewerKind.MEDIA
    isTextual(entry.name, entry.mimeType) -> ViewerKind.TEXT
    else -> ViewerKind.NONE
}

/** A file with a viewer of its own opens in it: an EPUB is a zip, but it is a book first. */
internal fun opensAsArchive(entry: Entry, archives: ArchiveEngine): Boolean =
    viewerFor(entry) == ViewerKind.NONE && archives.canBrowse(entry)

private val TEXT_EXTENSIONS = setOf(
    "txt", "log", "json", "xml", "yml", "yaml", "toml", "ini", "cfg", "conf",
    "properties", "csv", "tsv", "sql", "sh", "bash", "zsh", "fish", "bat", "ps1", "kt", "kts", "java",
    "c", "h", "cpp", "hpp", "cc", "cs", "m", "py", "rb", "php", "pl", "lua", "go", "rs", "swift",
    "js", "ts", "jsx", "tsx", "css", "scss", "html", "htm", "gradle", "pro", "gitignore", "env",
    "lst", "diff", "patch", "m3u", "m3u8", "sha256",
)

private val TEXT_MIME_TYPES = setOf("application/xml", "application/x-sh", "application/javascript")

internal fun isJson(name: String, mimeType: String): Boolean {
    val type = mimeType.substringBefore(';').trim().lowercase()
    return name.endsWith(".json", ignoreCase = true) || type == "application/json" ||
        (type.startsWith("application/") && type.endsWith("+json"))
}

/** [mimeType] may be one the user picked under "Open as" rather than the file's own. */
internal fun isTextual(name: String, mimeType: String): Boolean =
    mimeType.startsWith("text/") || mimeType in TEXT_MIME_TYPES || isJson(name, mimeType) ||
        isSubtitleFile(name) || isMarkdown(name, mimeType) ||
        name.substringAfterLast('.', "").lowercase() in TEXT_EXTENSIONS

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
            ViewerOverflow(entry, viewModel, onDismiss, fileActionsEnabled, closeOnRename, preserveInputFocus,
                onOverlayVisibilityChange, menuItems)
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
    var menu by remember { mutableStateOf(false) }
    var menuFocusable by remember { mutableStateOf(true) }
    val inputMode = LocalInputModeManager.current
    var renaming by remember { mutableStateOf(false) }
    var properties by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var savingCopy by remember { mutableStateOf(false) }
    var editingMetadata by remember(entry.ref) { mutableStateOf(false) }
    var cleanShare by remember(entry.ref) { mutableStateOf(false) }
    var conversion by remember(entry.ref) { mutableStateOf<Boolean?>(null) }
    val metadata = remember(entry) { metadataFormat(entry) }
    val subtitle = remember(entry.name) { isSubtitleFile(entry.name) }
    val canConvert = remember(entry) { canConvertFile(entry) }
    val canReduce = remember(entry) { canConvertImage(entry) }
    val overlayOpen = menu || properties || renaming || deleting || savingCopy || editingMetadata || cleanShare || conversion != null
    DisposableEffect(overlayOpen) {
        onOverlayVisibilityChange(overlayOpen)
        onDispose { onOverlayVisibilityChange(false) }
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
            DropdownMenuItem(text = { Text("File info") },
                leadingIcon = { Icon(Icons.Outlined.Info, null) },
                onClick = { menu = false; properties = true })
            DropdownMenuItem(text = { Text("Rename") },
                leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                onClick = { menu = false; renaming = true })
            DropdownMenuItem(text = { Text("Share") },
                leadingIcon = { Icon(Icons.Outlined.Share, null) },
                onClick = { menu = false; viewModel.shareFromViewer(entry) })
            if (metadata != null) {
                DropdownMenuItem(text = { Text("Share without metadata") },
                    leadingIcon = { Icon(Icons.Outlined.Share, null) },
                    onClick = { menu = false; viewModel.requireArchivePassword(entry) { cleanShare = true } })
                DropdownMenuItem(text = { Text(if (metadata.photo != null) "Edit metadata" else "Clear metadata") },
                    leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                    onClick = { menu = false; viewModel.requireArchivePassword(entry) { editingMetadata = true } })
            }
            if (canConvert) {
                DropdownMenuItem(text = { Text(ExplorerAction.CONVERT_FILE.label) },
                    leadingIcon = { Icon(ExplorerAction.CONVERT_FILE.actionIcon, null) },
                    onClick = { menu = false; viewModel.requireArchivePassword(entry) { conversion = false } })
            }
            if (canReduce) {
                DropdownMenuItem(text = { Text(ExplorerAction.REDUCE_FILE_SIZE.label) },
                    leadingIcon = { Icon(ExplorerAction.REDUCE_FILE_SIZE.actionIcon, null) },
                    onClick = { menu = false; viewModel.requireArchivePassword(entry) { conversion = true } })
            }
            DropdownMenuItem(text = { Text("Delete") },
                leadingIcon = { Icon(Icons.Outlined.DeleteOutline, null) },
                onClick = { menu = false; deleting = true; viewModel.requestDelete(listOf(entry), viewer = true) })
        }
    }

    if (cleanShare) ShareWithoutMetadataDialog(listOf(entry), viewModel) { cleanShare = false }
    if (editingMetadata) MediaMetadataDialog(entry, viewModel) { editingMetadata = false }
    conversion?.let { FileConversionDialog(entry, it, viewModel) { conversion = null } }
    if (savingCopy) {
        val state by viewModel.state.collectAsState()
        SaveToFolderDialog(viewModel, entry.name, state.preferences.showHidden, state.session.skipVaultTransferWarning,
            onDismiss = { savingCopy = false }, failureMessage = "The subtitle could not be saved",
            sourceVault = entry.ref.provider.takeIf { entry.ref.isVaultEntry }, sourceRefs = listOf(entry.ref)) { folder, name, confirmed ->
            viewModel.files.saveSubtitleFile(entry, folder, name, confirmed)
        }
    }
    if (properties) PropertiesScreen(listOf(entry), viewModel) { properties = false }
    if (deleting) {
        val state by viewModel.state.collectAsState()
        if (state.deleteCheck != null) DeleteDialog(state, viewModel, onDismiss = { deleting = false },
            onDeleted = { deleting = false; onDismiss() })
    }
    if (renaming) {
        val state by viewModel.state.collectAsState()
        RenameDialog(entry, includeExtension = state.preferences.renameIncludesExtension,
            verifyByDefault = viewModel.operations.renameVerification(listOf(entry)),
            onRemember = { viewModel.setPreferences(viewModel.state.value.preferences.copy(renameIncludesExtension = it)) },
            onDismiss = { renaming = false }) { name, verify ->
            viewModel.operations.renameEntry(entry, name, verify)
            renaming = false
            if (closeOnRename) onDismiss()
        }
    }
}
