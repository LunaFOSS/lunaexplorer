package com.lunaexplorer.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.AltRoute
import androidx.compose.material.icons.automirrored.outlined.Sort
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.lockbox.LockboxMatches
import com.lunaexplorer.core.Entry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@Composable
internal fun ColumnScope.LockboxTagBrowser(state: LockboxSearch, vocabulary: LockboxVocabulary?,
    matches: LockboxMatches?, allFiles: Boolean, failure: String?, back: () -> Unit, showResults: () -> Unit) {
    var filter by remember { mutableStateOf("") }
    var popular by remember { mutableStateOf(true) }
    var related by remember { mutableStateOf(false) }
    val current = if (allFiles) vocabulary else remember(matches) {
        matches?.let { LockboxVocabulary(it.tagCounts, it.files.size) }
    }
    val source = if (related) current else vocabulary
    var tags by remember(source, filter, popular) { mutableStateOf<List<String>?>(null, referentialEqualityPolicy()) }
    LaunchedEffect(source, filter, popular) {
        val counts = source?.counts ?: return@LaunchedEffect
        tags = withContext(Dispatchers.Default) {
            val rows = counts.keys.filter { ensureActive(); it.contains(filter, ignoreCase = true) }
            if (popular) rows.sortedWith(compareByDescending<String> { counts[it] }.thenBy { it }) else rows.sorted()
        }
    }
    ToolBar("Browse tags", back) {
        TextButton(onClick = showResults) { Text(current?.let { "Show ${it.files}" } ?: "Results") }
    }
    OutlinedTextField(filter, { filter = it }, Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        label = { Text("Find a tag") }, placeholder = { Text("Tag or namespace") }, singleLine = true,
        trailingIcon = {
            if (filter.isNotEmpty()) ToolIcon(Icons.Outlined.Close, "Clear tag filter") { filter = "" }
        })
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!related, { related = false }, label = { Text("All tags") })
            FilterChip(related, { related = true }, label = { Text("In results") })
        }
        TextButton(onClick = { popular = !popular }) {
            Icon(Icons.AutoMirrored.Outlined.Sort, null, Modifier.size(18.dp))
            Text(if (popular) "By count" else "By name", Modifier.padding(start = 4.dp))
        }
    }
    LockboxChips(state)
    val rows = tags
    when {
        source == null && failure != null -> Text(failure, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
        source == null || rows == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        rows.isEmpty() -> Text(if (filter.isEmpty()) "No tags" else "No matching tags", Modifier.padding(16.dp))
        else -> {
            val listKey = remember(source, filter, popular) { Any() }
            FastLazyColumn(Modifier.weight(1f), state = remember(listKey) { LazyListState() },
                contentPadding = PaddingValues(start = 16.dp, end = 12.dp, bottom = 12.dp)) {
                stickyHeader {
                    Surface(color = MaterialTheme.colorScheme.surface) {
                        LockboxTagColumns("${rows.size} tags")
                    }
                }
                items(rows) { tag ->
                    LockboxTagRow(tag, source.counts[tag], state)
                }
            }
        }
    }
}

@Composable
private fun LockboxTagColumns(title: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
        for (label in listOf("All", "Any", "Not")) {
            Box(Modifier.width(48.dp), contentAlignment = Alignment.Center) {
                Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun LockboxTagRow(tag: String, count: Int?, state: LockboxSearch) {
    val selection = state.terms[tag]
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 48.dp).clickable { state.toggle(tag, LockboxMatch.ALL) }
            .padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(lockboxTagLabel(tag), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                color = if (selection == null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.primary)
            if (count != null) Text(count.toString(), Modifier.padding(start = 4.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        }
        for (mode in LockboxMatch.entries) {
            val icon = when (mode) {
                LockboxMatch.ALL -> Icons.Outlined.Add
                LockboxMatch.ANY -> Icons.AutoMirrored.Outlined.AltRoute
                LockboxMatch.NOT -> Icons.Outlined.Remove
            }
            FilledIconToggleButton(checked = selection == mode, onCheckedChange = { state.toggle(tag, mode) }) {
                Icon(icon, "${mode.label} $tag", Modifier.size(20.dp))
            }
        }
    }
}

@Composable
internal fun LockboxFileDetails(entry: Entry, state: LockboxSearch, viewModel: BrowserViewModel,
    reveal: (Entry) -> Unit, onTagSearch: (String) -> Unit, showImage: () -> Unit, dismiss: () -> Unit) {
    val id = entry.ref.provider
    LockboxTagScreen(id, viewModel, dismiss) {
        val version = viewModel.lockboxVersion(id)?.collectAsState()?.value ?: return@LockboxTagScreen
        var editing by remember { mutableStateOf(false) }
        var tags by remember(version) { mutableStateOf<List<String>?>(null) }
        var failed by remember(version) { mutableStateOf(false) }
        LaunchedEffect(version) {
            try {
                tags = viewModel.readLockboxTags(entry.ref)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                failed = true
            }
        }
        ToolBar("File details", dismiss) {
            if (viewModel.canSetLockboxTags(id)) TextButton(enabled = tags != null, onClick = { editing = true }) {
                Text("Edit tags")
            }
        }
        val image = isLockboxImage(entry)
        val names = tags
        FastLazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(start = 16.dp, end = 12.dp, bottom = 16.dp)) {
            item {
                if (image) LockboxPreview(entry, viewModel, Modifier.fillMaxWidth().height(216.dp)
                    .clickable(onClickLabel = "View image", onClick = showImage))
                Text(entry.name, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
                Text(listOfNotNull(formatBytes(entry.size), entry.mimeType, entry.modified?.let(::formatDate)).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (image) TextButton(onClick = showImage) { Text("View image") }
                    TextButton(onClick = { if (viewModel.isLockbox(id)) reveal(entry) }) { Text("Go to location") }
                }
                LockboxChips(state)
                when {
                    failed -> Text("Could not read Lockbox tags", color = MaterialTheme.colorScheme.error)
                    names == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    names.isEmpty() -> Text("No tags")
                }
            }
            if (!names.isNullOrEmpty()) {
                stickyHeader {
                    Surface(color = MaterialTheme.colorScheme.surface) { LockboxTagColumns("Filter by tag") }
                }
                items(names) { tag -> LockboxTagRow(tag, null, state) }
            }
        }
        if (editing) LockboxTagsDialog(entry.ref, viewModel, onTagSearch = onTagSearch) { editing = false }
    }
}
