@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.lunaexplorer.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import com.lunaexplorer.core.ChecksumResult
import com.lunaexplorer.core.ChecksumStatus
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.ManifestChecksum
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

internal fun isChecksumManifest(name: String): Boolean = name.endsWith(".sha256", ignoreCase = true)

@Composable
internal fun ChecksumManifestSave(entries: List<Entry>, base: NodeRef, destination: Pair<Entry, String>?,
    viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    val state by viewModel.state.collectAsState()
    SaveToFolderDialog(viewModel, "checksums.sha256", state.preferences.showHidden, state.session.skipVaultTransferWarning,
        onDismiss = onDismiss, failureMessage = "Could not create the checksum manifest",
        sourceVault = base.provider.takeIf { base.isVaultEntry }, initialDestination = destination, sourceFolder = base) { folder, name, confirmed ->
        viewModel.files.saveChecksumManifest(entries, base, folder, name, confirmed)
    }
}

private enum class ChecksumTargetType { FOLDER, FILE }
private data class ChecksumTarget(val ref: NodeRef, val path: String, val type: ChecksumTargetType)

@Composable
internal fun ChecksumManifestViewer(entry: Entry, viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    var target by remember(entry.ref) { mutableStateOf<ChecksumTarget?>(null) }
    var choosing by remember(entry.ref) { mutableStateOf<ChecksumTargetType?>(null) }
    var loadingFolder by remember(entry.ref) { mutableStateOf(true) }
    var verifying by remember(entry.ref) { mutableStateOf(false) }
    var results by remember(entry.ref) { mutableStateOf<List<ChecksumResult>?>(null) }
    var error by remember(entry.ref) { mutableStateOf<String?>(null) }
    var choices by remember(entry.ref, target) { mutableStateOf<List<ManifestChecksum>?>(null) }
    var chosenChecksum by remember(entry.ref, target) { mutableStateOf<ManifestChecksum?>(null) }
    val state by viewModel.state.collectAsState()
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val sourceVault = entry.ref.provider.takeIf { entry.ref.isVaultEntry }
    val targetVault = target?.ref?.takeIf { it.isVaultEntry }?.provider
    val privateContent = sourceVault != null || targetVault != null
    val screenshots = LocalVaultScreenshots.current
    val secure = if (screenshots.dialog(sourceVault) == SecureFlagPolicy.SecureOn ||
        screenshots.dialog(targetVault) == SecureFlagPolicy.SecureOn) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit
    ProtectDialogOverview(privateContent && screenshots.block)

    LaunchedEffect(entry.ref) {
        try {
            val parent = viewModel.files.checksumManifestParent(entry)
            if (parent != null) {
                target = ChecksumTarget(parent, viewModel.files.shownPathOf(parent) ?: "Containing folder", ChecksumTargetType.FOLDER)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ensureActive()
            error = failure.message ?: "Could not open the containing folder"
        } finally {
            loadingFolder = false
        }
    }

    val targetLocked = targetVault != null && targetVault !in unlocked
    LaunchedEffect(targetLocked) {
        if (targetLocked) {
            verifying = false
            results = null
            target = null
            error = "Vault closed"
        }
    }
    LaunchedEffect(verifying, target, targetLocked) {
        val selected = target ?: return@LaunchedEffect
        if (!verifying || targetLocked) return@LaunchedEffect
        try {
            if (selected.type == ChecksumTargetType.FOLDER) {
                results = viewModel.files.verifyChecksumManifest(entry, selected.ref)
            } else {
                val expected = chosenChecksum ?: run {
                    val checksums = viewModel.files.manifestFileChecksums(entry)
                    require(checksums.isNotEmpty()) { "No valid checksums to verify" }
                    checksums.singleOrNull() ?: run {
                        choices = checksums
                        return@LaunchedEffect
                    }
                }
                results = listOf(viewModel.files.verifyManifestFile(selected.ref, expected))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ensureActive()
            error = failure.message ?: "Could not verify checksums"
        } finally {
            verifying = false
        }
    }

    FullScreenDialog(onDismissRequest = onDismiss, securePolicy = secure,
        content = vaultDialogContent(privateContent) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                    ToolBar(entry.name, onDismiss)
                    FlowRow(Modifier.padding(horizontal = 16.dp)) {
                        TextButton(enabled = !verifying && !loadingFolder, onClick = { choosing = ChecksumTargetType.FOLDER }) {
                            Text("Choose folder…")
                        }
                        TextButton(enabled = !verifying && !loadingFolder, onClick = { choosing = ChecksumTargetType.FILE }) {
                            Text("Choose file…")
                        }
                        TextButton(enabled = target != null && !verifying && !targetLocked, onClick = {
                            results = null
                            error = null
                            choices = null
                            chosenChecksum = null
                            verifying = true
                        }) { Text("Verify") }
                    }
                    if (!targetLocked) target?.path?.let { Text(it, Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) }
                    if (verifying) LinearProgressIndicator(Modifier.fillMaxWidth())
                    error?.let { Text(it, Modifier.padding(20.dp), color = MaterialTheme.colorScheme.error) }
                    if (!targetLocked) {
                        choices?.let { available ->
                            ChecksumChoices(available) { expected ->
                                chosenChecksum = expected
                                choices = null
                                verifying = true
                            }
                        }
                        results?.let { ChecksumResultList(it) }
                    }
                }
            }
        },
    )
    choosing?.let { type ->
        val dismiss = { choosing = null }
        val choose: (NodeRef, String) -> Unit = { ref, path ->
            target = ChecksumTarget(ref, path, type)
            choosing = null
            results = null
            error = null
            choices = null
            chosenChecksum = null
        }
        when (type) {
            ChecksumTargetType.FOLDER -> ReadableFolderChooser(viewModel, state.preferences.showHidden, dismiss, onChoose = choose)
            ChecksumTargetType.FILE -> ReadableFileChooser(viewModel, state.preferences.showHidden, dismiss) { file, path ->
                choose(file.ref, path)
            }
        }
    }
}

@Composable
private fun ChecksumChoices(checksums: List<ManifestChecksum>, onChoose: (ManifestChecksum) -> Unit) {
    val counts = remember(checksums) { checksums.groupingBy { it.path }.eachCount() }
    Text("Choose a checksum", Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleSmall)
    HorizontalDivider()
    LazyColumn {
        items(checksums) { checksum ->
            val duplicate = (counts[checksum.path] ?: 0) > 1
            ListItem(headlineContent = { Text(checksum.path) },
                supportingContent = if (duplicate) { { Text(checksum.sha256) } } else null,
                modifier = Modifier.clickable(role = Role.Button) { onChoose(checksum) })
        }
    }
}

@Composable
private fun ChecksumResultList(results: List<ChecksumResult>) {
    val counts = remember(results) { results.groupingBy { it.status }.eachCount() }
    val summary = ChecksumStatus.entries.mapNotNull { status -> counts[status]?.let { "$it ${status.label}" } }.joinToString(" · ")
    Text(summary, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleSmall)
    HorizontalDivider()
    LazyColumn {
        items(results) { row ->
            ListItem(headlineContent = { Text(row.path) }, supportingContent = { Text(row.status.label) })
        }
    }
}

private val ChecksumStatus.label: String get() = when (this) {
    ChecksumStatus.MATCH -> "Matched"
    ChecksumStatus.CHANGED -> "Changed"
    ChecksumStatus.MISSING -> "Missing"
    ChecksumStatus.UNREADABLE -> "Unreadable"
    ChecksumStatus.INVALID -> "Invalid"
}
