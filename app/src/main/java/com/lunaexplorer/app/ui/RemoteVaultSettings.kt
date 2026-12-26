package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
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
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.SavedRemoteVaultCredentials
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.VaultLoginStatus
import com.lunaexplorer.app.storage.cryptomator.RemoteVaultConnection
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificate
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificateException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    login: Overlay.RemoteVaultLogin? = null): Unit = key(kind, login) {
    val webDav = kind == VaultKind.WEBDAV
    val target = login?.target
    val close by rememberUpdatedState(dismiss)
    var create by remember { mutableStateOf(false) }
    var endpoint by remember { mutableStateOf(target?.endpoint.orEmpty()) }
    var region by remember { mutableStateOf(target?.region ?: "us-east-1") }
    var bucket by remember { mutableStateOf(target?.bucket.orEmpty()) }
    var prefix by remember { mutableStateOf(target?.prefix.orEmpty()) }
    var account by remember { mutableStateOf(login?.account.orEmpty()) }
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
    fun locationId(username: String): String = if (webDav)
        RemoteVaultConnection.WebDav(endpoint, username, "").locationId
    else RemoteVaultConnection.S3.locationId(endpoint, region, bucket, prefix, username)

    val savedId = remember(endpoint, region, bucket, prefix, account, target) {
        if (target != null && account.isEmpty() && endpoint == target.endpoint && region == target.region &&
            bucket == target.bucket && prefix == target.prefix) target.vaultId
        else try { locationId(account) } catch (_: IllegalArgumentException) { null }
    }
    val hubLogin = login?.takeIf { it.remembered && savedId == it.target.vaultId }
    var status by remember(savedId, create) { mutableStateOf(VaultLoginStatus(hubLogin != null, title = hubLogin?.title)) }
    val wasRemembered = status.remembered
    val hasSaved = status.hasCredential
    val enroll = rememberChoice?.takeIf { (id, checked) -> checked || id == savedId }?.second ?: wasRemembered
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
        if (working) return
        val typed = if (useSaved) null else password.encodeToByteArray()
        password = ""; confirmation = ""; failure = null; working = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var pass = typed
            try {
                val manual = if (useSaved) null else if (webDav) RemoteVaultConnection.WebDav(endpoint, account, secret)
                    else RemoteVaultConnection.S3(endpoint, region, bucket, prefix, account, secret, token)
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
                    check(saved.id == locationId(saved.username)) { "Saved credentials belong to a different vault" }
                    pass = saved.password.encodeToByteArray()
                }
                val credential = requireNotNull(pass)
                val initial = saved?.remoteConnection() ?: requireNotNull(manual)
                suspend fun connect(connection: RemoteVaultConnection) {
                    viewModel.openRemoteFileVault(connection, credential.copyOf(), create, saved?.let { it::matchesConfig },
                        verifyExisting = true, rememberedTitle = status.title.takeIf { enroll && connection.locationId == savedId }) { mount ->
                        if (saveLogin || saveLocation) viewModel.rememberAfterUnlock(authenticate) {
                            viewModel.withMountedVaultConfig(mount) { config ->
                                val location = RememberedVault(kind, name.ifEmpty { connection.title }, RememberedVault.digest(config),
                                    endpoint = endpoint, region = if (webDav) "" else region, bucket = bucket,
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
                    connect(RemoteVaultConnection.WebDav(saved?.location?.endpoint ?: endpoint,
                        saved?.username ?: account, saved?.serverPassword ?: secret, approved))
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

    SectionHeading(if (login == null) "Cryptomator vault" else kind.displayName)
    if (hasSaved && enroll) FilledTonalButton(enabled = !working, onClick = { open(useSaved = true) }) { Text("Use saved credentials") }
    if (login == null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(!create, { create = false; confirmation = "" }, enabled = !working, label = { Text("Existing vault") })
        FilterChip(create, { create = true }, enabled = !working, label = { Text("New vault") })
    }
    VaultConnectionField(if (webDav) "Vault folder URL" else "Endpoint (optional)", endpoint, !working,
        type = KeyboardType.Uri) { endpoint = it }
    if (!webDav) {
        VaultConnectionField("Region", region, !working) { region = it }
        VaultConnectionField("Bucket", bucket, !working) { bucket = it }
        VaultConnectionField("Folder prefix", prefix, !working) { prefix = it }
    }
    VaultConnectionField(if (webDav) "Username" else "Access key ID", account, !working) { account = it }
    VaultConnectionField(if (webDav) "Server password" else "Secret access key", secret, !working,
        type = KeyboardType.Password) { secret = it }
    if (!webDav) VaultConnectionField("Session token (optional)", token, !working,
        type = KeyboardType.Password) { token = it }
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
    val ready = if (webDav) endpoint.isNotEmpty() else
        region.isNotEmpty() && bucket.isNotEmpty() && account.isNotEmpty() && secret.isNotEmpty()
    Button(enabled = !working && ready && password.isNotEmpty() && (!create || password == confirmation),
        onClick = { open(useSaved = false) }) { Text(if (create) "Create" else "Unlock") }
    if (webDav && login == null) WebDavApprovalSettings(viewModel)
}

@Composable
private fun VaultConnectionField(label: String, value: String, enabled: Boolean,
    type: KeyboardType = KeyboardType.Text, change: (String) -> Unit) {
    OutlinedTextField(value, change, modifier = Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
        enabled = enabled, keyboardOptions = KeyboardOptions(keyboardType = type),
        visualTransformation = if (type == KeyboardType.Password) PasswordVisualTransformation() else VisualTransformation.None)
}
