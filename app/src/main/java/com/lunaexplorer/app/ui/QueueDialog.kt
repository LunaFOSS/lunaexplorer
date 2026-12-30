@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lunaexplorer.app.ui

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.lunaexplorer.app.model.*
import com.lunaexplorer.core.*

@Composable
internal fun QueueDialog(
    operations: List<QueueItem>,
    focusId: String?,
    moreHistory: Boolean,
    onFocusHandled: (String) -> Unit,
    includeExtension: Boolean,
    onRemember: (Boolean) -> Unit,
    onCancel: (String) -> Unit,
    onConflict: (String, ConflictPolicy, String?) -> Unit,
    onInspect: (String) -> Unit,
    onReport: (String) -> Unit,
    onSaveReport: (String) -> Unit,
    onRemoveHistory: (String) -> Unit,
    onClearHistory: () -> Unit,
    onShowOlder: () -> Unit,
    onDismiss: () -> Unit,
    onStopCleanup: (String) -> Unit = {},
) {
    val listState = rememberLazyListState()
    val hasHistory = moreHistory || operations.any { it.isHistoryEntry }
    var clearHistory by rememberSaveable { mutableStateOf(false) }
    var removeId by rememberSaveable { mutableStateOf<String?>(null) }
    var stopId by rememberSaveable { mutableStateOf<String?>(null) }
    stopId?.let { id ->
        if (operations.any { it.id == id && it.cleaning && it.cancelRequested }) {
            AlertDialog(
                properties = vaultDialogProperties(),
                onDismissRequest = { stopId = null },
                title = { Text("Stop cleanup?") },
                text = { Text("Temporary files may remain at the destination and use storage space.") },
                confirmButton = { TextButton(onClick = { stopId = null; onStopCleanup(id) }) { Text("Stop cleanup") } },
                dismissButton = { TextButton(onClick = { stopId = null }) { Text("Continue cleanup") } },
            )
        } else LaunchedEffect(id) { stopId = null }
    }
    val focusIndex = if (focusId == null) -1 else operations.indexOfFirst { it.id == focusId }
    LaunchedEffect(focusId, focusIndex) {
        if (focusId != null && focusIndex >= 0) {
            listState.requestScrollToItem(focusIndex)
            onFocusHandled(focusId)
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = vaultDialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.widthIn(max = 620.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 32.dp).heightIn(max = 680.dp),
            shape = RoundedCornerShape(20.dp), tonalElevation = 4.dp) {
            Column {
                Row(Modifier.fillMaxWidth().padding(start = 22.dp, top = 8.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Operations", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    ToolIcon(Icons.Outlined.Close, "Close", onClick = onDismiss)
                }
                HorizontalDivider()
                if (hasHistory) {
                    Row(Modifier.fillMaxWidth().padding(end = 12.dp), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { clearHistory = true }) { Text("Clear history") }
                    }
                    HorizontalDivider()
                }
                if (operations.isEmpty() && !moreHistory) {
                    Column(Modifier.padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Outlined.TaskAlt, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(10.dp))
                        Text("Nothing running", style = MaterialTheme.typography.titleMedium)
                    }
                } else FastLazyColumn(Modifier.weight(1f, fill = false), state = listState, contentPadding = PaddingValues(vertical = 4.dp)) {
                    items(operations, key = { it.id }) { operation ->
                        OperationRow(operation, includeExtension, onRemember, onCancel, onConflict, onInspect, onReport,
                            onSaveReport, onRemoveHistory = { removeId = it }, onStopCleanup = { stopId = it })
                    }
                    if (moreHistory) item {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            TextButton(onClick = onShowOlder) { Text("Show older") }
                        }
                    }
                }
            }
        }
        if (clearHistory && hasHistory) {
            AlertDialog(
                properties = vaultDialogProperties(),
                onDismissRequest = { clearHistory = false },
                title = { Text("Clear operation history?") },
                confirmButton = { TextButton(onClick = { clearHistory = false; onClearHistory() }) { Text("Clear") } },
                dismissButton = { TextButton(onClick = { clearHistory = false }) { Text("Cancel") } },
            )
        }
        removeId?.let { id -> operations.firstOrNull { it.id == id && it.isHistoryEntry } }?.let { operation ->
            AlertDialog(
                properties = vaultDialogProperties(),
                onDismissRequest = { removeId = null },
                title = { Text("Remove from history?") },
                text = { Text(operation.title) },
                confirmButton = { TextButton(onClick = { removeId = null; onRemoveHistory(operation.id) }) { Text("Remove") } },
                dismissButton = { TextButton(onClick = { removeId = null }) { Text("Cancel") } },
            )
        }
    }
}

@Composable
private fun OperationRow(
    operation: QueueItem,
    includeExtension: Boolean,
    onRemember: (Boolean) -> Unit,
    onCancel: (String) -> Unit,
    onConflict: (String, ConflictPolicy, String?) -> Unit,
    onInspect: (String) -> Unit,
    onReport: (String) -> Unit,
    onSaveReport: (String) -> Unit,
    onRemoveHistory: (String) -> Unit,
    onStopCleanup: (String) -> Unit,
) {
    var expanded by rememberSaveable(operation.id) { mutableStateOf(false) }
    val status = operation.status.uppercase()
    val conflict = status == "CONFLICT"
    val running = status == "RUNNING"
    val queued = status == "QUEUED"
    val cancellable = running && !operation.cancelRequested || queued || conflict
    val failed = status in setOf("FAILED", "INTERRUPTED", "PARTIAL")
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth().combinedClickable(onClick = { expanded = !expanded }, role = Role.Button).heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(when {
                conflict -> Icons.AutoMirrored.Outlined.HelpOutline
                failed -> Icons.Outlined.ErrorOutline
                running || queued -> Icons.Outlined.SyncAlt
                status == "CANCELLED" -> Icons.Outlined.Cancel
                else -> Icons.Outlined.TaskAlt
            }, null, tint = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(operation.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(when {
                    operation.cancelling -> "Cancelling…"
                    operation.cleaning -> "Cleaning up"
                    queued && operation.waitingFor != null -> operation.waitingFor
                    else -> operation.status.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }
                },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (operation.cleaning && operation.cancelRequested) TextButton(onClick = { onStopCleanup(operation.id) }) { Text("Stop cleanup") }
            else if (cancellable) ToolIcon(Icons.Outlined.Close, "Cancel", onClick = { onCancel(operation.id) })
            else Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
        }
        val progress = operation.progress.takeIf { running && !operation.cancelling }
        if (progress != null) RunningProgress(progress)
        else if (running) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 6.dp))
        if (!operation.cancelling && progress == null && (operation.currentName.isNotBlank() || operation.bytes > 0)) {
            Text(listOfNotNull(operation.currentName.takeIf { it.isNotBlank() },
                operation.bytes.takeIf { it > 0 }?.let { formatBytes(it) }).joinToString("  ·  "),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (conflict) {
            if (operation.detail.isNotBlank()) {
                Text(operation.detail, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall)
            }
            var renaming by rememberSaveable(operation.id) { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth().fastHorizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (operation.conflictFolders) {
                    TextButton(onClick = { onConflict(operation.id, ConflictPolicy.MERGE, null) }) { Text("Merge") }
                }
                if (operation.conflictFiles || operation.conflicts.isEmpty()) {
                    TextButton(onClick = { onConflict(operation.id, ConflictPolicy.REPLACE, null) }) { Text("Overwrite") }
                }
                TextButton(onClick = { onConflict(operation.id, ConflictPolicy.KEEP_BOTH, null) }) { Text("Keep both") }
                // A typed name resolves only the first waiting item; the rest of the batch keeps waiting.
                val first = operation.conflicts.firstOrNull()?.name.orEmpty()
                if (first.isNotBlank() || operation.taggedImportConflict && first.isNotEmpty()) {
                    TextButton(onClick = { renaming = true }) { Text("Rename…") }
                }
                TextButton(onClick = { onConflict(operation.id, ConflictPolicy.SKIP, null) }) { Text("Skip") }
            }
            // The conflict list can empty while the dialog is open, if another decision lands first.
            val waiting = operation.conflicts.firstOrNull()
            if (renaming && waiting != null) {
                // A lazy item has its own saved-state registry even inside a protected vault window.
                CompositionLocalProvider(vaultSaveableState(operation.conflictVaults.isNotEmpty())) {
                    RenameDialog(
                        original = waiting.name,
                        directory = waiting.directory,
                        taggedImport = operation.taggedImportConflict,
                        stateKey = "${operation.id}:${waiting.name}",
                        includeExtension = includeExtension,
                        onRemember = onRemember,
                        onDismiss = { renaming = false },
                        onConfirm = { renamed -> renaming = false; onConflict(operation.id, ConflictPolicy.ASK, renamed) },
                    )
                }
            }
        } else if (operation.detail.isNotBlank() && operation.detail != progress?.heading && (failed || expanded)) {
            Text(operation.detail, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall)
        }
        if (expanded) {
            operation.results.forEach { result ->
                Text(result, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall)
            }
            if (operation.artifacts.isNotEmpty()) {
                Text("Recorded objects", Modifier.padding(top = 10.dp), style = MaterialTheme.typography.labelLarge)
                operation.artifacts.forEach { artifact ->
                    SelectionContainer {
                        Text("${artifact.provider}: ${artifact.key}", Modifier.padding(top = 4.dp),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            FlowRow(Modifier.fillMaxWidth()) {
                TextButton(onClick = { onInspect(operation.id) }) { Text("Inspect destination") }
                TextButton(onClick = { onReport(operation.id) }) { Text("Share report") }
                TextButton(onClick = { onSaveReport(operation.id) }) { Text("Save report") }
                if (operation.isHistoryEntry) {
                    TextButton(onClick = { onRemoveHistory(operation.id) }) { Text("Remove from history") }
                }
            }
        }
    }
    HorizontalDivider(Modifier.padding(horizontal = 18.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
}

@Composable
private fun RunningProgress(progress: OperationProgress) {
    val colors = MaterialTheme.colorScheme
    val percent = progress.percent
    val fraction = progress.fraction
    val batch = progress.batchFraction
    Column(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        if (batch != null) {
            val total = if (progress.transferred > 0) " · ${formatBytes(progress.transferred)} transferred" else ""
            Text(progress.position + total, style = MaterialTheme.typography.labelLarge, color = colors.secondary)
            LinearProgressIndicator(progress = { batch }, modifier = Modifier.fillMaxWidth(), color = colors.secondary)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (batch == null) progress.heading else progress.activity, Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge, color = colors.primary)
            if (percent != null) Text("$percent%", style = MaterialTheme.typography.labelLarge, color = colors.primary)
        }
        if (fraction != null) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        else LinearProgressIndicator(Modifier.fillMaxWidth())
        val metrics = progress.metrics
        if (metrics.isNotEmpty()) Text(metrics, style = MaterialTheme.typography.bodySmall)
        if (progress.name.isNotEmpty()) Text(progress.name, style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun OverwriteWarning(inVault: Boolean = false, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        properties = vaultDialogProperties(),
        onDismissRequest = onDismiss,
        title = { Text("Overwrite?") },
        text = { Text(if (inVault) "This vault cannot protect against concurrent changes." else "FTP cannot protect against concurrent changes.") },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Overwrite") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
