package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.storage.b2.B2Account
import com.lunaexplorer.app.storage.smb.SmbAccount
import com.lunaexplorer.app.storage.transfer.TransferAccount
import com.lunaexplorer.app.storage.transfer.TransferProtocol
import com.lunaexplorer.app.storage.webdav.WebDavAccount
import com.lunaexplorer.app.storage.webdav.folder

internal enum class NetworkCredentialType { SMB, B2, TRANSFER, WEBDAV }

@Composable
internal fun CredentialVaultSettings(state: BrowserState, viewModel: BrowserViewModel, actions: LunaActions,
    manageNetwork: () -> Unit, discard: () -> Unit) {
    val open by viewModel.vault.secrets.collectAsState()
    SettingsSectionHeading("Network credentials", divider = false)
    SettingsLink("Manage network credentials", "SMB, FTP and WebDAV passwords, B2 application keys, SFTP and SSH credentials") {
        withVault(viewModel, actions) { if (viewModel.vault.open()) manageNetwork() }
    }
    SwitchRow("Require device authentication for network credentials", state.vaultLocked) { on ->
        if (on && !viewModel.vault.canLock()) viewModel.showMessage("Set a screen lock on this device first")
        else actions.unlockVault { proved -> if (proved) viewModel.vault.setLocked(on) }
    }
    if (state.vaultLocked) {
        if (open != null) OutlinedButton(onClick = viewModel.vault::close) { Text("Lock now") }
        else OutlinedButton(onClick = {
            actions.unlockVault { proved -> if (proved) viewModel.vault.open() }
        }) { Text("Unlock") }
    }
    SettingsSectionHeading("File vaults")
    SettingsLink("Manage vault credentials", "Remembered locations, vault passwords, WebDAV and SMB logins, S3 keys and session tokens") {
        viewModel.showOverlay(Overlay.ManageVaults(fromCredentialSettings = true))
    }
    SettingsDivider()
    TextButton(onClick = discard, modifier = Modifier.settingsSearchAnchor("Discard the vault")) { Text("Discard the vault") }
}

private data class NetworkCredential(val type: NetworkCredentialType, val id: String, val title: String, val provider: String)

@Composable
internal fun NetworkCredentialEntries(state: BrowserState, viewModel: BrowserViewModel, actions: LunaActions,
    editSmb: (SmbAccount) -> Unit, editB2: (B2Account) -> Unit, editTransfer: (TransferAccount) -> Unit,
    editWebDav: (WebDavAccount) -> Unit) {
    val stored by viewModel.vault.secrets.collectAsState()
    val secrets = stored
    if (secrets == null) {
        OutlinedButton(onClick = { withVault(viewModel, actions) { viewModel.vault.open() } }) { Text("Unlock") }
        return
    }
    var forgetting by remember { mutableStateOf<NetworkCredential?>(null) }
    if (secrets.smbPasswords.isEmpty() && secrets.b2Keys.isEmpty() && secrets.transferCredentials.isEmpty() && secrets.webDavLogins.isEmpty()) {
        Text("No saved network credentials", style = MaterialTheme.typography.bodyMedium)
    }
    for (id in secrets.smbPasswords.keys) {
        val account = state.smbAccounts.find { it.id == id }
        val entry = NetworkCredential(NetworkCredentialType.SMB, id, account?.name?.ifEmpty { account.host } ?: id, "SMB")
        NetworkCredentialRow(entry, account?.let { { editSmb(it) } }) { forgetting = entry }
    }
    for (id in secrets.b2Keys.keys) {
        val account = state.b2Accounts.find { it.id == id }
        val entry = NetworkCredential(NetworkCredentialType.B2, id, account?.name?.ifEmpty { account.keyId } ?: id, "Backblaze B2")
        NetworkCredentialRow(entry, account?.let { { editB2(it) } }) { forgetting = entry }
    }
    for (id in secrets.transferCredentials.keys) {
        val account = state.transferAccounts.find { it.id == id }
        val provider = when (account?.protocol) {
            TransferProtocol.FTP -> "FTP"
            TransferProtocol.SFTP -> "SFTP / SSH"
            null -> "FTP / SFTP / SSH"
        }
        val entry = NetworkCredential(NetworkCredentialType.TRANSFER, id, account?.name?.ifEmpty { account.host } ?: id, provider)
        NetworkCredentialRow(entry, account?.let { { editTransfer(it) } }) { forgetting = entry }
    }
    for (id in secrets.webDavLogins.keys) {
        val account = state.webDavAccounts.find { it.id == id }
        val entry = NetworkCredential(NetworkCredentialType.WEBDAV, id, account?.name?.ifEmpty { account.folder()?.host ?: "WebDAV" }
            ?: id, "WebDAV")
        NetworkCredentialRow(entry, account?.let { { editWebDav(it) } }) { forgetting = entry }
    }
    forgetting?.let { entry ->
        ForgetCredentialConfirmation("${entry.title} · ${entry.provider}", dismiss = { forgetting = null }) {
            forgetting = null
            withVault(viewModel, actions) {
                viewModel.vault.forgetCredential(entry.type, entry.id)?.let(viewModel::showMessage)
            }
        }
    }
}

@Composable
private fun NetworkCredentialRow(entry: NetworkCredential, edit: (() -> Unit)?, forget: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            if (edit != null) SettingsLink(entry.title, entry.provider, onOpen = edit)
            else {
                Text(entry.title, style = MaterialTheme.typography.bodyLarge)
                Text(entry.provider, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        ToolIcon(Icons.Outlined.DeleteOutline, "Forget ${entry.title}", onClick = forget)
    }
}

@Composable
internal fun VaultAccess.mayHaveCredential(type: NetworkCredentialType, id: String): Boolean {
    val stored by secrets.collectAsState()
    val known = stored ?: return true
    return when (type) {
        NetworkCredentialType.SMB -> id in known.smbPasswords
        NetworkCredentialType.B2 -> id in known.b2Keys
        NetworkCredentialType.TRANSFER -> id in known.transferCredentials
        NetworkCredentialType.WEBDAV -> id in known.webDavLogins
    }
}

@Composable
internal fun ForgetNetworkCredentialButton(viewModel: BrowserViewModel, actions: LunaActions, type: NetworkCredentialType,
    id: String, enabled: Boolean, result: (String?) -> Unit) {
    ForgetCredentialButton(enabled) {
        withVault(viewModel, actions, result) { result(viewModel.vault.forgetCredential(type, id)) }
    }
}

@Composable
internal fun ForgetCredentialButton(enabled: Boolean, forget: () -> Unit) {
    var confirming by remember { mutableStateOf(false) }
    TextButton(enabled = enabled, onClick = { confirming = true }) { Text("Forget saved credential") }
    if (confirming) ForgetCredentialConfirmation(dismiss = { confirming = false }) {
        confirming = false
        forget()
    }
}

@Composable
private fun ForgetCredentialConfirmation(description: String? = null, dismiss: () -> Unit, forget: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text("Forget saved credential?") },
        text = description?.let { { Text(it) } },
        confirmButton = { TextButton(onClick = forget) { Text("Forget") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}
