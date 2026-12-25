package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BookmarkAdd
import androidx.compose.material.icons.outlined.BookmarkRemove
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FolderSpecial
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.lunaexplorer.app.model.BookmarkList
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.View
import com.lunaexplorer.app.model.VirtualFolder
import com.lunaexplorer.app.model.VirtualFolderRule
import com.lunaexplorer.app.model.VirtualRuleField
import com.lunaexplorer.app.storage.VirtualIndexFailure
import com.lunaexplorer.app.storage.VirtualSourcePhase
import com.lunaexplorer.app.storage.VirtualSourceStatus
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.isVaultEntry
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest

@Composable
internal fun VirtualFoldersHeading(showDescription: Boolean = false) {
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 16.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        HorizontalDivider(Modifier.padding(bottom = 4.dp))
        Text("VIRTUAL FOLDERS", Modifier.semantics { heading() }, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary)
        if (showDescription) Text("Virtual folders show items from selected locations that match your rules.",
            Modifier.testTag("virtual-folders-description"), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun VirtualFolderRow(folder: VirtualFolder, viewModel: BrowserViewModel, selected: Boolean = false,
    onOpen: () -> Unit = {}) {
    val title = LocalVaultScreenshots.current.virtualTitle(folder, active = selected)
    LocationRow(title, Icons.Outlined.FolderSpecial, Hue.ACCENT, selected,
        onClick = { viewModel.openVirtualFolder(folder.id); onOpen() })
}

@Composable
internal fun ManageVirtualFoldersRow(onManage: () -> Unit) {
    LocationRow("Manage virtual folders", Icons.Outlined.FolderSpecial, onClick = onManage)
}

@Composable
internal fun VirtualFolderActions(folder: VirtualFolder, viewModel: BrowserViewModel, dismiss: () -> Unit) {
    DropdownMenuItem(text = { Text("Edit virtual folder") }, leadingIcon = { Icon(Icons.Outlined.Edit, null) },
        onClick = { dismiss(); viewModel.openVirtualFolderSettings(folder.id) })
    for (list in BookmarkList.entries) {
        val pinned = if (list == BookmarkList.HOME) folder.pinHome else folder.pinSidebar
        val place = if (list == BookmarkList.HOME) "Home" else "sidebar"
        DropdownMenuItem(text = { Text(if (pinned) "Unpin from $place" else "Pin to $place") },
            leadingIcon = { Icon(if (pinned) Icons.Outlined.BookmarkRemove else Icons.Outlined.BookmarkAdd, null) },
            onClick = { dismiss(); viewModel.setVirtualFolderPinned(folder.id, list, !pinned) })
    }
}

@Composable
internal fun VirtualFolderArchiveDialog(state: BrowserState, viewModel: BrowserViewModel, dismiss: () -> Unit) {
    val sources = remember { state.selectedEntries }
    var destination by remember { mutableStateOf<NodeRef?>(null) }
    val target = destination
    if (target == null) {
        val sameFolder = rememberSameDestinationFolder(viewModel, sources.map { it.ref })
        FolderDestinationChooser(viewModel, state.preferences.showHidden, onDismiss = dismiss, sameFolder = sameFolder) { folder, _ ->
            destination = folder.ref
        }
    } else {
        ArchiveDialog(sources, onDismiss = dismiss, verifyByDefault = state.preferences.verifyTransfers) { name, options, deleteAfter, verify ->
            viewModel.operations.createArchive(sources, name, options, deleteAfter, destination = target, verify = verify)
            dismiss()
        }
    }
}

@Composable
internal fun VirtualFolderStrip(view: View.VirtualFolder, state: BrowserState, viewModel: BrowserViewModel) {
    var details by remember(view.id, state.activeTabId) { mutableStateOf(false) }
    val phases = view.sources.groupingBy { it.phase }.eachCount()
    val scanning = phases[VirtualSourcePhase.SCANNING]
    val stale = view.sources.count { it.stale }
    val folder = state.virtualFolders.folders.firstOrNull { it.id == view.id }
    val sources = remember(state.virtualFolders.sources) { state.virtualFolders.sources.associateBy { it.ref } }
    val fields = remember(folder?.rule) { folder?.rule?.fields().orEmpty() }
    val restricted = view.sources.mapNotNull { source ->
        val network = viewModel.isVirtualSourceNetwork(source.ref)
        val missing = buildList {
            if (VirtualRuleField.CONTENT in fields && (network || sources[source.ref]?.fullText != true)) {
                add("Contents unavailable")
            }
            if (network && fields.any { it in MEDIA_FIELDS }) add("Media details unavailable")
        }
        if (missing.isEmpty()) null else source.ref to missing.joinToString("  ·  ")
    }.toMap()
    val note = listOfNotNull(
        view.note.takeIf { it.isNotEmpty() },
        stale.takeIf { it > 0 }?.let { if (it == 1) "Refresh needed" else "Refresh needed ($it)" },
        scanning?.let { "Indexing $it" },
        phases[VirtualSourcePhase.NEW]?.let { "$it awaiting scan" },
        phases[VirtualSourcePhase.PARTIAL]?.let { "$it partial" },
        phases[VirtualSourcePhase.UNAVAILABLE]?.let { "$it unavailable" },
        restricted.size.takeIf { it > 0 }?.let { "$it with limited fields" },
    ).joinToString("  ·  ")
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.fillMaxWidth().padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            if (scanning != null) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            else Icon(Icons.Outlined.FolderSpecial, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 6.dp)) {
                Text(view.summary, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                if (note.isNotEmpty()) {
                    Text(note, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            ToolIcon(Icons.Outlined.Info, "Index status") { details = true }
            ToolIcon(Icons.Outlined.Refresh, "Refresh virtual folder", enabled = !state.refreshing, onClick = viewModel::refresh)
        }
    }
    if (details) {
        var selectedSource by remember(view.id, state.activeTabId) { mutableStateOf<NodeRef?>(null) }
        val unlocked by viewModel.unlockedFileVaults.collectAsState()
        val visible = view.sources.filter { !it.ref.isVaultEntry || it.ref.provider in unlocked }
        val selected = visible.firstOrNull { it.ref == selectedSource }
        val close = { if (selected != null) selectedSource = null else details = false }
        val privateContent = visible.any { it.ref.isVaultEntry }
        SideEffect { if (selected == null && selectedSource != null) selectedSource = null }
        AlertDialog(
            onDismissRequest = close,
            properties = if (privateContent && LocalVaultScreenshots.current.block) {
                DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
            } else vaultDialogProperties(),
            title = { Text(if (selected == null) "Index status" else "Index failures") },
            text = vaultDialogContent(privateContent = true.takeIf { privateContent }) {
                if (selected != null) {
                    VirtualSourceFailures(selected.ref, sources[selected.ref]?.title ?: "Source", selected, viewModel)
                } else {
                    Column(Modifier.heightIn(max = 320.dp).fastVerticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (visible.isEmpty()) Text("No source status")
                        for (source in visible) {
                            Column {
                                Text(sources[source.ref]?.title ?: "Source", style = MaterialTheme.typography.titleSmall)
                                val status = when (source.phase) {
                                    VirtualSourcePhase.NEW -> if (viewModel.isVirtualSourceNetwork(source.ref)) "Refresh to index" else "Awaiting scan"
                                    VirtualSourcePhase.SCANNING -> "Indexing"
                                    VirtualSourcePhase.READY -> "Ready"
                                    VirtualSourcePhase.PARTIAL -> "Partial index"
                                    VirtualSourcePhase.UNAVAILABLE -> "Unavailable"
                                }
                                val counts = buildList {
                                    add(status)
                                    if (source.stale) add("Refresh needed")
                                    if (source.indexed > 0) add("${source.indexed} indexed")
                                    if (source.pending > 0) add("${source.pending} pending")
                                }
                                Text(counts.joinToString("  ·  "), style = MaterialTheme.typography.bodySmall)
                                restricted[source.ref]?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                                source.lastScanned?.let { time ->
                                    val date = remember(time) { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(time)) }
                                    Text("Last scanned $date", style = MaterialTheme.typography.bodySmall)
                                }
                                VirtualFailureCount(source) { selectedSource = source.ref }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = close) { Text(if (selected == null) "Close" else "Back") } },
        )
    }
}

@Composable
internal fun VirtualFailureCount(status: VirtualSourceStatus?, onClick: () -> Unit) {
    if (status != null && status.failures > 0) {
        TextButton(onClick = onClick) { Text("${status.failures} failed") }
    }
}

@Composable
internal fun VirtualSourceFailures(ref: NodeRef, title: String, status: VirtualSourceStatus?, viewModel: BrowserViewModel) = key(ref) {
    val loaded by produceState<Result<List<VirtualIndexFailure>>?>(null, viewModel, ref) {
        viewModel.virtualIndexRevision.collectLatest {
            value = try { Result.success(viewModel.virtualSourceFailures(ref)) }
            catch (error: Exception) { ensureActive(); Result.failure(error) }
        }
    }
    val failures = loaded?.getOrNull()
    val scanning = status?.phase == VirtualSourcePhase.SCANNING
    val note = when {
        loaded == null -> "Reading"
        failures == null -> "Could not read index failures"
        failures.isEmpty() && scanning -> "Indexing"
        failures.isEmpty() && (status?.failures ?: 0) == 0 -> "No index failures"
        !scanning && (status?.failures ?: 0) > failures.size -> "Refresh to record missing failure details."
        else -> null
    }
    Column(Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        note?.let { Text(it, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall) }
        if (!failures.isNullOrEmpty()) {
            FastLazyColumn(Modifier.fillMaxWidth().heightIn(max = 280.dp), contentPadding = PaddingValues(vertical = 4.dp)) {
                items(failures) { failure ->
                    Column(Modifier.padding(vertical = 5.dp)) {
                        Text(failure.path.ifEmpty { title }, style = MaterialTheme.typography.bodyMedium)
                        Text("${failure.stage.label} · ${failure.reason}", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        TextButton(enabled = !scanning, onClick = { viewModel.refreshVirtualSource(ref) }) { Text("Refresh") }
    }
}

private fun VirtualFolderRule.fields(): Set<VirtualRuleField> = when (this) {
    is VirtualFolderRule.Predicate -> setOf(field)
    is VirtualFolderRule.Group -> rules.flatMap { it.fields() }.toSet()
}

private val MEDIA_FIELDS = setOf(VirtualRuleField.WIDTH, VirtualRuleField.HEIGHT, VirtualRuleField.DURATION, VirtualRuleField.CAPTURED)
