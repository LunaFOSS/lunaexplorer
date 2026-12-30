package com.lunaexplorer.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.lockbox.LockboxTagMode
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageFailureDetail
import com.lunaexplorer.core.storageFailureDetail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val LockboxTagMode?.label get() = when (this) {
    null -> "Keep tags"
    LockboxTagMode.ADD -> "Add tags"
    LockboxTagMode.REMOVE -> "Remove tags"
    LockboxTagMode.REPLACE -> "Replace tags"
}

private enum class BatchPage { OPTIONS, FOLDERS, REVIEW }

@Stable
private class LockboxChanges(val action: LockboxAction) {
    var folder by mutableStateOf("")
    var flatten by mutableStateOf(false)
    var mode by mutableStateOf(if (action == LockboxAction.TAGS) LockboxTagMode.ADD else null)
    val input = LockboxTagInput()
    var tags by mutableStateOf<List<String>>(emptyList())
    val destination get() = folder.takeIf { action == LockboxAction.MOVE }
    val validFolder get() = folder.isEmpty() || validLockboxPath(folder)

    fun destinationFor(path: String): String {
        val relative = if (flatten) path.substringAfterLast('/') else path
        return if (folder.isEmpty()) relative else "$folder/$relative"
    }

    fun prepare(): Boolean {
        if (!validFolder) return false
        tags = try {
            if (mode == null) emptyList() else input.tags()
        } catch (_: IllegalArgumentException) {
            return false
        }
        return mode == null || mode == LockboxTagMode.REPLACE || tags.isNotEmpty()
    }
}

@Composable
internal fun LockboxBatchDialog(
    id: String,
    viewModel: BrowserViewModel,
    batch: LockboxBatch,
    vocabulary: LockboxVocabulary?,
    dismiss: () -> Unit,
    done: () -> Unit,
) {
    val changes = remember(batch) { LockboxChanges(batch.action) }
    val deleting = batch.action == LockboxAction.DELETE
    var page by remember(batch) { mutableStateOf(if (deleting) BatchPage.REVIEW else BatchPage.OPTIONS) }
    var failure by remember(batch) { mutableStateOf<String?>(null) }
    var saving by remember(batch) { mutableStateOf(false) }
    var operation by remember(batch) { mutableStateOf<Job?>(null) }
    var uncertain by remember(batch) { mutableStateOf(false) }
    fun back() {
        if (saving) return
        failure = null
        if (page == BatchPage.OPTIONS || deleting || uncertain) dismiss() else page = BatchPage.OPTIONS
    }

    LockboxTagScreen(id, viewModel, ::back) {
        val version = viewModel.lockboxVersion(id)?.collectAsState()?.value ?: return@LockboxTagScreen
        val stale = !saving && (version != batch.version || !viewModel.canSetLockboxTags(id))
        val scope = rememberCoroutineScope()
        var selection by remember(batch) { mutableStateOf<List<Pair<String, Entry>>?>(null, referentialEqualityPolicy()) }
        LaunchedEffect(batch) {
            val files = withContext(Dispatchers.Default) { batch.selectedFiles() }
            if (viewModel.isLockbox(id)) selection = files
        }
        BackHandler { back() }
        val files = selection
        when {
            stale && !uncertain -> {
                ToolBar(batch.action.label, dismiss)
                Text("Vault changed. Select files again.", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
            }
            files == null -> {
                ToolBar(batch.action.label, ::back)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            page == BatchPage.FOLDERS -> LockboxFolders(id, viewModel, ::back) { path ->
                changes.folder = path
                if (path.isEmpty()) changes.flatten = true
                back()
            }
            page == BatchPage.OPTIONS -> {
                ToolBar(batch.action.label, ::back) {
                    TextButton(enabled = changes.validFolder && (changes.destination != "" || changes.flatten), onClick = {
                        if (changes.prepare()) {
                            failure = null
                            page = BatchPage.REVIEW
                        } else failure = "Enter valid tags or check the quotes."
                    }) { Text("Review") }
                }
                failure?.let { Text(it, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error) }
                LockboxOptions(id, viewModel, changes, vocabulary, files) { page = BatchPage.FOLDERS }
            }
            else -> {
                val confirm = when (batch.action) {
                    LockboxAction.TAGS -> "Apply"
                    LockboxAction.MOVE -> "Move"
                    LockboxAction.DELETE -> "Delete"
                }
                ToolBar("Review", ::back) {
                    TextButton(enabled = !saving && !uncertain, onClick = {
                        if (saving || uncertain) return@TextButton
                        saving = true
                        failure = null
                        operation = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            try {
                                val entries = withContext(Dispatchers.Default) { files.map { ensureActive(); it.second } }
                                viewModel.editLockboxFiles(id, entries, changes.destination, changes.flatten,
                                    changes.mode, changes.tags, deleting)
                                done()
                            } catch (cancelled: CancellationException) {
                                if (scope.isActive) {
                                    uncertain = true
                                    failure = "Cancellation requested. Check Operations before retrying."
                                }
                                throw cancelled
                            } catch (error: Exception) {
                                ensureActive()
                                uncertain = error.storageFailureDetail == StorageFailureDetail.UncertainVaultCommit
                                failure = when {
                                    uncertain -> "Save unconfirmed. Lock and reopen the vault before retrying."
                                    error is StorageException && error.reason == StorageError.CONFLICT ->
                                        "Vault changed or paths conflict. Check the selection and destination."
                                    error is StorageException && error.reason == StorageError.INVALID_NAME ->
                                        "Check the destination and tags"
                                    else -> {
                                        uncertain = true
                                        "Changes unconfirmed. Check Operations before retrying."
                                    }
                                }
                            } finally { saving = false }
                        }
                    }) {
                        Text("$confirm ${files.size}", color = if (deleting && !saving && !uncertain) MaterialTheme.colorScheme.error
                            else LocalContentColor.current)
                    }
                }
                if (saving) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        LinearProgressIndicator(Modifier.weight(1f))
                        TextButton(onClick = { operation?.cancel() }) { Text("Cancel") }
                    }
                }
                failure?.let { Text(it, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error) }
                LockboxReview(changes, files)
            }
        }
    }
}

@Composable
private fun ColumnScope.LockboxOptions(id: String, viewModel: BrowserViewModel, changes: LockboxChanges,
    vocabulary: LockboxVocabulary?, files: List<Pair<String, Entry>>, choose: () -> Unit) {
    FastLazyColumn(Modifier.fillMaxWidth().weight(1f),
        contentPadding = PaddingValues(start = 16.dp, end = 24.dp, bottom = 12.dp)) {
        item {
            LockboxEditFields(id, viewModel, changes, vocabulary, files.size, choose)
            SettingsSectionHeading("Current tags")
        }
        items(files.size, key = { files[it].second.ref.key }) { index ->
            val (path, entry) = files[index]
            LockboxCurrentTags(path, entry, viewModel)
            HorizontalDivider()
        }
    }
}

@Composable
private fun LockboxEditFields(id: String, viewModel: BrowserViewModel, changes: LockboxChanges,
    vocabulary: LockboxVocabulary?, count: Int, choose: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text("$count selected", style = MaterialTheme.typography.titleMedium)
        val moving = changes.action == LockboxAction.MOVE
        if (moving) {
            OutlinedTextField(changes.folder, { changes.folder = it }, Modifier.fillMaxWidth(),
                label = { Text("Destination folder") }, placeholder = { Text(if (changes.flatten) "Vault root" else "Photos/Archive") },
                trailingIcon = { ToolIcon(Icons.Outlined.FolderOpen, "Choose folder", onClick = choose) },
                singleLine = true, isError = !changes.validFolder)
            if (!changes.validFolder) Text("Enter a vault-relative folder path", color = MaterialTheme.colorScheme.error)
            SwitchRow("Flatten folders", changes.flatten) { changes.flatten = it }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (moving) FilterChip(changes.mode == null, { changes.mode = null }, label = { Text("Keep tags") })
            for (mode in LockboxTagMode.entries) {
                FilterChip(changes.mode == mode, { changes.mode = mode }, label = { Text(mode.label) })
            }
        }
        if (changes.mode != null) {
            LockboxTagField(changes.input, "Tags")
            LockboxTagSuggestions(id, viewModel, changes.input, vocabulary)
        }
    }
}

private class TagPreview(val labels: List<String>, val total: Int)

@Composable
private fun LockboxCurrentTags(path: String, entry: Entry, viewModel: BrowserViewModel) {
    val ref = entry.ref
    var preview by remember(ref) { mutableStateOf<TagPreview?>(null) }
    var failed by remember(ref) { mutableStateOf(false) }
    var inspecting by remember(ref) { mutableStateOf(false) }
    LaunchedEffect(ref) {
        try {
            val tags = viewModel.readLockboxTags(ref)
            ensureActive()
            if (viewModel.isLockbox(ref.provider)) preview = TagPreview(tags.take(6), tags.size)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ensureActive()
            failed = true
        }
    }
    val tags = preview
    val hasTags = tags != null && tags.total > 0
    Row(Modifier.fillMaxWidth().clickable(enabled = hasTags, onClickLabel = "View all tags") { inspecting = true }
        .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(path, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            when {
                failed -> Text("Could not read tags", color = MaterialTheme.colorScheme.error)
                tags == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                tags.total == 0 -> Text("No tags", color = MaterialTheme.colorScheme.onSurfaceVariant)
                else -> FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (tag in tags.labels) {
                        Text(lockboxTagLabel(tag), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    if (tags.total > tags.labels.size) Text("+${tags.total - tags.labels.size}")
                }
            }
        }
        if (hasTags) Icon(Icons.Outlined.ChevronRight, null, Modifier.padding(start = 8.dp))
    }
    if (inspecting) LockboxTagsDialog(ref, viewModel, readOnly = true) { inspecting = false }
}

@Composable
private fun ColumnScope.LockboxReview(changes: LockboxChanges, files: List<Pair<String, Entry>>) {
    FastLazyColumn(Modifier.fillMaxWidth().weight(1f),
        contentPadding = PaddingValues(start = 16.dp, end = 20.dp, top = 8.dp, bottom = 16.dp)) {
        item {
            if (changes.action == LockboxAction.DELETE) {
                Text("Permanently delete ${files.size} from the vault?", style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.error)
            } else {
                changes.destination?.let { path ->
                    Text(if (changes.flatten) "Move filenames only" else "Move with folder structure", style = MaterialTheme.typography.titleMedium)
                    Text(path.ifEmpty { "Vault root" })
                }
                if (changes.mode != null) {
                    if (changes.tags.isEmpty()) Text("Clear all tags", color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.titleMedium)
                    else Text(changes.mode.label, style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        items(changes.tags) { tag -> Text(lockboxTagLabel(tag)) }
        item { SettingsSectionHeading("${files.size} selected") }
        items(files.size, key = { files[it].second.ref.key }) { index ->
            val path = files[index].first
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                Text(path)
                if (changes.destination != null) Text("→ ${changes.destinationFor(path)}", color = MaterialTheme.colorScheme.primary)
            }
            HorizontalDivider()
        }
    }
}

@Composable
internal fun ColumnScope.LockboxFolders(id: String, viewModel: BrowserViewModel, back: () -> Unit, choose: (String) -> Unit) {
    var filter by remember { mutableStateOf("") }
    var folders by remember { mutableStateOf<List<String>?>(null, referentialEqualityPolicy()) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(id) {
        try {
            folders = viewModel.lockboxFolders(id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ensureActive()
            failed = true
        }
    }
    var matches by remember(filter) { mutableStateOf<List<String>?>(null, referentialEqualityPolicy()) }
    LaunchedEffect(filter, folders) {
        val all = folders ?: return@LaunchedEffect
        matches = if (filter.isEmpty()) all else withContext(Dispatchers.Default) {
            all.filter { ensureActive(); it.contains(filter, ignoreCase = true) }
        }
    }
    ToolBar("Choose folder", back)
    OutlinedTextField(filter, { filter = it }, Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        label = { Text("Filter folders") }, singleLine = true)
    val rows = matches
    when {
        failed -> Text("Could not read folders", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
        rows == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        rows.isEmpty() -> Text("No matching folders", Modifier.padding(16.dp))
        else -> FastLazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(end = 12.dp)) {
            items(rows) { path ->
                Row(Modifier.fillMaxWidth().clickable { choose(path) }.heightIn(min = 52.dp).padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.FolderOpen, null)
                    Text(path.ifEmpty { "Vault root" }, Modifier.padding(start = 12.dp))
                }
            }
        }
    }
}
