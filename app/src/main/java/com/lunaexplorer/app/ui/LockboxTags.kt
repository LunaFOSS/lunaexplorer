package com.lunaexplorer.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.FormatListBulleted
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.automirrored.outlined.Label
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.ViewCompact
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageFailureDetail
import com.lunaexplorer.core.storageFailureDetail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
internal fun LockboxTagScreen(id: String, viewModel: BrowserViewModel, dismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit) {
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    if (id !in unlocked) {
        LaunchedEffect(id) { dismiss() }
        return
    }
    ProtectDialogOverview(true)
    key(id) {
        FullScreenDialog(dismiss, SecureFlagPolicy.SecureOn, vaultDialogContent(true) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), content = content)
            }
        })
    }
}

@Composable
internal fun LockboxImageTags(ref: NodeRef, viewModel: BrowserViewModel, protectedGallery: Boolean, settled: Boolean,
    onTagSearch: ((String) -> Unit)?, onTagsCommitted: (Entry) -> Unit = {}) {
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    if (ref.provider !in unlocked) return
    var showing by remember(ref) { mutableStateOf(false) }
    val version = viewModel.lockboxVersion(ref.provider)?.collectAsState()?.value ?: return
    val secure = protectedGallery || LocalVaultScreenshots.current.blocks(ref)
    var preview by remember(ref, version, secure) { mutableStateOf<String?>(null) }
    if (secure && settled && preview == null) {
        LaunchedEffect(ref, version) {
            try {
                val tags = viewModel.readLockboxTags(ref)
                ensureActive()
                preview = if (tags.isEmpty()) "No tags" else
                    tags.joinToString("  ·  ", limit = 6) { lockboxTagLabel(it).take(160) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) { ensureActive() }
        }
    }
    Surface(onClick = { showing = true }, enabled = settled,
        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(horizontal = 12.dp, vertical = 16.dp),
        shape = MaterialTheme.shapes.large, color = Color.Black.copy(alpha = .72f), contentColor = Color.White) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.AutoMirrored.Outlined.Label, "Lockbox tags", Modifier.size(20.dp))
            Text(if (settled) preview ?: "Tags" else "Tags", Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Outlined.ChevronRight, null, Modifier.size(18.dp))
        }
    }
    if (showing) LockboxTagsDialog(ref, viewModel, onTagSearch, onTagsCommitted = onTagsCommitted) { showing = false }
}

@Composable
internal fun LockboxTagsDialog(ref: NodeRef, viewModel: BrowserViewModel, onTagSearch: ((String) -> Unit)? = null,
    readOnly: Boolean = false, onTagsCommitted: (Entry) -> Unit = {}, dismiss: () -> Unit) {
    var saving by remember(ref) { mutableStateOf(false) }
    val close = { if (!saving) dismiss() }
    LockboxTagScreen(ref.provider, viewModel, close) {
        val writable = !readOnly && viewModel.canSetLockboxTags(ref.provider)
        var original by remember(ref) { mutableStateOf<List<String>?>(null) }
        var removed by remember(ref) { mutableStateOf(emptySet<String>()) }
        val newTags = remember(ref) { LockboxTagInput() }
        var help by remember(ref) { mutableStateOf(false) }
        var failure by remember(ref) { mutableStateOf<String?>(null) }
        var compact by remember(ref) { mutableStateOf(false) }
        var selecting by remember(ref) { mutableStateOf(!writable && onTagSearch != null) }
        var selected by remember(ref) { mutableStateOf(emptySet<String>()) }
        var searchError by remember(ref) { mutableStateOf<String?>(null) }
        val editing = writable && !selecting
        val changed = removed.isNotEmpty() || newTags.value.text.isNotBlank()
        fun toggle(tag: String) {
            if (tag !in selected && selected.size >= 256) {
                searchError = "Select up to 256 tags"
                return
            }
            searchError = null
            selected = if (tag in selected) selected - tag else selected + tag
        }
        val scope = rememberCoroutineScope()
        LaunchedEffect(ref) {
            try {
                original = viewModel.readLockboxTags(ref)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                failure = "Could not read Lockbox tags"
            }
        }
        ToolBar("Lockbox tags", close) {
            if (selecting && onTagSearch != null) {
                TextButton(enabled = selected.isNotEmpty(), onClick = {
                    val query = selected.joinToString(" ") { lockboxLiteral(it) }
                    if (query.encodeToByteArray().size > 65_536) {
                        searchError = "Query exceeds 64 KiB. Select fewer tags."
                    } else if (selected.isNotEmpty() && viewModel.isLockbox(ref.provider)) {
                        dismiss()
                        onTagSearch(query)
                    }
                }) {
                    Text(if (selected.isEmpty()) "Search" else "Search (${selected.size})")
                }
            }
            if (editing) ToolIcon(Icons.AutoMirrored.Outlined.HelpOutline, "Tag syntax") { help = !help }
            if (editing) TextButton(enabled = !saving && original != null && changed,
                onClick = {
                    val before = original ?: return@TextButton
                    val added = try {
                        newTags.tags()
                    } catch (_: IllegalArgumentException) {
                        failure = "Invalid tag or incomplete quotes"
                        return@TextButton
                    }
                    val tags = (before.filterNot { it in removed } + added).distinct()
                    saving = true
                    failure = null
                    scope.launch {
                        try {
                            if (tags != before) onTagsCommitted(viewModel.writeLockboxTags(ref, tags, before))
                            dismiss()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            ensureActive()
                            failure = when {
                                error.storageFailureDetail == StorageFailureDetail.UncertainVaultCommit ->
                                    "Save outcome unknown. Lock and reopen the vault before retrying."
                                error is StorageException && error.reason == StorageError.CONFLICT ->
                                    "Vault changed. Lock and reopen before editing tags."
                                else -> "Invalid tags or vault unavailable"
                            }
                        } finally { saving = false }
                    }
                }) { Text("Save") }
        }
        if (saving || original == null && failure == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        failure?.let { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
        original?.let { tags ->
            if (onTagSearch != null && tags.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).fastHorizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = !saving && !changed, onClick = { compact = !compact; selecting = true }) {
                        Icon(if (compact) Icons.AutoMirrored.Outlined.FormatListBulleted else Icons.Outlined.ViewCompact,
                            null, Modifier.size(18.dp))
                        Text(if (compact) "List" else "Compact", Modifier.padding(start = 6.dp))
                    }
                    if (writable) TextButton(enabled = !saving && !changed, onClick = {
                        compact = false
                        selecting = !selecting
                    }) {
                        Icon(if (selecting) Icons.Outlined.Edit else Icons.Outlined.Search, null, Modifier.size(18.dp))
                        Text(if (selecting) "Edit tags" else "Select tags", Modifier.padding(start = 6.dp))
                    }
                    if (selecting && selected.isNotEmpty()) ToolIcon(Icons.Outlined.Close, "Clear tag selection") {
                        selected = emptySet()
                        searchError = null
                    }
                }
                if (selecting) searchError?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
            }
            if (editing) Column(Modifier.fillMaxWidth().fastVerticalScroll(rememberScrollState())) {
                if (help) Text("Tags are case-sensitive. Use Commas for multi-word tags. " +
                    "With Spaces, use tag=\"blue sky\". To include a comma, use tag=\"blue, sky\". " +
                    "Escape quotes with \\\" and backslashes with \\\\.",
                    Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                LockboxTagField(newTags, "New tags", Modifier.padding(horizontal = 16.dp), enabled = !saving, maxLines = 2)
                if (!saving) LockboxTagSuggestions(ref.provider, viewModel, newTags)
            }
            if (tags.isEmpty()) Text("No tags", Modifier.padding(16.dp))
            if (compact) CompactLockboxTags(tags, selected, ::toggle)
            else FastLazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(start = 16.dp, end = 24.dp, bottom = 8.dp)) {
                items(tags) { tag ->
                    val checked = if (selecting) tag in selected else tag !in removed
                    val control = if (!editing && !selecting) Modifier else Modifier.toggleable(checked, enabled = !saving, role = Role.Checkbox) {
                        if (selecting) toggle(tag) else removed = if (it) removed - tag else removed + tag
                    }
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).then(control), verticalAlignment = Alignment.CenterVertically) {
                        if (editing || selecting) Checkbox(checked, onCheckedChange = null, enabled = !saving)
                        Text(lockboxTagLabel(tag), Modifier.padding(start = 12.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.CompactLockboxTags(tags: List<String>, selected: Set<String>, toggle: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    // Flow a bounded group at a time so a large tag list stays lazy.
    val group = 32
    FastLazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(start = 12.dp, end = 20.dp, bottom = 16.dp)) {
        items((tags.size + group - 1) / group) { index ->
            val start = index * group
            FlowRow(Modifier.fillMaxWidth()) {
                for (i in start until minOf(start + group, tags.size)) {
                    val tag = tags[i]
                    val checked = tag in selected
                    Text(lockboxTagLabel(tag), Modifier.padding(vertical = 2.dp).clip(MaterialTheme.shapes.small)
                        .background(if (checked) colors.primaryContainer else Color.Transparent)
                        .toggleable(checked, role = Role.Checkbox) { toggle(tag) }
                        .padding(horizontal = 5.dp, vertical = 3.dp),
                        color = if (checked) colors.onPrimaryContainer else colors.onSurface,
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Stable
internal class LockboxTagInput {
    var value by mutableStateOf(TextFieldValue())
    var separator by mutableStateOf(LockboxTagSeparator.SPACE)

    fun tags() = lockboxTagList(value.text, separator).distinct()
}

@Composable
internal fun LockboxTagField(input: LockboxTagInput, label: String, modifier: Modifier = Modifier,
    enabled: Boolean = true, minLines: Int = 1, maxLines: Int = 4) {
    val commas = input.separator == LockboxTagSeparator.COMMA
    Column(modifier.fillMaxWidth()) {
        OutlinedTextField(input.value, { input.value = it }, Modifier.fillMaxWidth(),
            label = { Text(label) }, enabled = enabled, minLines = minLines, maxLines = maxLines,
            placeholder = { Text(if (commas) "winter, blue sky" else "winter tag=\"blue sky\"") })
        Row(Modifier.fillMaxWidth().fastHorizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Split by", style = MaterialTheme.typography.labelLarge)
            FilterChip(!commas, { input.separator = LockboxTagSeparator.SPACE },
                label = { Text("Spaces") }, enabled = enabled)
            FilterChip(commas, { input.separator = LockboxTagSeparator.COMMA },
                label = { Text("Commas") }, enabled = enabled)
        }
    }
}

@Composable
internal fun LockboxTagSuggestions(id: String, viewModel: BrowserViewModel, input: LockboxTagInput,
    vocabulary: LockboxVocabulary? = null) {
    var loaded by remember(id) { mutableStateOf<LockboxVocabulary?>(null) }
    val value = input.value
    val completion = lockboxCompletion(value, query = false, separator = input.separator) ?: return
    if (vocabulary == null && loaded == null) LaunchedEffect(id) {
        try {
            val catalog = viewModel.lockboxCatalog(id)
            loaded = LockboxVocabulary(catalog.tagCounts, catalog.fileCount)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { ensureActive() }
    }
    LockboxSuggestions(vocabulary ?: loaded, completion.prefix) { tag -> input.value = completion.complete(value.text, tag) }
}
