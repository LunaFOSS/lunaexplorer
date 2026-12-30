package com.lunaexplorer.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.lockbox.LockboxCatalog
import com.lunaexplorer.app.storage.lockbox.LockboxCleanup
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
internal fun LockboxCheckpointPicker(viewModel: BrowserViewModel, pin: Entry?, enabled: Boolean, select: (Entry?) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    if (choosing) {
        val browser by viewModel.state.collectAsState()
        LocalVaultFileChooser(viewModel, browser.preferences.showHidden, opening = true,
            onDismiss = { choosing = false }, title = "Trusted checkpoint") {
            choosing = false
            select(it)
        }
    }
    Row(Modifier.fillMaxWidth()) {
        TextButton(onClick = { choosing = true }, enabled = enabled, modifier = Modifier.weight(1f, false)) {
            Text(pin?.name ?: "Use trusted checkpoint…", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (pin != null) TextButton(onClick = { select(null) }, enabled = enabled) { Text("Clear") }
    }
}

private enum class VaultTool(val title: String) {
    VERIFY("Verify vault"), CHECKPOINT("Save checkpoint"), EXTRACT("Extract folder"),
    PASSWORD("Change vault password"), CLEANUP("Reclaim space")
}

@Composable
internal fun LockboxMaintenance(id: String, info: LockboxCatalog, viewModel: BrowserViewModel) {
    var tool by remember(id) { mutableStateOf<VaultTool?>(null) }
    SettingsSectionHeading("Vault tools")
    for (item in VaultTool.entries) {
        if (item == VaultTool.PASSWORD && !info.writable) continue
        TextButton(onClick = { tool = item }) { Text(item.title) }
    }
    tool?.let { selected ->
        key(selected) {
            LockboxTagScreen(id, viewModel, { tool = null }) {
                MaintenanceForm(id, selected, info, viewModel) { tool = null }
            }
        }
    }
}

@Composable
private fun ColumnScope.MaintenanceForm(id: String, tool: VaultTool, info: LockboxCatalog,
    viewModel: BrowserViewModel, back: () -> Unit) {
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var folder by remember { mutableStateOf<Entry?>(null) }
    var source by remember { mutableStateOf("") }
    var name by remember { mutableStateOf(if (tool == VaultTool.CHECKPOINT) "checkpoint.pin" else "Extracted") }
    var localPicker by remember { mutableStateOf(false) }
    var vaultPicker by remember { mutableStateOf(false) }
    var trusted by remember { mutableStateOf<Entry?>(null) }
    var preview by remember { mutableStateOf<LockboxCleanup?>(null) }
    val browser by viewModel.state.collectAsState()
    var verify by remember { mutableStateOf(browser.preferences.verifyTransfers) }
    var confirmed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val version = viewModel.lockboxVersion(id)?.collectAsState()?.value ?: return
    LaunchedEffect(version) { preview = null; confirmed = false }
    if (vaultPicker) {
        BackHandler { vaultPicker = false }
        LockboxFolders(id, viewModel, { vaultPicker = false }) {
            source = it
            vaultPicker = false
        }
        return
    }
    if (localPicker) {
        LocalVaultFileChooser(viewModel, browser.preferences.showHidden, opening = false,
            onDismiss = { localPicker = false }, title = "Destination folder") {
            folder = it
            localPicker = false
        }
    }
    ToolBar(tool.title, back) {}
    Column(Modifier.weight(1f).fillMaxWidth().fastVerticalScroll(rememberScrollState())
        .padding(start = 16.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val plan = preview
        val ready = when (tool) {
            VaultTool.VERIFY -> {
                Text("Read and authenticate all files and catalog pages. This can download the entire vault.")
                true
            }
            VaultTool.PASSWORD -> {
                Text("Luna will lock this vault and remove its saved sign-in. Backups still use the old password.")
                Text("The master key stays the same. If the password may have leaked, create a new vault.")
                PasswordInput("Current password", current, !busy) { current = it }
                PasswordInput("New password", next, !busy) { next = it }
                PasswordInput("Confirm new password", confirmation, !busy) { confirmation = it }
                if (confirmation.isNotEmpty() && confirmation != next) Text("Passwords do not match", color = MaterialTheme.colorScheme.error)
                current.isNotEmpty() && next.isNotEmpty() && current != next && next == confirmation
            }
            VaultTool.CHECKPOINT, VaultTool.EXTRACT -> {
                if (tool == VaultTool.EXTRACT) {
                    Text("Files will be saved unencrypted. An interruption may leave partial files. Export tags separately.")
                    SwitchRow("Verify extracted files", verify) { if (!busy) verify = it }
                    OutlinedButton(onClick = { vaultPicker = true }, enabled = !busy) {
                        Text(source.ifEmpty { "Entire vault" })
                    }
                } else Text("Keep this file outside the vault. It can verify this snapshot or up to 256 later changes.")
                OutlinedButton(onClick = { localPicker = true }, enabled = !busy) {
                    Text(if (folder == null) "Choose destination…" else "Change destination…")
                }
                folder?.let { LockboxOutputPath(it, viewModel) }
                OutlinedTextField(value = name, onValueChange = { name = it }, modifier = Modifier.fillMaxWidth(),
                    label = { Text(if (tool == VaultTool.CHECKPOINT) "Filename" else "New folder name") },
                    singleLine = true, enabled = !busy)
                name.isNotEmpty() && folder != null
            }
            VaultTool.CLEANUP -> {
                Text("Stop other clients and sync tools. Preview unused encrypted objects before permanent removal.")
                if (plan != null) {
                    Text("Unused objects · " + plan.objects + " · " + formatBytes(plan.bytes), style = MaterialTheme.typography.titleMedium)
                    if (plan.deferred > 0) Text("Deferred · " + plan.deferred)
                    if (plan.objects > 0 && info.writable) {
                        Text("Select a trusted checkpoint for this exact vault state. Cleanup cannot be undone.")
                        LockboxCheckpointPicker(viewModel, trusted, !busy) { trusted = it }
                        SwitchRow("I have verified a separate backup", confirmed) { if (!busy) confirmed = it }
                    } else if (!info.writable) Text("Reopen with write access to reclaim space.")
                }
                if (!info.kind.remote) {
                    PasswordInput("Vault password", current, !busy) { current = it }
                }
                (info.kind.remote || current.isNotEmpty()) &&
                    (plan == null || info.writable && plan.objects > 0 && trusted != null && confirmed)
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        result?.let { Text(it) }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val action = when (tool) {
            VaultTool.CLEANUP -> if (plan == null) "Preview cleanup" else "Delete unused objects"
            VaultTool.EXTRACT -> "Extract unencrypted"
            else -> tool.title
        }
        Button(enabled = ready && !busy, onClick = {
            busy = true
            result = null
            error = null
            scope.launch {
                try {
                    result = when (tool) {
                        VaultTool.VERIFY -> {
                            viewModel.verifyLockbox(id)
                            "Vault verified"
                        }
                        VaultTool.CHECKPOINT -> {
                            val generation = viewModel.saveLockboxCheckpoint(id, requireNotNull(folder), name)
                            "Saved checkpoint for generation " + generation
                        }
                        VaultTool.EXTRACT -> {
                            viewModel.extractLockboxFolder(id, source, requireNotNull(folder), name, version, verify)
                            "Extraction queued"
                        }
                        VaultTool.PASSWORD -> {
                            val old = current.encodeToByteArray()
                            val replacement = next.encodeToByteArray()
                            current = ""; next = ""; confirmation = ""
                            viewModel.changeLockboxPassword(id, old, replacement)
                            null
                        }
                        VaultTool.CLEANUP -> {
                            val password = current.takeIf { !info.kind.remote }?.encodeToByteArray()
                            current = ""
                            val counts = viewModel.pruneLockbox(id, password, trusted, plan)
                            preview = if (plan == null) counts else null
                            if (plan == null) null else {
                                confirmed = false
                                trusted = null
                                if (info.kind.remote) "Cleanup complete. Save a fresh checkpoint." else "Cleanup complete"
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    ensureActive()
                    error = when {
                        failure is StorageException && failure.reason == StorageError.AUTH -> "Check the vault password."
                        tool == VaultTool.CLEANUP -> "Cleanup unavailable or interrupted. Reopen, verify and preview again."
                        tool == VaultTool.CHECKPOINT -> "Could not save. Choose a new file outside the vault."
                        tool == VaultTool.VERIFY -> "Verification failed. Check storage access and vault integrity."
                        tool == VaultTool.PASSWORD -> "Could not confirm the password change. Reopen the vault."
                        else -> "Choose a new folder outside the vault."
                    }
                    preview = null
                    confirmed = false
                } finally { busy = false }
            }
        }) { Text(action) }
        if (plan != null && !busy) TextButton(onClick = { preview = null; confirmed = false }) { Text("Reset preview") }
    }
}

@Composable
private fun PasswordInput(label: String, value: String, enabled: Boolean, change: (String) -> Unit) {
    OutlinedTextField(value, change, modifier = Modifier.fillMaxWidth(), label = { Text(label) }, enabled = enabled,
        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = PasswordVisualTransformation())
}
