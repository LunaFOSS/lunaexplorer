package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import com.lunaexplorer.app.model.lockboxWriteKey
import com.lunaexplorer.app.model.lockboxWritesFor
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.SavedFileVaultPassword
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.VaultLoginStatus
import com.lunaexplorer.app.storage.vaultPasswordBacking
import com.lunaexplorer.core.Entry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class FileVaultAction { CREATE, UNLOCK, CRYPTOMATOR_UNLOCK, LOCKBOX_UNLOCK }

@Composable
internal fun FileVaultDialog(folder: Entry, viewModel: BrowserViewModel, existingOnly: Boolean = false,
    kind: VaultKind? = null, remembered: Boolean = false, rememberedTitle: String? = null, dismiss: () -> Unit
): Unit = key(folder.ref, kind, existingOnly, remembered) {
    ProtectDialogOverview(true)
    var detected by remember { mutableStateOf<LocalVaultFolder?>(null) }
    val action = detected?.action
    val formatKind = kind ?: detected?.kind ?: VaultKind.GOCRYPTFS
    var status by remember { mutableStateOf(VaultLoginStatus(remembered, title = rememberedTitle)) }
    val saved = status.hasCredential
    val wasRemembered = status.remembered
    var manualEntry by remember { mutableStateOf(false) }
    var rememberVault by remember { mutableStateOf(remembered) }
    var name by remember { mutableStateOf("") }
    var save by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var writable by remember { mutableStateOf(false) }
    var creation by remember { mutableStateOf(LockboxCreation()) }
    var checkpoint by remember(folder.ref) { mutableStateOf<com.lunaexplorer.core.Entry?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var authenticating by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val authenticate = LocalAuthenticateFileVault.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val close by rememberUpdatedState(dismiss)

    LaunchedEffect(Unit) {
        try {
            if (!remembered && viewModel.enterOpenFileVault(folder.ref)) {
                close()
                return@LaunchedEffect
            }
            val available = viewModel.inspectLocalVaultFolder(folder.ref)
            require(available.action != null) { "Choose a vault or an empty folder" }
            require(!existingOnly || available.action != FileVaultAction.CREATE) { "Vault configuration missing" }
            val requested = kind ?: available.kind ?: VaultKind.GOCRYPTFS
            require(available.selectableFor(requested, existingOnly)) { "Vault format changed" }
            val backing = viewModel.fileVaultBacking(folder.ref)
            val (login, locationId) = withContext(Dispatchers.IO) {
                val location = backing.vaultPasswordBacking(requested)
                val id = RememberedVault.localId(requested, location.path)
                val hasPassword = viewModel.fileVaultPasswords.hasSaved(location, requested)
                val login = if (remembered) VaultLoginStatus(true, hasPassword, rememberedTitle)
                    else viewModel.rememberedVaults.loginStatus(id, hasPassword)
                login to id
            }
            status = login
            writable = available.action == FileVaultAction.LOCKBOX_UNLOCK &&
                viewModel.state.value.preferences.lockboxWritesFor(requested.lockboxWriteKey(locationId))
            rememberVault = status.remembered
            detected = available
        } catch (error: Exception) { ensureActive(); failure = error.message ?: "Could not read folder" }
    }
    suspend fun authenticateForVault(): Boolean {
        check(viewModel.vault.canLock()) { "Set a screen lock on this device first" }
        authenticating = true
        return try {
            if (authenticate()) lifecycle.withResumed { true } else false
        } finally { authenticating = false }
    }

    fun open(useSaved: Boolean) {
        if (working) return
        val create = action == FileVaultAction.CREATE
        val saveRemembered = rememberVault && !wasRemembered
        val savePassword = rememberVault && save && !useSaved
        val forgetRemembered = wasRemembered && !rememberVault
        val typed = if (useSaved) null else password.toByteArray(Charsets.UTF_8)
        password = ""; confirmation = ""; failure = null; working = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if ((useSaved || savePassword || saveRemembered || forgetRemembered) && !authenticateForVault()) return@launch
                var credential: SavedFileVaultPassword? = null
                try {
                    val pass = if (useSaved) {
                        val backing = viewModel.fileVaultBacking(folder.ref)
                        withContext(Dispatchers.IO) {
                            val id = RememberedVault.localId(formatKind, backing.vaultPasswordBacking(formatKind).path)
                            viewModel.rememberedVaults.readLocalPassword(id).also { credential = it }.password
                        }
                    } else requireNotNull(typed)
                    val accept = credential?.let { it::matchesConfig }
                    viewModel.openFileVault(folder.ref, pass.copyOf(), create, formatKind, accept, verifyExisting = true,
                        rememberedTitle = status.title.takeIf { rememberVault }, writable = create || writable,
                        cipher = creation.cipher.code, checkpoint = checkpoint) { dir, mount ->
                        if (savePassword || saveRemembered) viewModel.rememberAfterUnlock(authenticate) {
                            viewModel.withMountedVaultConfig(mount) { config ->
                                val title = name.ifEmpty { folder.name.ifEmpty { dir.path } }
                                val location = RememberedVault(formatKind, title, RememberedVault.digest(config),
                                    path = dir.vaultPasswordBacking(formatKind).path)
                                if (savePassword) viewModel.rememberedVaults.enroll(location) {
                                    viewModel.fileVaultPasswords.save(dir, config, pass, formatKind)
                                } else viewModel.rememberedVaults.enroll(location)
                            }
                        }
                        if (forgetRemembered) viewModel.rememberAfterUnlock(authenticate) {
                            val id = withContext(Dispatchers.IO) {
                                RememberedVault.localId(formatKind, dir.vaultPasswordBacking(formatKind).path)
                            }
                            viewModel.forgetRememberedVault(id)
                        }
                    }
                } finally { credential?.password?.fill(0) }
                close()
            } catch (error: Exception) {
                ensureActive()
                failure = error.message ?: "Could not open vault"
            } finally { typed?.fill(0); working = false }
        }
    }

    val creating = action == FileVaultAction.CREATE
    val offerSaved = saved && rememberVault && !creating
    val useSaved = offerSaved && !manualEntry
    val format = formatKind.formatName
    fun forgetPassword() {
        working = true
        scope.launch {
            try {
                if (!authenticateForVault()) return@launch
                val dir = viewModel.fileVaultBacking(folder.ref)
                withContext(Dispatchers.IO) {
                    val id = RememberedVault.localId(formatKind, dir.vaultPasswordBacking(formatKind).path)
                    viewModel.rememberedVaults.forgetCredential(id)
                }
                status = status.copy(hasCredential = false); save = false; failure = null
            } catch (error: Exception) {
                ensureActive(); failure = error.message ?: "Could not forget password"
            } finally { working = false }
        }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = vaultDialogContent(true) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Outlined.Lock, null, tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    val title = when {
                        action == null && kind == null -> "Open vault"
                        creating -> "Create $format vault"
                        else -> "Open $format vault"
                    }
                    Text(title, style = MaterialTheme.typography.titleLarge)
                    Text(folder.name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        },
        text = vaultDialogContent(true) {
            Column(Modifier.fillMaxWidth().fastVerticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (action != null) {
                    if (!useSaved) OutlinedTextField(password, { password = it }, label = { Text("Password") },
                        modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !working,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password,
                            imeAction = if (creating) ImeAction.Next else ImeAction.Done))
                    if (creating) OutlinedTextField(confirmation, { confirmation = it }, label = { Text("Confirm password") },
                        modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !working,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    if (formatKind == VaultKind.LOCKBOX_LOCAL && creating) {
                        LockboxCreationFields(creation, !working) { creation = it }
                    }
                    if (formatKind == VaultKind.LOCKBOX_LOCAL && !creating) {
                        LockboxCheckpointPicker(viewModel, checkpoint, !working) { checkpoint = it }
                    }
                    if (offerSaved) {
                        OutlinedButton(enabled = !working, onClick = {
                            if (useSaved) { manualEntry = true; failure = null } else open(useSaved = true)
                        }) {
                            Icon(if (useSaved) Icons.Outlined.Keyboard else Icons.Outlined.Key, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(if (useSaved) "Enter password" else "Use saved password")
                        }
                    }
                    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                            if (formatKind == VaultKind.LOCKBOX_LOCAL && !creating) {
                                SwitchRow("Allow writes for this session", writable) { if (!working) writable = it }
                            }
                            SwitchRow("Remember vault", rememberVault) {
                                if (!working) { rememberVault = it; if (!it) save = false }
                            }
                            if (rememberVault && !wasRemembered) VaultNameField(name, !working) { name = it }
                            if (rememberVault && !useSaved && viewModel.vault.canLock()) {
                                val label = if (saved) "Replace saved password" else "Save password"
                                SwitchRow(label, save) { if (!working) save = it }
                            }
                        }
                    }
                    if (saved) ForgetCredentialButton(!working, ::forgetPassword)
                }
                if (working && !authenticating) LinearProgressIndicator(Modifier.fillMaxWidth())
                failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(enabled = !working && action != null && (useSaved || password.isNotEmpty() && (!creating || password == confirmation)),
                onClick = { open(useSaved) }) { Text(if (creating) "Create" else if (useSaved) "Use saved password" else "Unlock") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun VaultNameField(value: String, enabled: Boolean, change: (String) -> Unit) {
    OutlinedTextField(value, change, label = { Text("Name (optional)") }, modifier = Modifier.fillMaxWidth(),
        enabled = enabled, singleLine = true)
}
