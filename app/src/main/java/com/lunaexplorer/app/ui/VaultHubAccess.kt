package com.lunaexplorer.app.ui

import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.Location
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.View
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.VaultLocked
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal suspend fun BrowserViewModel.listRememberedVaults() = withContext(Dispatchers.IO) { rememberedVaults.list() }

internal suspend fun BrowserViewModel.forgetRememberedVault(id: String) = withContext(Dispatchers.IO) { rememberedVaults.forget(id) }

internal fun BrowserState.withMountedVaultNames(titles: Map<String, String>): BrowserState {
    val renamed = roots.mapNotNull { root ->
        titles[root.ref.provider]?.takeIf { it != root.title }?.let { root.ref to it }
    }.toMap()
    if (renamed.isEmpty()) return this
    fun relabel(location: Location) = location.copy(crumbs = location.crumbs.map { crumb ->
        renamed[crumb.ref]?.let { crumb.copy(name = it) } ?: crumb
    })
    val folder = view as? View.Folder
    return copy(
        roots = roots.map { root -> renamed[root.ref]?.let { root.copy(title = it) } ?: root },
        tabs = tabs.map { tab -> tab.copy(history = tab.history.map(::relabel)) },
        recent = recent.map(::relabel),
        view = folder?.copy(
            directory = folder.directory?.let { entry -> renamed[entry.ref]?.let { entry.copy(name = it) } ?: entry },
            listingLocation = folder.listingLocation?.let(::relabel)
        ) ?: view
    )
}

internal suspend fun BrowserViewModel.showVaultLogin(record: RememberedVault) {
    val source = state.value.overlay
    if (source != Overlay.VaultHub && source !is Overlay.ManageVaults) return
    val login = when (record.kind) {
        VaultKind.GOCRYPTFS, VaultKind.CRYPTOMATOR, VaultKind.LOCKBOX_LOCAL ->
            Overlay.OpenBookmarkedVault(localVaultFolder(record.path), remembered = true, kind = record.kind, title = record.title)
        VaultKind.WEBDAV, VaultKind.S3, VaultKind.LOCKBOX_WEBDAV, VaultKind.LOCKBOX_SMB ->
            Overlay.RemoteVaultLogin(record.remoteBookmark, remembered = true, account = record.account, title = record.title)
        VaultKind.LUNACRYPT -> Overlay.OpenLunaCryptVault(localLunaCryptFile(record.path), rememberedTitle = record.title)
    }
    if (state.value.overlay === source) showOverlay(login)
}

internal suspend fun BrowserViewModel.withMountedVaultConfig(mount: String, save: (ByteArray) -> Unit) {
    val config = fileVaultPasswordConfig(mount)
    try {
        withContext(Dispatchers.IO) {
            check(mount in unlockedFileVaults.value) { "Vault locked" }
            save(config)
        }
    } finally { config.fill(0) }
}

internal suspend fun BrowserViewModel.rememberAfterUnlock(authenticate: suspend () -> Boolean,
    cancelledMessage: String = "Vault opened. Credentials were not saved.", save: suspend () -> Unit) {
    try {
        try { save() } catch (_: VaultLocked) {
            currentCoroutineContext().ensureActive()
            if (!authenticate()) { showMessage(cancelledMessage); return }
            save()
        }
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        showMessage("Vault opened. Could not save vault details.")
    }
}
