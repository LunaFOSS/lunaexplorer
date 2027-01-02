@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.lunaexplorer.app.model.ExtractPlan
import com.lunaexplorer.app.model.canDeleteFiles
import com.lunaexplorer.core.ArchiveEngine
import com.lunaexplorer.core.ArchiveFormat
import com.lunaexplorer.core.archiveFormatOf
import com.lunaexplorer.core.ArchiveOptions
import com.lunaexplorer.core.CompressionPreset
import com.lunaexplorer.core.compressionLevel
import kotlin.math.roundToInt
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.isVaultEntry
import com.lunaexplorer.core.ZipEncryption

val LocalArchives = staticCompositionLocalOf<ArchiveEngine?> { null }
internal const val EXTRACT_HERE = "Extract here"
internal const val EXTRACT_DESTINATION_HINT = "Open the destination folder, then tap $EXTRACT_HERE"

@Composable
fun ArchiveDialog(entries: List<Entry>, onDismiss: () -> Unit, verifyByDefault: Boolean = false,
    onCreate: (name: String, options: ArchiveOptions, deleteAfter: Boolean, verify: Boolean) -> Unit) {
    val suggested = remember(entries) {
        entries.singleOrNull()?.name?.substringBeforeLast('.')?.ifBlank { null } ?: "archive"
    }
    var name by rememberSaveable(suggested) { mutableStateOf(suggested) }
    var format by rememberSaveable { mutableStateOf(ArchiveFormat.ZIP) }
    var requestedLevel by rememberSaveable { mutableIntStateOf(CompressionPreset.NORMAL.level) }
    val level = format.compressionLevel(requestedLevel)
    val levels = remember(format) { (0..9).map(format::compressionLevel).distinct() }
    var comment by rememberSaveable { mutableStateOf("") }
    var encryption by rememberSaveable { mutableStateOf(ZipEncryption.NONE) }
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var reveal by rememberSaveable { mutableStateOf(false) }
    var deleteAfter by rememberSaveable { mutableStateOf(false) }
    var verify by rememberSaveable { mutableStateOf(verifyByDefault) }
    val canDelete = entries.canDeleteFiles
    val fileName = "${name.trim()}.${format.extension}"
    val singleFileOnly = (format == ArchiveFormat.GZIP || format == ArchiveFormat.XZ) &&
        entries.count { !it.directory } != entries.size
    val encrypting = format == ArchiveFormat.ZIP && encryption != ZipEncryption.NONE
    val passwordsMatch = !encrypting || (password.isNotEmpty() && password == confirm)
    val valid = name.isNotBlank() && !singleFileOnly && passwordsMatch
    val protect = encrypting || entries.any { it.ref.isVaultEntry }
    val screenshots = LocalVaultScreenshots.current
    ProtectDialogOverview(encrypting || screenshots.block && entries.any { it.ref.isVaultEntry })

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = if (encrypting || entries.any { screenshots.blocks(it.ref) })
            SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit),
        title = { Text("Add to archive") },
        text = vaultDialogContent(protect) {
            Column(Modifier.fastVerticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true,
                    supportingText = { Text(fileName) }, modifier = Modifier.fillMaxWidth())

                Text("FORMAT", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ArchiveFormat.entries.filter { it.creatable }.forEach { option ->
                        FilterChip(selected = format == option, onClick = { format = option },
                            label = { Text(option.label) })
                    }
                }
                if (singleFileOnly) {
                    Text("${format.label} holds a single file.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }

                if (format.compressible) {
                    Text("COMPRESSION  ·  $level", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CompressionPreset.entries.forEach { option ->
                            FilterChip(selected = level == format.compressionLevel(option.level), onClick = { requestedLevel = option.level },
                                label = { Text(option.label) })
                        }
                    }
                    Slider(
                        value = levels.indexOf(level).toFloat(),
                        onValueChange = { requestedLevel = levels[it.roundToInt()] },
                        valueRange = 0f..levels.lastIndex.toFloat(),
                        steps = levels.size - 2,
                        modifier = Modifier.fillMaxWidth().semantics { stateDescription = level.toString() },
                    )
                }

                if (format == ArchiveFormat.ZIP) {
                    OutlinedTextField(comment, { comment = it }, label = { Text("Comment (optional)") },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                }

                if (format == ArchiveFormat.ZIP) {
                    Text("ENCRYPTION", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ZipEncryption.entries.forEach { option ->
                            FilterChip(selected = encryption == option, onClick = { encryption = option },
                                label = { Text(option.label) })
                        }
                    }
                    if (encrypting) {
                        OutlinedTextField(password, { password = it }, label = { Text("Password") },
                            singleLine = true, modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                TextButton(onClick = { reveal = !reveal }) { Text(if (reveal) "Hide" else "Show") }
                            })
                        OutlinedTextField(confirm, { confirm = it }, label = { Text("Confirm password") },
                            singleLine = true, modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            isError = confirm.isNotEmpty() && confirm != password,
                            visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation())
                    }
                }

                ArchiveOption("Verify (SHA-256)", verify, enabled = true) { verify = it }
                ArchiveOption("Delete files after archiving", deleteAfter, canDelete) { deleteAfter = it }
                Text("${entries.size} item${if (entries.size == 1) "" else "s"} will be added.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onCreate(fileName, ArchiveOptions(format, level, comment.trim(),
                        if (encrypting) encryption else ZipEncryption.NONE, if (encrypting) password else ""),
                        deleteAfter && canDelete, verify)
                },
                enabled = valid,
            ) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun ExtractDialog(archive: Entry, onDismiss: () -> Unit, canExtractHere: Boolean = true,
    canOverwrite: Boolean? = false, overwriteByDefault: Boolean = false, verifyByDefault: Boolean = false,
    onExtract: (ExtractPlan, Boolean) -> Unit) {
    val suggested = remember(archive) {
        archive.name.removeSuffix(".gz").removeSuffix(".xz").removeSuffix(".bz2").removeSuffix(".tar")
            .substringBeforeLast('.').ifBlank { "extracted" }
    }
    var intoFolder by rememberSaveable { mutableStateOf(true) }
    var folder by rememberSaveable(suggested) { mutableStateOf(suggested) }
    var keepBoth by rememberSaveable { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var reveal by rememberSaveable { mutableStateOf(false) }
    var deleteAfter by rememberSaveable { mutableStateOf(false) }
    var verify by rememberSaveable(archive.ref) { mutableStateOf(verifyByDefault) }
    val canDelete = !archive.ref.isVaultEntry && Capability.DELETE in archive.capabilities
    var overwrite by rememberSaveable(archive.ref) { mutableStateOf(overwriteByDefault) }
    val showOverwrite = canDelete && deleteAfter && canOverwrite == true
    val encryptable = remember(archive) {
        (archiveFormatOf(archive.name) ?: ArchiveFormat.ZIP) in ENCRYPTABLE
    }

    val screenshots = LocalVaultScreenshots.current
    ProtectDialogOverview(encryptable || screenshots.block && archive.ref.isVaultEntry)
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = if (encryptable || screenshots.blocks(archive.ref))
            SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit),
        title = { Text("Extract ${archive.name}") },
        text = vaultDialogContent(encryptable || archive.ref.isVaultEntry) {
            Column(Modifier.fastVerticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Into a new folder", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    Switch(checked = intoFolder, onCheckedChange = { intoFolder = it })
                }
                if (intoFolder) {
                    OutlinedTextField(folder, { folder = it }, label = { Text("Folder name") },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                } else if (!keepBoth) {
                    Text("Replaces colliding names.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (encryptable) {
                    OutlinedTextField(password, { password = it }, label = { Text("Password") },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            TextButton(onClick = { reveal = !reveal }) { Text(if (reveal) "Hide" else "Show") }
                        })
                }
                ArchiveOption("Rename conflicting files and folders", keepBoth, enabled = true) { keepBoth = it }
                ArchiveOption("Verify (SHA-256)", verify, enabled = true) { verify = it }
                if (!archive.ref.isVaultEntry) ArchiveOption("Delete archive after extraction", deleteAfter, canDelete) { deleteAfter = it }
                if (showOverwrite) {
                    ArchiveOption("Overwrite then delete", overwrite, enabled = true) { overwrite = it }
                    OverwriteLimit()
                }
            }
        },
        confirmButton = {
            fun extract(here: Boolean) {
                val plan = ExtractPlan(intoFolder = if (intoFolder) folder else null,
                    password = if (encryptable) password else "", deleteAfter = deleteAfter && canDelete,
                    keepBoth = keepBoth, overwriteSource = showOverwrite && overwrite, verify = verify)
                onExtract(plan, here)
            }
            val ready = (!intoFolder || folder.isNotEmpty()) && (!deleteAfter || !canDelete || canOverwrite != null)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { extract(here = false) }, enabled = ready) {
                    Text("Choose folder")
                }
                if (canExtractHere) TextButton(onClick = { extract(here = true) }, enabled = ready) {
                    Text(EXTRACT_HERE)
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ArchiveOption(label: String, checked: Boolean, enabled: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onCheckedChange),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

private val ENCRYPTABLE = setOf(ArchiveFormat.ZIP, ArchiveFormat.SEVEN_Z, ArchiveFormat.RAR)
