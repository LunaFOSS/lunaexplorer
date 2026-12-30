package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.ViewerKind
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.FileTypes
import com.lunaexplorer.core.RichTextFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private val markdownTypes = setOf("text/markdown", "text/x-markdown", "application/markdown")
private val rtfTypes = setOf("text/rtf", "application/rtf", "application/x-rtf")

internal fun isMarkdown(name: String, mime: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in FileTypes.markdown || mime.substringBefore(';').lowercase() in markdownTypes

internal fun isRtf(name: String, mime: String): Boolean =
    name.substringAfterLast('.', "").equals("rtf", ignoreCase = true) || mime.substringBefore(';').lowercase() in rtfTypes

private const val RICH_TEXT_LIMIT = 8L * 1024 * 1024

private class ReadingBuffer(private val bytes: ByteArray, private val mime: String) {
    @Synchronized
    fun open(width: Int, height: Int, textSize: Int, checkActive: () -> Unit): ReadingLayout =
        ReadingLayout.open(bytes, mime, width, height, textSize, checkActive)

    @Synchronized
    fun clear() {
        bytes.fill(0)
    }
}

@Composable
internal fun RichTextDocumentViewer(entry: Entry, kind: ViewerKind, viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    val markdown = kind == ViewerKind.MARKDOWN
    var buffer by remember(entry.ref, kind) { mutableStateOf<ReadingBuffer?>(null) }
    var failure by remember(entry.ref, kind) { mutableStateOf<String?>(null) }
    var textSize by rememberSaveable(entry.ref, kind) { mutableIntStateOf(100) }
    var jump by remember(entry.ref, kind) { mutableStateOf<ReadingPosition?>(null) }
    LaunchedEffect(entry.ref, kind) {
        var opened: ReadingBuffer? = null
        try {
            val source = viewModel.files.readBytes(entry, RICH_TEXT_LIMIT, budgetNetwork = true).getOrThrow()
            if (markdown) {
                opened = ReadingBuffer(source, "text/markdown")
            } else {
                try {
                    withContext(Dispatchers.Default) {
                        val context = currentCoroutineContext()
                        opened = ReadingBuffer(RichTextFormat.toHtml(source) { context.ensureActive() }, "text/html")
                    }
                } finally {
                    source.fill(0)
                }
            }
            buffer = opened
            viewModel.awaitViewerClose(entry.ref)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            failure = error.message ?: "This document could not be opened."
        } finally {
            buffer = null
            withContext(NonCancellable + Dispatchers.Default) { opened?.clear() }
        }
    }
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(
        WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))) {
        ViewerBar(entry.name, onDismiss, entry, viewModel, subtitle = if (markdown) "Markdown" else "RTF") {
            if (markdown) {
                IconButton(onClick = { viewModel.showOverlay(Overlay.Viewer(entry, ViewerKind.CODE)) }) {
                    Icon(Icons.Outlined.Edit, "Edit source")
                }
            }
            if (buffer != null) ReadingTextSizeMenu { textSize = it }
        }
        val current = buffer
        val error = failure
        when {
            error != null -> Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(error, color = MaterialTheme.colorScheme.error)
            }
            current == null -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            else -> OfflineReadingSection(current, 0, textSize, 0, jump, onJump = { jump = it },
                onJumpHandled = { jump = null }, modifier = Modifier.weight(1f)) { width, height, checkActive ->
                current.open(width, height, textSize, checkActive)
            }
        }
    }
}
