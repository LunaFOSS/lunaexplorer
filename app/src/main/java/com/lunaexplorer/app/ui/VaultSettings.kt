package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.VAULT_THUMBNAIL_CACHE_BUDGETS_MIB
import com.lunaexplorer.app.storage.VaultKind

@Composable
internal fun VaultSettings(preferences: Preferences, viewModel: BrowserViewModel, onChange: (Preferences) -> Unit,
    location: SettingsLocation, navigate: (SettingsLocation) -> Unit) {
    if (location.vaultFormat == VaultFormat.LUNACRYPT) {
        var open by remember { mutableStateOf<Boolean?>(null) }
        open?.let { opening ->
            LocalVaultFileChooser(viewModel, preferences.showHidden, opening, { open = null }) { entry ->
                open = null
                viewModel.showOverlay(if (opening) Overlay.OpenLunaCryptVault(entry) else Overlay.CreateLunaCryptVault(entry))
            }
        }
        SettingsLink("Open LunaCrypt vault", "") { open = true }
        SettingsLink("Create LunaCrypt vault", "") { open = false }
        return
    }
    var choosing by remember { mutableStateOf<VaultKind?>(null) }
    choosing?.let { kind ->
        LocalVaultFolderChooser(viewModel, kind, preferences.showHidden, { choosing = null }) { folder ->
            choosing = null
            viewModel.showOverlay(Overlay.OpenLocalVault(folder, kind))
        }
    }
    if (location.vaultFormat != null) {
        SectionHeading("Storage")
        for (kind in VaultKind.entries.filter { it.format == location.vaultFormat }) {
            SettingsLink(kind.storageName, "") {
                if (kind.remote) navigate(location.copy(vaultKind = kind))
                else choosing = kind
            }
        }
        if (location.vaultFormat == VaultFormat.LOCKBOX) {
            SettingsSectionHeading("Defaults")
            SwitchRow("Open Lockbox searches in gallery view", preferences.lockboxGalleryByDefault) {
                onChange(preferences.copy(lockboxGalleryByDefault = it))
            }
            LockboxWriteSettings(preferences, viewModel, onChange)
        }
        return
    }
    SettingsSectionHeading("Open or create a vault", divider = false)
    SettingsLink("Remembered vaults", "") { viewModel.showOverlay(Overlay.ManageVaults()) }
    SettingsLink(VaultFormat.GOCRYPTFS.title, "") { choosing = VaultKind.GOCRYPTFS }
    SettingsLink(VaultFormat.CRYPTOMATOR.title, "") { navigate(location.copy(vaultFormat = VaultFormat.CRYPTOMATOR)) }
    SettingsLink(VaultFormat.LUNACRYPT.title, "") { navigate(location.copy(vaultFormat = VaultFormat.LUNACRYPT)) }
    SettingsLink(VaultFormat.LOCKBOX.title, "") { navigate(location.copy(vaultFormat = VaultFormat.LOCKBOX)) }
    SettingsSectionHeading("Security")
    SwitchRow("Block screenshots in vaults", preferences.blockVaultScreenshots) {
        onChange(preferences.copy(blockVaultScreenshots = it))
    }
    val timeout = preferences.vaultLockTimeoutMinutes
    var minutes by rememberSaveable(timeout) { mutableStateOf(timeout.toString()) }
    OutlinedTextField(value = minutes, onValueChange = { value ->
        minutes = value
        value.toIntOrNull()?.takeIf { it >= 0 }?.let { onChange(preferences.copy(vaultLockTimeoutMinutes = it)) }
    }, modifier = Modifier.settingsSearchAnchor("Background vault lock timeout (minutes)"),
        label = { Text("Background vault lock timeout (minutes)") }, singleLine = true,
        isError = minutes.toIntOrNull()?.let { it < 0 } ?: true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    SettingsLink("Credential vault", "Local vault passwords, WebDAV and SMB logins, and S3 credentials") {
        navigate(SettingsLocation(SettingsPage.CREDENTIALS))
    }
    SettingsSectionHeading("Imports")
    SwitchRow("Move by default when importing", preferences.moveOnVaultImport) {
        onChange(preferences.copy(moveOnVaultImport = it))
    }
    SettingsSectionHeading("Previews")
    val vaultLimit = preferences.vaultThumbnailsMaxMb
    SwitchRow("Vault thumbnails", vaultLimit > 0) {
        onChange(preferences.copy(vaultThumbnailsMaxMb = if (it) 10 else 0))
    }
    if (vaultLimit > 0) {
        var typed by rememberSaveable(vaultLimit) { mutableStateOf(vaultLimit.toString()) }
        OutlinedTextField(value = typed, onValueChange = { value ->
            typed = value
            value.toIntOrNull()?.takeIf { it > 0 }?.let { onChange(preferences.copy(vaultThumbnailsMaxMb = it)) }
        }, label = { Text("Maximum vault file size (MB)") }, singleLine = true,
            isError = typed.toIntOrNull()?.let { it <= 0 } ?: true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    }
    VaultThumbnailCacheBudget(preferences.vaultThumbnailCacheBytes shr 20) { size ->
        onChange(preferences.copy(vaultThumbnailCacheMiB = size))
    }
    VaultThumbnailSettings(preferences, viewModel, onChange)
}

@Composable
private fun VaultThumbnailCacheBudget(sizeMiB: Int, onChange: (Int) -> Unit) {
    val title = "Thumbnail memory budget"
    var expanded by remember { mutableStateOf(false) }
    fun label(size: Int) = if (size == 0) "Off" else "$size MiB"
    Column(Modifier.fillMaxWidth().settingsSearchAnchor(title)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Box {
                OutlinedButton(onClick = { expanded = true },
                    modifier = Modifier.semantics { contentDescription = title }) {
                    Text(label(sizeMiB))
                    Icon(Icons.Outlined.ArrowDropDown, null)
                }
                FastDropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                    for (size in VAULT_THUMBNAIL_CACHE_BUDGETS_MIB) {
                        DropdownMenuItem(text = { Text(label(size)) }, onClick = {
                            expanded = false
                            onChange(size)
                        })
                    }
                }
            }
        }
        Text("With Off, Luna uses memory to show thumbnails and releases them as you scroll away. " +
            "A budget keeps recent thumbnails for scrolling back until the vault locks or Luna leaves the foreground.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

internal enum class VaultFormat(val title: String) {
    GOCRYPTFS("gocryptfs"), CRYPTOMATOR("Cryptomator"), LUNACRYPT("LunaCrypt"), LOCKBOX("LunaLockbox")
}

internal val VaultKind.format: VaultFormat get() = when (this) {
    VaultKind.GOCRYPTFS -> VaultFormat.GOCRYPTFS
    VaultKind.CRYPTOMATOR, VaultKind.WEBDAV, VaultKind.S3 -> VaultFormat.CRYPTOMATOR
    VaultKind.LUNACRYPT -> VaultFormat.LUNACRYPT
    VaultKind.LOCKBOX_LOCAL, VaultKind.LOCKBOX_WEBDAV, VaultKind.LOCKBOX_SMB -> VaultFormat.LOCKBOX
}

internal val VaultKind.formatName get() = format.title
internal val VaultKind.storageName: String get() = when (this) {
    VaultKind.GOCRYPTFS, VaultKind.CRYPTOMATOR, VaultKind.LUNACRYPT, VaultKind.LOCKBOX_LOCAL -> "Local"
    VaultKind.WEBDAV, VaultKind.LOCKBOX_WEBDAV -> "WebDAV"
    VaultKind.LOCKBOX_SMB -> "SMB"
    VaultKind.S3 -> "S3"
}
internal val VaultKind.displayName get() = "$formatName · $storageName"
