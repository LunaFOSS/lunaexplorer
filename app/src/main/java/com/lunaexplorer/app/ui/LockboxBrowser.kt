package com.lunaexplorer.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.automirrored.outlined.Sort
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.model.ExplorerMenus
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.ViewerKind
import com.lunaexplorer.app.storage.lockbox.LockboxMatches
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

private enum class BrowsePage { FILES, TAGS, HELP, FILTERS }

internal class LockboxVocabulary(val counts: Map<String, Int>, val files: Int)

@Stable
internal class LockboxSearch {
    var query by mutableStateOf(TextFieldValue())
    var terms by mutableStateOf<Map<String, LockboxMatch>>(emptyMap())
    var limits by mutableStateOf(LockboxLimits())
    var order by mutableStateOf(LockboxOrder.PATH)
    var grid by mutableStateOf(false)
    var collapsed by mutableStateOf(false)

    fun toggle(tag: String, mode: LockboxMatch) {
        terms = if (terms[tag] == mode) terms - tag else terms + (tag to mode)
    }

    fun reset(text: String = "") {
        query = TextFieldValue(text, TextRange(text.length))
        terms = emptyMap()
        limits = LockboxLimits()
    }
}

private class SearchSession(query: String, startWithTags: Boolean, grid: Boolean) {
    val state = LockboxSearch().also { it.reset(query); it.grid = grid }
    val path = mutableStateListOf(if (startWithTags) BrowsePage.TAGS else BrowsePage.FILES)
    val inspect = mutableStateOf<Entry?>(null)
    val gallery = mutableStateOf<LockboxGalleryState?>(null)
}

@Composable
internal fun LockboxSearchDialog(
    id: String,
    viewModel: BrowserViewModel,
    startWithTags: Boolean = false,
    initialQuery: String = "",
    onReveal: (() -> Unit)? = null,
    dismiss: () -> Unit,
) {
    val browser by viewModel.state.collectAsState()
    // A document viewer can be in another window above this search. Expose the browser for Paste.
    val leave by rememberUpdatedState<() -> Unit> { dismiss(); onReveal?.invoke() }
    LaunchedEffect(id, viewModel) {
        viewModel.operations.lockboxTransfers.first { it == id }
        leave()
    }
    // Keep only navigation state when searching from an image, never the result lists or bitmaps.
    val sessions = remember(id, startWithTags, initialQuery) {
        mutableStateListOf(SearchSession(initialQuery, startWithTags, browser.preferences.lockboxGalleryByDefault))
    }
    val session = sessions.last()
    val path = session.path
    fun back() {
        when {
            !viewModel.isLockbox(id) -> dismiss()
            path.size > 1 -> path.removeAt(path.lastIndex)
            sessions.size > 1 -> sessions.removeAt(sessions.lastIndex)
            else -> dismiss()
        }
    }
    key(session) {
        LockboxSearchScreen(id, viewModel, session, browser.preferences.explorerMenus, ::back, onReveal = leave, searchTags = { query ->
            if (viewModel.isLockbox(id)) sessions.add(SearchSession(query, false, session.state.grid))
        })
    }
}

@Composable
private fun LockboxSearchScreen(id: String, viewModel: BrowserViewModel, session: SearchSession, menus: ExplorerMenus,
    back: () -> Unit, onReveal: () -> Unit, searchTags: (String) -> Unit) {
    LockboxTagScreen(id, viewModel, back) {
        val page = session.path.last()
        val version = viewModel.lockboxVersion(id)?.collectAsState()?.value ?: return@LockboxTagScreen
        val state = session.state
        var inspect by session.inspect
        var gallery by session.gallery
        var vocabulary by remember(version) { mutableStateOf<LockboxVocabulary?>(null) }
        var focused by remember { mutableStateOf(false) }
        var submit by remember { mutableIntStateOf(0) }
        val raw = state.query.text
        val terms = state.terms
        val limits = state.limits
        val allFiles = raw.isBlank() && terms.isEmpty() && limits == LockboxLimits()
        val tagsOnly = allFiles && page == BrowsePage.TAGS
        val request = remember(version, raw, terms, limits, submit, tagsOnly) { Any() }
        var matches by remember(request) { mutableStateOf<LockboxMatches?>(null) }
        var failure by remember(request) { mutableStateOf<String?>(null) }

        LaunchedEffect(request) {
            try {
                if (focused && raw.isNotEmpty()) delay(200)
                if (vocabulary == null && (!allFiles || tagsOnly)) {
                    val summary = viewModel.lockboxCatalog(id)
                    vocabulary = LockboxVocabulary(summary.tagCounts, summary.fileCount)
                }
                if (tagsOnly) return@LaunchedEffect
                val expression = lockboxExpression(raw, terms, limits)
                val result = viewModel.browseLockbox(id, expression, limits.minTags.toIntOrNull() ?: 0, limits.maxTags.toIntOrNull())
                ensureActive()
                if (allFiles && vocabulary == null) vocabulary = LockboxVocabulary(result.tagCounts, result.files.size)
                matches = result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                failure = when {
                    error is IllegalArgumentException || error is StorageException && error.reason == StorageError.INVALID_NAME ->
                        "Invalid query. Check search syntax."
                    else -> "Search failed. Check the query limits and vault access."
                }
            }
        }

        val result = matches
        val order = state.order
        var sorted by remember(result, order) { mutableStateOf(if (order == LockboxOrder.PATH) result else null) }
        LaunchedEffect(result, order) {
            if (result != null && order != LockboxOrder.PATH) {
                val files = withContext(Dispatchers.Default) { order.sort(result.files) }
                if (viewModel.isLockbox(id)) sorted = LockboxMatches(files, result.tagCounts)
            }
        }
        val current = sorted
        val countLabel = current?.let { if (it.files.isEmpty()) "No matching files" else "${it.files.size} found" }.orEmpty()
        val writable = viewModel.canSetLockboxTags(id)
        val selection = remember(current, version) {
            if (current != null && current.files.isNotEmpty()) LockboxSelection(current.files, version) else null
        }
        var batch by remember { mutableStateOf<LockboxBatch?>(null) }
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        fun finishTyping() {
            focus.clearFocus()
            keyboard?.hide()
            focused = false
        }
        fun go(to: BrowsePage) { finishTyping(); session.path.add(to) }
        fun search() {
            finishTyping()
            if (matches == null) submit++
        }
        fun open(entry: Entry) {
            if (!viewModel.isLockbox(id)) return
            finishTyping()
            when (val kind = viewerFor(entry)) {
                ViewerKind.IMAGE -> gallery = LockboxGalleryState(entry)
                ViewerKind.NONE -> viewModel.showOverlay(Overlay.Opening(entry))
                else -> viewModel.showOverlay(Overlay.Viewer(entry, kind))
            }
        }
        fun reveal(file: Entry) {
            if (viewModel.isLockbox(id)) viewModel.revealEntry(file)
            onReveal()
        }

        when (page) {
            BrowsePage.HELP -> LockboxSyntax(back) { state.reset(it); back() }
            BrowsePage.FILTERS -> LockboxFilters(state.limits, apply = { state.limits = it; back() }, back = back)
            BrowsePage.TAGS -> LockboxTagBrowser(state, vocabulary, result, tagsOnly, failure, back) {
                if (session.path.size > 1) back() else go(BrowsePage.FILES)
            }
            BrowsePage.FILES -> {
                if (selection?.active == true) {
                    BackHandler { selection.stop() }
                    key(selection) {
                        LockboxSelectionBar(selection, viewModel, menus, writable, ::reveal, ::open) { batch = it }
                    }
                } else if (state.grid && state.collapsed && failure == null) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        ToolIcon(Icons.AutoMirrored.Outlined.ArrowBack, "Back", onClick = back)
                        Text(countLabel,
                            Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                        ToolIcon(Icons.Outlined.ExpandMore, "Expand search") { state.collapsed = false }
                    }
                } else {
                    ToolBar("Lockbox", back) {
                        if (raw.isNotEmpty() || !allFiles) ToolIcon(Icons.Outlined.RestartAlt, "Clear search") {
                            finishTyping()
                            state.reset()
                        }
                        ToolIcon(Icons.AutoMirrored.Outlined.HelpOutline, "Search syntax") { go(BrowsePage.HELP) }
                        TextButton(onClick = ::search) { Text("Search") }
                    }
                    OutlinedTextField(state.query, { state.query = it },
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp).onFocusChanged { focused = it.isFocused },
                        label = { Text("Tag query") }, placeholder = { Text("(winter OR spring) -draft ext:jpg") },
                        singleLine = true, isError = failure != null,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { search() }),
                        trailingIcon = if (raw.isEmpty()) null else { {
                            ToolIcon(Icons.Outlined.Close, "Clear query") { state.query = TextFieldValue() }
                        } })
                    if (focused) {
                        val completion = lockboxCompletion(state.query)
                        if (completion != null) LockboxSuggestions(vocabulary, completion.prefix) { tag ->
                            state.query = completion.complete(raw, tag)
                        }
                    }
                    failure?.let { message ->
                        TextButton(onClick = { go(BrowsePage.HELP) }) { Text(message, color = MaterialTheme.colorScheme.error) }
                    }
                    LockboxChips(state)
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                            TextButton(onClick = { go(BrowsePage.TAGS) }) { Text("Browse tags") }
                            TextButton(onClick = { go(BrowsePage.FILTERS) }) { Text("Filters") }
                        }
                        LockboxSort(state)
                        ToolIcon(if (state.grid) Icons.AutoMirrored.Outlined.ViewList else Icons.Outlined.GridView,
                            if (state.grid) "List view" else "Grid view") {
                            finishTyping()
                            state.grid = !state.grid
                        }
                    }
                    if (current != null) Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(countLabel,
                            Modifier.weight(1f).padding(bottom = 6.dp), style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (selection != null) {
                            TextButton(onClick = { finishTyping(); selection.start(all = false) }) { Text("Select") }
                            TextButton(onClick = { finishTyping(); selection.start(all = true) }) { Text("Select all") }
                        }
                        if (state.grid) ToolIcon(Icons.Outlined.ExpandLess, "Collapse search") {
                            finishTyping()
                            state.collapsed = true
                        }
                    }
                }
                if (current != null) {
                    val files = current.files
                    val grid = state.grid
                    key(request, order) {
                        LockboxResults(files, grid, viewModel, Modifier.weight(1f), selection, onSelect = {
                            finishTyping()
                            selection?.toggle(it)
                        }, onOpen = ::open, onReveal = ::reveal, onInspect = {
                            finishTyping()
                            inspect = it
                        })
                    }
                } else if (failure == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }

        batch?.let { selected ->
            LockboxBatchDialog(id, viewModel, selected, vocabulary, dismiss = { batch = null }) {
                batch = null
                selection?.stop()
            }
        }
        inspect?.let { file ->
            LockboxFileDetails(file, state, viewModel, ::reveal, searchTags, showImage = {
                inspect = null
                gallery = LockboxGalleryState(file)
            }) { inspect = null }
        }
        gallery?.let { session ->
            if (current != null) LockboxGallery(session, current.files, viewModel, searchTags,
                onDetails = { gallery = null; inspect = it }) { gallery = null }
            else if (failure != null) LaunchedEffect(Unit) { gallery = null }
        }
    }
}

@Composable
private fun LockboxSort(state: LockboxSearch) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        ToolIcon(Icons.AutoMirrored.Outlined.Sort, "Sort results") { expanded = true }
        FastDropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            for (choice in LockboxOrder.entries) {
                DropdownMenuItem(text = { Text(choice.label) }, onClick = {
                    state.order = choice
                    expanded = false
                }, trailingIcon = { if (state.order == choice) Icon(Icons.Outlined.Check, null) })
            }
        }
    }
}

@Composable
internal fun LockboxChips(state: LockboxSearch) {
    val conditions = remember(state.limits) { state.limits.predicates() + listOfNotNull(state.limits.countLabel()) }
    if (state.terms.isEmpty() && conditions.isEmpty()) return
    val selections = remember(state.terms) { state.terms.toList() }
    LazyRow(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items(selections) { (tag, mode) ->
            InputChip(selected = true, onClick = { state.toggle(tag, mode) }, label = {
                Text("${mode.label}  ${lockboxTagLabel(tag)}", Modifier.widthIn(max = 220.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }, trailingIcon = { Icon(Icons.Outlined.Close, "Remove $tag", Modifier.size(16.dp)) })
        }
        if (conditions.isNotEmpty()) item {
            InputChip(selected = true, onClick = { state.limits = LockboxLimits() },
                label = { Text(conditions.joinToString(" · "), Modifier.widthIn(max = 240.dp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis) },
                trailingIcon = { Icon(Icons.Outlined.Close, "Remove filters", Modifier.size(16.dp)) })
        }
    }
}

@Composable
internal fun LockboxSuggestions(vocabulary: LockboxVocabulary?, prefix: String, choose: (String) -> Unit) {
    if (vocabulary == null || prefix.isEmpty()) return
    var suggestions by remember(vocabulary, prefix) { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(vocabulary, prefix) {
        suggestions = withContext(Dispatchers.Default) { lockboxSuggestions(vocabulary.counts, prefix) }
    }
    if (suggestions.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
        .padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (tag in suggestions) SuggestionChip(onClick = { choose(tag) }, label = {
            Text("${lockboxTagLabel(tag)}  ${vocabulary.counts[tag]}", Modifier.widthIn(max = 240.dp),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        })
    }
}
