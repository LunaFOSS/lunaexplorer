package com.lunaexplorer.app.model

import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.ConflictPolicy
import com.lunaexplorer.core.NodeRef

enum class ViewerKind { IMAGE, PSD, TEXT, CODE, JSON, MEDIA, DATABASE, PDF, DOCUMENT, MARKDOWN, RTF, HEX, CHECKSUM_MANIFEST, NONE }

sealed interface Overlay {
    data class RunProcedure(val procedure: StoredProcedure) : Overlay
    data object Create : Overlay
    data object BatchRename : Overlay
    data object Rename : Overlay
    data object Delete : Overlay
    data object NewFile : Overlay
    data object Archive : Overlay
    data object Extract : Overlay
    data object PinPath : Overlay
    data object GoTo : Overlay
    data object Search : Overlay
    data object ViewOptions : Overlay
    data class Terminal(val directory: NodeRef? = null, val entries: List<Entry> = emptyList()) : Overlay
    data object Settings : Overlay
    data object VirtualFolderSettings : Overlay
    data object HomeSettings : Overlay
    data object SidebarSettings : Overlay
    data object VaultSettings : Overlay
    data object CredentialSettings : Overlay
    data class ManageVaults(val fromCredentialSettings: Boolean = false) : Overlay
    data object VaultHub : Overlay
    data class OpenLocalVault(val folder: Entry, val cryptomator: Boolean) : Overlay
    data class OpenLunaCryptVault(val file: Entry, val rememberedTitle: String? = null) : Overlay
    data class CreateLunaCryptVault(val folder: Entry) : Overlay
    data object Queue : Overlay
    data class Overwrite(val operationId: String, val policy: ConflictPolicy, val inVault: Boolean = false) : Overlay
    data class EditBookmark(val bookmark: Bookmark, val list: BookmarkList) : Overlay
    data class AddBookmark(val proposal: Bookmark, val list: BookmarkList = BookmarkList.SIDEBAR) : Overlay
    data class OpenBookmarkedVault(val folder: Entry, val remembered: Boolean = false, val cryptomator: Boolean? = null, val title: String? = null) : Overlay
    data class RemoteVaultLogin(val target: Destination.RemoteVault, val remembered: Boolean = false, val account: String = "", val title: String? = null) : Overlay {
        override fun toString() = "RemoteVaultLogin"
    }
    data class Properties(val entries: List<Entry>) : Overlay
    data class FileTags(val entries: List<Entry>) : Overlay
    data class EditMediaMetadata(val entries: List<Entry>) : Overlay
    data class ShareWithoutMetadata(val entries: List<Entry>) : Overlay
    data class FileConversion(val entry: Entry, val reduce: Boolean = false) : Overlay
    data class VersionHistory(val ref: NodeRef, val title: String, val hiddenFiles: Boolean = false) : Overlay
    data class CompareFolders(val left: NodeRef, val leftPath: String, val right: NodeRef? = null, val rightPath: String = "") : Overlay
    // StateFlow would otherwise conflate two intents handing over the same file.
    data class Viewer(val entry: Entry, val kind: ViewerKind, val initialPage: Int = 0, val externalLaunch: Long = 0) : Overlay
    data class Package(val entry: Entry, val externalLaunch: Long = 0) : Overlay
    data class Opening(val entry: Entry, val externalLaunch: Long = 0) : Overlay
    data class Install(val entry: Entry) : Overlay
    data class Manifest(val entry: Entry) : Overlay
    data class ArchivePassword(
        val entry: Entry,
        val title: String,
        val error: String? = null,
        val verifying: Boolean = false,
    ) : Overlay
    data class Drop(val entries: List<Entry>, val destination: NodeRef, val title: String) : Overlay
}
