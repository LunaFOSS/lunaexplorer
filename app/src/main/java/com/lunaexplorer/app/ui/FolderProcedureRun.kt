package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.Screen
import com.lunaexplorer.app.model.StoredProcedure
import com.lunaexplorer.app.model.View
import com.lunaexplorer.core.*

internal val BrowserState.procedureFolder: Entry? get() {
    val folder = view as? View.Folder ?: return null
    if (screen != Screen.BROWSER || error != null || folder.closedToApps || folder.ref != folder.listingRef ||
        folder.ref != location?.ref || folder.ref.isVaultEntry || roots.none { it.ref.provider == folder.ref.provider }) return null
    return folder.directory?.takeIf { it.ref == folder.ref && !it.link && Capability.LIST in it.capabilities }
}

@Composable
internal fun FolderProcedureRun(
    procedure: StoredProcedure,
    folder: NodeRef,
    folderLabel: String,
    procedures: Procedures,
    onDismiss: () -> Unit,
) {
    var preview by remember(procedure, folder) { mutableStateOf(false) }
    val target = folder.takeIf { procedure.steps.requiresCurrentFolder }
    if (preview) {
        ProcedurePreviewDialog(procedure.steps, procedures, procedure.id, target) { preview = false }
        return
    }
    AlertDialog(
        properties = vaultDialogProperties(),
        onDismissRequest = onDismiss,
        title = { Text(procedure.name) },
        text = {
            Column(Modifier.fastVerticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (target == null) "Saved locations" else folderLabel, color = MaterialTheme.colorScheme.primary)
                procedure.steps.forEachIndexed { index, step ->
                    Text("${index + 1}. ${stepTitle(step)}")
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                procedures.run(procedure, target)
                onDismiss()
            }) { Text("Run") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
            TextButton(onClick = { preview = true }) { Text("Preview") }
        },
    )
}

@Composable
internal fun PreviewStoredProcedure(procedure: StoredProcedure, state: BrowserState, procedures: Procedures, onDismiss: () -> Unit) {
    if (procedure.steps.requiresCurrentFolder) {
        ChooseProcedureFolder(procedure, state, procedures, previewOnly = true, onDismiss = onDismiss)
    } else ProcedurePreviewDialog(procedure.steps, procedures, procedure.id, onDismiss = onDismiss)
}

@Composable
internal fun ChooseProcedureFolder(
    procedure: StoredProcedure,
    state: BrowserState,
    procedures: Procedures,
    previewOnly: Boolean = false,
    onDismiss: () -> Unit,
) {
    var choice by remember(procedure) { mutableStateOf<Pair<NodeRef, String>?>(null) }
    val selected = choice
    if (selected != null) {
        if (previewOnly) {
            ProcedurePreviewDialog(procedure.steps, procedures, procedure.id, selected.first, onDismiss)
        } else FolderProcedureRun(procedure, selected.first, selected.second, procedures, onDismiss)
        return
    }
    val back = remember { ProcedureScreenBack() }
    FullScreenDialog(onDismissRequest = { (back.action ?: onDismiss)() }) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
                ToolBar("Choose folder", { (back.action ?: onDismiss)() })
                state.procedureFolder?.let { folder ->
                    TextButton(onClick = { choice = folder.ref to (state.directoryPath ?: folder.name) }) {
                        Text("Use current folder")
                    }
                }
                ProcedureLocationPicker(state, procedures, foldersOnly = true,
                    onBackChanged = { back.action = it }, onClose = onDismiss) { folder, label ->
                    choice = folder to (procedures.shownPath(ProcedureLocation(folder)) ?: label)
                }
            }
        }
    }
}
