@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.data.SettingsRegistry
import com.lunaexplorer.app.model.*
import com.lunaexplorer.app.storage.MediaCategory
import com.lunaexplorer.app.storage.ViewerAdvertising
import com.lunaexplorer.app.storage.VaultKind

internal enum class SettingsDetail(val title: String, val page: SettingsPage, val keywords: String = "") {
    THUMBNAILS("Thumbnail quality", SettingsPage.APPEARANCE, "resolution percentage image preview"),
    MEDIA("Media categories", SettingsPage.FILES),
    DEFAULTS("Default apps", SettingsPage.FILES),
    FOLDERS("Per-folder display settings", SettingsPage.FILES),
    LICENSES("Open source licenses", SettingsPage.ABOUT,
        "licences open-source third-party third party notices copyright GPL libraries dependencies legal"),
}

internal data class SettingsLocation(
    val page: SettingsPage? = null,
    val network: NetworkKind? = null,
    val detail: SettingsDetail? = null,
    val exportCategory: String? = null,
    val vaultKind: VaultKind? = null,
    val vaultFormat: VaultFormat? = null,
    val networkCredentials: Boolean = false,
    val explorerSurface: ExplorerSurface? = null,
) {
    val path = if (exportCategory != null) "Export › $exportCategory"
        else listOfNotNull(page?.title, network?.title, vaultFormat?.title, vaultKind?.storageName, detail?.title,
            explorerSurface?.label).joinToString(" › ")
}

internal data class SettingsHit(
    val title: String,
    val location: SettingsLocation,
    val anchor: String = title,
    val keywords: String = "",
) {
    val context = location.path
    val terms = searchText("$title ${context.takeUnless { it == SettingsPage.TRANSFER.title }.orEmpty()} $keywords")
}

private val whitespace = Regex("\\s+")

private fun searchText(text: String) = text.lowercase().replace("colour", "color")

private val settingsIndex by lazy {
    buildList<SettingsHit> {
        fun addHit(page: SettingsPage, title: String, anchor: String = title, keywords: String = "",
            network: NetworkKind? = null, detail: SettingsDetail? = null, exportCategory: String? = null, vaultKind: VaultKind? = null,
            vaultFormat: VaultFormat? = vaultKind?.format, explorerSurface: ExplorerSurface? = null) {
            add(SettingsHit(title, SettingsLocation(page, network, detail, exportCategory, vaultKind, vaultFormat,
                explorerSurface = explorerSurface), anchor, keywords))
        }

        for (page in SettingsPage.entries) addHit(page, page.title, keywords = when (page) {
            SettingsPage.VAULTS -> "encrypted gocryptfs Cryptomator LunaLockbox LunaCrypt"
            SettingsPage.SIDEBAR -> "drawer navigation"
            SettingsPage.LOGS -> "debug diagnostic logs record view save troubleshoot"
            SettingsPage.EXPLORER -> "customize action menus rearrange reorder hide show"
            SettingsPage.VIRTUAL_FOLDERS -> "saved searches indexed sources filters OCR full text"
            else -> ""
        })
        for (surface in ExplorerSurface.entries) addHit(SettingsPage.EXPLORER, surface.label, explorerSurface = surface,
            keywords = when (surface) {
                ExplorerSurface.LOCATION_MENU -> "three dot overflow folder page results sections collapse expand"
                ExplorerSurface.SELECTION_MENU -> "three dot overflow selected files sections collapse expand"
                ExplorerSurface.SELECTION_BAR -> "bottom toolbar quick actions selected files"
                ExplorerSurface.SELECTION_MORE -> "bottom sheet additional actions selected files"
                ExplorerSurface.VIEWER_MENU -> "viewer overflow file actions"
                ExplorerSurface.LOCKBOX_BAR -> "vault gallery search selection shortcuts"
                ExplorerSurface.LOCKBOX_MORE -> "vault gallery search overflow"
            })
        for (detail in SettingsDetail.entries) addHit(detail.page, detail.title, detail = detail, keywords = detail.keywords)
        for (kind in NetworkKind.entries) {
            addHit(SettingsPage.NETWORK, kind.title, network = kind)
            if (kind != NetworkKind.SSH && kind != NetworkKind.WEBDAV) addHit(SettingsPage.NETWORK, "Network thumbnails",
                keywords = "MB per thumbnail download budget size limit", network = kind)
            val addServer = when (kind) {
                NetworkKind.B2 -> "Add a B2 account"
                NetworkKind.WEBDAV -> "Add a WebDAV server"
                else -> "Add an ${kind.title} server"
            }
            addHit(SettingsPage.NETWORK, addServer,
                anchor = if (kind == NetworkKind.B2) "Accounts" else "Servers",
                keywords = if (kind == NetworkKind.B2) "bucket application key" else "host account credentials password",
                network = kind)
        }
        addHit(SettingsPage.NETWORK, "Clear cached lists", "Cached lists", "cache", NetworkKind.B2)
        addHit(SettingsPage.VAULTS, "Remembered vaults", keywords = "vault hub credentials gocryptfs Cryptomator LunaLockbox")
        addHit(SettingsPage.VAULTS, "Cryptomator", anchor = "Storage", vaultFormat = VaultFormat.CRYPTOMATOR)
        addHit(SettingsPage.VAULTS, "LunaLockbox", anchor = "Storage", vaultFormat = VaultFormat.LOCKBOX,
            keywords = "encrypted local folder SMB WebDAV vaults")
        addHit(SettingsPage.VAULTS, "LunaCrypt", anchor = "Open LunaCrypt vault", vaultFormat = VaultFormat.LUNACRYPT)
        addHit(SettingsPage.VAULTS, "Open LunaCrypt vault", vaultFormat = VaultFormat.LUNACRYPT,
            keywords = "local encrypted file unlock read-only password")
        addHit(SettingsPage.VAULTS, "Create LunaCrypt vault", vaultFormat = VaultFormat.LUNACRYPT,
            keywords = "local encrypted file password capacity cipher")
        for (kind in VaultKind.entries) {
            if (kind == VaultKind.LUNACRYPT) continue
            val title = if (kind == VaultKind.GOCRYPTFS) kind.formatName else kind.storageName
            addHit(SettingsPage.VAULTS, title, anchor = if (kind.remote) "${kind.formatName} vault" else title,
                vaultKind = kind.takeIf { kind.remote }, vaultFormat = kind.format.takeUnless { it == VaultFormat.GOCRYPTFS },
                keywords = "${kind.displayName} open unlock create encrypted vault password")
        }
        for (kind in VaultKind.entries.filter { it.webDav }) {
            addHit(SettingsPage.VAULTS, "Remembered certificate approvals", vaultKind = kind, vaultFormat = kind.format,
                keywords = "${kind.formatName} HTTPS TLS trust forget fingerprint")
        }
        addHit(SettingsPage.NETWORK, "Remembered certificate approvals", network = NetworkKind.WEBDAV,
            keywords = "WebDAV HTTPS TLS trust forget fingerprint")
        addHit(SettingsPage.NETWORK, "Deleting on B2", "Deleting",
            VersionedDelete.entries.joinToString(" ") { it.label }, NetworkKind.B2)
        addHit(SettingsPage.CREDENTIALS, "Manage network credentials", keywords = "SMB B2 FTP SSH keys passwords")
        addHit(SettingsPage.CREDENTIALS, "Manage vault credentials", keywords = "LunaLockbox Cryptomator gocryptfs WebDAV SMB S3 passwords")
        addHit(SettingsPage.CREDENTIALS, "Discard the vault", keywords = "clear credentials")
        addHit(SettingsPage.VAULTS, "Vault thumbnails", keywords = "optional gocryptfs Cryptomator LunaLockbox previews")
        addHit(SettingsPage.ACCESS, "Turn on full access", keywords = "storage permission")
        addHit(SettingsPage.ACCESS, "Add a location", keywords = "storage grant")
        addHit(SettingsPage.TRANSFER, "Export settings", keywords = "backup settings file")
        addHit(SettingsPage.TRANSFER, "Import settings",
            keywords = "restore backup settings file credentials gocryptfs Cryptomator LunaLockbox " +
                SettingsRegistry.units.filter { it.sensitive }.joinToString(" ") { it.label })
        addHit(SettingsPage.ADVANCED, "Reset all settings", keywords = "restore defaults")
        addHit(SettingsPage.ABOUT, "App version", keywords = "release build number source GitHub")
        addHit(SettingsPage.LOGS, "View log")
        for (kind in ViewerAdvertising.kinds) addHit(SettingsPage.OPEN_WITH, kind.label)
        addHit(SettingsPage.OPEN_WITH, "Save with Luna favorites", keywords = "share pinned destinations bookmarks")

        for (unit in SettingsRegistry.units) {
            if (!unit.selectedByDefaultForExport || unit.page == "Bookmarks") {
                addHit(SettingsPage.TRANSFER, unit.label, exportCategory = unit.page, keywords = when (unit.page) {
                    "Vaults" -> "gocryptfs Cryptomator LunaLockbox encrypted vault credentials"
                    "Network" -> "network account credentials"
                    else -> ""
                })
                continue
            }
            val detail = if (unit.id.startsWith("appearance.thumbnailQuality.")) SettingsDetail.THUMBNAILS else when (unit.page) {
                "Media categories" -> SettingsDetail.MEDIA
                "Default apps" -> SettingsDetail.DEFAULTS
                else -> null
            }
            val page = when {
                detail != null -> detail.page
                unit.page == "Subtitles" -> SettingsPage.PLAYER
                else -> SettingsPage.entries.firstOrNull { it.title == unit.page } ?: continue
            }
            if (page == SettingsPage.NETWORK || page == SettingsPage.EXPLORER ||
                unit.id == "files.folderViews" || unit.id == "network.webDavCertificates") continue
            val title = when (unit.id) {
                "files.vaultThumbnailsMaxMb" -> "Maximum vault file size (MB)"
                "subtitles.enabled" -> "Custom appearance"
                "subtitles.bold" -> "Bold text"
                "subtitles.edge" -> "Text edge"
                else -> unit.label.replace("colour", "color")
            }
            val anchor = if (detail == SettingsDetail.THUMBNAILS) title.removeSuffix(" thumbnail quality") else when (unit.id) {
                "files.view", "files.gridCell" -> "Default view"
                "files.descending" -> "Sort by"
                "appearance.customTheme" -> "Theme"
                "appearance.accentSeed" -> "Accent"
                "appearance.hiddenIconFade", "appearance.hiddenTextFade" -> "Hidden items"
                "start.path" -> "Custom folder"
                "documents.folders" -> "Add a folder"
                "deleting.largeDeleteGb" -> "Large deletion warning"
                "subtitles.edgeColor", "subtitles.outlineThicknessPercent" -> "Text edge"
                "files.vaultThumbnailsMaxMb" -> "Vault thumbnails"
                else -> title
            }
            val keywords = when (unit.id) {
                "vaults.lockboxGalleryByDefault" -> "list grid default tags"
                "vaults.lockboxWritesByDefault", "vaults.lockboxWriteOverrides" -> "read only access global override"
                "documents.folders" -> "serve network SMB CIFS Samba FTP FTPS SFTP WebDAV Backblaze B2 read only write permissions picker"
                "network.vaultLocked" -> "biometrics fingerprint PIN network credentials"
                "advanced.playbackWhileAppLocked" -> "app screen lock audio video music media vault"
                "advanced.pipWhileAppLocked" -> "app screen lock PiP picture-in-picture video playback floating"
                "advanced.inheritTabHistory" -> "navigation folder back forward copy keep browsing"
                "advanced.newSystemFilesWindow" -> "navigation folder Android/data files app DocumentsUI separate task recents history"
                "advanced.overwriteDeleteDefault" -> "overwrite then delete contents recycle bin vault imports extract everywhere"
                "advanced.temporaryCopies" -> "temporary local files cache copies disk ask allow block storage privacy"
                "advanced.verifyTransfers" -> "verification verify copy move paste save export import archive checksum SHA-256 read back"
                "advanced.simultaneousOperations", "advanced.networkTransfers", "advanced.localTransfers",
                "advanced.vaultTransfers", "advanced.parallelUploads" ->
                    "operations performance concurrency parallel simultaneous transfers connections limits uploads B2"
                "advanced.operationHistoryLimit" -> "operations queue retention keep completed entries reports custom"
                "advanced.appScreenLockTimeoutSeconds" -> "app screen lock background authentication reenter delay hours minutes seconds"
                "openWith.offerSoundPicker" -> "alarm ringtone notification"
                "files.vaultLockTimeoutMinutes" -> "gocryptfs Cryptomator LunaLockbox automatic background autolock"
                "files.vaultThumbnailsMaxMb" -> "gocryptfs Cryptomator LunaLockbox thumbnails preview limit"
                "vaults.vaultThumbnailCacheMiB" -> "LunaCrypt gocryptfs Cryptomator LunaLockbox previews cache RAM scrolling"
                "vaults.moveOnVaultImport" -> "import files and folders vault copy move delete originals"
                "vaults.thumbnailOverrides" -> "gocryptfs Cryptomator LunaLockbox thumbnail previews override per vault"
                "appearance.theme" -> "dark light follow system"
                "appearance.customTheme" -> "background cards text accent hex hue saturation lightness contrast"
                "appearance.accent" -> Accent.entries.joinToString(" ") { it.label }
                "appearance.accentSeed" -> "custom hex hue saturation lightness"
                "appearance.syntaxScheme" -> SyntaxScheme.entries.joinToString(" ") { it.label }
                "home.tools", "sidebar.tools" -> HomeTool.entries.joinToString(" ", prefix = "reorder hide show ") { it.label }
                "home.categories", "sidebar.categories" -> MediaCategory.entries.joinToString(" ", prefix = "reorder hide show ") { it.label }
                "sidebar.recentCount" -> "recents count history"
                "files.view" -> ViewMode.entries.joinToString(" ") { it.label }
                "files.sort" -> SortOrder.entries.joinToString(" ") { it.label }
                "files.dropAction" -> DropAction.entries.joinToString(" ") { it.label }
                "video.exitBehavior" -> VideoExitBehavior.entries.joinToString(" ") { it.label }
                "pdf.direction" -> PdfDirection.entries.joinToString(" ") { it.label }
                "pdf.pageLayout" -> PdfPageLayout.entries.joinToString(" ") { it.label }
                else -> ""
            }
            addHit(page, title, anchor, "${unit.page} ${unit.label} $keywords", detail = detail,
                vaultFormat = VaultFormat.LOCKBOX.takeIf { unit.id.startsWith("vaults.lockbox") })
        }
    }.distinctBy { it.location to it.title }
}

internal fun findSettings(query: String): List<SettingsHit> {
    val words = searchText(query).split(whitespace).filter(String::isNotEmpty)
    if (words.isEmpty()) return SettingsPage.entries.map { SettingsHit(it.title, SettingsLocation(it)) }
    val phrase = words.joinToString(" ")
    return settingsIndex.filter { hit -> words.all { it in hit.terms } }
        .sortedBy { hit -> when {
            searchText(hit.title) == phrase -> 0
            words.all { it in searchText(hit.title) } -> 1
            else -> 2
        } }
}

@Composable
internal fun SettingsSearchField(query: String, modifier: Modifier, onQueryChange: (String) -> Unit) {
    val focus = remember { FocusRequester() }
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        OutlinedTextField(query, onQueryChange, singleLine = true, placeholder = { Text("Search settings") },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            modifier = modifier.focusRequester(focus).testTag("settingsSearchQuery"))
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
}

@Composable
internal fun SettingsSearchResults(query: String, onOpen: (SettingsHit) -> Unit) {
    val hits = remember(query) { findSettings(query) }
    val keyboard = LocalSoftwareKeyboardController.current
    if (hits.isEmpty()) Text("No matching settings", Modifier.padding(vertical = 16.dp),
        style = MaterialTheme.typography.bodyMedium)
    hits.forEach { hit ->
        val context = hit.context.takeUnless { it == hit.title }.orEmpty().removeSuffix(" › ${hit.title}")
        val icon = hit.location.explorerSurface?.settingsIcon ?: hit.location.page?.icon.takeIf { context.isEmpty() }
        SettingsLink(hit.title, context, icon = icon) {
            keyboard?.hide()
            onOpen(hit)
        }
    }
}

internal val LocalSettingsSearchAnchor = compositionLocalOf<String?> { null }

@Composable
internal fun Modifier.settingsSearchAnchor(label: String): Modifier {
    if (LocalSettingsSearchAnchor.current != label) return this
    val requester = remember { BringIntoViewRequester() }
    var placed by remember { mutableStateOf(false) }
    LaunchedEffect(placed) { if (placed) requester.bringIntoView() }
    return bringIntoViewRequester(requester).onGloballyPositioned { placed = true }
}
