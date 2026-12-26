@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lunaexplorer.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lunaexplorer.core.*
import com.lunaexplorer.app.model.*

@Composable
internal fun FilterStrip(state: BrowserState, viewModel: BrowserViewModel, onClose: () -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.fillMaxWidth().padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.FilterAlt, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(10.dp))
            BasicTextField(
                value = state.filter,
                onValueChange = viewModel::setFilter,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.weight(1f).padding(vertical = 12.dp).focusRequester(focus),
                decorationBox = { field ->
                    if (state.filter.isEmpty()) {
                        Text("Filter this folder", style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    field()
                },
            )
            Text("${state.entries.size}", Modifier.padding(horizontal = 8.dp),
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ToolIcon(Icons.Outlined.Close, "Close filter", onClick = { viewModel.setFilter(""); onClose() })
        }
    }
}

@Composable
internal fun ArchiveOpeningStrip(opening: ArchiveOpening, onCancel: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.FolderZip, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                    Text("Opening ${opening.name}", style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val total = opening.total
                    Text(when {
                        opening.fromStart && total != null -> "Reading from the start  ·  ${formatBytes(opening.bytesRead)} of ${formatBytes(total)}"
                        opening.fromStart -> "Reading from the start  ·  ${formatBytes(opening.bytesRead)}"
                        else -> "Reading the index  ·  ${formatBytes(opening.bytesRead)}"
                    }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                TextButton(onClick = onCancel) { Text("Cancel") }
            }
            val total = opening.total
            if (opening.fromStart && total != null && total > 0) {
                LinearProgressIndicator(progress = { (opening.bytesRead.toFloat() / total).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
internal fun OperationsStrip(operation: QueueItem, active: Int, onQueue: () -> Unit, onDismiss: (String) -> Unit,
    queued: Int = 0) {
    val status = operation.status.uppercase()
    val interrupted = status == "INTERRUPTED"
    val waiting = status == "CONFLICT" || interrupted
    val progress = operation.progress.takeIf { status == "RUNNING" && !operation.cancelling }
    val fraction = progress?.fraction
    val colors = MaterialTheme.colorScheme
    val accent = if (waiting) colors.onErrorContainer else colors.primary
    val muted = if (waiting) colors.onErrorContainer else colors.onSurfaceVariant
    Surface(color = if (waiting) colors.errorContainer else colors.surfaceContainerHigh) {
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f)
                        .clickable(onClickLabel = "Open operations", role = Role.Button, onClick = onQueue)
                        .heightIn(min = 48.dp).padding(start = 14.dp, end = if (interrupted) 0.dp else 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (waiting) Icon(Icons.Outlined.ErrorOutline, null, Modifier.size(16.dp), tint = accent)
                    else if (fraction != null) Text("${progress.percent}%", style = MaterialTheme.typography.labelLarge, color = accent)
                    else CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = accent)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                        val title = if (active + queued > 1) listOfNotNull(
                            "$active running".takeIf { active > 0 }, "$queued queued".takeIf { queued > 0 }, operation.title
                        ).joinToString(" · ") else operation.title
                        Text(title, style = MaterialTheme.typography.bodyLarge,
                            color = if (waiting) colors.onErrorContainer else colors.onSurface,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            if (waiting) status.lowercase().replaceFirstChar { it.uppercase() }
                            else if (operation.cancelling) "Cancelling…"
                            else if (progress != null) listOfNotNull(progress.heading, progress.speed ?: progress.volume,
                                progress.remaining).joinToString(" · ")
                            else listOfNotNull(if (status == "QUEUED") operation.waitingFor ?: "Queued" else "Running",
                                operation.bytes.takeIf { it > 0 }?.let { formatBytes(it) })
                                .joinToString("  ·  "),
                            style = MaterialTheme.typography.bodySmall, color = muted,
                            maxLines = if (progress?.counts != null) 2 else 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(when {
                        interrupted -> "Details"
                        waiting -> "Resolve"
                        else -> "Operations"
                    }, style = MaterialTheme.typography.labelLarge, color = accent)
                    Icon(Icons.Outlined.ChevronRight, null, Modifier.size(18.dp), tint = accent)
                }
                if (interrupted) IconButton(onClick = { onDismiss(operation.id) }) {
                    Icon(Icons.Outlined.Close, "Dismiss interrupted operation", tint = accent)
                }
            }
            if (fraction != null) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
internal fun SearchStrip(state: BrowserState, viewModel: BrowserViewModel) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Search, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Text(state.searchSummary, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                if (state.searching) TextButton(onClick = viewModel::cancelSearch) { Text("Stop") }
                ToolIcon(Icons.Outlined.Close, "Close search", onClick = viewModel::closeSearch)
            }
            val category = (state.view as? View.Category)?.category
            if (category != null) {
                var adding by remember(category) { mutableStateOf(false) }
                var typed by remember(category) { mutableStateOf("") }
                val active = state.extensions
                val extras = state.preferences.categoryExtras[category.name].orEmpty()
                val view = LocalView.current
                FlowRow(
                    Modifier.padding(start = 40.dp, end = 14.dp, bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FilterChip(active.isEmpty(), { viewModel.clearExtensions() }, label = { Text("All") })
                    (category.commonExtensions + extras).distinct().forEach { extension ->
                        val remove = { viewModel.removeCategoryExtra(category, extension) }
                        val removable = if (extension !in extras) Modifier else Modifier
                            .lunaLongPress(view, extension, remove)
                            // Accessibility equivalent of the long press.
                            .semantics { onLongClick(label = "Remove $extension") { remove(); true } }
                        FilterChip(
                            selected = extension in active,
                            onClick = { viewModel.toggleExtension(extension) },
                            label = { Text(extension.uppercase()) },
                            modifier = removable,
                        )
                    }
                    AssistChip(onClick = { adding = !adding }, label = { Text("+") })
                }
                if (adding) {
                    Row(Modifier.padding(start = 40.dp, end = 14.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(typed, { typed = it }, singleLine = true,
                            label = { Text("Extension") }, modifier = Modifier.weight(1f))
                        TextButton(enabled = typed.isNotBlank(), onClick = {
                            val cleaned = typed.trim().trimStart('.').lowercase()
                            if (cleaned.isNotEmpty()) {
                                viewModel.setPreferences(state.preferences.copy(
                                    categoryExtras = state.preferences.categoryExtras +
                                        (category.name to (extras + cleaned)),
                                ))
                                viewModel.setExtensions(active + cleaned)
                                viewModel.showCategory(category)
                            }
                            typed = ""; adding = false
                        }) { Text("Add") }
                    }
                }
            }
            if (state.searchNote.isNotEmpty()) {
                Text(state.searchNote, Modifier.padding(start = 40.dp, end = 14.dp, bottom = 6.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

internal data class SelectionCapabilities(
    val entries: List<Entry>,
    val resolved: Boolean,
    val insideArchive: Boolean,
    val canCopy: Boolean,
    val canMove: Boolean,
    val canShare: Boolean,
    val canRename: Boolean,
    val canDelete: Boolean,
) {
    val single: Entry? get() = entries.singleOrNull().takeIf { resolved }
    val canOpenAs: Boolean get() = single != null && canShare
}

internal fun selectionCapabilities(state: BrowserState, viewModel: BrowserViewModel): SelectionCapabilities {
    val entries = state.selectedEntries
    val resolved = state.screen == Screen.BROWSER && entries.isNotEmpty() && entries.size == state.selected.size
    val canCopy = resolved && entries.all { it.directory || Capability.READ in it.capabilities }
    val canDelete = resolved && entries.all { Capability.DELETE in it.capabilities }
    val canRenameHere = when {
        state.view is View.VirtualFolder -> entries.size == 1
        state.searchActive -> entries.size > 1
        else -> true
    }
    return SelectionCapabilities(entries, resolved, viewModel.insideArchive(), canCopy,
        canMove = canCopy && canDelete,
        canShare = resolved && entries.all { !it.directory && Capability.READ in it.capabilities },
        canRename = resolved && canRenameHere && entries.all { Capability.RENAME in it.capabilities },
        canDelete = canDelete)
}

@Composable
internal fun SelectionBar(
    state: BrowserState,
    viewModel: BrowserViewModel,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onProperties: () -> Unit,
    onOpenAs: (Entry) -> Unit,
    onArchive: () -> Unit,
    onExtract: () -> Unit,
    moreRequested: Boolean = false,
    onDismissMore: () -> Unit = {},
    dialogs: SelectionActionDialogs = rememberSelectionActionDialogs(state),
) {
    val selection = selectionCapabilities(state, viewModel)
    val entries = selection.entries
    val sourceVault = selection.sourceVault
    if (dialogs.movingToVault && sourceVault != null) {
        var verify by remember(sourceVault) { mutableStateOf(state.preferences.verifyTransfers) }
        FolderDestinationChooser(viewModel, state.preferences.showHidden, onDismiss = { dialogs.movingToVault = false },
            sourceVault = sourceVault, footer = { VerifyCheckbox(verify) { verify = it } }) { folder, _ ->
            dialogs.movingToVault = false
            val unlocked = viewModel.unlockedFileVaults.value
            if (selection.canMove && sourceVault in unlocked && folder.ref.provider in unlocked && folder.ref.provider != sourceVault) {
                viewModel.dropInto(entries, folder.ref, move = true, verify = verify)
            }
        }
    }
    var more by remember(state.activeTabId, state.selected) { mutableStateOf(false) }
    LaunchedEffect(moreRequested, selection.resolved) {
        if (moreRequested && !selection.resolved) onDismissMore()
    }
    val shortcuts = selectionActionItems(state, viewModel, selection, ExplorerSurface.SELECTION_BAR, dialogs,
        onOpenAs, onRename, onDelete, onProperties, onArchive, onExtract)
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, tonalElevation = 3.dp) {
        Column {
            FlowRow(Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically) {
                ToolIcon(Icons.Outlined.Close, "Clear selection", onClick = viewModel::clearSelection)
                Text("${state.selected.size} of ${state.entries.size}",
                    Modifier.padding(end = 4.dp), style = MaterialTheme.typography.labelLarge)
                ScopeChip("All", "Select all", onClick = viewModel::selectAll)
                ScopeChip("Files", "Select all files",
                    enabled = state.entries.any { !it.directory }, onClick = viewModel::selectAllFiles)
                ScopeChip("Folders", "Select all folders",
                    enabled = state.entries.any { it.directory }, onClick = viewModel::selectAllFolders)
                ScopeChip("Invert", "Invert selection", onClick = viewModel::invertSelection)
                ScopeChip("Fill", "Fill selection", enabled = entries.size > 1, onClick = viewModel::fillSelection)
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (state.preferences.explorerMenus.isCustomized(ExplorerSurface.SELECTION_BAR)) {
                    Row(Modifier.weight(1f).fastHorizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically) {
                        for (item in shortcuts) {
                            BarAction(item.icon, item.label, Modifier.width(if (item.label.length > 10) 104.dp else 64.dp),
                                item.enabled, maxLines = 2, onClick = item.activate)
                        }
                    }
                    BarAction(Icons.Outlined.MoreHoriz, "More", Modifier.width(64.dp), selection.resolved) { more = true }
                } else {
                    for (item in shortcuts) {
                        BarAction(item.icon, item.label, Modifier.weight(1f), item.enabled, onClick = item.activate)
                    }
                    BarAction(Icons.Outlined.MoreHoriz, "More", Modifier.weight(1f), selection.resolved) { more = true }
                }
            }
        }
    }
    if ((more || moreRequested) && selection.resolved) {
        val close = {
            more = false
            if (moreRequested) onDismissMore()
        }
        val items = selectionActionItems(state, viewModel, selection, ExplorerSurface.SELECTION_MORE, dialogs,
            onOpenAs, onRename, onDelete, onProperties, onArchive, onExtract)
        BottomSheet(onDismiss = close, expanded = true) {
            Column(Modifier.fastVerticalScroll(rememberScrollState())) {
                if (items.isEmpty()) {
                    Text("No actions for this selection", Modifier.padding(horizontal = 20.dp, vertical = 16.dp))
                }
                items.selectionActionSections(SelectionActionItem::group).forEachIndexed { index, section ->
                    SelectionActionSectionHeading(items[section.first].group, index > 0, Modifier.padding(horizontal = 16.dp))
                    for (itemIndex in section) {
                        val item = items[itemIndex]
                        SheetAction(item.icon, item.label) {
                            close()
                            item.activate()
                        }
                    }
                }
                Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
            }
        }
    }
    dialogs.mergingPdfs?.let { PdfMergeDialog(it, viewModel) { dialogs.mergingPdfs = null } }
    dialogs.vaultDrag?.let { requested ->
        val unlocked by viewModel.unlockedFileVaults.collectAsState()
        val allowed = selection.canShare && entries == requested && LocalAppScreenLock.current?.canAccess == true &&
            requested.all { !it.ref.isVaultEntry || it.ref.provider in unlocked }
        if (allowed) {
            VaultFileDragDialog(requested) { dialogs.vaultDrag = null }
        } else LaunchedEffect(requested) { dialogs.vaultDrag = null }
    }
}

@Composable
private fun ScopeChip(label: String, description: String, enabled: Boolean = true, onClick: () -> Unit) {
    AssistChip(
        onClick = onClick,
        enabled = enabled,
        label = { Text(label) },
        modifier = Modifier.semantics { contentDescription = description },
    )
}

@Composable
private fun BarAction(icon: ImageVector, label: String, modifier: Modifier, enabled: Boolean, maxLines: Int = 1,
    onClick: () -> Unit) {
    val ink = if (enabled) MaterialTheme.colorScheme.onSecondaryContainer
    else MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.38f)
    Column(modifier.clip(RoundedCornerShape(12.dp))
        .clickable(enabled = enabled, onClick = onClick, role = Role.Button)
        .heightIn(min = 48.dp).padding(vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, Modifier.size(21.dp), tint = ink)
        Spacer(Modifier.height(2.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = ink,
            maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun ClipboardBar(clipboard: Clipboard, state: BrowserState, viewModel: BrowserViewModel) {
    val unpacking = viewModel.operations.isExtraction(clipboard)
    val canPaste = state.canPasteHere
    val verify = clipboard.verify ?: state.preferences.verifyTransfers
    var listing by remember { mutableStateOf(false) }
    val summary: @Composable RowScope.() -> Unit = {
        Icon(when {
            unpacking -> Icons.Outlined.Unarchive
            clipboard.move -> Icons.AutoMirrored.Outlined.DriveFileMove
            else -> Icons.Outlined.ContentCopy
        }, null, Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f).combinedClickable(onClick = { listing = !listing }, role = Role.Button)
            .padding(vertical = 6.dp)) {
            Text(when {
                clipboard.extract != null -> "Extracting"
                unpacking -> "Extracting ${clipboard.entries.size}"
                clipboard.move -> "Moving ${clipboard.entries.size}"
                else -> "Copying ${clipboard.entries.size}"
            }, style = MaterialTheme.typography.labelLarge)
            Text(clipboard.entries.joinToString(", ") { it.name },
                style = MaterialTheme.typography.bodySmall, maxLines = if (listing) 6 else 1,
                overflow = TextOverflow.Ellipsis)
        }
    }
    val cancel: @Composable () -> Unit = {
        ToolIcon(Icons.Outlined.Close, "Cancel", onClick = viewModel.operations::clearClipboard)
    }
    val actions: @Composable () -> Unit = {
        VerifyCheckbox(verify, onChange = viewModel.operations::verifyClipboard)
        // The archive password is asked at paste, not at copy: the clipboard outlives navigation.
        if (!clipboard.move && clipboard.extract == null) {
            TextButton(onClick = {
                viewModel.requireArchivePassword(clipboard.entries) { viewModel.operations.paste(keep = true) }
            }, enabled = canPaste) { Text(if (unpacking) "Extract, keep" else "Paste, keep") }
        }
        TextButton(onClick = {
            viewModel.requireArchivePassword(clipboard.entries) { viewModel.operations.paste() }
        }, enabled = canPaste) { Text(if (unpacking) EXTRACT_HERE else "Paste here") }
    }
    Surface(color = MaterialTheme.colorScheme.primaryContainer, tonalElevation = 3.dp) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp)) {
            if (maxWidth >= 540.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) { summary(); actions(); cancel() }
            } else Column {
                Row(verticalAlignment = Alignment.CenterVertically) { summary(); cancel() }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically) { actions() }
            }
        }
    }
}
