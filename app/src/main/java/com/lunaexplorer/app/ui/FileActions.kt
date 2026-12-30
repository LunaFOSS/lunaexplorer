package com.lunaexplorer.app.ui

import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.lunaexplorer.app.model.*
import com.lunaexplorer.app.model.ExplorerAction.*
import com.lunaexplorer.app.storage.metadataFormat
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.PhotoMetadataFormat

internal class SelectionCapabilities(
    val entries: List<Entry>,
    val resolved: Boolean = entries.isNotEmpty(),
    val insideArchive: Boolean = false,
    writable: Boolean = true,
    allowRename: Boolean = true,
    allowTransfer: Boolean = true,
) {
    val single = entries.singleOrNull().takeIf { resolved }
    val canCopy = resolved && allowTransfer && entries.canCopyFiles
    val canDelete = resolved && writable && entries.canDeleteFiles
    val canMove = canCopy && canDelete
    val canShare = resolved && entries.all { !it.directory && Capability.READ in it.capabilities }
    val canRename = resolved && writable && allowRename && entries.all { Capability.RENAME in it.capabilities }
    val canOpenAs get() = single != null && canShare

    private val metadata by lazy { single?.let(::metadataFormat) }
    private val canStrip by lazy { canShare && entries.all { metadataFormat(it) != null } }
    private val canEdit by lazy {
        canShare && if (single != null) metadata != null else entries.all { PhotoMetadataFormat.forEntry(it) != null }
    }
    private val canMerge by lazy { resolved && canMergePdfs(entries) }

    fun prepareFileTools(actions: List<ExplorerAction>) {
        if (SHARE_WITHOUT_METADATA in actions) canStrip
        if (EDIT_METADATA in actions) canEdit
        if (MERGE_PDFS in actions) canMerge
    }

    fun fileAction(
        id: ExplorerAction,
        surface: ExplorerSurface,
        viewModel: BrowserViewModel,
        keepDisabled: Boolean = false,
        transfer: (Boolean) -> Unit,
        share: () -> Unit,
        delete: () -> Unit,
        dialog: (ExplorerAction) -> Unit,
    ): SelectionActionItem? {
        fun item(available: Boolean, label: String = id.labelFor(surface), run: () -> Unit) =
            if (available || keepDisabled) SelectionActionItem(id, label, available, run) else null

        fun tool(available: Boolean, label: String = id.label) = item(available, label) {
            viewModel.requireArchivePassword(entries) { dialog(id) }
        }

        return when (id) {
            COPY -> if (insideArchive) null else item(canCopy) { transfer(false) }
            MOVE -> item(canMove) { transfer(true) }
            SHARE -> item(canShare, run = share)
            RENAME -> item(canRename) { dialog(id) }
            DELETE -> item(canDelete, run = delete)
            PROPERTIES -> item(resolved) { dialog(id) }
            SHARE_WITHOUT_METADATA -> tool(canStrip)
            EDIT_METADATA -> tool(canEdit, if (metadata != null && metadata?.photo == null) "Clear metadata" else "Edit metadata")
            CONVERT_FILE -> tool(canShare && single != null && canConvertFile(single))
            REDUCE_FILE_SIZE -> tool(canShare && single != null && canConvertImage(single))
            MERGE_PDFS -> tool(canMerge)
            else -> null
        }
    }
}

internal fun selectionCapabilities(state: BrowserState, viewModel: BrowserViewModel): SelectionCapabilities {
    val entries = state.selectedEntries
    val resolved = state.screen == Screen.BROWSER && entries.isNotEmpty() && entries.size == state.selected.size
    val canRenameHere = when {
        state.view is View.VirtualFolder -> entries.size == 1
        state.searchActive -> entries.size > 1
        else -> true
    }
    return SelectionCapabilities(entries, resolved, viewModel.insideArchive(), allowRename = canRenameHere)
}

internal fun ExplorerAction.labelFor(surface: ExplorerSurface): String = when {
    surface == ExplorerSurface.VIEWER_MENU && this == PROPERTIES -> "File info"
    surface == ExplorerSurface.LOCKBOX_MORE && this == MOVE -> "Move via clipboard"
    surface == ExplorerSurface.LOCKBOX_BAR && this == MOVE_WITHIN_LOCKBOX -> "Move"
    (surface == ExplorerSurface.LOCKBOX_BAR || surface == ExplorerSurface.LOCKBOX_MORE) && this == LOCKBOX_TAGS -> "Edit tags"
    else -> label
}

@Composable
internal fun FileMenuItem(action: SelectionActionItem, active: () -> Boolean = { true }, dismiss: () -> Unit) {
    DropdownMenuItem(text = { Text(action.label) }, leadingIcon = { Icon(action.icon, null) },
        enabled = action.enabled, onClick = { dismiss(); if (active()) action.activate() })
}

@Composable
internal fun FileActionDialog(
    action: ExplorerAction,
    entries: List<Entry>,
    viewModel: BrowserViewModel,
    dismiss: () -> Unit,
    canRename: () -> Boolean = { true },
    onRenamed: () -> Unit = {},
) {
    when (action) {
        RENAME -> {
            val entry = entries.single()
            val browser by viewModel.state.collectAsState()
            RenameDialog(entry, includeExtension = browser.preferences.renameIncludesExtension,
                verifyByDefault = viewModel.operations.renameVerification(entries),
                onRemember = { viewModel.setPreferences(viewModel.state.value.preferences.copy(renameIncludesExtension = it)) },
                onDismiss = dismiss) { name, verify ->
                if (canRename()) {
                    viewModel.operations.renameEntry(entry, name, verify)
                    onRenamed()
                }
                dismiss()
            }
        }
        PROPERTIES -> PropertiesScreen(entries, viewModel, dismiss)
        SHARE_WITHOUT_METADATA -> ShareWithoutMetadataDialog(entries, viewModel, dismiss)
        EDIT_METADATA -> MediaMetadataDialog(entries, viewModel, dismiss)
        CONVERT_FILE, REDUCE_FILE_SIZE -> FileConversionDialog(entries.single(), action == REDUCE_FILE_SIZE, viewModel, dismiss)
        MERGE_PDFS -> PdfMergeDialog(entries, viewModel, dismiss)
        else -> Unit
    }
}
