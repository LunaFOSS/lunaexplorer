package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.Bookmark
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.BrowserTab
import com.lunaexplorer.app.model.FolderView
import com.lunaexplorer.app.model.Location
import com.lunaexplorer.app.model.OPERATION_HISTORY_LIMIT_RANGE
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.RECENT_LOCATION_LIMIT
import com.lunaexplorer.app.model.THUMBNAIL_PERCENT
import com.lunaexplorer.app.model.VirtualFolderConfig
import com.lunaexplorer.app.model.inFileVault
import com.lunaexplorer.app.model.withoutLocations
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificate
import com.lunaexplorer.app.storage.transfer.TransferAccount
import com.lunaexplorer.app.storage.webdav.WebDavAccount
import com.lunaexplorer.app.storage.b2.B2Account
import com.lunaexplorer.app.storage.smb.SmbAccount
import com.lunaexplorer.core.isVaultEntry
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// Invalid sessions are reset by the ViewModel.
@Serializable
data class SessionDocument(
    val tabs: List<BrowserTab> = emptyList(),
    val activeTabId: String = "",
    val bookmarks: List<Bookmark> = emptyList(),
    val homeBookmarks: List<Bookmark> = emptyList(),
    val recent: List<Location> = emptyList(),
    val preferences: Preferences = Preferences(),
    val virtualFolders: VirtualFolderConfig = VirtualFolderConfig(),
    val folderViews: Map<String, FolderView> = emptyMap(),
    val smbAccounts: List<SmbAccount> = emptyList(),
    val b2Accounts: List<B2Account> = emptyList(),
    val transferAccounts: List<TransferAccount> = emptyList(),
    val webDavAccounts: List<WebDavAccount> = emptyList(),
    val webDavCertificates: Map<String, String> = emptyMap(),
    val vaultLocked: Boolean = false,
)

object SessionCodec {
    val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; encodeDefaults = false }

    fun encode(state: BrowserState): String {
        val virtual = state.virtualFolders.persistent()
        val ids = virtual.folders.mapTo(HashSet()) { it.id }
        return json.encodeToString(SessionDocument(
            tabs = state.tabs.mapNotNull { tab -> tab.withoutLocations { location -> location.crumbs.any { it.ref.isVaultEntry } }
                ?.copy(virtualFolderId = tab.virtualFolderId?.takeIf { it in ids }) },
            activeTabId = state.activeTabId,
            bookmarks = state.bookmarks.filterNot { it.inFileVault },
            homeBookmarks = state.homeBookmarks.filterNot { it.inFileVault },
            recent = state.recent.filterNot { location -> location.crumbs.any { it.ref.isVaultEntry } }.take(RECENT_LOCATION_LIMIT),
            preferences = state.preferences,
            virtualFolders = virtual,
            folderViews = state.folderViews,
            smbAccounts = state.smbAccounts,
            b2Accounts = state.b2Accounts,
            transferAccounts = state.transferAccounts,
            webDavAccounts = state.webDavAccounts,
            webDavCertificates = state.webDavCertificates,
            vaultLocked = state.vaultLocked,
        ))
    }

    fun decode(raw: String): BrowserState {
        val document = json.decodeFromString<SessionDocument>(raw)
        val virtual = document.virtualFolders.persistent()
        val ids = virtual.folders.mapTo(HashSet()) { it.id }
        val tabs = document.tabs.filter { it.history.isNotEmpty() }
            .map { it.copy(index = it.index.coerceIn(it.history.indices), virtualFolderId = it.virtualFolderId?.takeIf { id -> id in ids }) }
            .take(12)
        return BrowserState(
            tabs = tabs,
            activeTabId = document.activeTabId.takeIf { id -> tabs.any { it.id == id } } ?: tabs.firstOrNull()?.id.orEmpty(),
            bookmarks = document.bookmarks,
            homeBookmarks = document.homeBookmarks,
            recent = document.recent.take(RECENT_LOCATION_LIMIT),
            preferences = document.preferences.copy(
                thumbnailPercentages = document.preferences.thumbnailPercentages.filterValues { it in THUMBNAIL_PERCENT },
                operationHistoryLimit = document.preferences.operationHistoryLimit?.takeIf { it in OPERATION_HISTORY_LIMIT_RANGE },
                simultaneousOperations = document.preferences.simultaneousOperations.coerceIn(1, 8),
                networkTransfers = document.preferences.networkTransfers.coerceIn(1, 8),
                localTransfers = document.preferences.localTransfers.coerceIn(1, 8),
                vaultTransfers = document.preferences.vaultTransfers.coerceIn(1, 8),
            ),
            virtualFolders = virtual,
            folderViews = document.folderViews,
            smbAccounts = document.smbAccounts,
            b2Accounts = document.b2Accounts,
            transferAccounts = document.transferAccounts,
            webDavAccounts = document.webDavAccounts,
            webDavCertificates = document.webDavCertificates.filter { (origin, der) ->
                WebDavCertificate.fromSaved(origin, der) != null
            },
            vaultLocked = document.vaultLocked,
        )
    }
}
