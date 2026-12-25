package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.work.TransferVerification
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.JsonTreeNode
import com.lunaexplorer.core.JsonValueEdit
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
internal fun JsonEditValueDialog(viewModel: BrowserViewModel, target: JsonEditTarget, node: JsonTreeNode,
    readValue: suspend () -> String?, onDismiss: () -> Unit, onSaved: (Entry) -> Unit) {
    var original by remember(node) { mutableStateOf<String?>(null) }
    var draft by remember(node) { mutableStateOf("") }
    var failure by remember(node) { mutableStateOf<String?>(null) }
    var job by remember(node) { mutableStateOf<Job?>(null) }
    var operation by remember(node) { mutableStateOf<String?>(null) }
    var verify by remember(node) { mutableStateOf(viewModel.state.value.preferences.verifyTransfers) }
    val scope = rememberCoroutineScope()
    val tooLarge = "This JSON value is too large to edit"
    LaunchedEffect(node) {
        try {
            val value = readValue()
            if (value == null || tooLargeToEdit(value)) failure = tooLarge
            else {
                original = value
                draft = value
            }
        } catch (error: Exception) {
            ensureActive()
            failure = error.message ?: "Could not read the JSON value"
        }
    }

    fun cancel() {
        val id = operation
        if (id != null) {
            viewModel.operations.cancelOperation(id)
        } else {
            job?.cancel()
            onDismiss()
        }
    }

    fun save() {
        val old = original ?: return
        val replacement = draft
        val saving = scope.launch(TransferVerification(verify), start = CoroutineStart.LAZY) {
            val saved = try {
                failure = null
                val id = viewModel.files.queueJsonValueEdit(target, node, old, replacement)
                operation = id
                viewModel.files.awaitJsonValueEdit(target, id)
            } catch (error: Exception) {
                ensureActive()
                failure = error.message ?: "Could not save the JSON value"
                return@launch
            } finally {
                job = null
                operation = null
            }
            onSaved(saved)
        }
        job = saving
        saving.start()
    }

    val busy = job != null
    AlertDialog(onDismissRequest = { if (operation == null) cancel() }, properties = vaultDialogProperties(),
        title = { Text("Edit value") },
        text = vaultDialogContent(target.entry.ref.isVaultEntry) {
            Column(Modifier.fastVerticalScroll(rememberScrollState(), reserveScrollbarSpace = true),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (original != null) {
                    OutlinedTextField(draft, { text ->
                        if (text.length > JsonValueEdit.MAX_VALUE_BYTES || tooLargeToEdit(text)) failure = tooLarge
                        else {
                            draft = text
                            failure = null
                        }
                    }, Modifier.fillMaxWidth().heightIn(max = 260.dp).testTag("jsonEditValue"),
                        label = { Text("Value") }, readOnly = busy,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        visualTransformation = rememberCodeHighlighting(draft, CodeLanguage.JSON))
                    VerifyCheckbox(verify, enabled = !busy) { verify = it }
                }
                if (busy || original == null && failure == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = ::save, enabled = !busy && original != null && draft != original) {
                Text(if (busy) "Saving…" else "Save")
            }
        },
        dismissButton = { TextButton(onClick = ::cancel) { Text("Cancel") } })
}
