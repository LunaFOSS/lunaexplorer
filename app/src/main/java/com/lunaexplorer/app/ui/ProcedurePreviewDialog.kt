package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.lunaexplorer.core.CopyChangesAction
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.inFolder
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.ProcedureStep
import com.lunaexplorer.core.ProcedureStepPreview
import com.lunaexplorer.core.ProcedureTagTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

@Composable
internal fun ProcedurePreviewDialog(steps: List<ProcedureStep>, procedures: Procedures, procedureId: String,
    folder: NodeRef? = null, onDismiss: () -> Unit) {
    var rows by remember(steps, procedureId, folder) { mutableStateOf<List<ProcedureStepPreview>?>(null) }
    var failure by remember(steps, procedureId, folder) { mutableStateOf<String?>(null) }
    LaunchedEffect(steps, procedures, procedureId, folder) {
        try {
            rows = procedures.preview(if (folder == null) steps else steps.inFolder(folder), procedureId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ensureActive()
            failure = error.message ?: "Could not preview procedure"
        }
    }
    FullScreenDialog(onDismissRequest = onDismiss) {
        Surface(Modifier.fillMaxSize().testTag("procedure-preview")) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                ToolBar("Preview procedure", onDismiss)
                val error = failure
                val loaded = rows
                when {
                    error != null -> Text(error, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
                    loaded == null -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("Reading files…", Modifier.padding(16.dp))
                    }
                    else -> FastLazyColumn(Modifier.weight(1f),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
                        loaded.forEachIndexed { index, row ->
                            val step = steps[index]
                            val destination = procedures.previewDestination(row)
                            item(key = "step-$index") {
                                Column(Modifier.padding(top = 16.dp, bottom = 4.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    HorizontalDivider()
                                    Text("${index + 1}. ${stepTitle(step)}", style = MaterialTheme.typography.titleMedium)
                                    PreviewStepDetails(step, steps, row, destination)
                                }
                            }
                            itemsIndexed(row.sources, key = { at, _ -> "step-$index-source-$at" }) { _, source ->
                                val recursive = step.type == OperationType.DELETE && !step.deleteEmptyFolders &&
                                    source.entry.directory && !source.entry.link
                                val path = procedures.previewPath(source)
                                Text(if (recursive) "$path and contents" else path, Modifier.padding(vertical = 3.dp),
                                    style = MaterialTheme.typography.bodyMedium)
                            }
                            itemsIndexed(row.existingNames.toList(), key = { at, _ -> "step-$index-existing-$at" }) { _, name ->
                                Text("$name already exists at the destination", Modifier.padding(vertical = 3.dp),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            }
                            itemsIndexed(row.copyChanges?.rows.orEmpty(), key = { at, _ -> "step-$index-backup-$at" }) { _, change ->
                                val message = listOfNotNull(change.action.label, change.path.joinToString("/"), change.issue)
                                    .joinToString(" · ")
                                val color = if (change.action == CopyChangesAction.CONFLICT) MaterialTheme.colorScheme.error
                                    else LocalContentColor.current
                                Text(message, Modifier.padding(vertical = 3.dp), style = MaterialTheme.typography.bodyMedium, color = color)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewStepDetails(
    step: ProcedureStep,
    steps: List<ProcedureStep>,
    row: ProcedureStepPreview,
    destination: String?,
) {
    val stoppedBy = row.stoppedBy
    if (stoppedBy != null) {
        Text("Stops at step $stoppedBy", style = MaterialTheme.typography.bodySmall)
        return
    }
    if (step.conditions.isNotEmpty()) Text(conditionSummary(step, steps), style = MaterialTheme.typography.bodySmall)
    for (stop in row.conditionalStops) {
        Text("May stop at step $stop", style = MaterialTheme.typography.bodySmall)
    }
    if (row.affectedBy.isNotEmpty()) {
        Text("May change after ${stepNumbers(row.affectedBy)}", style = MaterialTheme.typography.bodySmall)
    }
    step.tagAction?.let { action ->
        Text(action.tag, style = MaterialTheme.typography.bodyMedium)
        row.fromCopyStep?.let { stepNumber ->
            Text(if (action.target == ProcedureTagTarget.ORIGINALS) "Originals copied by step $stepNumber"
                else "Copies made by step $stepNumber", style = MaterialTheme.typography.bodySmall)
        }
    }
    if (destination != null) {
        val name = row.targetNames.singleOrNull().takeIf { step.name != null }
        val path = if (name == null) destination else destination + (if (destination.endsWith('/')) "" else "/") + name
        Text("To $path", style = MaterialTheme.typography.bodyMedium)
    } else if (step.type == OperationType.RENAME && row.targetNames.isNotEmpty()) {
        Text("Rename to ${row.targetNames.single()}", style = MaterialTheme.typography.bodyMedium)
    }
    if (row.createsDestination) Text("Creates missing folders", style = MaterialTheme.typography.bodySmall)
    row.problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    if (step.type == OperationType.DELETE && step.keepVersions) {
        Text("Keep versions on versioned storage", style = MaterialTheme.typography.bodySmall)
    }
    row.copyChanges?.let { changes ->
        Text("${changes.unchanged} unchanged · ${changes.destinationOnly} destination only",
            style = MaterialTheme.typography.bodySmall)
    }
    if (step.control == null && step.type != OperationType.CREATE_FOLDER && row.fromCopyStep == null && step.copyChanges == null) {
        if (row.sources.isNotEmpty()) {
            val count = row.sources.size
            Text(if (count == 1) "1 item matches now" else "$count items match now",
                style = MaterialTheme.typography.bodySmall)
        } else if (row.problem == null) {
            Text("No matches now", style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun stepNumbers(numbers: List<Int>): String =
    (if (numbers.size == 1) "step " else "steps ") + numbers.joinToString(", ")
