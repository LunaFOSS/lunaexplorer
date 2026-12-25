package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Compare
import androidx.compose.material.icons.outlined.DragHandle
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.outlined.FullscreenExit
import androidx.compose.material.icons.outlined.GridOff
import androidx.compose.material.icons.outlined.GridOn
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lunaexplorer.app.storage.decodePsdThumbnail
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.ExpectedReplacement
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.PsdBlendMode
import com.lunaexplorer.core.PsdDocument
import com.lunaexplorer.core.PsdLayer
import com.lunaexplorer.core.PsdRenderLimitException
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException

private const val PSD_PREVIEW_SIZE = 1600
private const val PSD_HISTORY_LIMIT = 40

private data class PsdSave(val operationId: String, val layers: List<PsdLayer>, val replacesOriginal: Boolean)
private data class PsdOverview(
    val image: ImageBitmap,
    val layers: List<PsdLayer>,
    val thumbnail: Boolean = false,
    val approximate: Boolean = false,
)
private class PsdViewerSession(
    val document: PsdDocument,
    val prepareComposite: suspend () -> Unit,
    val verifyUnchanged: suspend () -> Unit,
    val captureReplacement: suspend () -> ExpectedReplacement,
)

internal class PsdDraft(val document: PsdDocument) {
    private var history by mutableStateOf(listOf(document.layers))
    private var cursor by mutableIntStateOf(0)
    private var savedLayers by mutableStateOf(document.layers)
    private var renamingLayer: Int? = null
    var visibilityOverrides by mutableStateOf(emptyMap<Int, Boolean>())
        private set
    var opacityOverrides by mutableStateOf(emptyMap<Int, Int>())
        private set

    val layers: List<PsdLayer> get() = history[cursor]
    val canUndo: Boolean get() = cursor > 0
    val canRedo: Boolean get() = cursor < history.lastIndex
    val changed: Boolean get() = layers != document.layers && layers != savedLayers
    val canRename: Boolean get() = document.editable || document.canRenameLayers

    fun undo() {
        finishRename()
        if (canUndo) cursor--
    }

    fun redo() {
        finishRename()
        if (canRedo) cursor++
    }

    fun markSaved(revision: List<PsdLayer>) {
        savedLayers = revision
    }

    fun finishRename(id: Int? = null) {
        if (id == null || renamingLayer == id) renamingLayer = null
    }

    fun rename(id: Int, name: String) {
        val next = layers.map { if (it.id == id) it.copy(name = name) else it }
        if (next == layers) return
        val startingIndex = if (renamingLayer == id) cursor - 1 else cursor
        val previous = history.take(startingIndex + 1)
        val replacesPrevious = next == previous.last()
        history = if (replacesPrevious) previous else (previous + listOf(next)).takeLast(PSD_HISTORY_LIMIT + 1)
        cursor = history.lastIndex
        renamingLayer = id.takeUnless { replacesPrevious }
    }

    fun toggleVisibility(id: Int) {
        finishRename()
        if (document.editable) {
            commit(layers.map { if (it.id == id) it.copy(visible = !it.visible) else it })
        } else {
            val layer = layers.first { it.id == id }
            visibilityOverrides = if (id in visibilityOverrides) visibilityOverrides - id
                else visibilityOverrides + (id to !layer.visible)
        }
    }

    fun resetLayerPreview() {
        visibilityOverrides = emptyMap()
        opacityOverrides = emptyMap()
    }

    fun setOpacity(id: Int, value: Int) {
        if (document.editable) {
            commit(layers.map { if (it.id == id) it.copy(opacity = value) else it })
        } else if (id in document.opacityPreviewIds) {
            finishRename()
            val layer = layers.first { it.id == id }
            opacityOverrides = if (value == layer.opacity) opacityOverrides - id else opacityOverrides + (id to value)
        }
    }

    fun setBlendMode(id: Int, mode: PsdBlendMode) {
        if (mode !in document.blendModesFor(id)) return
        commit(layers.map { if (it.id == id) it.copy(blendMode = mode) else it })
    }

    fun moveLayer(id: Int, distance: Int) {
        val layer = layers.firstOrNull { it.id == id } ?: return
        val siblings = layers.filter { it.parentId == layer.parentId }
        val target = siblings.getOrNull(siblings.indexOf(layer) + distance) ?: return
        commit(document.moveLayer(layers, id, target.id))
    }

    private fun commit(next: List<PsdLayer>) {
        finishRename()
        if (next == layers) return
        history = (history.take(cursor + 1) + listOf(next)).takeLast(PSD_HISTORY_LIMIT + 1)
        cursor = history.lastIndex
    }
}

@Composable
internal fun PsdViewer(entry: Entry, viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    val vaultId = entry.ref.provider.takeIf { entry.ref.isVaultEntry }
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val locked = vaultId != null && vaultId !in unlocked
    val dismiss by rememberUpdatedState(onDismiss)
    val screenshots = LocalVaultScreenshots.current
    LaunchedEffect(locked) { if (locked) dismiss() }
    if (locked) return
    ProtectDialogOverview(vaultId != null && screenshots.block)

    var session by remember(entry.ref) { mutableStateOf<PsdViewerSession?>(null) }
    var failure by remember(entry.ref) { mutableStateOf<String?>(null) }
    LaunchedEffect(entry.ref) {
        try {
            viewModel.files.withPsdDocument(entry) { document, prepareComposite, verifyUnchanged, captureReplacement ->
                session = PsdViewerSession(document, prepareComposite, verifyUnchanged, captureReplacement)
                awaitCancellation()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ensureActive()
            failure = error.message ?: "This PSD could not be opened"
        } catch (_: OutOfMemoryError) {
            ensureActive()
            failure = "This PSD is too large to open"
        }
    }

    val opened = session
    val loaded = opened?.document
    val draft = remember(loaded) { loaded?.let(::PsdDraft) }
    var save by remember(loaded) { mutableStateOf<PsdSave?>(null) }
    var confirmExit by remember(loaded) { mutableStateOf(false) }
    var choosingDestination by remember(loaded) { mutableStateOf(false) }
    var showLayers by remember(loaded) { mutableStateOf(false) }
    var fullScreen by remember(loaded) { mutableStateOf(false) }
    var soloLayer by remember(loaded) { mutableStateOf<Int?>(null) }
    var pngExport by remember(loaded) { mutableStateOf<PsdOverview?>(null) }
    val browser by viewModel.state.collectAsState()
    val pending = save
    val saveStatus = pending?.let { copy -> browser.operations.firstOrNull { it.id == copy.operationId }?.status }
    LaunchedEffect(pending, saveStatus) {
        if (saveStatus == "SUCCEEDED") {
            draft?.markSaved(pending.layers)
            if (pending.replacesOriginal) dismiss()
        }
        if (saveStatus != null && saveStatus != "QUEUED" && saveStatus != "RUNNING") save = null
    }
    val changed = draft?.changed == true
    val overrides = draft?.visibilityOverrides.orEmpty()
    val opacityOverrides = draft?.opacityOverrides.orEmpty()
    val resetPreviewLabel = when {
        overrides.isNotEmpty() && opacityOverrides.isNotEmpty() -> "Reset layer preview"
        opacityOverrides.isNotEmpty() -> "Reset opacity"
        overrides.isNotEmpty() -> "Reset visibility"
        else -> null
    }
    val originalNames = remember(loaded) { loaded?.layers.orEmpty().associate { it.id to it.name } }
    val editedLayers = draft?.layers
    val workingLayers = remember(editedLayers, overrides, opacityOverrides) {
        editedLayers?.map { layer -> layer.copy(name = originalNames.getValue(layer.id), visible = overrides[layer.id] ?: layer.visible,
            opacity = opacityOverrides[layer.id] ?: layer.opacity) }
    }
    val solo = remember(loaded, workingLayers) {
        if (loaded == null || workingLayers == null) null else PsdSolo(workingLayers,
            if (loaded.editable) originalNames.keys else loaded.visibilityPreviewIds)
    }
    val isolated = remember(solo, soloLayer) { soloLayer?.let { solo?.isolate(it) } }
    LaunchedEffect(soloLayer, isolated) { if (soloLayer != null && isolated == null) soloLayer = null }
    val currentLayers = isolated ?: workingLayers
    var compareOriginal by remember(loaded, currentLayers) { mutableStateOf(false) }
    val canCompare = loaded != null && currentLayers != loaded.layers
    val showingOriginal = canCompare && compareOriginal
    val requestedLayers = if (showingOriginal) loaded?.layers else currentLayers
    val preview = rememberPsdPreview(loaded, requestedLayers)
    val exportable = preview.overview?.takeIf { !it.thumbnail && it.layers == requestedLayers && preview.failure == null }
    val mode = when {
        showingOriginal -> "Original"
        isolated != null -> editedLayers?.find { it.id == soloLayer }?.name?.takeIf { it.isNotEmpty() }?.let { "Solo · $it" } ?: "Solo"
        resetPreviewLabel != null -> "Layer preview"
        else -> null
    }
    fun requestClose() {
        when {
            fullScreen -> fullScreen = false
            changed -> confirmExit = true
            else -> dismiss()
        }
    }

    Dialog(onDismissRequest = ::requestClose, properties = DialogProperties(usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false, securePolicy = screenshots.dialog(vaultId))) {
        PrivateVaultContent(vaultId != null) {
            SystemBars(shown = !fullScreen)
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
                    val focus = LocalFocusManager.current
                    if (vaultId != null) VaultViewerLabel(vaultId)
                    val details = loaded?.let {
                        val mode = when {
                            it.editable -> ""
                            it.canRenameLayers -> " · Rename only"
                            else -> " · Read-only"
                        }
                        "${it.width} × ${it.height}$mode"
                    }
                    if (!fullScreen) ViewerBar(entry.name, ::requestClose, entry = entry, viewModel = viewModel,
                        subtitle = details, fileActionsEnabled = !changed && save == null, closeOnRename = true) {
                        if (loaded?.layers?.isNotEmpty() == true) {
                            TextButton(onClick = {
                                focus.clearFocus()
                                draft?.finishRename()
                                showLayers = !showLayers
                            }, modifier = Modifier.semantics { stateDescription = if (showLayers) "Open" else "Closed" },
                                colors = ButtonDefaults.textButtonColors(containerColor = if (showLayers)
                                    MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)) { Text("Layers") }
                        }
                        if (draft?.canRename == true) {
                            ToolIcon(Icons.Outlined.Save, "Save a copy", enabled = changed && save == null) {
                                focus.clearFocus()
                                draft.finishRename()
                                choosingDestination = true
                            }
                        }
                    }
                    if (!fullScreen && draft != null) {
                        Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (draft.canRename) {
                                    ToolIcon(Icons.AutoMirrored.Outlined.Undo, "Undo", enabled = draft.canUndo) {
                                        focus.clearFocus()
                                        compareOriginal = false
                                        draft.undo()
                                    }
                                    ToolIcon(Icons.AutoMirrored.Outlined.Redo, "Redo", enabled = draft.canRedo) {
                                        focus.clearFocus()
                                        compareOriginal = false
                                        draft.redo()
                                    }
                                }
                                Box(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                                    if (mode != null) Text(mode, style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (isolated != null) ToolIcon(Icons.Outlined.Restore, "Clear solo preview") { soloLayer = null }
                                else if (resetPreviewLabel != null) ToolIcon(Icons.Outlined.Restore, resetPreviewLabel) {
                                    compareOriginal = false
                                    draft.resetLayerPreview()
                                }
                                if (canCompare) ToolIcon(Icons.Outlined.Compare,
                                    if (showingOriginal) "Show current preview" else "Compare with original") {
                                    focus.clearFocus()
                                    draft.finishRename()
                                    compareOriginal = !showingOriginal
                                }
                                ToolIcon(Icons.Outlined.FileDownload, "Export PNG", enabled = exportable != null && save == null) {
                                    focus.clearFocus()
                                    draft.finishRename()
                                    pngExport = exportable
                                }
                            }
                        }
                    }
                    when {
                        opened != null && draft != null && requestedLayers != null -> PsdCanvas(opened, draft, entry.name, showLayers,
                            preview, requestedLayers, soloLayer, { solo?.isolate(it) != null }, { layer ->
                                compareOriginal = false
                                soloLayer = layer
                            }, mode, fullScreen, {
                                focus.clearFocus()
                                draft.finishRename()
                                fullScreen = !fullScreen
                            }, Modifier.weight(1f), loadingDetail = pngExport == null && !choosingDestination)
                        failure != null -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                            Text(requireNotNull(failure), Modifier.padding(24.dp))
                        }
                        else -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }
                    Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.ime.union(WindowInsets.navigationBars)))
                }
            }
            if (confirmExit) {
                AlertDialog(onDismissRequest = { confirmExit = false }, title = { Text("Discard changes?") },
                    properties = DialogProperties(securePolicy = screenshots.dialog(vaultId)),
                    confirmButton = { TextButton(onClick = dismiss) { Text("Discard") } },
                    dismissButton = { TextButton(onClick = { confirmExit = false }) { Text("Cancel") } })
            }
            if (choosingDestination && opened != null && draft != null) {
                val extension = if (opened.document.largeDocument) "psb" else "psd"
                suspend fun saveLayered(folder: NodeRef, name: String, confirmed: Boolean, expected: ExpectedReplacement?): String {
                    val revision = draft.layers
                    val operationId = try {
                        viewModel.files.saveEditedPhoto(entry, folder, name, "image/vnd.adobe.photoshop", confirmed,
                            expectedReplacement = expected) { output, checkCancelled ->
                            opened.verifyUnchanged()
                            opened.document.write(revision, output, checkCancelled)
                            opened.verifyUnchanged()
                        }
                    } catch (_: OutOfMemoryError) {
                        currentCoroutineContext().ensureActive()
                        throw IOException("The edited PSD is too large to save")
                    }
                    save = PsdSave(operationId, revision, replacesOriginal = expected != null)
                    return operationId
                }
                val overwrite = if (entry.name.endsWith(".$extension", ignoreCase = true)) {
                    DestinationOverwrite(entry, revision = opened.captureReplacement) { folder, expected ->
                        saveLayered(folder, entry.name, false, expected)
                    }
                } else null
                SaveToFolderDialog(viewModel, entry.name.substringBeforeLast('.', entry.name) + "-edited.$extension",
                    browser.preferences.showHidden, browser.session.skipVaultTransferWarning,
                    onDismiss = { choosingDestination = false }, failureMessage = "The PSD could not be saved", sourceVault = vaultId,
                    sourceRefs = listOf(entry.ref), overwrite = overwrite) { folder, name, confirmed ->
                    saveLayered(folder, name, confirmed, null)
                }
            }
            val png = pngExport
            if (png != null && opened != null) {
                val suffix = if (png.approximate) "-preview.png" else ".png"
                var progress by remember(png) { mutableIntStateOf(-1) }
                SaveToFolderDialog(viewModel, entry.name.substringBeforeLast('.', entry.name) + suffix,
                    browser.preferences.showHidden, browser.session.skipVaultTransferWarning,
                    onDismiss = { pngExport = null }, failureMessage = "The PNG could not be exported", sourceVault = vaultId,
                    sourceRefs = listOf(entry.ref), savingIndicator = {
                        if (progress in 0..99) {
                            Text("Rendering PNG · $progress%", style = MaterialTheme.typography.bodySmall)
                            LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                        } else LinearProgressIndicator(Modifier.fillMaxWidth())
                    }) { folder, name, confirmed ->
                    progress = -1
                    if (png.layers == opened.document.layers) opened.prepareComposite()
                    try {
                        viewModel.files.saveEditedPhoto(entry, folder, name, "image/png", confirmed) { output, checkCancelled ->
                            opened.verifyUnchanged()
                            writePsdPng(opened.document, png.layers, png.approximate, output, checkCancelled) { progress = it }
                            opened.verifyUnchanged()
                        }
                    } catch (_: OutOfMemoryError) {
                        currentCoroutineContext().ensureActive()
                        throw IOException("The PNG is too large to export")
                    }
                }
            }
        }
    }
}

private class PsdPreviewState {
    var overview by mutableStateOf<PsdOverview?>(null)
    var failure by mutableStateOf<String?>(null)
    var original: PsdOverview? = null
    var edited: PsdOverview? = null
}

@Composable
private fun rememberPsdPreview(document: PsdDocument?, layers: List<PsdLayer>?): PsdPreviewState {
    val preview = remember(document) { PsdPreviewState() }
    LaunchedEffect(document, layers) {
        if (document == null || layers == null) return@LaunchedEffect
        preview.failure = null
        val original = layers == document.layers
        val cached = if (original) preview.original else preview.edited?.takeIf { it.layers == layers }
        try {
            val frame = cached ?: renderPsd(document, layers)
            ensureActive()
            if (frame != null) {
                if (original) preview.original = frame else preview.edited = frame
                preview.overview = frame
            } else preview.failure = "This PSD has no supported preview"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ensureActive()
            preview.failure = "This PSD preview could not be decoded"
        } catch (_: OutOfMemoryError) {
            ensureActive()
            preview.failure = "This PSD is too large to preview"
        }
    }
    return preview
}

@Composable
private fun PsdCanvas(session: PsdViewerSession, draft: PsdDraft, name: String, showLayers: Boolean,
    state: PsdPreviewState, visualLayers: List<PsdLayer>, soloLayer: Int?, canSolo: (Int) -> Boolean,
    onSolo: (Int?) -> Unit, mode: String?, fullScreen: Boolean, onToggleFullScreen: () -> Unit, modifier: Modifier,
    loadingDetail: Boolean) {
    val document = session.document
    val panelState = rememberPsdLayersPanelState(document)
    var panelFraction by remember(document) { mutableFloatStateOf(0.55f) }

    val shown = state.overview
    val failure = state.failure
    val refreshing = shown?.layers != visualLayers && failure == null
    val displayedLayers = shown?.takeIf { loadingDetail && !refreshing && !it.thumbnail }?.layers
    var detailFailure by remember(session, displayedLayers) { mutableStateOf<ZoomImageFailure?>(null) }
    val detail = remember(session, displayedLayers) {
        if (displayedLayers == null) return@remember null
        ZoomImageDetail(IntSize(document.width, document.height), onFailure = { detailFailure = it },
            isRenderLimit = { it is PsdRenderLimitException }) { area, sample ->
            if (displayedLayers == document.layers) session.prepareComposite()
            withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
                document.renderRegion(area.left, area.top, area.width, area.height, displayedLayers, sample, context::ensureActive)
                    ?.let { image -> Bitmap.createBitmap(image.argb, image.width, image.height, Bitmap.Config.ARGB_8888).asImageBitmap() }
            }
        }
    }
    val preview = remember(document) {
        movableContentOf<@Composable () -> Unit> { content -> content() }
    }
    val previewStatus = failure ?: when {
        shown?.thumbnail == true -> "Embedded thumbnail"
        detailFailure == ZoomImageFailure.MEMORY -> "Not enough memory for full resolution"
        detailFailure == ZoomImageFailure.LIMIT -> "Full-resolution preview exceeds render limits"
        detailFailure == ZoomImageFailure.UNAVAILABLE -> "Full-resolution preview unavailable"
        shown?.approximate == true && mode != "Layer preview" -> "Layer preview"
        else -> null
    }
    val drawPreview: @Composable (Modifier) -> Unit = { space ->
        preview {
            PsdPreviewPane(name, document, shown, detail, previewStatus,
                fullScreen, onToggleFullScreen, refreshing, space)
        }
    }
    val panel: @Composable (Modifier) -> Unit = { space ->
        PsdLayersPanel(draft, panelState, soloLayer, canSolo, onSolo, space)
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val height = constraints.maxHeight.coerceAtLeast(1).toFloat()
        when {
            fullScreen || !showLayers -> drawPreview(Modifier.fillMaxSize())
            maxWidth >= 600.dp -> Row(Modifier.fillMaxSize()) {
                drawPreview(Modifier.weight(1f).fillMaxHeight())
                VerticalDivider()
                panel(Modifier.widthIn(max = 360.dp).fillMaxWidth(.42f).fillMaxHeight())
            }
            else -> Column(Modifier.fillMaxSize()) {
                val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
                val minimum = 0.30f
                val maximum = 0.80f
                val fraction = if (keyboard) maxOf(panelFraction, 0.70f) else panelFraction
                val resize = rememberDraggableState { delta ->
                    panelFraction = (panelFraction - delta / height).coerceIn(minimum, maximum)
                }
                drawPreview(Modifier.weight(1f - fraction).fillMaxWidth())
                HorizontalDivider()
                Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                    Box(Modifier.fillMaxWidth().height(24.dp).draggable(resize, Orientation.Vertical, enabled = !keyboard)
                        .semantics {
                            contentDescription = "Layer panel size"
                            progressBarRangeInfo = ProgressBarRangeInfo(fraction, minimum..maximum)
                            if (!keyboard) setProgress { value ->
                                panelFraction = value.coerceIn(minimum, maximum)
                                true
                            }
                        }, contentAlignment = Alignment.Center) {
                        Icon(Icons.Outlined.DragHandle, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                panel(Modifier.weight(fraction).fillMaxWidth())
            }
        }
    }
}

@Composable
private fun PsdPreviewPane(name: String, document: PsdDocument, shown: PsdOverview?, detail: ZoomImageDetail?,
    status: String?, fullScreen: Boolean, onToggleFullScreen: () -> Unit, refreshing: Boolean, modifier: Modifier) {
    var showGrid by remember(document) { mutableStateOf(true) }
    var controls by remember(fullScreen) { mutableStateOf(true) }
    Box(modifier.clipToBounds().background(MaterialTheme.colorScheme.surfaceContainerLow), contentAlignment = Alignment.Center) {
        if (shown == null) {
            if (status == null) CircularProgressIndicator() else Text(status, Modifier.padding(24.dp))
            return@Box
        }
        val tile = with(LocalDensity.current) { 8.dp.roundToPx().coerceAtLeast(1) }
        val light = MaterialTheme.colorScheme.surfaceContainerLow.toArgb()
        val dark = MaterialTheme.colorScheme.surfaceContainerHighest.toArgb()
        val grid = remember(tile, light, dark) {
            val edge = tile * 2
            val colors = IntArray(edge * edge) { index ->
                if (index / edge / tile == index % edge / tile) light else dark
            }
            val bitmap = Bitmap.createBitmap(colors, edge, edge, Bitmap.Config.ARGB_8888).asImageBitmap()
            ShaderBrush(ImageShader(bitmap, TileMode.Repeated, TileMode.Repeated))
        }
        ZoomableImage(remember(shown.image) { BitmapPainter(shown.image) }, name, document, detail = detail,
            showZoomControls = controls, imageBackground = grid.takeIf { showGrid },
            onTap = { if (fullScreen) controls = !controls })
        if (refreshing) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))
        if (!controls) return@Box
        val top = if (fullScreen) Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)) else Modifier
        FilledTonalIconButton(onClick = onToggleFullScreen, modifier = top.align(Alignment.TopEnd).padding(8.dp)) {
            if (fullScreen) Icon(Icons.Outlined.FullscreenExit, "Exit full screen")
            else Icon(Icons.Outlined.Fullscreen, "Full screen")
        }
        Surface(Modifier.align(Alignment.BottomStart).padding(8.dp), shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceContainerHigh, tonalElevation = 2.dp) {
            ToolIcon(if (showGrid) Icons.Outlined.GridOn else Icons.Outlined.GridOff,
                if (showGrid) "Hide transparency grid" else "Show transparency grid") { showGrid = !showGrid }
        }
        if (status != null) {
            Surface(top.align(Alignment.TopStart).padding(start = 8.dp, top = 8.dp, end = 64.dp), shape = MaterialTheme.shapes.small) {
                Text(status, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

private suspend fun renderPsd(document: PsdDocument, layers: List<PsdLayer>): PsdOverview? = withContext(Dispatchers.IO) {
    val context = currentCoroutineContext()
    val original = layers == document.layers
    val rendered = try {
        document.render(layers, PSD_PREVIEW_SIZE, context::ensureActive)
    } catch (error: IOException) {
        if (!original) throw error
        return@withContext renderPsdThumbnail(document, layers) ?: throw error
    }
    context.ensureActive()
    if (rendered != null) {
        val image = Bitmap.createBitmap(rendered.argb, rendered.width, rendered.height, Bitmap.Config.ARGB_8888)
        PsdOverview(image.asImageBitmap(), layers, approximate = rendered.approximate)
    } else if (original) renderPsdThumbnail(document, layers) else null
}

private fun renderPsdThumbnail(document: PsdDocument, layers: List<PsdLayer>): PsdOverview? =
    document.thumbnailJpeg?.let { jpeg -> decodePsdThumbnail(jpeg, PSD_PREVIEW_SIZE) }
        ?.let { PsdOverview(it.asImageBitmap(), layers, thumbnail = true) }
