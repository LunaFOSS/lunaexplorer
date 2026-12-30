package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.lockbox.LockboxStorageProvider
import com.lunaexplorer.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private enum class Coverage { ALL, LISTED, STRICT }

@Composable
internal fun LockboxImportDialog(
    destination: NodeRef,
    viewModel: BrowserViewModel,
    showHidden: Boolean,
    source: Entry? = null,
    initialManifest: Entry? = null,
    onDismiss: () -> Unit,
    onImport: () -> Unit = onDismiss,
) {
    val existing = source == null
    val id = destination.provider
    LockboxTagScreen(id, viewModel, onDismiss) {
        val scope = rememberCoroutineScope()
        val version = viewModel.lockboxVersion(id)?.collectAsState()?.value
        var manifest by remember { mutableStateOf(initialManifest) }
        var choosing by remember { mutableStateOf(false) }
        var mode by remember { mutableStateOf(CatalogTagMode.ADD) }
        var coverage by remember { mutableStateOf(Coverage.ALL) }
        var hidden by remember { mutableStateOf(false) }
        var name by remember { mutableStateOf(source?.name.orEmpty()) }
        val shared = remember { LockboxTagInput() }
        var preview by remember(version, manifest, coverage, hidden, mode, shared.value.text, shared.separator, name) {
            mutableStateOf<TagImportReport?>(null)
        }
        var problem by remember(manifest, coverage, hidden, mode, shared.value.text, shared.separator, name) { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        val report = preview
        val selected = manifest

        fun proceed(queue: Boolean = false) {
            if (busy || version == null) return
            problem = null
            if (!existing) {
                try {
                    LockboxStorageProvider.validateComponent(name)
                } catch (_: StorageException) {
                    problem = "Choose a valid name for the imported item."
                    return
                }
            }
            val tags = try {
                if (selected == null) shared.tags() else emptyList()
            } catch (_: IllegalArgumentException) {
                problem = "Invalid tag or incomplete quotes"
                return
            }
            val options = TagImportOptions(sharedTags = tags, singleFile = source?.directory == false,
                mode = mode, listedOnly = coverage == Coverage.LISTED, strict = coverage == Coverage.STRICT,
                excludeHidden = hidden)
            if (source != null && queue) {
                viewModel.operations.importIntoVault(destination, listOf(source), selected, options, name)
                onImport()
                return
            }
            busy = true
            scope.launch {
                try {
                    val result = if (source != null) {
                        viewModel.operations.previewLockboxImport(destination, source, selected, name, options)
                    } else {
                        viewModel.operations.importLockboxTags(destination, requireNotNull(selected), options,
                            applyVersion = version.takeIf { report != null })
                    }
                    ensureActive()
                    if (report == null) {
                        preview = result
                    } else {
                        viewModel.showMessage(if (result.files == 1) "Updated tags on 1 file" else "Updated tags on ${result.files} files")
                        onDismiss()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    ensureActive()
                    preview = null
                    problem = importFailure(failure)
                } finally {
                    busy = false
                }
            }
        }

        ToolBar(if (existing) "Import tags" else "Import with tags", onDismiss)
        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(if (report == null) "Checking files and tags…" else "Updating tags…", Modifier.padding(16.dp))
            TextButton(onClick = onDismiss, modifier = Modifier.padding(horizontal = 12.dp)) { Text("Cancel") }
        } else {
            Column(Modifier.weight(1f).fillMaxWidth().fastVerticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 24.dp, top = 8.dp, bottom = 12.dp)) {
                if (report != null) {
                    Text("Import preview", style = MaterialTheme.typography.titleMedium)
                    if (existing) Text(when (mode) {
                        CatalogTagMode.REPLACE -> "Replace all tags on matching files"
                        CatalogTagMode.REMOVE -> "Remove listed tags from matching files"
                        CatalogTagMode.ADD -> "Add tags to matching files"
                    }) else Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    ReportCounts(report, existing, selected != null)
                    TextButton(onClick = { preview = null }) { Text("Change options") }
                } else {
                    if (source != null) {
                        OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true,
                            label = { Text(if (source.directory) "New folder name" else "Filename") })
                        if (source.directory) SwitchRow("Exclude hidden files and folders", hidden) { hidden = it }
                    } else {
                        Text("Match paths relative to this folder", style = MaterialTheme.typography.titleSmall)
                        val browser by viewModel.state.collectAsState()
                        Text(browser.location?.title.orEmpty(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    if (source?.directory != false) {
                        SettingsSectionHeading("Tag manifest", divider = !existing)
                        Text("JSONL, JSON, CSV, TSV or TXT", style = MaterialTheme.typography.bodyMedium)
                        selected?.let { Text(it.name, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { choosing = true }) {
                                Text(if (selected == null) "Choose manifest…" else "Change manifest…")
                            }
                            if (!existing && selected != null) TextButton(onClick = {
                                manifest = null
                                coverage = Coverage.ALL
                            }) { Text("Remove") }
                        }
                    }
                    if (existing) {
                        SettingsSectionHeading("For matching files")
                        ChoiceRow("Add tags", mode == CatalogTagMode.ADD) { mode = CatalogTagMode.ADD }
                        ChoiceRow("Remove tags", mode == CatalogTagMode.REMOVE) { mode = CatalogTagMode.REMOVE }
                        ChoiceRow("Replace all tags", mode == CatalogTagMode.REPLACE) { mode = CatalogTagMode.REPLACE }
                        SwitchRow("Require every row to match", coverage == Coverage.STRICT) {
                            coverage = if (it) Coverage.STRICT else Coverage.ALL
                        }
                    } else if (selected != null) {
                        SettingsSectionHeading("Files to import")
                        ChoiceRow("All files, unlisted files untagged", coverage == Coverage.ALL) { coverage = Coverage.ALL }
                        ChoiceRow("Listed files only", coverage == Coverage.LISTED) { coverage = Coverage.LISTED }
                        ChoiceRow("Require exact coverage", coverage == Coverage.STRICT) { coverage = Coverage.STRICT }
                    } else {
                        LockboxTagField(shared, if (source?.directory == true) "Tags for all files" else "Tags",
                            minLines = 2, maxLines = 6)
                    }
                }
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 12.dp)) }
            }
            HorizontalDivider()
            FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onDismiss) { Text("Cancel") }
                if (source != null) {
                    if (report == null) TextButton(onClick = { proceed() }, enabled = version != null && name.isNotEmpty()) {
                        Text("Preview import")
                    }
                    Button(onClick = { proceed(queue = true) },
                        enabled = version != null && name.isNotEmpty() && report?.files != 0) { Text("Continue") }
                } else {
                    Button(onClick = { proceed() }, enabled = version != null && selected != null && report?.files != 0) {
                        Text(when (val count = report?.files) {
                            null -> "Preview import"
                            1 -> "Apply to 1 file"
                            else -> "Apply to $count files"
                        })
                    }
                }
            }
        }
        if (choosing) {
            LocalVaultFileChooser(viewModel, showHidden, opening = true, onDismiss = { choosing = false }, title = "Tag manifest") {
                manifest = it
                choosing = false
                problem = null
            }
        }
    }
}

@Composable
private fun ReportCounts(report: TagImportReport, existing: Boolean, hasManifest: Boolean) {
    @Composable fun count(label: String, value: Number) {
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Text(label, Modifier.weight(1f))
            Text(value.toString())
        }
    }
    count(if (existing) "Files to change" else "Files to copy", report.files)
    if (hasManifest) {
        count("Matched files", report.matched)
        count("Unmatched rows", report.missing)
        count("Unlisted files", report.unlisted)
        count("Duplicate tags removed", report.duplicatesRemoved)
    }
    if (report.hidden > 0) count("Hidden items skipped", report.hidden)
    if (report.unsupported > 0) count("Unsupported items skipped", report.unsupported)
}

private fun importFailure(failure: Exception): String = when (val detail = failure.storageFailureDetail) {
    is StorageFailureDetail.InvalidTagManifest -> when {
        detail.tooLarge -> "Too many files or tags. Split the import into smaller batches."
        detail.missing -> "Some files or manifest rows are missing a match."
        detail.line != null -> "Check the path and tags on manifest line " + detail.line
        else -> "Check the manifest format and keep it outside the source folder."
    }
    StorageFailureDetail.UncertainVaultCommit -> "Save outcome unknown. Lock and reopen the vault before retrying."
    else -> when ((failure as? StorageException)?.reason) {
        StorageError.CONFLICT -> "Selection changed or name already in use. Check the destination and try again."
        StorageError.INVALID_NAME -> "Invalid path, tag or manifest"
        StorageError.NOT_FOUND -> "A file could not be matched."
        else -> "Could not import. Check the selected files and vault access."
    }
}

@Composable
internal fun LockboxOutputPath(directory: Entry, viewModel: BrowserViewModel) {
    key(directory.ref) {
        val path by produceState(directory.name) {
            value = viewModel.files.shownPathOf(directory.ref) ?: directory.name
        }
        Text(path)
    }
}

@Composable
internal fun LockboxExportTagsDialog(id: String, viewModel: BrowserViewModel, showHidden: Boolean, dismiss: () -> Unit) {
    LockboxTagScreen(id, viewModel, dismiss) {
        val scope = rememberCoroutineScope()
        var folder by remember { mutableStateOf<Entry?>(null) }
        var choosing by remember { mutableStateOf(false) }
        var name by remember { mutableStateOf("tags.jsonl") }
        var saving by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        val selected = folder
        ToolBar("Export vault tags", dismiss)
        Column(Modifier.fillMaxWidth().fastVerticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Export all file paths and tags as unencrypted JSON Lines outside the vault?",
                style = MaterialTheme.typography.titleMedium)
            if (saving) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(onClick = dismiss) { Text("Cancel") }
            } else {
                TextButton(onClick = { choosing = true }) { Text(if (selected == null) "Choose folder…" else "Change folder…") }
                selected?.let { LockboxOutputPath(it, viewModel) }
                OutlinedTextField(name, { name = it; error = null }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Filename") })
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (selected != null) {
                    Button(enabled = name.isNotBlank(), onClick = {
                        saving = true
                        scope.launch {
                            try {
                                val count = viewModel.operations.exportLockboxTags(id, selected, name)
                                ensureActive()
                                viewModel.showMessage(if (count == 1) "Exported tags for 1 file" else "Exported tags for $count files")
                                dismiss()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                ensureActive()
                                error = if (failure.storageFailureDetail == StorageFailureDetail.UncertainVaultCommit)
                                    "Export unconfirmed. Check for a plaintext file before retrying."
                                else "Could not export. Choose a new filename outside any vault."
                            } finally { saving = false }
                        }
                    }) { Text("Export unencrypted tags") }
                }
            }
        }
        if (choosing) {
            LocalVaultFileChooser(viewModel, showHidden, opening = false, onDismiss = { choosing = false }, title = "Export folder") {
                folder = it
                error = null
                choosing = false
            }
        }
    }
}
