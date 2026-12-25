package com.lunaexplorer.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.FileVersionHistory
import com.lunaexplorer.core.HiddenVersionCursor
import com.lunaexplorer.core.HiddenVersionFile
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageVersionHistory
import com.lunaexplorer.core.StoredFileVersion
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
internal fun VersionHistoryDialog(
    overlay: Overlay.VersionHistory,
    state: BrowserState,
    viewModel: BrowserViewModel,
    onDismiss: () -> Unit,
) {
    val provider = viewModel.versionHistoryProvider(overlay.ref) ?: return
    if (overlay.hiddenFiles) HiddenVersionsDialog(overlay.ref, provider, state, viewModel, onDismiss)
    else FileVersionsDialog(overlay.ref, overlay.title, provider, state, viewModel, onDismiss)
}

@Composable
private fun HiddenVersionsDialog(
    folder: NodeRef,
    provider: StorageVersionHistory,
    state: BrowserState,
    viewModel: BrowserViewModel,
    onDismiss: () -> Unit,
) {
    var files by remember(folder) { mutableStateOf(emptyList<HiddenVersionFile>()) }
    var cursor by remember(folder) { mutableStateOf<HiddenVersionCursor?>(null) }
    var complete by remember(folder) { mutableStateOf(false) }
    var loading by remember(folder) { mutableStateOf(true) }
    var request by remember(folder) { mutableIntStateOf(0) }
    var failure by remember(folder) { mutableStateOf<String?>(null) }
    var selected by remember(folder) { mutableStateOf<HiddenVersionFile?>(null) }
    LaunchedEffect(folder, request) {
        loading = true
        failure = null
        try {
            val page = provider.hiddenVersionFiles(folder, cursor)
            files = (files + page.files).distinctBy { it.ref }
            cursor = page.next
            complete = cursor == null
        } catch (error: Exception) {
            ensureActive()
            failure = error.message ?: "Could not find hidden files"
        } finally { loading = false }
    }
    val file = selected
    if (file != null) {
        FileVersionsDialog(file.ref, file.relativePath, provider, state, viewModel) { selected = null }
        return
    }

    Dialog(onDismissRequest = onDismiss, properties = vaultDialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.statusBarsPadding().navigationBarsPadding()) {
                ToolBar("Recover hidden files", onDismiss)
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                FastLazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    if (complete && files.isEmpty()) item {
                        Text("No hidden files with retained versions", Modifier.padding(16.dp))
                    }
                    items(files, key = { it.ref.key }) { hidden ->
                        Column(Modifier.fillMaxWidth().clickable { selected = hidden }
                            .padding(horizontal = 16.dp, vertical = 10.dp)) {
                            Text(hidden.relativePath)
                            Text(formatTimestamp(hidden.hiddenAt), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        HorizontalDivider()
                    }
                }
                failure?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
                if (!complete) TextButton(onClick = {
                    loading = true
                    request++
                }, enabled = !loading, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                    Text(if (failure == null) "Load more" else "Retry")
                }
            }
        }
    }
}

@Composable
private fun FileVersionsDialog(
    file: NodeRef,
    title: String,
    provider: StorageVersionHistory,
    state: BrowserState,
    viewModel: BrowserViewModel,
    onDismiss: () -> Unit,
) {
    var history by remember(file) { mutableStateOf<FileVersionHistory?>(null) }
    var loadError by remember(file) { mutableStateOf<String?>(null) }
    var attempt by remember(file) { mutableIntStateOf(0) }
    var downloading by remember(file) { mutableStateOf<StoredFileVersion?>(null) }
    var restoring by remember(file) { mutableStateOf<StoredFileVersion?>(null) }
    var submitting by remember(file) { mutableStateOf(false) }
    var restoreError by remember(file) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(file, attempt) {
        try { history = provider.versionHistory(file) }
        catch (error: Exception) {
            ensureActive()
            loadError = error.message ?: "Could not load versions"
        }
    }
    val download = downloading
    if (download != null) {
        SaveToFolderDialog(viewModel, download.entry.name, state.preferences.showHidden,
            state.session.skipVaultTransferWarning, onDismiss = { downloading = null },
            failureMessage = "Could not queue the version download", sourceRefs = listOf(file)) { folder, name, confirmed ->
            viewModel.downloadVersion(download, folder, name, confirmed)
        }
        return
    }

    val selected = restoring
    val currentHistory = history
    val dismiss = {
        if (!submitting) {
            if (selected == null) onDismiss() else restoring = null
        }
    }
    Dialog(onDismissRequest = dismiss, properties = vaultDialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.statusBarsPadding().navigationBarsPadding()) {
                ToolBar("Version history", dismiss)
                Text(title, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
                if (currentHistory == null && loadError == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                FastLazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    loadError?.let { error ->
                        item {
                            Text(error, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = { loadError = null; attempt++ }) { Text("Retry") }
                        }
                    }
                    if (currentHistory?.versions?.isEmpty() == true) item {
                        Text("No retained versions", Modifier.padding(16.dp))
                    }
                    items(currentHistory?.versions.orEmpty(), key = { it.entry.ref.key }) { version ->
                        VersionRow(version, currentHistory?.canRestore == true, selected == null && !submitting,
                            onDownload = { downloading = version },
                            onRestore = { restoring = version; restoreError = null })
                        HorizontalDivider()
                    }
                }
                if (selected != null && currentHistory != null) {
                    var verify by remember(selected) { mutableStateOf(state.preferences.verifyTransfers) }
                    HorizontalDivider()
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text("Restore as latest?", style = MaterialTheme.typography.titleMedium)
                        Text(versionTimestamp(selected.storedAt), style = MaterialTheme.typography.bodySmall)
                        VerifyCheckbox(verify, enabled = !submitting) { verify = it }
                        restoreError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        if (submitting) LinearProgressIndicator(Modifier.fillMaxWidth())
                        Row(Modifier.align(Alignment.End)) {
                            TextButton(enabled = !submitting, onClick = { restoring = null }) { Text("Cancel") }
                            TextButton(enabled = !submitting, onClick = {
                                submitting = true
                                restoreError = null
                                scope.launch {
                                    try {
                                        viewModel.restoreVersion(currentHistory, selected, verify)
                                        viewModel.showOverlay(Overlay.Queue)
                                    } catch (error: Exception) {
                                        ensureActive()
                                        restoreError = error.message ?: "Could not queue the restore"
                                    } finally { submitting = false }
                                }
                            }) { Text("Restore") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VersionRow(
    version: StoredFileVersion,
    canRestore: Boolean,
    enabled: Boolean,
    onDownload: () -> Unit,
    onRestore: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(versionTimestamp(version.storedAt))
        val details = listOfNotNull("Current".takeIf { version.current }, version.entry.size?.let(::formatBytes))
        if (details.isNotEmpty()) Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row {
            TextButton(enabled = enabled && Capability.READ in version.entry.capabilities, onClick = onDownload) {
                Text("Download")
            }
            if (canRestore && !version.current) TextButton(enabled = enabled, onClick = onRestore) {
                Text("Restore as latest")
            }
        }
    }
}

private fun versionTimestamp(millis: Long): String =
    "${formatTimestamp(millis)}.${(millis % 1000).toString().padStart(3, '0')}"
