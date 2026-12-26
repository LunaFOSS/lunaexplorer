package com.lunaexplorer.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.model.Location
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.Screen
import com.lunaexplorer.app.model.View
import com.lunaexplorer.app.model.VirtualFolder
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageRoot
import com.lunaexplorer.core.isVaultEntry

internal data class VaultScreenshots(
    val block: Boolean = true,
    val allowed: String? = null,
    val visible: String? = allowed,
    val unlockedVaults: Set<String> = emptySet(),
) {
    fun blocks(ref: NodeRef?): Boolean = ref?.isVaultEntry == true && block && ref.provider != allowed

    fun concealedTitle(location: Location?, roots: List<StorageRoot>): String? {
        if (!block) return null
        val vault = location?.crumbs?.firstOrNull { it.ref.isVaultEntry && it.ref.provider != visible } ?: return null
        return roots.find { it.ref.provider == vault.ref.provider }?.title ?: "Vault"
    }

    fun virtualTitle(folder: VirtualFolder, active: Boolean): String =
        if (block && !active && folder.vaultRefs.isNotEmpty()) "Vault virtual folder" else folder.title

    fun dialog(vault: String?): SecureFlagPolicy = when {
        vault == null -> SecureFlagPolicy.Inherit
        block && allowed != vault -> SecureFlagPolicy.SecureOn
        else -> SecureFlagPolicy.Inherit
    }

    fun protectRecents(state: BrowserState): Boolean =
        if (allowed == null) secureBrowser(state) else copy(allowed = null).secureBrowser(state)

    fun secureBrowser(state: BrowserState): Boolean {
        if (!block) return false
        if (state.screen == Screen.BROWSER) {
            if (state.view !is View.Category && state.view !is View.VirtualFolder &&
                state.location?.crumbs?.any { blocks(it.ref) } == true) return true
            if (state.clipboard?.entries?.any { blocks(it.ref) } == true) return true
            when (val view = state.view) {
                is View.Folder -> if (blocks(view.ref) || blocks(view.listingRef)) return true
                is View.Search -> if (blocks(view.root)) return true
                is View.Category -> if (state.entries.any { blocks(it.ref) }) return true
                is View.VirtualFolder -> if (state.virtualFolders.folders.firstOrNull { it.id == view.id }
                        ?.vaultRefs?.isNotEmpty() == true || view.sources.any { it.ref.isVaultEntry } ||
                        state.entries.any { it.ref.isVaultEntry }) return true
                null -> Unit
            }
        }
        if (state.vaultShare?.any { blocks(it.ref) } == true || state.deleteCheck?.entries?.any { blocks(it.ref) } == true) return true
        return when (val overlay = state.overlay) {
            is Overlay.Viewer -> blocks(overlay.entry.ref)
            is Overlay.Properties -> overlay.entries.any { blocks(it.ref) }
            is Overlay.EditMediaMetadata -> overlay.entries.any { blocks(it.ref) }
            is Overlay.ShareWithoutMetadata -> overlay.entries.any { blocks(it.ref) }
            is Overlay.FileConversion -> blocks(overlay.entry.ref)
            is Overlay.CompareFolders -> blocks(overlay.left) || blocks(overlay.right)
            is Overlay.Terminal -> blocks(overlay.directory) || overlay.entries.any { blocks(it.ref) }
            Overlay.Queue -> state.operations.any { job ->
                job.conflictVaults.any { it != allowed } || job.conflicts.any { blocks(it.ref) } ||
                    job.artifacts.any { it.provider in unlockedVaults && blocks(it) }
            }
            is Overlay.Overwrite -> overlay.inVault
            is Overlay.Drop -> blocks(overlay.destination) || overlay.entries.any { blocks(it.ref) }
            is Overlay.EditBookmark -> (overlay.bookmark.destination as? Destination.Place)?.location?.crumbs?.any { blocks(it.ref) } == true
            is Overlay.AddBookmark -> (overlay.proposal.destination as? Destination.Place)?.location?.crumbs?.any { blocks(it.ref) } == true
            Overlay.VaultHub, is Overlay.ManageVaults, Overlay.CredentialSettings, is Overlay.OpenBookmarkedVault,
            is Overlay.OpenLocalVault, is Overlay.OpenLunaCryptVault, is Overlay.CreateLunaCryptVault,
            is Overlay.RemoteVaultLogin, is Overlay.ArchivePassword -> true
            is Overlay.Package -> blocks(overlay.entry.ref)
            is Overlay.Install -> blocks(overlay.entry.ref)
            is Overlay.Manifest -> blocks(overlay.entry.ref)
            is Overlay.Opening -> blocks(overlay.entry.ref)
            else -> false
        }
    }
}

internal val BrowserState.screenshotVault: String? get() {
    if (!preferences.blockVaultScreenshots || screen != Screen.BROWSER) return null
    val folder = location?.ref ?: return null
    val shown = when (val current = view) {
        is View.Category, is View.VirtualFolder -> return null
        is View.Search -> current.root
        is View.Folder -> current.ref
        null -> folder
    }
    return shown.provider.takeIf { shown.isVaultEntry && it == folder.provider }
}

internal val LocalVaultScreenshots = compositionLocalOf { VaultScreenshots() }

internal val LocalVaultWindowPolicy = compositionLocalOf { SecureFlagPolicy.Inherit }

@Composable
internal fun vaultDialogProperties(usePlatformDefaultWidth: Boolean = true): DialogProperties =
    DialogProperties(usePlatformDefaultWidth = usePlatformDefaultWidth, securePolicy = LocalVaultWindowPolicy.current)
