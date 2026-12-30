package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.SavedFileVaultPassword
import com.lunaexplorer.app.storage.SavedRemoteVaultCredentials
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.VaultLocked
import com.lunaexplorer.app.storage.remoteConnection
import com.lunaexplorer.app.storage.remoteLocationId
import com.lunaexplorer.app.storage.vaultPasswordBacking
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificate
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificateException
import com.lunaexplorer.app.storage.folderPasswordDigest
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class VaultLoginChanges(val password: String = "", val server: String? = null, val token: String? = null) {
    val changed get() = password.isNotEmpty() || server != null || token != null
    override fun toString() = "VaultLoginChanges"
}

private fun RememberedVault.withEditedId(original: RememberedVault): RememberedVault {
    if (local || original.sameCredentialTarget(this)) return this
    val id = kind.remoteLocationId(endpoint, region, bucket, prefix, account)
    return copy(remoteId = id)
}

private suspend fun withCatalogKey(authenticate: suspend () -> Boolean, operation: () -> Unit): Boolean {
    try { withContext(Dispatchers.IO) { operation() } } catch (_: VaultLocked) {
        currentCoroutineContext().ensureActive()
        if (!authenticate()) return false
        withContext(Dispatchers.IO) { operation() }
    }
    return true
}

private suspend fun BrowserViewModel.verifyVaultEdit(
    original: RememberedVault, target: RememberedVault, changes: VaultLoginChanges, hasSaved: Boolean,
    save: Boolean, authenticate: suspend () -> Boolean,
    review: suspend (WebDavCertificate) -> WebDavCertificate?,
): RememberedVault? {
    val useStored = hasSaved && original.sameCredentialTarget(target)
    val useLocalPassword = target.local && useStored && changes.password.isEmpty()
    val useRemote = !target.local && useStored && (changes.password.isEmpty() || changes.server == null ||
        target.kind == VaultKind.S3 && changes.token == null)
    if ((save || useLocalPassword || useRemote) && !authenticate()) return null
    val saved = if (useRemote) withContext(Dispatchers.IO) { rememberedVaults.readRemoteCredential(original.id) } else null
    check(saved == null || original.sameCredentialTarget(saved.location)) { "Remembered vault changed" }
    var localPassword: SavedFileVaultPassword? = null
    val pass = if (useLocalPassword) {
        try { withContext(Dispatchers.IO) { rememberedVaults.readLocalPassword(original.id).also { localPassword = it }.password } }
        catch (failure: Throwable) { localPassword?.password?.fill(0); throw failure }
    } else changes.password.ifEmpty { saved?.password.orEmpty() }.encodeToByteArray()
    try {
        require(pass.isNotEmpty()) { "Enter the vault password" }
        val username = saved?.username ?: target.account
        val server = changes.server ?: saved?.serverPassword.orEmpty()
        val token = changes.token ?: saved?.sessionToken.orEmpty()
        val config = if (target.containerFile) testLunaCryptVault(File(target.path), pass.copyOf(), localPassword?.configDigest)
            else if (target.local) testLocalVault(File(target.path), pass.copyOf(), target.kind)
            else {
                suspend fun test(certificate: WebDavCertificate?) =
                    testRemoteVault(target.kind.remoteConnection(target.endpoint, target.region, target.bucket, target.prefix,
                        username, server, token, approvedCertificate = certificate), pass.copyOf())
                try { test(null) } catch (error: WebDavCertificateException) {
                    currentCoroutineContext().ensureActive()
                    test(review(error.certificate) ?: return null)
                }
            }
        try {
            if (useStored && changes.password.isEmpty()) check(original.matchesConfig(config)) {
                "Vault configuration changed. Enter the vault password."
            }
            val checked = target.copy(configDigest = RememberedVault.digest(config))
            if (save && !withCatalogKey(authenticate) {
                rememberedVaults.update(original, checked) { record ->
                    when {
                        record.containerFile -> fileVaultPasswords.saveLunaCrypt(File(record.path), checked.configDigest.hexToByteArray(), pass)
                        record.local -> fileVaultPasswords.save(File(record.path), config, pass, record.kind)
                        else -> remoteVaultCredentials.save(SavedRemoteVaultCredentials(record, username, server, pass.decodeToString(), token))
                    }
                }
            }) return null
            return checked
        } finally { config.fill(0) }
    } finally { pass.fill(0) }
}

@Composable
internal fun RememberedVaultEditor(record: RememberedVault, viewModel: BrowserViewModel, authenticate: suspend () -> Boolean,
    onSaved: (RememberedVault) -> Unit, onCancel: () -> Unit) {
    val scope = rememberCoroutineScope()
    var draft by remember(record) { mutableStateOf(record) }
    var changes by remember(record) { mutableStateOf(VaultLoginChanges()) }
    var hasSaved by remember(record) { mutableStateOf<Boolean?>(null) }
    var storeLogin by remember(record) { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    var confirmMoveWithoutLogin by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var failure by remember { mutableStateOf(false) }
    val review = rememberWebDavTrustReview(viewModel)
    LaunchedEffect(record) {
        try {
            val present = withContext(Dispatchers.IO) { viewModel.rememberedVaults.hasCredential(record) }
            hasSaved = present
            storeLogin = present
        } catch (error: Exception) { ensureActive(); failure = true; result = error.message ?: "Could not read saved credentials" }
    }
    val existing = hasSaved == true
    val sameTarget = record.sameCredentialTarget(draft)
    val keep = existing && sameTarget
    val saveLogin = keep || storeLogin
    LaunchedEffect(draft, changes) { result = null }
    val enabled = !working && hasSaved != null
    fun edit(action: suspend () -> Unit) {
        if (working) return
        working = true
        result = null
        failure = false
        scope.launch {
            try { action() } catch (error: Exception) {
                ensureActive()
                result = error.message ?: "Could not update vault"
                failure = true
            } finally { working = false }
        }
    }
    fun submit(save: Boolean) = edit {
        val target = draft.copy(title = draft.title.ifEmpty { draft.defaultTitle }).withEditedId(record)
        require(target.valid()) { "Invalid vault location" }
        if (save && (!saveLogin || keep && !changes.changed)) {
            if (withCatalogKey(authenticate) { viewModel.rememberedVaults.update(record, target) }) onSaved(target)
        } else {
            val checked = viewModel.verifyVaultEdit(record, target, changes, existing, save, authenticate, review) ?: return@edit
            if (save) onSaved(checked) else result = if (record.local) "Vault unlocked" else "Connected"
        }
    }
    val validLogin = (keep || changes.password.isNotEmpty()) &&
        (record.kind.webDav || record.local || draft.account.isNotEmpty() && (keep || !changes.server.isNullOrEmpty()))

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionHeading(draft.kind.displayName)
        VaultEditField("Name", draft.title, enabled = !working) { draft = draft.copy(title = it) }
        if (record.local) {
            OutlinedTextField(draft.path, {}, Modifier.fillMaxWidth(), readOnly = true,
                label = { Text(if (record.containerFile) "Vault file" else "Vault folder") })
            OutlinedButton(enabled = enabled, onClick = { choosing = true }) {
                Text(if (record.containerFile) "Choose file" else "Choose folder")
            }
        } else {
            val s3 = record.kind == VaultKind.S3
            VaultEditField(if (s3) "Endpoint (optional)" else "Vault folder URL", draft.endpoint, enabled,
                keyboard = KeyboardType.Uri) { draft = draft.copy(endpoint = it) }
            if (s3) {
                VaultEditField("Region", draft.region, enabled) { draft = draft.copy(region = it) }
                VaultEditField("Bucket", draft.bucket, enabled) { draft = draft.copy(bucket = it) }
                VaultEditField("Folder prefix", draft.prefix, enabled) { draft = draft.copy(prefix = it) }
            }
            VaultEditField(if (s3) "Access key ID" else "Username", draft.account, enabled) { draft = draft.copy(account = it) }
            VaultEditField(if (s3) "Secret access key" else "Server password", changes.server.orEmpty(), enabled,
                secret = true, saved = keep && changes.server == null, clear = if (record.kind.webDav && keep) {
                    { changes = changes.copy(server = if (changes.server == "") null else "") }
                } else null) { changes = changes.copy(server = it.ifEmpty { null }) }
            if (s3) VaultEditField("Session token (optional)", changes.token.orEmpty(), enabled, secret = true,
                saved = keep && changes.token == null, clear = if (keep) {
                    { changes = changes.copy(token = if (changes.token == "") null else "") }
                } else null) { changes = changes.copy(token = it.ifEmpty { null }) }
        }
        VaultEditField("Vault password", changes.password, enabled, secret = true, saved = keep && changes.password.isEmpty()) {
            changes = changes.copy(password = it)
        }
        if (!keep) SwitchRow(if (record.local) "Save password" else "Save credentials", storeLogin) { if (enabled) storeLogin = it }
        if (keep) ForgetCredentialButton(enabled) {
            edit {
                if (!authenticate()) return@edit
                withContext(Dispatchers.IO) { viewModel.rememberedVaults.forgetCredential(record) }
                hasSaved = false
                storeLogin = false
            }
        }
        result?.let { Text(it, color = if (failure) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary) }
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = enabled && validLogin, onClick = { submit(false) }) {
                Text(if (record.local) "Test unlock" else "Test connection")
            }
            FilledTonalButton(enabled = enabled && (!saveLogin || validLogin), onClick = {
                if (existing && !sameTarget && !saveLogin) confirmMoveWithoutLogin = true else submit(true)
            }) { Text("Save") }
            TextButton(onClick = onCancel) { Text("Cancel") }
        }
    }
    if (choosing) {
        val state by viewModel.state.collectAsState()
        if (record.containerFile) LocalVaultFileChooser(viewModel, state.preferences.showHidden, opening = true,
            onDismiss = { choosing = false }) { file ->
            choosing = false
            edit {
                val selected = viewModel.lunaCryptVaultBacking(file.ref)
                draft = draft.copy(path = selected.path, configDigest = record.configDigest.takeIf { selected.path == record.path }.orEmpty())
            }
        } else LocalVaultFolderChooser(viewModel, record.kind, state.preferences.showHidden,
            { choosing = false }, existingOnly = true) { folder ->
            choosing = false
            edit {
                val selected = viewModel.fileVaultBacking(folder.ref)
                draft = withContext(Dispatchers.IO) {
                    val directory = selected.vaultPasswordBacking(record.kind)
                    val digest = folderPasswordDigest(directory, record.kind)
                    draft.copy(path = directory.path, configDigest = digest.toHexString())
                }
            }
        }
    }
    if (confirmMoveWithoutLogin) AlertDialog(onDismissRequest = { confirmMoveWithoutLogin = false },
        title = { Text("Save location and forget credentials?") }, confirmButton = {
            TextButton(onClick = { confirmMoveWithoutLogin = false; submit(true) }) { Text("Save") }
        }, dismissButton = { TextButton(onClick = { confirmMoveWithoutLogin = false }) { Text("Cancel") } })
}

@Composable
private fun VaultEditField(label: String, value: String, enabled: Boolean, keyboard: KeyboardType = KeyboardType.Text,
    secret: Boolean = false, saved: Boolean = false, clear: (() -> Unit)? = null, change: (String) -> Unit) {
    OutlinedTextField(value, change, modifier = Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
        label = { Text(label) }, placeholder = if (saved) ({ Text("Saved") }) else null,
        trailingIcon = clear?.let { action -> { TextButton(enabled = enabled, onClick = action) { Text(if (saved || value.isNotEmpty()) "Clear" else "Keep saved") } } },
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else keyboard),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None)
}
