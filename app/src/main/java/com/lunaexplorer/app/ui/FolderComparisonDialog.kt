package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.core.FolderComparisonResult
import com.lunaexplorer.core.FolderCopyDirection
import com.lunaexplorer.core.FolderDifference
import com.lunaexplorer.core.FolderDifferenceKind
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
internal fun FolderComparisonDialog(overlay: Overlay.CompareFolders, viewModel: BrowserViewModel, showHidden: Boolean,
    onDismiss: () -> Unit) {
    val other = overlay.right
    if (other == null) {
        ReadableFolderChooser(viewModel, showHidden, onDismiss) { ref, path ->
            viewModel.showOverlay(overlay.copy(right = ref, rightPath = path))
        }
        return
    }
    val screenshots = LocalVaultScreenshots.current
    ProtectDialogOverview(screenshots.blocks(overlay.left) || screenshots.blocks(other))
    var compareContents by remember(overlay) { mutableStateOf(false) }
    var verifyCopy by remember(overlay) { mutableStateOf(viewModel.state.value.preferences.verifyTransfers) }
    var showMatches by remember(overlay) { mutableStateOf(false) }
    var retry by remember(overlay) { mutableIntStateOf(0) }
    var result by remember(overlay) { mutableStateOf<FolderComparisonResult?>(null) }
    var failure by remember(overlay) { mutableStateOf<String?>(null) }
    var direction by remember(overlay) { mutableStateOf(FolderCopyDirection.LEFT_TO_RIGHT) }
    var selection by remember(overlay, direction) { mutableStateOf(emptySet<List<String>>()) }
    var confirm by remember(overlay, direction) { mutableStateOf(false) }
    var submitting by remember(overlay) { mutableStateOf(false) }
    var copyFailure by remember(overlay, direction) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(overlay, showHidden, compareContents, retry) {
        result = null
        failure = null
        copyFailure = null
        selection = emptySet()
        try {
            val compared = viewModel.compareFolders(overlay.left, other, showHidden, compareContents)
            if (!compared.canCopyTo(direction) && compared.canCopyTo(FolderCopyDirection.RIGHT_TO_LEFT)) {
                direction = FolderCopyDirection.RIGHT_TO_LEFT
            }
            result = compared
        } catch (error: Exception) {
            ensureActive()
            failure = error.message ?: "Could not compare folders"
        }
    }

    fun queueCopy() {
        val compared = result ?: return
        if (submitting || selection.isEmpty()) return
        confirm = false
        submitting = true
        copyFailure = null
        scope.launch {
            try {
                val request = compared.copyRequest(direction, selection, verify = verifyCopy)
                viewModel.operations.checkComparisonCopy(request)
                onDismiss()
                viewModel.operations.submit(request, "Copy compared files", allowImportOptions = false) {
                    if (viewModel.state.value.overlay == null) viewModel.showOverlay(Overlay.Queue)
                }
            } catch (error: Exception) {
                ensureActive()
                copyFailure = error.message ?: "Could not prepare the copy"
                submitting = false
            }
        }
    }

    val compared = result
    val available = remember(compared, direction) {
        if (compared?.canCopyTo(direction) == true) compared.rows.filter { it.canCopy(direction) } else emptyList()
    }
    val rows = remember(compared, showMatches) {
        compared?.rows.orEmpty().filter { showMatches || it.kind != FolderDifferenceKind.MATCH }
    }
    val replaceCount = remember(compared, selection) {
        compared?.rows.orEmpty().count { it.path in selection && it.kind == FolderDifferenceKind.CHANGED }
    }
    val busy = submitting || compared == null && failure == null

    Dialog(onDismissRequest = onDismiss, properties = vaultDialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.statusBarsPadding().navigationBarsPadding()) {
                ToolBar("Compare folders", onDismiss) {
                    ToolIcon(Icons.Outlined.Refresh, "Compare again", enabled = !busy) { result = null; retry++ }
                }
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    ComparisonPath("Left", overlay.leftPath)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) { ComparisonPath("Right", overlay.rightPath) }
                        TextButton(enabled = !submitting, onClick = {
                            viewModel.showOverlay(overlay.copy(right = null, rightPath = ""))
                        }) { Text("Change") }
                    }
                }
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = compareContents, enabled = !submitting,
                        onClick = { result = null; compareContents = !compareContents },
                        label = { Text("Compare by SHA-256") })
                    FilterChip(selected = showMatches, enabled = compared != null, onClick = { showMatches = !showMatches },
                        label = { Text("Show matches") })
                }
                HorizontalDivider()
                if (compared == null && failure == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                FastLazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    when {
                        failure != null -> item {
                            Text(failure.orEmpty(), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
                        }
                        compared != null && rows.isEmpty() -> item {
                            Text(if (compared.rows.isEmpty()) "No files" else "No differences", Modifier.padding(16.dp))
                        }
                    }
                    items(rows, key = { it.path.joinToString("/") }) { row ->
                        val copyable = row.canCopy(direction) && compared?.canCopyTo(direction) == true
                        ComparisonRow(row, row.path in selection, copyable, !busy, compareContents) { selected ->
                            selection = if (selected) selection + setOf(row.path) else selection - setOf(row.path)
                        }
                    }
                }
                if (compared != null) {
                    HorizontalDivider()
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                        copyFailure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (choice in FolderCopyDirection.entries) {
                                FilterChip(selected = choice == direction, enabled = !busy && compared.canCopyTo(choice),
                                    onClick = { direction = choice }, label = {
                                        Text(if (choice == FolderCopyDirection.LEFT_TO_RIGHT) "Left → Right" else "Right → Left")
                                    })
                            }
                            if (available.isNotEmpty()) VerifyCheckbox(verifyCopy, enabled = !busy) { verifyCopy = it }
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            val allSelected = available.isNotEmpty() && available.size == selection.size
                            TextButton(enabled = !busy && available.isNotEmpty(), onClick = {
                                selection = if (allSelected) emptySet() else available.mapTo(HashSet()) { it.path }
                            }) { Text(if (allSelected) "Clear selection" else "Select all") }
                            FilledTonalButton(enabled = !busy && selection.isNotEmpty(), onClick = {
                                if (replaceCount > 0) confirm = true else queueCopy()
                            }) { Text(if (selection.isEmpty()) "Copy" else "Copy (${selection.size})") }
                        }
                    }
                }
            }
        }
    }
    if (confirm) {
        AlertDialog(onDismissRequest = { confirm = false }, properties = vaultDialogProperties(),
            title = { Text(if (replaceCount == 1) "Replace 1 existing file?" else "Replace $replaceCount existing files?") },
            confirmButton = { TextButton(onClick = ::queueCopy) { Text("Copy") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } })
    }
}

@Composable
private fun ComparisonPath(label: String, path: String) {
    Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(path, maxLines = 1, overflow = TextOverflow.StartEllipsis)
}

@Composable
private fun ComparisonRow(row: FolderDifference, selected: Boolean, copyable: Boolean, enabled: Boolean,
    checked: Boolean, onSelection: (Boolean) -> Unit) {
    val label = when (row.kind) {
        FolderDifferenceKind.LEFT_ONLY -> "Only on left"
        FolderDifferenceKind.RIGHT_ONLY -> "Only on right"
        FolderDifferenceKind.CHANGED -> "Changed"
        FolderDifferenceKind.MATCH -> if (checked) "SHA-256 match" else "Size and time match"
        FolderDifferenceKind.UNVERIFIED -> "Unknown size or time"
        FolderDifferenceKind.BLOCKED -> "Blocked"
    }
    val selection = if (copyable) Modifier.toggleable(selected, enabled = enabled, role = Role.Checkbox,
        onValueChange = onSelection) else Modifier
    Row(Modifier.fillMaxWidth().then(selection).heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (copyable) Checkbox(selected, onCheckedChange = null, enabled = enabled)
        Column(Modifier.weight(1f)) {
            Text(row.path.joinToString("/"), style = MaterialTheme.typography.bodyMedium, maxLines = 2)
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
