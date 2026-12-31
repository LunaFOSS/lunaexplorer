@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.lunaexplorer.app.ui

import android.content.ClipData
import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.automirrored.outlined.NavigateBefore
import androidx.compose.material.icons.automirrored.outlined.NavigateNext
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FormatSize
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.outlined.FullscreenExit
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.model.PdfDirection
import com.lunaexplorer.app.model.PdfPageLayout
import com.lunaexplorer.app.storage.DocumentResourceResult
import com.lunaexplorer.app.storage.DocumentResourceTransport
import com.lunaexplorer.app.storage.PDF_EDIT_FILE_LIMIT
import com.lunaexplorer.app.storage.ReadingDocument
import com.lunaexplorer.app.storage.ReadingPackageTooLarge
import com.lunaexplorer.app.storage.ViewerInput
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.isVaultEntry
import java.io.Closeable
import java.io.File
import java.util.zip.ZipException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

internal val LocalOpenPdf = staticCompositionLocalOf<suspend (Context, ParcelFileDescriptor) -> PdfReader> {
    ::openWorkerPdfReader
}

internal fun documentExtension(entry: Entry): String? {
    val extension = entry.name.substringAfterLast('.', "").lowercase()
    if (extension in setOf("pdf", "epub", "docx", "pptx")) return extension
    return when (entry.mimeType.substringBefore(';').trim().lowercase()) {
        "application/pdf" -> "pdf"
        "application/epub+zip" -> "epub"
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx"
        else -> null
    }
}

@Composable
internal fun DocumentViewer(
    entry: Entry,
    viewModel: BrowserViewModel,
    onDismiss: () -> Unit,
    asPdf: Boolean = false,
    fullScreen: Boolean = false,
    onFullScreenChange: (Boolean) -> Unit = {},
    findOpen: Boolean = false,
    onFindChange: (Boolean) -> Unit = {},
    editorOpen: Boolean = false,
    onEditorChange: (Boolean) -> Unit = {},
    initialPage: Int = 0,
) {
    val application = LocalContext.current.applicationContext
    val openPdf = LocalOpenPdf.current
    var pdf by remember(entry.ref) { mutableStateOf<PdfReader?>(null) }
    var book by remember(entry.ref) { mutableStateOf<ReadingDocument?>(null) }
    var failure by remember(entry.ref) { mutableStateOf<String?>(null) }
    var pdfRevision by remember(entry.ref) { mutableIntStateOf(0) }
    var pdfPage by rememberSaveable(entry.ref, initialPage) { mutableIntStateOf(initialPage) }
    val browserState by viewModel.state.collectAsState()
    val extension = remember(entry, asPdf) { if (asPdf) "pdf" else documentExtension(entry) }
    if (extension == "pdf" && !editorOpen) SystemBars(shown = !fullScreen)
    LaunchedEffect(application, openPdf, entry.ref, extension, pdfRevision) {
        var source: ViewerInput? = null
        var opened: Closeable? = null
        failure = null
        try {
            // Assign inside the IO block: withContext drops its result if cancelled on return, which
            // would leak the open renderer or archive.
            withContext(Dispatchers.IO) {
                if (entry.ref.isVaultEntry && extension == "pdf") {
                    opened = openPdf(application, viewModel.files.vaultPdf(entry))
                } else {
                    val limit = if (extension == "pdf") PDF_EDIT_FILE_LIMIT else ReadingDocument.MAX_FILE_BYTES
                    val input = viewModel.files.viewerInput(entry, limit).getOrThrow()
                    source = input
                    if (extension == "pdf") {
                        opened = openPdf(application, ParcelFileDescriptor.open(input.file, ParcelFileDescriptor.MODE_READ_ONLY))
                        input.checkUnchanged()
                    } else opened = ReadingDocument.open(input, extension.orEmpty())
                }
            }
            when (val ready = opened) {
                is PdfReader -> pdf = ready
                is ReadingDocument -> book = ready
            }
            viewModel.awaitViewerClose(entry.ref)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = when (error) {
                is SecurityException -> PDF_OPEN_SECURITY_ERROR
                is ZipException -> "This file could not be read as EPUB, DOCX or PPTX. Password-protected Office files need another app."
                else -> error.message ?: "This document could not be opened."
            }
        } finally {
            pdf = null
            book = null
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { opened?.close() }
                source?.close()
            }
        }
    }
    if (extension == "pdf" && editorOpen) {
        PdfEditingSession(entry, pdfPage, viewModel) { reload ->
            if (reload) pdfRevision++
            onEditorChange(false)
        }
        return
    }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().then(if (fullScreen) Modifier else Modifier
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)))) {
            if (!fullScreen) ViewerBar(entry.name, onDismiss, entry, viewModel,
                subtitle = when (extension) { "pdf" -> "PDF"; "epub" -> "EPUB"; "docx" -> "Word · DOCX"; "pptx" -> "PowerPoint · PPTX"; else -> "Document" }) {
                if (extension == "pdf" && (pdf != null || failure != null)) {
                    ToolIcon(Icons.Outlined.Edit, "Edit PDF") { onEditorChange(true) }
                }
                if (pdf != null) {
                    IconButton(onClick = { onFindChange(!findOpen) }) { Icon(Icons.Outlined.Search, "Find") }
                    IconButton(onClick = {
                        onFindChange(false)
                        onFullScreenChange(true)
                    }) { Icon(Icons.Outlined.Fullscreen, "Full screen") }
                }
            }
            when {
                failure != null -> Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(failure!!, color = MaterialTheme.colorScheme.error)
                }
                pdf != null -> PdfPages(pdf!!, browserState.preferences, viewModel::setPreferences, Modifier.weight(1f),
                    fullScreen = fullScreen, onFullScreenChange = onFullScreenChange,
                    findOpen = findOpen && !fullScreen, onCloseFind = { onFindChange(false) },
                    initialPage = pdfPage, onPageChanged = { pdfPage = it })
                book != null -> ReadingPages(book!!, Modifier.weight(1f), requestCopy = {
                    viewModel.files.requireTemporaryCopy("Luna needs a temporary local file to display this large document preview.")
                })
                else -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(16.dp))
                        Text("Opening document…")
                    }
                }
            }
        }
        if (fullScreen) FilledTonalIconButton(onClick = { onFullScreenChange(false) },
            modifier = Modifier.align(Alignment.TopEnd)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).padding(8.dp)) {
            Icon(Icons.Outlined.FullscreenExit, "Exit full screen")
        }
    }
}

@Composable
internal fun ReadingPages(
    book: ReadingDocument,
    modifier: Modifier,
    requestCopy: suspend () -> Unit = { throw ReadingPackageTooLarge() },
    fetch: suspend (String, Set<String>) -> DocumentResourceResult = remember(book) { DocumentResourceTransport()::fetch },
) {
    val cache = LocalContext.current.applicationContext.cacheDir
    var directory by remember(book) { mutableStateOf<File?>(null) }
    var section by rememberSaveable { mutableIntStateOf(0) }
    var contents by remember { mutableStateOf(false) }
    var jump by remember { mutableStateOf<ReadingPosition?>(null) }
    var textSize by rememberSaveable { mutableIntStateOf(100) }
    val external = remember(book) { DocumentExternalContent(book, fetch) }
    LaunchedEffect(external, section, external.request) { external.read(section) }
    Column(modifier.fillMaxWidth()) {
        book.notice?.let { Text(it, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (book.sections.size > 1) {
                IconButton(onClick = { jump = null; section-- }, enabled = section > 0) { Icon(Icons.AutoMirrored.Outlined.NavigateBefore, "Previous section") }
                TextButton(onClick = { contents = true }, modifier = Modifier.weight(1f)) { Text("${section + 1} of ${book.sections.size}") }
                IconButton(onClick = { jump = null; section++ }, enabled = section + 1 < book.sections.size) { Icon(Icons.AutoMirrored.Outlined.NavigateNext, "Next section") }
                IconButton(onClick = { contents = true }) { Icon(Icons.AutoMirrored.Outlined.List, "Contents") }
            } else Spacer(Modifier.weight(1f))
            if (external.downloading) CircularProgressIndicator(Modifier.padding(12.dp).size(22.dp), strokeWidth = 2.dp)
            else if (external.canReview) IconButton(onClick = external::review) {
                Icon(Icons.Outlined.Language, "External content")
            }
            ReadingTextSizeMenu { textSize = it }
        }
        external.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp)) }
        OfflineReadingSection(book, section, textSize, external.revision, jump, onJump = { position ->
            if (position.section in book.sections.indices) {
                jump = position
                section = position.section
            }
        }, onJumpHandled = { jump = null }, Modifier.weight(1f)) { width, height, checkActive ->
            try {
                ReadingLayout.open(book, section, width, height, textSize, directory, checkActive)
            } catch (_: ReadingPackageTooLarge) {
                if (!book.source.temporary) requestCopy()
                checkActive()
                directory = File(cache, "viewers")
                ReadingLayout.open(book, section, width, height, textSize, directory, checkActive)
            }
        }
    }
    DocumentResourcePrompt(external)
    if (contents) AlertDialog(onDismissRequest = { contents = false }, title = { Text("Contents") }, text = {
        FastLazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
            itemsIndexed(book.sections) { index, item ->
                TextButton(onClick = { jump = null; section = index; contents = false }, modifier = Modifier.fillMaxWidth()) {
                    Text(item.title, modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }, confirmButton = { TextButton(onClick = { contents = false }) { Text("Close") } })
}

@Composable
internal fun ReadingTextSizeMenu(onChange: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) { Icon(Icons.Outlined.FormatSize, "Text size") }
        FastDropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            listOf(80, 100, 120, 150, 180, 220).forEach { size ->
                DropdownMenuItem(text = { Text("$size%") }, onClick = {
                    onChange(size)
                    expanded = false
                })
            }
        }
    }
}

@Composable
internal fun OfflineReadingSection(
    subject: Any, section: Int, textSize: Int, revision: Int, jump: ReadingPosition?,
    onJump: (ReadingPosition) -> Unit, onJumpHandled: () -> Unit, modifier: Modifier,
    open: suspend (width: Int, height: Int, checkActive: () -> Unit) -> ReadingLayout,
) {
    var progress by rememberSaveable(subject, section) { mutableFloatStateOf(0f) }
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val width = maxWidth.value.roundToInt()
        val height = maxHeight.value.roundToInt()
        if (width <= 0 || height <= 0) return@BoxWithConstraints
        key(subject, section, textSize, width, height, revision) {
            var layout by remember { mutableStateOf<ReadingLayout?>(null) }
            var failure by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(Unit) {
                var opened: ReadingLayout? = null
                try {
                    withContext(Dispatchers.IO) {
                        val context = currentCoroutineContext()
                        opened = open(width, height) { context.ensureActive() }
                    }
                    layout = opened
                    awaitCancellation()
                } catch (_: LinkageError) {
                    currentCoroutineContext().ensureActive()
                    failure = "The document renderer is unavailable."
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    failure = error.message ?: "This document could not be opened."
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) { opened?.close() }
                }
            }
            val current = layout
            when {
                failure != null -> Text(failure!!, color = MaterialTheme.colorScheme.error)
                current == null -> CircularProgressIndicator()
                else -> {
                    val viewport = remember(current) {
                        PdfViewportState(List(current.pageCount) { current.pageSize }, PdfDirection.VERTICAL, PdfPageLayout.CONTINUOUS,
                            initialPage = (progress * (current.pageCount - 1)).roundToInt())
                    }
                    LaunchedEffect(viewport) {
                        snapshotFlow { viewport.page }.collect { progress = it.toFloat() / (current.pageCount - 1).coerceAtLeast(1) }
                    }
                    LaunchedEffect(jump) {
                        val target = jump?.takeIf { it.section == section } ?: return@LaunchedEffect
                        val page = target.page.coerceIn(0, current.pageCount - 1)
                        snapshotFlow { viewport.fittedSize(page).width }.first { it > 0 }
                        viewport.goToPage(page)
                        if (target.y > 0) viewport.revealMatch(page, Rect(0f, target.y, current.pageSize.width.toFloat(), target.y))
                        onJumpHandled()
                    }
                    ReadingViewport(current, viewport, onJump)
                }
            }
        }
    }
}

@Composable
internal fun ReadingViewport(layout: ReadingLayout, viewport: PdfViewportState, onJump: (ReadingPosition) -> Unit) {
    var range by remember(layout) { mutableStateOf<ReadingRange?>(null) }
    val highlights = remember(layout) { mutableStateMapOf<Int, PdfTextSelection>() }
    var failure by remember(layout) { mutableStateOf<String?>(null) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    fun follow(link: ReadingLink) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { layout.destination(link) }?.let(onJump)
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                failure = error.message ?: "This link could not be opened."
            }
        }
    }
    Box(Modifier.fillMaxSize()) {
        val gestures = Modifier.readingSelection(viewport, { range }, { highlights[it] }, { range = it })
        PdfViewport(viewport, tapToTurn = false, swipeToTurn = true, Modifier.fillMaxSize().then(gestures).background(Color.White)) { index ->
            val selection = range
            LaunchedEffect(selection) {
                if (selection == null || index !in selection.first.page..selection.last.page) {
                    highlights.remove(index)
                    return@LaunchedEffect
                }
                val (from, to) = selection.points(index, viewport.sourceSize(index))
                try {
                    val part = withContext(Dispatchers.IO) { layout.select(index, from, to, selection.word) }
                    if (part == null) {
                        highlights.remove(index)
                        if (range == selection && selection.word) range = null
                    } else {
                        highlights[index] = part
                        if (range == selection && selection.word && part.start.point != null && part.end.point != null) {
                            range = ReadingRange(ReadingBoundary(index, part.start.point), ReadingBoundary(index, part.end.point))
                        }
                    }
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    failure = error.message ?: "This text could not be selected."
                }
            }
            DisposableEffect(index) { onDispose { highlights.remove(index) } }
            val scale = when {
                viewport.zoom > 3 -> 6f
                viewport.zoom > 1.5f -> 3f
                else -> 1.5f
            }
            val renderWidth = (viewport.fittedPageWidth(index) * scale).roundToInt()
            var frame by remember(layout, index) { mutableStateOf<ReadingFrame?>(null) }
            LaunchedEffect(layout, index, renderWidth) {
                if (renderWidth <= 0) return@LaunchedEffect
                try {
                    val rendered = layout.render(index, renderWidth)
                    viewport.showPageOverflow(index, rendered.width)
                    frame = rendered
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    failure = error.message ?: "This page could not be read."
                }
            }
            val ready = frame
            if (ready != null) {
                val size = IntSize(ready.width, layout.pageSize.height)
                Box(Modifier.fillMaxSize()) {
                    PdfSelectablePage(remember(ready) { ready.bitmap.asImageBitmap() }, index + 1, size.width, size.height,
                        textSelectable = false, selection = highlights[index], onSelect = { _, _, _ -> },
                        displayScale = viewport.zoom, drawStartHandle = index == selection?.first?.page,
                        drawEndHandle = index == selection?.last?.page,
                        modifier = Modifier.fillMaxSize().semantics { text = AnnotatedString(ready.text) }
                            .pointerInput(ready) {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false)
                                    val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                                    val point = PdfPageCoordinates(size.width, size.height, this.size).toPage(up.position)
                                    val link = ready.links.firstOrNull { it.bounds.contains(point) } ?: return@awaitEachGesture
                                    follow(link)
                                }
                            })
                    if (ready.links.isNotEmpty()) BoxWithConstraints(Modifier.matchParentSize(), contentAlignment = androidx.compose.ui.AbsoluteAlignment.TopLeft) {
                        ready.links.forEach { link ->
                            val bounds = link.bounds
                            Spacer(Modifier.absoluteOffset(maxWidth * (bounds.left / size.width), maxHeight * (bounds.top / size.height))
                                .size(maxWidth * (bounds.width / size.width), maxHeight * (bounds.height / size.height))
                                .semantics {
                                    contentDescription = link.label
                                    onClick(label = "Open link") { follow(link); true }
                                })
                        }
                    }
                }
            }
        }
        Column(Modifier.align(Alignment.TopEnd)) {
            failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            range?.let { selection ->
                Surface(shape = MaterialTheme.shapes.small, tonalElevation = 3.dp) {
                    Row {
                        TextButton(onClick = {
                            scope.launch {
                                try {
                                    val text = withContext(Dispatchers.IO) {
                                        val context = currentCoroutineContext()
                                        layout.copy(selection) { context.ensureActive() }
                                    }
                                    if (text.isNotEmpty()) clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Document text", text)))
                                } catch (error: Exception) {
                                    currentCoroutineContext().ensureActive()
                                    failure = error.message ?: "This text could not be copied."
                                }
                            }
                        }) { Text("Copy") }
                        TextButton(onClick = { range = null }) { Text("Clear") }
                    }
                }
            }
        }
    }
}
