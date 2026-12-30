package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.lockbox.LockboxCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

@Composable
internal fun LockboxDetailsDialog(id: String, viewModel: BrowserViewModel, browseTags: () -> Unit, dismiss: () -> Unit) {
    LockboxTagScreen(id, viewModel, dismiss) {
        val version = viewModel.lockboxVersion(id)?.collectAsState()?.value
        var catalog by remember(id, version) { mutableStateOf<LockboxCatalog?>(null, referentialEqualityPolicy()) }
        var failed by remember(id, version) { mutableStateOf(false) }
        LaunchedEffect(id, version) {
            try {
                catalog = viewModel.lockboxCatalog(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                failed = true
            }
        }
        ToolBar("Vault details", dismiss) {
            TextButton(enabled = catalog != null, onClick = { if (viewModel.isLockbox(id)) browseTags() }) {
                Text("Browse tags")
            }
        }
        val info = catalog
        if (failed) {
            Text("Could not read vault details", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
        } else if (info == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            Column(Modifier.weight(1f).fillMaxWidth().fastVerticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 24.dp, top = 8.dp, bottom = 16.dp)) {
                Text(info.title, style = MaterialTheme.typography.titleMedium)
                LockboxDetail("Format", "${info.kind.formatName} v${info.formatVersion}")
                LockboxDetail(if (info.kind.remote) "Protocol" else "Storage", info.kind.storageName)
                LockboxDetail("Access", if (info.writable) "Read and write" else "Read-only")
                LockboxWriteDefault(id, viewModel)
                LockboxDetail("Cipher", LockboxCipher.entries.firstOrNull { it.code == info.cipher }?.label ?: "Unknown")
                SettingsSectionHeading("Contents")
                LockboxDetail("Files", info.fileCount.toString())
                LockboxDetail("Folders", info.folderCount.toString())
                val size = formatBytes(info.bytes)
                LockboxDetail("Content size", if (info.bytes < 1024) size else "$size (${info.bytes} B)")
                SettingsSectionHeading("Tags")
                LockboxDetail("Distinct tags", info.tagCounts.size.toString())
                LockboxDetail("Tagged files", info.taggedFileCount.toString())
                LockboxDetail("Untagged files", (info.fileCount - info.taggedFileCount).toString())
                LockboxMaintenance(id, info, viewModel)
            }
        }
    }
}

@Composable
private fun LockboxDetail(label: String, value: String) {
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(vertical = 8.dp)) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(1f), textAlign = TextAlign.End)
    }
}
