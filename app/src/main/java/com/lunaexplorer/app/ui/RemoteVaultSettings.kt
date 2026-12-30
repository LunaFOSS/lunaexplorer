package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.lockboxWriteKey
import com.lunaexplorer.app.model.lockboxWritesFor
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.SavedRemoteVaultCredentials
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.VaultLoginStatus
import com.lunaexplorer.app.storage.remoteConnection
import com.lunaexplorer.app.storage.remoteLocationId
import com.lunaexplorer.app.storage.cryptomator.RemoteVaultConnection
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificate
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificateException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class LockboxCipher(val code: Int, val label: String) {
    XCHACHA(1, "XChaCha20-Poly1305"), AES(2, "AES-256-GCM-SIV"), CASCADE(3, "Cascade")
}

internal data class LockboxCreation(
    val cipher: LockboxCipher = LockboxCipher.XCHACHA,
)

@Composable
internal fun LockboxCreationFields(current: LockboxCreation, enabled: Boolean, change: (LockboxCreation) -> Unit) {
    Text("Cipher")
    VaultChoice(current.cipher, LockboxCipher.entries, LockboxCipher::label, enabled) { change(current.copy(cipher = it)) }
}

private enum class CertificateDecision { CANCEL, SESSION, REMEMBER }

private class CertificateReview(val certificate: WebDavCertificate) {
    val decision = CompletableDeferred<CertificateDecision>()
}

@Composable
internal fun rememberWebDavTrustReview(viewModel: BrowserViewModel): suspend (WebDavCertificate) -> WebDavCertificate? {
    var pending by remember { mutableStateOf<CertificateReview?>(null) }
    pending?.let { review ->
        var inspecting by remember(review) { mutableStateOf(false) }
        ProtectDialogOverview(true)
        AlertDialog(onDismissRequest = { review.decision.complete(CertificateDecision.CANCEL) },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text("Invalid WebDAV certificate") },
            text = vaultDialogContent(true) {
                Column(Modifier.fastVerticalScroll(rememberScrollState())) {
                    Text(review.certificate.origin)
                    Text(review.certificate.reason)
                    SectionHeading("SHA-256 fingerprint")
                    Text(review.certificate.sha256)
                    TextButton(onClick = { inspecting = true }) { Text("View certificate") }
                    TextButton(onClick = { review.decision.complete(CertificateDecision.CANCEL) }) { Text("Cancel") }
                    Button(onClick = { review.decision.complete(CertificateDecision.SESSION) }) { Text("Trust for this session") }
                    FilledTonalButton(onClick = { review.decision.complete(CertificateDecision.REMEMBER) }) { Text("Remember approval") }
                }
            }, confirmButton = {})
        if (inspecting) WebDavCertificateDialog(review.certificate, { inspecting = false })
    }
    return { certificate ->
        val review = CertificateReview(certificate)
        pending = review
        try {
            when (review.decision.await()) {
                CertificateDecision.CANCEL -> null
                CertificateDecision.SESSION -> certificate
                CertificateDecision.REMEMBER -> certificate.also(viewModel::rememberWebDavApproval)
            }
        } finally { if (pending === review) pending = null }
    }
}

@Composable
internal fun RemoteVaultLoginDialog(login: Overlay.RemoteVaultLogin, viewModel: BrowserViewModel, dismiss: () -> Unit) {
    ProtectDialogOverview(true)
    FullScreenDialog(onDismissRequest = dismiss, securePolicy = SecureFlagPolicy.SecureOn,
        content = vaultDialogContent(true) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                ToolBar("Open vault", dismiss) {}
                Column(Modifier.fastVerticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    RemoteVaultSettings(login.target.kind, viewModel, dismiss, login)
                }
            }
        }
    })
}

@Composable
internal fun RemoteVaultSettings(kind: VaultKind, viewModel: BrowserViewModel, dismiss: () -> Unit,
    login: Overlay.RemoteVaultLogin? = null) {
    if (!kind.remote || login != null && login.target.kind != kind) {
        Text("Invalid remote vault", color = MaterialTheme.colorScheme.error)
        return
    }
    key(kind, login) { RemoteVaultForm(kind, viewModel, dismiss, login) }
}

@Composable
private fun RemoteVaultForm(kind: VaultKind, viewModel: BrowserViewModel, dismiss: () -> Unit,
    login: Overlay.RemoteVaultLogin?) {
    val s3 = kind == VaultKind.S3
    val target = login?.target
    val close by rememberUpdatedState(dismiss)
    var create by remember { mutableStateOf(false) }
    var endpoint by remember { mutableStateOf(target?.endpoint.orEmpty()) }
    var region by remember { mutableStateOf(target?.region ?: "us-east-1") }
    var bucket by remember { mutableStateOf(target?.bucket.orEmpty()) }
    var prefix by remember { mutableStateOf(target?.prefix.orEmpty()) }
    var account by remember { mutableStateOf(login?.account.orEmpty()) }
    var creation by remember { mutableStateOf(LockboxCreation()) }
    var checkpoint by remember(kind, endpoint, account, create) { mutableStateOf<com.lunaexplorer.core.Entry?>(null) }
    var secret by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var rememberChoice by remember { mutableStateOf<Pair<String?, Boolean>?>(null) }
    var name by remember { mutableStateOf("") }
    var saveCredentials by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val review = rememberWebDavTrustReview(viewModel)
    val authenticate = LocalAuthenticateFileVault.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    fun locationId(username: String): String = kind.remoteLocationId(endpoint, region, bucket, prefix, username)

    val typedId = remember(endpoint, region, bucket, prefix, account) {
        try { locationId(account) } catch (_: IllegalArgumentException) { null }
    }
    val savedId = if (target != null && account.isEmpty() && endpoint == target.endpoint && region == target.region &&
        bucket == target.bucket && prefix == target.prefix) target.vaultId else typedId
    val hubLogin = login?.takeIf { it.remembered && savedId == it.target.vaultId }
    var status by remember(savedId, create) { mutableStateOf(VaultLoginStatus(hubLogin != null, title = hubLogin?.title)) }
    val wasRemembered = status.remembered
    val hasSaved = status.hasCredential
    val enroll = rememberChoice?.takeIf { (id, checked) -> checked || id == savedId }?.second ?: wasRemembered
    // Anonymous WebDAV and a saved login can have different write defaults and session choices.
    val savedLogin = hasSaved && enroll && !create
    val separateSavedLogin = savedLogin && typedId != null && typedId != savedId
    val sessionId = typedId ?: savedId.takeIf { savedLogin }
    val preferences = viewModel.state.collectAsState().value.preferences
    var writable by remember(endpoint, account, create, sessionId) {
        mutableStateOf(!create && preferences.lockboxWritesFor(kind.lockboxWriteKey(sessionId)))
    }
    var savedWritable by remember(endpoint, account, create, savedId, separateSavedLogin) {
        mutableStateOf(separateSavedLogin && preferences.lockboxWritesFor(kind.lockboxWriteKey(savedId)))
    }
    LaunchedEffect(savedId, create) {
        if (savedId != null && !create) {
            try {
                status = withContext(Dispatchers.IO) {
                    val hasLogin = viewModel.remoteVaultCredentials.hasSaved(savedId)
                    if (hubLogin != null) VaultLoginStatus(true, hasLogin, hubLogin.title)
                    else viewModel.rememberedVaults.loginStatus(savedId, hasLogin)
                }
            }
            catch (error: Exception) { ensureActive(); failure = error.message ?: "Saved credentials unavailable" }
        }
    }

    fun open(useSaved: Boolean) {
        if (working || kind.lockbox && create && !writable) return
        val allowWrites = if (useSaved && separateSavedLogin) savedWritable else writable
        val typed = if (useSaved) null else password.encodeToByteArray()
        password = ""; confirmation = ""; failure = null; working = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var pass = typed
            try {
                fun connection(certificate: WebDavCertificate? = null) = kind.remoteConnection(
                    endpoint, region, bucket, prefix, account, secret, token, allowWrites, certificate,
                    cipher = creation.cipher.code)
                val manual = if (useSaved) null else connection()
                val saveLogin = enroll && saveCredentials && !useSaved
                val saveLocation = enroll && !wasRemembered
                val forgetLocation = !enroll && wasRemembered
                if (useSaved || saveLogin || saveLocation || forgetLocation) {
                    check(viewModel.vault.canLock()) { "Set a screen lock on this device first" }
                    if (!authenticate()) return@launch
                    lifecycle.withResumed { }
                }
                val saved = if (useSaved) withContext(Dispatchers.IO) {
                    viewModel.rememberedVaults.readRemoteCredential(requireNotNull(savedId))
                } else null
                if (saved != null) {
                    check(saved.location.kind == kind && saved.id == locationId(saved.username)) {
                        "Saved credentials belong to a different vault"
                    }
                    pass = saved.password.encodeToByteArray()
                }
                val credential = requireNotNull(pass)
                val initial = saved?.remoteConnection(allowWrites) ?: requireNotNull(manual)
                suspend fun connect(connection: RemoteVaultConnection) {
                    viewModel.openRemoteFileVault(connection, credential.copyOf(), create, saved?.let { it::matchesConfig },
                        verifyExisting = true, checkpoint = checkpoint, rememberedTitle = status.title.takeIf { enroll && connection.locationId == savedId }) { mount ->
                        if (saveLogin || saveLocation) viewModel.rememberAfterUnlock(authenticate) {
                            viewModel.withMountedVaultConfig(mount) { config ->
                                val location = RememberedVault(kind, name.ifEmpty { connection.title }, RememberedVault.digest(config),
                                    endpoint = endpoint, region = if (s3) region else "", bucket = bucket,
                                    prefix = prefix, remoteId = connection.locationId, account = saved?.username ?: account)
                                if (saveLogin) viewModel.rememberedVaults.enroll(location) { registered ->
                                    viewModel.remoteVaultCredentials.save(SavedRemoteVaultCredentials(registered, account, secret, credential.decodeToString(), token))
                                } else viewModel.rememberedVaults.enroll(location)
                            }
                        }
                        if (forgetLocation) viewModel.rememberAfterUnlock(authenticate) {
                            viewModel.forgetRememberedVault(connection.locationId)
                        }
                    }
                }
                try { connect(initial) } catch (error: WebDavCertificateException) {
                    ensureActive()
                    val approved = review(error.certificate)
                    if (approved == null) { secret = ""; return@launch }
                    connect(saved?.remoteConnection(allowWrites, approved) ?: connection(approved))
                }
                close()
            } catch (error: Exception) {
                ensureActive()
                failure = error.message ?: "Could not open vault"
            } finally { pass?.fill(0); working = false }
        }
    }

    fun forget(id: String) {
        working = true
        scope.launch {
            try {
                if (!authenticate()) return@launch
                lifecycle.withResumed { }
                withContext(Dispatchers.IO) { viewModel.rememberedVaults.forgetCredential(id) }
                status = status.copy(hasCredential = false); saveCredentials = false; failure = null
            } catch (error: Exception) {
                ensureActive(); failure = error.message ?: "Could not forget credentials"
            } finally { working = false }
        }
    }

    SectionHeading(if (login == null) "${kind.formatName} vault" else kind.displayName)
    if (hasSaved && enroll && !kind.lockbox) FilledTonalButton(enabled = !working, onClick = { open(useSaved = true) }) { Text("Use saved credentials") }
    if (login == null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(!create, { create = false; confirmation = "" }, enabled = !working, label = { Text("Existing vault") })
        FilterChip(create, { create = true }, enabled = !working, label = { Text("New vault") })
    }
    VaultConnectionField(if (s3) "Endpoint (optional)" else "Vault folder URL", endpoint, !working,
        type = KeyboardType.Uri, placeholder = when (kind) {
            VaultKind.LOCKBOX_WEBDAV -> "https://server/dav/vault/"
            VaultKind.LOCKBOX_SMB -> "smb://server/share/vault/"
            else -> null
        }) { endpoint = it }
    if (s3) {
        VaultConnectionField("Region", region, !working) { region = it }
        VaultConnectionField("Bucket", bucket, !working) { bucket = it }
        VaultConnectionField("Folder prefix", prefix, !working) { prefix = it }
    }
    VaultConnectionField(if (s3) "Access key ID" else "Username", account, !working,
        placeholder = if (kind == VaultKind.LOCKBOX_SMB) "DOMAIN\\user" else null) { account = it }
    if (kind.lockbox && savedId == null && endpoint.isNotEmpty() && (kind.webDav || account.isNotEmpty())) {
        Text(if (kind.webDav) "Invalid HTTPS URL or username" else "Invalid SMB URL or username",
            color = MaterialTheme.colorScheme.error)
    }
    VaultConnectionField(if (s3) "Secret access key" else "Server password", secret, !working,
        type = KeyboardType.Password) { secret = it }
    if (s3) VaultConnectionField("Session token (optional)", token, !working,
        type = KeyboardType.Password) { token = it }
    if (kind.lockbox) {
        if (create) LockboxCreationFields(creation, !working) { creation = it }
        else LockboxCheckpointPicker(viewModel, checkpoint, !working) { checkpoint = it }
        key(endpoint, account, create, sessionId) {
            LockboxWriteAccess(kind, writable, !working,
                if (separateSavedLogin) "Allow writes with anonymous access" else "Allow writes for this session") { writable = it }
            if (separateSavedLogin) {
                LockboxWriteAccess(kind, savedWritable, !working, "Allow writes with saved credentials") { savedWritable = it }
            }
        }
        if (savedLogin) FilledTonalButton(enabled = !working, onClick = { open(useSaved = true) }) {
            Text("Use saved credentials")
        }
    }
    VaultConnectionField("Vault password", password, !working, type = KeyboardType.Password) { password = it }
    if (create) VaultConnectionField("Confirm password", confirmation, !working, type = KeyboardType.Password) { confirmation = it }
    SwitchRow("Remember vault", enroll) { if (!working) {
        rememberChoice = savedId to it
        if (!it) saveCredentials = false
    } }
    if (enroll && !wasRemembered) VaultNameField(name, !working) { name = it }
    if (enroll && viewModel.vault.canLock()) SwitchRow(if (hasSaved) "Replace saved credentials" else "Save credentials",
        saveCredentials) { if (!working) saveCredentials = it }
    if (hasSaved && savedId != null) ForgetCredentialButton(!working) { forget(savedId) }
    failure?.let { Text(it) }
    if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
    val ready = when {
        s3 -> region.isNotEmpty() && bucket.isNotEmpty() && account.isNotEmpty() && secret.isNotEmpty()
        kind.lockbox -> savedId != null && (!create || writable) &&
            (if (kind.webDav) account.isNotEmpty() || secret.isEmpty() else account.isNotEmpty() && secret.isNotEmpty())
        else -> endpoint.isNotEmpty()
    }
    Button(enabled = !working && ready && password.isNotEmpty() && (!create || password == confirmation),
        onClick = { open(useSaved = false) }) { Text(if (create) "Create" else "Unlock") }
    if (kind.webDav && login == null) WebDavApprovalSettings(viewModel)
}

@Composable
private fun LockboxWriteAccess(kind: VaultKind, writable: Boolean, enabled: Boolean, label: String, onChange: (Boolean) -> Unit) {
    var confirming by remember { mutableStateOf(false) }
    SwitchRow(label, writable) {
        if (enabled) {
            if (it) confirming = true else onChange(false)
        }
    }
    if (confirming) LockboxWriteWarning(kind, { confirming = false }) {
        confirming = false
        onChange(true)
    }
}

@Composable
internal fun LockboxWriteWarning(kind: VaultKind?, dismiss: () -> Unit, confirm: () -> Unit) {
    val webDav = "WebDAV writes require strong ETags and atomic conditional updates."
    val smb = "SMB writes require exclusive file creation, atomic renames and reliable flushes."
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = dismiss,
        title = { Text(when (kind) {
            null -> "Allow writes by default?"
            VaultKind.LOCKBOX_WEBDAV -> "Allow WebDAV writes?"
            else -> "Allow experimental SMB writes?"
        }) },
        text = {
            val required = when (kind) {
                null -> "$webDav Experimental $smb"
                VaultKind.LOCKBOX_WEBDAV -> webDav
                else -> smb
            }
            Text("$required Use the same protocol for all writers. Incompatible servers can cause data loss.")
        },
        confirmButton = { TextButton(onClick = confirm) { Text("Allow writes") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}

@Composable
private fun VaultConnectionField(label: String, value: String, enabled: Boolean,
    type: KeyboardType = KeyboardType.Text, placeholder: String? = null, change: (String) -> Unit) {
    OutlinedTextField(value, change, modifier = Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
        placeholder = placeholder?.let { { Text(it) } },
        enabled = enabled, keyboardOptions = KeyboardOptions(keyboardType = type),
        visualTransformation = if (type == KeyboardType.Password) PasswordVisualTransformation() else VisualTransformation.None)
}
