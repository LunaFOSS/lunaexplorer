package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.ExplorerAction
import com.lunaexplorer.app.model.ExplorerAction.*
import com.lunaexplorer.app.model.ExplorerSurface
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.View
import com.lunaexplorer.app.storage.metadataFormat
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.PhotoMetadataFormat
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.ensureActive

internal class SelectionActionDialogs {
    var movingToVault by mutableStateOf(false)
    var vaultDrag by mutableStateOf<List<Entry>?>(null)
    var mergingPdfs by mutableStateOf<List<Entry>?>(null)
}

@Composable
internal fun rememberSelectionActionDialogs(state: BrowserState): SelectionActionDialogs =
    remember(state.activeTabId, state.screen, state.selected) { SelectionActionDialogs() }

internal enum class SelectionActionGroup(val label: String) {
    LOCATION("Open and locate"), TRANSFER("Transfer and share"), ARCHIVES("Archives"),
    DOCUMENTS("Documents"), DETAILS("File details"), DELETION("Deletion"),
}

internal val ExplorerAction.selectionGroup: SelectionActionGroup get() = when (this) {
    OPEN, GO_TO_LOCATION, TERMINAL_HERE -> SelectionActionGroup.LOCATION
    COPY, COPY_ARCHIVE_MEMBERS, MOVE, MOVE_TO_VAULT, SHARE, DRAG_OUTSIDE_VAULT, COPY_TO_CLIPBOARD, SHARE_WITHOUT_METADATA ->
        SelectionActionGroup.TRANSFER
    LOOK_INSIDE, EXTRACT_MEMBERS, EXTRACT_ARCHIVE, ADD_TO_ARCHIVE -> SelectionActionGroup.ARCHIVES
    MERGE_PDFS -> SelectionActionGroup.DOCUMENTS
    DELETE, OVERWRITE_DELETE -> SelectionActionGroup.DELETION
    else -> SelectionActionGroup.DETAILS
}

internal fun <T> List<T>.selectionActionSections(groupOf: (T) -> SelectionActionGroup): List<IntRange> = buildList {
    val actions = this@selectionActionSections
    var start = 0
    for (index in 1..actions.lastIndex) {
        if (groupOf(actions[index]) != groupOf(actions[start])) {
            add(start until index)
            start = index
        }
    }
    if (actions.isNotEmpty()) add(start..actions.lastIndex)
}

@Composable
internal fun SelectionActionSectionHeading(group: SelectionActionGroup, separated: Boolean,
    modifier: Modifier = Modifier, trailing: @Composable (() -> Unit)? = null) {
    Column(modifier) {
        if (separated) HorizontalDivider()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(group.label, Modifier.weight(1f).padding(start = 4.dp, top = 12.dp, bottom = 4.dp)
                .semantics { heading() },
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            trailing?.invoke()
        }
    }
}

internal class SelectionActionItem(
    val id: ExplorerAction,
    val label: String,
    val enabled: Boolean,
    val activate: () -> Unit,
) {
    val icon: ImageVector get() = id.actionIcon

    val group: SelectionActionGroup get() = id.selectionGroup
}

internal val SelectionCapabilities.sourceVault: String? get() = entries.firstOrNull()?.ref?.takeIf { first ->
    first.isVaultEntry && entries.all { it.ref.provider == first.provider }
}?.provider

@Composable
internal fun selectionActionItems(
    state: BrowserState,
    viewModel: BrowserViewModel,
    selection: SelectionCapabilities,
    surface: ExplorerSurface,
    dialogs: SelectionActionDialogs,
    onOpenAs: (Entry) -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onProperties: () -> Unit,
    onArchive: () -> Unit,
    onExtract: () -> Unit,
): List<SelectionActionItem> {
    val menus = state.preferences.explorerMenus
    val customized = menus.isCustomized(surface)
    val actions = menus.actions(surface)
    val configured = if (surface == ExplorerSurface.SELECTION_MENU && !customized && state.view is View.VirtualFolder) {
        listOf(GO_TO_LOCATION) + actions
    } else actions
    val defaultBar = surface == ExplorerSurface.SELECTION_BAR && !customized
    val entries = selection.entries
    val single = selection.single
    val directory = state.directory
    val terminal = directory?.ref?.takeIf { ref ->
        TERMINAL_HERE in configured && selection.resolved && state.listingRef == ref && entries.all { it.ref.provider == ref.provider }
    }?.let { Overlay.Terminal(it, entries) }
    val canOpenTerminal by produceState(false, terminal, state.helper) {
        value = false
        if (terminal != null) {
            value = try {
                viewModel.terminalNeedsCredentials(requireNotNull(terminal.directory)) || viewModel.terminalContext(terminal) != null
            } catch (_: Exception) {
                ensureActive()
                false
            }
        }
    }
    val clipboardCandidate = COPY_TO_CLIPBOARD in configured && selection.canShare && entries.none { it.ref.isVaultEntry }
    val canCopyToClipboard by produceState(false, entries, clipboardCandidate, state.helper) {
        value = false
        value = clipboardCandidate && viewModel.files.canCopyToClipboard(entries)
    }
    val sourceVault = if (MOVE_TO_VAULT in configured) selection.sourceVault else null
    val canMoveToVault = if (sourceVault != null && selection.canMove) {
        val unlocked by viewModel.unlockedFileVaults.collectAsState()
        sourceVault in unlocked && state.roots.any {
            !it.hidden && !it.readOnly && it.ref.isVaultEntry && it.ref.provider in unlocked && it.ref.provider != sourceVault
        }
    } else false
    val archives = LocalArchives.current

    fun action(id: ExplorerAction, enabled: Boolean = true, label: String = id.label,
        activate: () -> Unit): SelectionActionItem? =
        if (enabled || defaultBar) SelectionActionItem(id, label, enabled, activate) else null

    return configured.mapNotNull { id ->
        when (id) {
            OPEN -> {
                val opensFolder = single?.directory == true && Capability.LIST in single.capabilities &&
                    (surface == ExplorerSurface.SELECTION_MENU || customized)
                if (single == null || !(selection.canOpenAs || opensFolder)) null
                else action(id) {
                    if (opensFolder) viewModel.openFolder(single) else onOpenAs(single)
                }
            }
            GO_TO_LOCATION -> if (single != null && state.searchActive) {
                action(id, label = if (state.view is View.VirtualFolder) "Open containing folder" else id.label) {
                    viewModel.revealEntry(single)
                }
            } else null
            TERMINAL_HERE -> if (terminal != null && canOpenTerminal) {
                action(id) { viewModel.showOverlay(terminal) }
            } else null
            COPY -> if (!selection.insideArchive) {
                action(id, selection.canCopy) { viewModel.operations.copySelection(false) }
            } else null
            COPY_ARCHIVE_MEMBERS -> if (selection.insideArchive && selection.canCopy) {
                action(id, label = "Copy") { viewModel.operations.copySelection(false) }
            } else null
            EXTRACT_MEMBERS -> if (selection.insideArchive) {
                action(id, selection.canCopy, "Extract", onExtract)
            } else null
            MOVE -> action(id, selection.canMove) { viewModel.operations.copySelection(true) }
            MOVE_TO_VAULT -> if (canMoveToVault) {
                action(id) { dialogs.movingToVault = true }
            } else null
            SHARE -> action(id, selection.canShare) { viewModel.shareEntries(entries) }
            DRAG_OUTSIDE_VAULT -> if (selection.canShare && entries.any { it.ref.isVaultEntry }) {
                action(id) { dialogs.vaultDrag = entries }
            } else null
            COPY_TO_CLIPBOARD -> if (clipboardCandidate && canCopyToClipboard) {
                action(id) {
                    viewModel.files.copyToClipboard(entries)
                    viewModel.clearSelection()
                }
            } else null
            SHARE_WITHOUT_METADATA -> if (selection.canShare && entries.all { metadataFormat(it) != null }) {
                action(id) { viewModel.requireArchivePassword(entries) { viewModel.showOverlay(Overlay.ShareWithoutMetadata(entries)) } }
            } else null
            LOOK_INSIDE -> if (single != null && selection.canOpenAs && archives?.canBrowse(single) == true) {
                action(id) { viewModel.browseArchive(single) }
            } else null
            EXTRACT_ARCHIVE -> if (!selection.insideArchive && single != null && selection.canOpenAs && archives?.canExtract(single) == true) {
                action(id, label = "Extract", activate = onExtract)
            } else null
            ADD_TO_ARCHIVE -> if (selection.canCopy && (state.dropHere != null || state.view is View.VirtualFolder ||
                    state.searchActive && state.location != null)) {
                action(id, activate = onArchive)
            } else null
            MERGE_PDFS -> if (selection.resolved && canMergePdfs(entries)) {
                action(id) { viewModel.requireArchivePassword(entries) { dialogs.mergingPdfs = entries } }
            } else null
            CONVERT_FILE, REDUCE_FILE_SIZE -> if (single != null && selection.canShare &&
                (if (id == REDUCE_FILE_SIZE) canConvertImage(single) else canConvertFile(single))) {
                action(id) {
                    viewModel.requireArchivePassword(single) {
                        viewModel.showOverlay(Overlay.FileConversion(single, reduce = id == REDUCE_FILE_SIZE))
                    }
                }
            } else null
            RENAME -> action(id, selection.canRename, activate = onRename)
            EDIT_METADATA -> {
                val metadata = single?.let(::metadataFormat)
                val batch = single == null && selection.canShare && entries.all { PhotoMetadataFormat.forEntry(it) != null }
                if (metadata != null || batch) {
                    action(id, label = if (metadata != null && metadata.photo == null) "Clear metadata" else "Edit metadata") {
                        viewModel.requireArchivePassword(entries) { viewModel.showOverlay(Overlay.EditMediaMetadata(entries)) }
                    }
                } else null
            }
            EDIT_FILE_TAGS -> if (selection.resolved && entries.all { viewModel.fileAnnotations.canAnnotate(it.ref) }) {
                action(id) { viewModel.showOverlay(Overlay.FileTags(entries)) }
            } else null
            VERSION_HISTORY -> if (single != null && !single.directory && viewModel.supportsVersionHistory(single)) {
                action(id) { viewModel.showOverlay(Overlay.VersionHistory(single.ref, single.name)) }
            } else null
            PROPERTIES -> action(id, selection.resolved, activate = onProperties)
            DELETE -> action(id, selection.canDelete, activate = onDelete)
            OVERWRITE_DELETE -> if (selection.canDelete && viewModel.operations.canOverwriteEntries(entries)) {
                action(id) { viewModel.requestDelete(entries, overwrite = true) }
            } else null
            else -> null
        }
    }
}
