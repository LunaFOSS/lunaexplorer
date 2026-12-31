package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.RotateLeft
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Crop
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.lunaexplorer.app.storage.ViewerInput
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.ExpectedReplacement
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class PhotoAdjustment(val label: String, val range: ClosedFloatingPointRange<Float>) {
    BRIGHTNESS("Brightness", -0.5f..0.5f),
    CONTRAST("Contrast", 0.5f..1.5f),
    SATURATION("Saturation", 0f..2f);

    fun value(edits: PhotoEdits): Float = when (this) {
        BRIGHTNESS -> edits.brightness
        CONTRAST -> edits.contrast
        SATURATION -> edits.saturation
    }

    fun withValue(edits: PhotoEdits, value: Float): PhotoEdits = when (this) {
        BRIGHTNESS -> edits.copy(brightness = value)
        CONTRAST -> edits.copy(contrast = value)
        SATURATION -> edits.copy(saturation = value)
    }
}

private enum class PhotoTool(val label: String) {
    TRANSFORM("Transform"), ADJUST("Adjust"), DRAW("Draw"), TEXT("Text"),
}

private data class PhotoSave(val operationId: String, val edits: PhotoEdits, val replacedDirectInput: Boolean)
private data class PhotoPreviewFrame(val edits: PhotoEdits, val bitmap: Bitmap)

internal suspend fun BrowserFiles.directPhotoRevision(entry: Entry, input: ViewerInput): Pair<Entry, ExpectedReplacement> =
    withContext(Dispatchers.IO) {
        require(!input.temporary && !entry.ref.isVaultEntry)
        input.checkUnchanged()
        // MediaStore listings only carry whole seconds.
        val original = currentEntry(entry.ref)
        val revision = captureOriginalReplacement(original, input.file::inputStream)
        input.checkUnchanged()
        original to revision
    }

@Composable
internal fun PhotoEditor(entry: Entry, viewModel: BrowserViewModel, onClose: () -> Unit) {
    val initial = remember { PhotoEdits() }
    var history by remember { mutableStateOf(listOf(initial)) }
    var cursor by remember { mutableIntStateOf(0) }
    val edits = history[cursor]
    var saved by remember { mutableStateOf(initial) }
    var trial by remember { mutableStateOf<PhotoEdits?>(null) }
    var crop by remember { mutableStateOf<PhotoCrop?>(null) }
    var tool by remember { mutableStateOf(PhotoTool.TRANSFORM) }
    var adjustment by remember { mutableStateOf(PhotoAdjustment.BRIGHTNESS) }
    var brush by remember { mutableStateOf(PhotoBrush()) }
    var selectedTextId by remember { mutableStateOf<Int?>(null) }
    var nextTextId by remember { mutableIntStateOf(0) }
    var textDraft by remember { mutableStateOf<PhotoText?>(null) }
    var visibleTextAnchor by remember { mutableStateOf<Offset?>(null) }
    var source by remember { mutableStateOf<PhotoSource?>(null) }
    var directInput by remember(entry.ref) { mutableStateOf<ViewerInput?>(null) }
    var originalEntry by remember(entry.ref) { mutableStateOf(entry) }
    var originalRevision by remember(entry.ref) { mutableStateOf<(suspend () -> ExpectedReplacement)?>(null) }
    var loadFailure by remember { mutableStateOf<String?>(null) }
    var discard by remember { mutableStateOf(false) }
    var showFormats by remember { mutableStateOf(false) }
    var format by remember { mutableStateOf<PhotoFormat?>(null) }
    var saving by remember { mutableStateOf<PhotoSave?>(null) }
    val browser by viewModel.state.collectAsState()
    val saveStatus = saving?.let { copy -> browser.operations.firstOrNull { it.id == copy.operationId }?.status }
    LaunchedEffect(saveStatus) {
        if (saveStatus == "SUCCEEDED") saving?.let { copy ->
            saved = copy.edits
            if (copy.replacedDirectInput) {
                directInput = null
                originalRevision = null
            }
        }
        if (saveStatus != null && saveStatus !in setOf("QUEUED", "RUNNING")) saving = null
    }
    val vaultId = entry.ref.provider.takeIf { entry.ref.isVaultEntry }
    val vaults by viewModel.unlockedFileVaults.collectAsState()
    val locked = vaultId != null && vaultId !in vaults
    LaunchedEffect(locked) { if (locked) onClose() }
    if (locked) return

    fun apply(next: PhotoEdits) {
        trial = null
        if (next == edits) return
        history = (history.take(cursor + 1) + next).takeLast(40)
        cursor = history.lastIndex
    }

    val selectedText = edits.texts.firstOrNull { it.id == selectedTextId } ?: edits.texts.lastOrNull()
    fun applyText(text: PhotoText) {
        val texts = edits.texts
        val updated = if (texts.any { it.id == text.id }) texts.map { if (it.id == text.id) text else it } else texts + text
        selectedTextId = text.id
        apply(edits.copy(texts = updated))
    }

    val close = {
        when {
            crop != null -> crop = null
            (trial ?: edits) != saved -> discard = true
            else -> onClose()
        }
    }
    BackHandler(onBack = close)
    val originalFormat = when (entry.name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> PhotoFormat.JPEG
        "png" -> PhotoFormat.PNG
        else -> null
    }
    LaunchedEffect(entry.ref) {
        var input: ViewerInput? = null
        var opened: PhotoSource? = null
        try {
            if (vaultId != null) {
                val bytes = viewModel.files.readBytes(entry, MAX_PHOTO_BYTES, budgetNetwork = true).getOrThrow()
                try {
                    withContext(Dispatchers.Default) {
                        if (originalFormat != null) {
                            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
                            val expected = ExpectedReplacement(entry.ref, entry.modified, entry.version, bytes.size.toLong(), digest)
                            originalRevision = { expected }
                        }
                        opened = openPhotoSource(bytes, retainDetail = true)
                    }
                }
                finally { if (opened?.holdsEncodedBytes != true) bytes.fill(0) }
            } else {
                val openedFile = viewModel.files.photoInput(entry)
                input = openedFile
                val file = openedFile.file
                val revision = if (originalFormat != null && !openedFile.temporary) {
                    val (live, expected) = viewModel.files.directPhotoRevision(entry, openedFile)
                    originalEntry = live
                    expected
                } else null
                withContext(Dispatchers.IO) {
                    opened = openPhotoSource(file)
                    openedFile.checkUnchanged()
                }
                directInput = openedFile.takeUnless { it.temporary }
                originalRevision = if (originalFormat == null) null else ({
                    revision ?: viewModel.files.captureOriginalReplacement(entry, file::inputStream)
                })
            }
            source = opened
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ensureActive()
            loadFailure = failure.message ?: "This image could not be decoded"
        } catch (_: OutOfMemoryError) {
            loadFailure = "This image is too large to edit"
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                try { opened?.close() } finally { input?.close() }
            }
        }
    }

    val photo = source
    val cropSelection = crop
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))) {
        val displaySize = photo?.displaySize(edits)
        ViewerBar("Edit photo", close, subtitle = displaySize?.let { "${it.width} × ${it.height}" }) {
            if (photo != null && cropSelection == null) {
                ToolIcon(Icons.AutoMirrored.Outlined.Undo, "Undo", enabled = cursor > 0) { trial = null; cursor-- }
                ToolIcon(Icons.AutoMirrored.Outlined.Redo, "Redo", enabled = cursor < history.lastIndex) { trial = null; cursor++ }
                Box {
                    ToolIcon(Icons.Outlined.Save, "Save a copy", enabled = edits != saved && trial == null && saving == null) { showFormats = true }
                    FastDropdownMenu(expanded = showFormats, onDismissRequest = { showFormats = false }) {
                        for (choice in PhotoFormat.entries) {
                            val export = photo.exportSize(edits, choice)
                            val label = if (photo.reduced) "${choice.name} · ${export.width} × ${export.height}" else choice.name
                            DropdownMenuItem(text = { Text(label) }, onClick = { showFormats = false; format = choice })
                        }
                    }
                }
            }
        }
        val previewArea = Modifier.fillMaxWidth().weight(1f).background(Color.Black)
        when {
            photo != null -> PhotoPreview(photo, trial ?: edits, cropSelection, previewArea,
                brush = brush.takeIf { tool == PhotoTool.DRAW && cropSelection == null },
                onStroke = { apply(edits.copy(strokes = edits.strokes + it)) },
                textToMove = selectedText.takeIf { tool == PhotoTool.TEXT && cropSelection == null },
                onMoveText = { position -> selectedText?.let { applyText(it.copy(position = position)) } },
                onVisibleCenter = if (tool == PhotoTool.TEXT) ({ visibleTextAnchor = it }) else null,
                onCrop = { crop = it })
            else -> Box(previewArea, contentAlignment = Alignment.Center) {
                val failure = loadFailure
                if (failure == null) CircularProgressIndicator()
                else Text(failure, Modifier.padding(24.dp), color = Color.White)
            }
        }
        if (photo != null) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                Column {
                    if (cropSelection != null) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            TextButton(onClick = { crop = null }) { Text("Cancel") }
                            TextButton(onClick = { crop = PhotoCrop.Full }) { Text("Reset crop") }
                            TextButton(onClick = { apply(edits.copy(crop = cropSelection)); crop = null }) { Text("Apply") }
                        }
                    } else {
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                            PhotoTool.entries.forEachIndexed { index, option ->
                                SegmentedButton(selected = tool == option, onClick = {
                                    trial = null
                                    if (tool != option) visibleTextAnchor = null
                                    tool = option
                                },
                                    shape = SegmentedButtonDefaults.itemShape(index, PhotoTool.entries.size),
                                    label = { Text(option.label) })
                            }
                        }
                        when (tool) {
                            PhotoTool.TRANSFORM -> Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                                .padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                ToolIcon(Icons.Outlined.Crop, "Crop") { trial = null; crop = edits.crop }
                                ToolIcon(Icons.AutoMirrored.Outlined.RotateLeft, "Rotate left") { apply(edits.rotate(false)) }
                                ToolIcon(Icons.AutoMirrored.Outlined.RotateRight, "Rotate right") { apply(edits.rotate()) }
                                TextButton(onClick = { apply(edits.flipHorizontal()) }) { Text("Flip horizontal") }
                                TextButton(onClick = { apply(edits.flipVertical()) }) { Text("Flip vertical") }
                                TextButton(onClick = { apply(initial) }, enabled = edits != initial) { Text("Reset") }
                            }
                            PhotoTool.ADJUST -> {
                                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    for (option in PhotoAdjustment.entries) {
                                        FilterChip(adjustment == option, onClick = { trial = null; adjustment = option },
                                            label = { Text(option.label) })
                                    }
                                }
                                val selected = adjustment
                                val value = selected.value(trial ?: edits)
                                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Slider(value, onValueChange = { trial = selected.withValue(edits, it) },
                                        valueRange = selected.range, modifier = Modifier.weight(1f),
                                        onValueChangeFinished = { trial?.let(::apply) })
                                    TextButton(onClick = { apply(selected.withValue(edits, selected.value(initial))) }) {
                                        Text("${(value * 100).roundToInt()}%")
                                    }
                                }
                            }
                            PhotoTool.DRAW -> PhotoDrawTools(brush, minOf(photo.size.width, photo.size.height), edits.strokes.isNotEmpty(),
                                onBrush = { brush = it }, onClear = { apply(edits.copy(strokes = emptyList())) })
                            PhotoTool.TEXT -> PhotoTextTools(edits.texts, selectedText,
                                onSelect = { selectedTextId = it },
                                onEdit = { current ->
                                    textDraft = current ?: PhotoText(nextTextId++, "", visibleTextAnchor ?: photo.textAnchor(edits),
                                        turns = edits.turns, mirrored = edits.mirrored)
                                },
                                onRemove = { id -> apply(edits.copy(texts = edits.texts.filterNot { it.id == id })) })
                        }
                    }
                }
            }
        }
    }
    val draft = textDraft
    if (draft != null && photo != null) {
        PhotoTextDialog(draft, minOf(photo.size.width, photo.size.height), vaultId,
            onApply = { applyText(it); textDraft = null }, onDismiss = { textDraft = null })
    }
    if (discard) {
        AlertDialog(onDismissRequest = { discard = false },
            properties = DialogProperties(securePolicy = LocalVaultScreenshots.current.dialog(vaultId)),
            title = { Text("Discard edits?") },
            confirmButton = { TextButton(onClick = onClose) { Text("Discard") } },
            dismissButton = { TextButton(onClick = { discard = false }) { Text("Keep editing") } },
        )
    }
    val output = format
    if (output != null && photo != null) {
        val name = entry.name.substringBeforeLast('.') + "-edited." + output.extension
        suspend fun save(folder: NodeRef, chosen: String, confirmed: Boolean, expected: ExpectedReplacement? = null): String {
            val input = directInput
            val replacing = input != null && expected != null
            val operationId = try {
                viewModel.files.saveEditedPhoto(originalEntry, folder, chosen, output.mimeType, confirmed, expected) { stream, checkCancelled ->
                    input?.checkUnchanged()
                    if (replacing) photo.prepareOverwrite()
                    photo.encode(edits, output, stream, checkCancelled)
                    input?.checkUnchanged()
                }
            } catch (_: OutOfMemoryError) {
                currentCoroutineContext().ensureActive()
                throw IOException("This image is too large to save")
            }
            saving = PhotoSave(operationId, edits, replacing)
            return operationId
        }
        val overwrite = originalRevision?.takeIf { output == originalFormat }?.let { revision ->
            DestinationOverwrite(originalEntry, revision) { folder, expected ->
                save(folder, originalEntry.name, confirmed = false, expected = expected)
            }
        }
        SaveToFolderDialog(viewModel, name, browser.preferences.showHidden, browser.session.skipVaultTransferWarning,
            onDismiss = { format = null }, failureMessage = "This image could not be saved", sourceVault = vaultId,
            sourceRefs = listOf(entry.ref), overwrite = overwrite) { folder, chosen, confirmed ->
            save(folder, chosen, confirmed)
        }
    }
}

@Composable
private fun PhotoPreview(source: PhotoSource, edits: PhotoEdits, crop: PhotoCrop?, modifier: Modifier,
    brush: PhotoBrush?, onStroke: (PhotoStroke) -> Unit, textToMove: PhotoText?, onMoveText: (Offset) -> Unit,
    onVisibleCenter: ((Offset) -> Unit)?, onCrop: (PhotoCrop) -> Unit) {
    val displayedEdits = edits.copy(crop = if (crop == null) edits.crop else PhotoCrop.Full, strokes = emptyList(), texts = emptyList())
    var preview by remember(source) { mutableStateOf<PhotoPreviewFrame?>(null) }
    var failed by remember(source) { mutableStateOf(false) }
    LaunchedEffect(source, displayedEdits) {
        try {
            val bitmap = withContext(Dispatchers.Default) { renderPhoto(source.preview, displayedEdits, maxSide = 1200) }
            preview = PhotoPreviewFrame(displayedEdits, bitmap)
            failed = false
        } catch (_: OutOfMemoryError) {
            ensureActive()
            failed = true
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        val frame = preview
        if (failed) {
            Text("This image is too large to preview", color = Color.White)
        } else if (frame != null) {
            val picture = remember(frame.bitmap) { BitmapPainter(frame.bitmap.asImageBitmap()) }
            val detail = remember(source, frame.edits) {
                val size = source.displaySize(frame.edits)
                ZoomImageDetail(IntSize(size.width, size.height)) { area, sample ->
                    withContext(Dispatchers.IO) {
                        val context = currentCoroutineContext()
                        source.renderRegion(frame.edits, Rect(area.left, area.top, area.right, area.bottom),
                            sample, context::ensureActive).asImageBitmap()
                    }
                }
            }
            val subject = remember(source, frame.edits.turns, frame.edits.mirrored, frame.edits.crop, crop != null) { Any() }
            val hasMarkup = brush != null || edits.strokes.isNotEmpty() || edits.texts.isNotEmpty()
            ZoomableImage(picture, "Photo preview", subject, detail = detail,
                panWithOneFinger = crop == null && brush == null && textToMove == null,
                showZoomControls = crop == null,
                overlay = if (frame.edits == displayedEdits && (crop != null || hasMarkup || onVisibleCenter != null)) { viewport ->
                    if (onVisibleCenter != null && !viewport.image.isEmpty) {
                        val image = viewport.image
                        val x = (maxOf(image.left, 0f) + minOf(image.right, viewport.bounds.width.toFloat())) * .5f
                        val y = (maxOf(image.top, 0f) + minOf(image.bottom, viewport.bounds.height.toFloat())) * .5f
                        SideEffect {
                            onVisibleCenter(source.textAnchor(displayedEdits,
                                Offset((x - image.left) / image.width, (y - image.top) / image.height)))
                        }
                    }
                    if (hasMarkup) {
                        PhotoDrawingLayer(viewport, source.size, detail.size, displayedEdits, edits.strokes, brush, onStroke,
                            texts = edits.texts, textToMove = textToMove, onMoveText = onMoveText)
                    }
                    if (crop != null) CropHandles(crop, viewport, detail.size, onCrop)
                } else null)
        }
    }
}

private fun PhotoSource.textAnchor(edits: PhotoEdits, point: Offset = Offset(.5f, .5f)): Offset {
    val output = displaySize(edits)
    val anchor = floatArrayOf(point.x * output.width, point.y * output.height)
    val inverse = Matrix()
    check(photoDrawingTransform(size, edits).invert(inverse))
    inverse.mapPoints(anchor)
    return Offset((anchor[0] / size.width).coerceIn(0f, 1f), (anchor[1] / size.height).coerceIn(0f, 1f))
}

@Composable
internal fun CropHandles(crop: PhotoCrop, viewport: ZoomImageViewport, photoSize: IntSize,
    onChange: (PhotoCrop) -> Unit, enabled: Boolean = true) {
    val current by rememberUpdatedState(crop)
    val image by rememberUpdatedState(viewport.image)
    val changed by rememberUpdatedState(onChange)
    Canvas(Modifier.fillMaxSize().pointerInput(photoSize, enabled) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val bounds = image
            if (bounds.isEmpty) return@awaitEachGesture
            var drag = current
            val x = (down.position.x - bounds.left) / bounds.width
            val y = (down.position.y - bounds.top) / bounds.height
            val touch = 24.dp.toPx()
            val xRadius = minOf(touch / bounds.width, (drag.right - drag.left) / 3)
            val yRadius = minOf(touch / bounds.height, (drag.bottom - drag.top) / 3)
            val active = x in (drag.left - xRadius)..(drag.right + xRadius) &&
                y in (drag.top - yRadius)..(drag.bottom + yRadius)
            if (!active) return@awaitEachGesture
            val xEdge = cropEdge(x, drag.left, drag.right, xRadius)
            val yEdge = cropEdge(y, drag.top, drag.bottom, yRadius)
            var accumulated = Offset.Zero
            var dragging = false
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.singleOrNull { it.pressed } ?: break
                if (change.id != down.id || change.isConsumed) break
                var amount = change.positionChange()
                if (!dragging) {
                    accumulated += amount
                    if (accumulated.getDistance() <= viewConfiguration.touchSlop) continue
                    dragging = true
                    amount = accumulated
                }
                change.consume()
                val (left, right) = cropAxis(drag.left, drag.right, amount.x / bounds.width, xEdge, yEdge == 0, 1f / photoSize.width)
                val (top, bottom) = cropAxis(drag.top, drag.bottom, amount.y / bounds.height, yEdge, xEdge == 0, 1f / photoSize.height)
                drag = PhotoCrop(left, top, right, bottom)
                changed(drag)
            }
        }
    }) {
        val bounds = viewport.image
        if (bounds.isEmpty) return@Canvas
        val left = bounds.left + crop.left * bounds.width
        val top = bounds.top + crop.top * bounds.height
        val right = bounds.left + crop.right * bounds.width
        val bottom = bounds.top + crop.bottom * bounds.height
        val width = right - left
        val height = bottom - top
        val shade = Color.Black.copy(alpha = 0.65f)
        drawRect(shade, topLeft = bounds.topLeft, size = Size(bounds.width, top - bounds.top))
        drawRect(shade, topLeft = Offset(bounds.left, bottom), size = Size(bounds.width, bounds.bottom - bottom))
        drawRect(shade, topLeft = Offset(bounds.left, top), size = Size(left - bounds.left, height))
        drawRect(shade, topLeft = Offset(right, top), size = Size(bounds.right - right, height))
        drawRect(Color.White, Offset(left, top), Size(width, height), style = Stroke(1.dp.toPx()))
        for (fraction in listOf(1f / 3, 2f / 3)) {
            val x = left + width * fraction
            val y = top + height * fraction
            drawLine(Color.White.copy(alpha = 0.5f), Offset(x, top), Offset(x, bottom), 1.dp.toPx())
            drawLine(Color.White.copy(alpha = 0.5f), Offset(left, y), Offset(right, y), 1.dp.toPx())
        }
        for (x in listOf(left, right)) for (y in listOf(top, bottom)) {
            drawCircle(Color.White, 4.dp.toPx(), Offset(x, y))
        }
    }
}

private fun cropEdge(position: Float, start: Float, end: Float, radius: Float): Int = when {
    abs(position - start) <= radius -> -1
    abs(position - end) <= radius -> 1
    else -> 0
}

private fun cropAxis(start: Float, end: Float, delta: Float, edge: Int, move: Boolean, minimum: Float): Pair<Float, Float> = when {
    edge < 0 -> (start + delta).coerceIn(0f, (end - minimum).coerceAtLeast(0f)) to end
    edge > 0 -> start to (end + delta).coerceIn((start + minimum).coerceAtMost(1f), 1f)
    move -> delta.coerceIn(-start, 1f - end).let { start + it to end + it }
    else -> start to end
}
