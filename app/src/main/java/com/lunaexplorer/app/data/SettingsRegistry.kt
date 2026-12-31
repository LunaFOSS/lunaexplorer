package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.*
import com.lunaexplorer.app.storage.MediaCategory
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull

// Import writers must validate values that the UI would otherwise constrain.
object SettingsRegistry {

    val pages: List<String> = listOf(
        "Appearance", "Home screen", "Sidebar", "Where Luna opens", "Files and folders", "Explorer actions", "Vaults", "Media categories",
        "Video player", "Audio player", "Subtitles", "PDF viewer", "Terminal",
        "Deleting", "Storage access", "Open with Luna", "Document provider", "Network", "Credential vault",
        "Bookmarks", "Stored procedures", "Virtual folders", "Default apps", "Local logging", "Advanced",
    )

    val units: List<TransferUnit> = buildList {
        add(choice("appearance.theme", "Appearance", "Theme", ThemeMode.entries,
            { it.theme }, { p, v -> p.copy(theme = v) }))
        add(unit("appearance.customTheme", "Appearance", "Custom theme colors",
            read = { TransferCodec.json.encodeToJsonElement(CustomTheme.serializer(), it.preferences.customTheme) },
            write = { value, source ->
                if (value.json.primitiveField("background")?.intOrNull == null) return@unit refuse("Choose a background color")
                try {
                    val colors = TransferCodec.json.decodeFromJsonElement(CustomTheme.serializer(), value.json)
                    applied(source, source.preferences.copy(customTheme = colors))
                } catch (_: IllegalArgumentException) {
                    refuse("Use opaque theme colors")
                }
            }))
        add(choice("appearance.accent", "Appearance", "Accent", Accent.entries,
            { it.accent }, { p, v -> p.copy(accent = v) }))
        add(int("appearance.accentSeed", "Appearance", "Custom accent colour", Int.MIN_VALUE..Int.MAX_VALUE,
            { it.accentSeed }, { p, v -> p.copy(accentSeed = v) }))
        add(unit("appearance.uiScale", "Appearance", "Interface size",
            read = { JsonPrimitive(it.preferences.uiScale) },
            write = { value, source ->
                val scale = (value.json as? JsonPrimitive)?.floatOrNull
                if (scale == null || scale !in 0.7f..1.6f) refuse("A size from 70% to 160%")
                else applied(source, source.preferences.copy(uiScale = scale))
            }))
        for (context in ThumbnailContext.entries) {
            add(int("appearance.thumbnailQuality." + context.name, "Appearance", context.label + " thumbnail quality",
                THUMBNAIL_PERCENT, { it.thumbnailPercentages[context] ?: context.defaultPercent },
                { p, v -> p.withThumbnailQuality(context, v) }, claims = setOf("thumbnailPercentages")))
        }
        add(flag("appearance.colorfulIcons", "Appearance", "Colorful icons",
            { it.colorfulIcons }, { p, v -> p.copy(colorfulIcons = v) }))
        add(int("appearance.hiddenIconFade", "Appearance", "Hidden item icon fade", HIDDEN_FADE_PERCENT,
            { it.hiddenIconFade }, { p, v -> p.copy(hiddenIconFade = v) }))
        add(int("appearance.hiddenTextFade", "Appearance", "Hidden item text fade", HIDDEN_FADE_PERCENT,
            { it.hiddenTextFade }, { p, v -> p.copy(hiddenTextFade = v) }))
        add(choice("appearance.syntaxScheme", "Appearance", "Code colors", SyntaxScheme.entries,
            { it.syntaxScheme }, { p, v -> p.copy(syntaxScheme = v) }))

        add(orderedChoices("home.tools", "Home screen", "Tools", HomeTool.entries,
            { it.homeTools }, { p, v -> p.copy(homeTools = v) }, claims = setOf("homeTools")))
        add(orderedChoices("home.categories", "Home screen", "On this device", MediaCategory.entries,
            { it.homeCategories }, { p, v -> p.copy(homeCategories = v) }, claims = setOf("homeCategories")))
        add(orderedChoices("sidebar.tools", "Sidebar", "Tools", HomeTool.entries,
            { it.sidebarTools }, { p, v -> p.copy(sidebarTools = v) }, claims = setOf("sidebarTools")))
        add(orderedChoices("sidebar.categories", "Sidebar", "On this device", MediaCategory.entries,
            { it.sidebarCategories }, { p, v -> p.copy(sidebarCategories = v) }, claims = setOf("sidebarCategories")))
        add(int("sidebar.recentCount", "Sidebar", "Recent locations", 0..RECENT_LOCATION_LIMIT,
            { it.sidebarRecentCount }, { p, v -> p.copy(sidebarRecentCount = v) }, claims = setOf("sidebarRecentCount")))

        add(choice("start.screen", "Where Luna opens", "Screen", Screen.entries,
            { it.startScreen }, { p, v -> p.copy(startScreen = v) }, claims = setOf("startScreen")))
        add(text("start.path", "Where Luna opens", "Folder",
            { it.startPath }, { p, v -> p.copy(startPath = v) }, claims = setOf("startPath")))

        add(choice("files.view", "Files and folders", "Default layout", ViewMode.entries,
            { it.view }, { p, v -> p.copy(view = v) }))
        add(choice("files.sort", "Files and folders", "Sort by", SortOrder.entries,
            { it.sort }, { p, v -> p.copy(sort = v) }))
        add(flag("files.descending", "Files and folders", "Descending order",
            { it.descending }, { p, v -> p.copy(descending = v) }))
        add(flag("files.sections", "Files and folders", "Sections",
            { it.sections }, { p, v -> p.copy(sections = v) }))
        add(flag("files.showHidden", "Files and folders", "Show hidden files",
            { it.showHidden }, { p, v -> p.copy(showHidden = v) }))
        add(flag("files.thumbnails", "Files and folders", "Thumbnails",
            { it.thumbnails }, { p, v -> p.copy(thumbnails = v) }))
        add(int("files.vaultThumbnailsMaxMb", "Vaults", "Vault thumbnail file size (MB)", 0..Int.MAX_VALUE,
            { it.vaultThumbnailsMaxMb }, { p, v -> p.copy(vaultThumbnailsMaxMb = v) }))
        add(unit("vaults.vaultThumbnailCacheMiB", "Vaults", "Thumbnail memory budget",
            read = { JsonPrimitive(it.preferences.vaultThumbnailCacheMiB) },
            write = { value, source ->
                val size = (value.json as? JsonPrimitive)?.intOrNull
                if (size == null || size !in VAULT_THUMBNAIL_CACHE_BUDGETS_MIB) {
                    refuse("Choose one of ${VAULT_THUMBNAIL_CACHE_BUDGETS_MIB.joinToString()} MiB")
                } else applied(source, source.preferences.copy(vaultThumbnailCacheMiB = size))
            }))
        add(vaultThumbnailOverrides())
        add(flag("vaults.lockboxGalleryByDefault", "Vaults", "Open Lockbox searches in gallery view",
            { it.lockboxGalleryByDefault }, { p, v -> p.copy(lockboxGalleryByDefault = v) }))
        add(TransferUnit("vaults.lockboxWritesByDefault", "Vaults", "Allow LunaLockbox writes by default",
            suggestOnImport = false,
            read = { JsonPrimitive(it.preferences.lockboxWritesByDefault) },
            write = { value, source ->
                val allow = (value.json as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                if (allow == null) refuse("Choose true or false")
                else applied(source, source.preferences.copy(lockboxWritesByDefault = allow))
            }))
        add(lockboxWriteOverrides())
        add(int("files.vaultLockTimeoutMinutes", "Vaults", "Background vault lock timeout (minutes)", 0..Int.MAX_VALUE,
            { it.vaultLockTimeoutMinutes }, { p, v -> p.copy(vaultLockTimeoutMinutes = v) }))
        add(vaultPasswords())
        add(rememberedVaults())
        add(remoteVaultCredentials())
        add(flag("vaults.blockVaultScreenshots", "Vaults", "Block screenshots in vaults",
            { it.blockVaultScreenshots }, { p, v -> p.copy(blockVaultScreenshots = v) }))
        add(flag("vaults.moveOnVaultImport", "Vaults", "Move by default when importing",
            { it.moveOnVaultImport }, { p, v -> p.copy(moveOnVaultImport = v) }))
        add(int("files.gridCell", "Files and folders", "Custom tile size", 0..512,
            { it.gridCell }, { p, v -> p.copy(gridCell = v) }))
        add(choice("files.dropAction", "Files and folders", "Drag and drop", DropAction.entries,
            { it.dropAction }, { p, v -> p.copy(dropAction = v) }))
        add(flag("files.renameIncludesExtension", "Files and folders", "Rename includes extension",
            { it.renameIncludesExtension }, { p, v -> p.copy(renameIncludesExtension = v) }))
        add(folderViews())
        add(unit("virtualFolders.configuration", "Virtual folders", "Virtual folders and index sources",
            claims = setOf("virtualFolders"),
            read = { source -> source.virtualFolders.persistent().takeIf { it.sources.isNotEmpty() }
                ?.let { TransferCodec.json.encodeToJsonElement(VirtualFolderConfig.serializer(), it) } },
            write = { value, source ->
                try {
                    val incoming = TransferCodec.json.decodeFromJsonElement(VirtualFolderConfig.serializer(), value.json)
                    incoming.validate()
                    require(incoming == incoming.persistent()) { "Vault sources belong to the unlocked session" }
                    val merged = VirtualFolderConfig(
                        sources = (source.virtualFolders.sources + incoming.sources).associateBy { it.ref }.values.toList(),
                        folders = (source.virtualFolders.folders + incoming.folders).associateBy { it.id }.values.toList(),
                    )
                    applied(source.copy(virtualFolders = merged))
                } catch (error: IllegalArgumentException) {
                    refuse(error.message ?: "Invalid virtual folders")
                }
            }))
        ExplorerSurface.entries.forEach { add(explorerMenu(it)) }

        add(flag("categories.ignoreDotFiles", "Media categories", "Ignore dot files",
            { it.ignoreDotFiles }, { p, v -> p.copy(ignoreDotFiles = v) }))
        add(flag("categories.includeNomedia", "Media categories", "Include .nomedia folders",
            { it.includeNomedia }, { p, v -> p.copy(includeNomedia = v) }))
        add(categoryExtras())

        add(flag("subtitles.enabled", "Subtitles", "Override subtitle styling",
            { it.subtitleAppearance.enabled }, { p, v -> p.subtitles { it.copy(enabled = v) } }))
        add(int("subtitles.textSizePercent", "Subtitles", "Text size", 50..200,
            { it.subtitleAppearance.textSizePercent }, { p, v -> p.subtitles { it.copy(textSizePercent = v) } }))
        add(choice("subtitles.font", "Subtitles", "Font", SubtitleFont.entries,
            { it.subtitleAppearance.font }, { p, v -> p.subtitles { it.copy(font = v) } }))
        add(flag("subtitles.bold", "Subtitles", "Bold",
            { it.subtitleAppearance.bold }, { p, v -> p.subtitles { it.copy(bold = v) } }))
        add(flag("subtitles.preserveEmphasis", "Subtitles", "Keep emphasis",
            { it.subtitleAppearance.preserveEmphasis }, { p, v -> p.subtitles { it.copy(preserveEmphasis = v) } }))
        add(flag("subtitles.preserveRelativeSizes", "Subtitles", "Keep relative text sizes",
            { it.subtitleAppearance.preserveRelativeSizes }, { p, v -> p.subtitles { it.copy(preserveRelativeSizes = v) } }))
        add(flag("subtitles.preserveColors", "Subtitles", "Keep text colors",
            { it.subtitleAppearance.preserveColors }, { p, v -> p.subtitles { it.copy(preserveColors = v) } }))
        add(int("subtitles.textColor", "Subtitles", "Text colour", Int.MIN_VALUE..Int.MAX_VALUE,
            { it.subtitleAppearance.textColor }, { p, v -> p.subtitles { it.copy(textColor = v) } }))
        add(int("subtitles.backgroundColor", "Subtitles", "Background colour", Int.MIN_VALUE..Int.MAX_VALUE,
            { it.subtitleAppearance.backgroundColor }, { p, v -> p.subtitles { it.copy(backgroundColor = v) } }))
        add(int("subtitles.backgroundOpacityPercent", "Subtitles", "Background opacity", 0..100,
            { it.subtitleAppearance.backgroundOpacityPercent },
            { p, v -> p.subtitles { it.copy(backgroundOpacityPercent = v) } }))
        add(choice("subtitles.edge", "Subtitles", "Edge", SubtitleEdge.entries,
            { it.subtitleAppearance.edge }, { p, v -> p.subtitles { it.copy(edge = v) } }))
        add(int("subtitles.edgeColor", "Subtitles", "Edge colour", Int.MIN_VALUE..Int.MAX_VALUE,
            { it.subtitleAppearance.edgeColor }, { p, v -> p.subtitles { it.copy(edgeColor = v) } }))
        add(int("subtitles.outlineThicknessPercent", "Subtitles", "Outline thickness", 50..300,
            { it.subtitleAppearance.outlineThicknessPercent },
            { p, v -> p.subtitles { it.copy(outlineThicknessPercent = v) } }))

        add(flag("player.doubleTap", "Video player", "Double tap controls",
            { it.playerDoubleTap }, { p, v -> p.copy(playerDoubleTap = v) },
            claims = setOf("playerDoubleTap")))
        add(flag("player.swipeSeek", "Video player", "Swipe to seek",
            { it.playerSwipeSeek }, { p, v -> p.copy(playerSwipeSeek = v) },
            claims = setOf("playerSwipeSeek")))
        add(flag("player.volumeGesture", "Video player", "Volume gesture",
            { it.playerVolumeGesture }, { p, v -> p.copy(playerVolumeGesture = v) },
            claims = setOf("playerVolumeGesture")))
        add(flag("player.brightnessGesture", "Video player", "Brightness gesture",
            { it.playerBrightnessGesture }, { p, v -> p.copy(playerBrightnessGesture = v) },
            claims = setOf("playerBrightnessGesture")))
        add(choice("video.exitBehavior", "Video player", "Default exit behavior", VideoExitBehavior.entries,
            { it.videoExitBehavior }, { p, v -> p.copy(videoExitBehavior = v) },
            claims = setOf("videoExitBehavior")))
        add(flag("audio.background", "Audio player", "Background play",
            { it.audioBackground }, { p, v -> p.copy(audioBackground = v) },
            claims = setOf("audioBackground")))
        add(flag("pdf.tapToTurn", "PDF viewer", "Tap to turn pages",
            { it.pdfTapToTurn }, { p, v -> p.copy(pdfTapToTurn = v) },
            claims = setOf("pdfTapToTurn")))
        add(flag("pdf.swipeToTurn", "PDF viewer", "Swipe to turn pages",
            { it.pdfSwipeToTurn }, { p, v -> p.copy(pdfSwipeToTurn = v) },
            claims = setOf("pdfSwipeToTurn")))
        add(choice("pdf.direction", "PDF viewer", "Direction", PdfDirection.entries,
            { it.pdfDirection }, { p, v -> p.copy(pdfDirection = v) },
            claims = setOf("pdfDirection")))
        add(choice("pdf.pageLayout", "PDF viewer", "Layout", PdfPageLayout.entries,
            { it.pdfPageLayout }, { p, v -> p.copy(pdfPageLayout = v) },
            claims = setOf("pdfPageLayout")))
        add(flag("pdf.fullScreen", "PDF viewer", "Full screen",
            { it.pdfFullScreen }, { p, v -> p.copy(pdfFullScreen = v) },
            claims = setOf("pdfFullScreen")))
        add(flag("terminal.disableSuggestions", "Terminal", "Disable keyboard suggestions",
            { it.terminalDisableSuggestions }, { p, v -> p.copy(terminalDisableSuggestions = v) },
            claims = setOf("terminalDisableSuggestions")))
        add(flag("terminal.tapOpensKeyboard", "Terminal", "Tap to open keyboard",
            { it.terminalTapOpensKeyboard }, { p, v -> p.copy(terminalTapOpensKeyboard = v) },
            claims = setOf("terminalTapOpensKeyboard")))
        add(choice("subtitles.position", "Subtitles", "Position", SubtitlePosition.entries,
            { it.subtitleAppearance.position }, { p, v -> p.subtitles { it.copy(position = v) } }))
        add(int("subtitles.verticalMarginPercent", "Subtitles", "Vertical margin", 0..30,
            { it.subtitleAppearance.verticalMarginPercent },
            { p, v -> p.subtitles { it.copy(verticalMarginPercent = v) } }))

        add(flag("deleting.confirmDelete", "Deleting", "Ask before deleting",
            { it.confirmDelete }, { p, v -> p.copy(confirmDelete = v) }))
        add(flag("deleting.recycleBin", "Deleting", "Delete to the recycle bin",
            { it.recycleBin }, { p, v -> p.copy(recycleBin = v) }))
        add(flag("deleting.warnLargeDelete", "Deleting", "Large deletion warning",
            { it.warnLargeDelete }, { p, v -> p.copy(warnLargeDelete = v) }))
        add(int("deleting.largeDeleteGb", "Deleting", "Warn at", 1..Int.MAX_VALUE,
            { it.largeDeleteGb }, { p, v -> p.copy(largeDeleteGb = v) }))

        add(flag("access.showDeviceRoot", "Storage access", "Show Root",
            { it.showDeviceRoot }, { p, v -> p.copy(showDeviceRoot = v) }))
        add(flag("access.shizuku", "Storage access", "Use Shizuku for Android/data and Android/obb",
            { it.shizuku }, { p, v -> p.copy(shizuku = v) }))
        add(flag("access.showAppData", "Storage access", "Show Luna's own data",
            { it.showAppData }, { p, v -> p.copy(showAppData = v) }))

        add(openWithLuna())
        add(flag("openWith.offerSaveFiles", "Open with Luna", "Save with Luna",
            { it.offerSaveFiles }, { p, v -> p.copy(offerSaveFiles = v) }))
        add(flag("openWith.offerSoundPicker", "Open with Luna", "Sound picker",
            { it.offerSoundPicker }, { p, v -> p.copy(offerSoundPicker = v) }))

        add(flag("documents.enabled", "Document provider", "Serve folders to other apps",
            { it.documentsProvider }, { p, v -> p.copy(documentsProvider = v) },
            claims = setOf("documentsProvider")))
        add(servedFolders())

        add(smbAccounts())
        add(webDavCertificates())
        add(smbPasswords())
        add(networkThumbnails("network.smbThumbnails", "SMB thumbnails", provider = "smb"))
        add(b2Accounts())
        add(transferAccounts())
        add(transferCredentials())
        add(webDavAccounts())
        add(webDavLogins())
        add(networkThumbnails("network.ftpThumbnails", "FTP thumbnails", provider = "ftp"))
        add(networkThumbnails("network.sftpThumbnails", "SFTP thumbnails", provider = "sftp"))
        add(b2Keys())
        add(networkThumbnails("network.b2Thumbnails", "B2 thumbnails", provider = "b2"))
        add(choice("network.b2Deleting", "Network", "Deleting on B2", VersionedDelete.entries,
            { it.versionedDelete }, { p, v -> p.copy(versionedDelete = v) }, claims = setOf("versionedDelete")))
        add(unit("network.vaultLocked", "Credential vault", "Require device authentication for network credentials",
            read = { JsonPrimitive(it.vaultLocked) },
            write = { value, source ->
                val on = (value.json as? JsonPrimitive)?.booleanOrNull
                // Only the flag is set here. The import applies it with VaultAccess.setLocked, which
                // re-encrypts the vault and refuses without a screen lock.
                if (on == null) refuse("true or false") else applied(source.copy(vaultLocked = on))
            }))

        add(bookmarks("bookmarks.sidebar", "Sidebar bookmarks", BookmarkList.SIDEBAR))
        add(bookmarks("bookmarks.home", "Home bookmarks", BookmarkList.HOME))
        add(bookmarks("vaults.sidebarBookmarks", "Sidebar vault bookmarks", BookmarkList.SIDEBAR, vaultRoots = true))
        add(bookmarks("vaults.homeBookmarks", "Home vault bookmarks", BookmarkList.HOME, vaultRoots = true))
        add(storedProcedures())

        add(openDefaults())

        add(flag("advanced.appScreenLock", "Advanced", "App screen lock",
            { it.appScreenLock }, { p, v -> p.copy(appScreenLock = v) }))
        add(int("advanced.appScreenLockTimeoutSeconds", "Advanced", "App lock timeout", 0..Int.MAX_VALUE,
            { it.appScreenLockTimeoutSeconds }, { p, v -> p.copy(appScreenLockTimeoutSeconds = v) }))
        add(flag("advanced.playbackWhileAppLocked", "Advanced", "Allow background playback while Luna is locked",
            { it.playbackWhileAppLocked }, { p, v -> p.copy(playbackWhileAppLocked = v) }))
        add(flag("advanced.pipWhileAppLocked", "Advanced", "Allow picture in picture while Luna is locked",
            { it.pipWhileAppLocked }, { p, v -> p.copy(pipWhileAppLocked = v) }))
        add(flag("advanced.inheritTabHistory", "Advanced", "New tabs inherit history",
            { it.inheritTabHistory }, { p, v -> p.copy(inheritTabHistory = v) }))
        add(flag("advanced.newSystemFilesWindow", "Advanced", "Open system Files in a new window",
            { it.newSystemFilesWindow }, { p, v -> p.copy(newSystemFilesWindow = v) }))
        add(choice("advanced.temporaryCopies", "Advanced", "Temporary local copies", TemporaryCopyMode.entries,
            { it.temporaryCopies }, { p, v -> p.copy(temporaryCopies = v) }))
        add(flag("advanced.verifyTransfers", "Advanced", "Verify transfers by default",
            { it.verifyTransfers }, { p, v -> p.copy(verifyTransfers = v) }))
        add(int("advanced.simultaneousOperations", "Advanced", "Simultaneous operations", 1..8,
            { it.simultaneousOperations }, { p, v -> p.copy(simultaneousOperations = v) }))
        add(int("advanced.networkTransfers", "Advanced", "Transfers per server", 1..8,
            { it.networkTransfers }, { p, v -> p.copy(networkTransfers = v) }))
        add(int("advanced.localTransfers", "Advanced", "Transfers per local volume", 1..8,
            { it.localTransfers }, { p, v -> p.copy(localTransfers = v) }))
        add(int("advanced.vaultTransfers", "Advanced", "Transfers per vault", 1..8,
            { it.vaultTransfers }, { p, v -> p.copy(vaultTransfers = v) }))
        add(flag("advanced.parallelUploads", "Advanced", "Parallel B2 multipart uploads",
            { it.parallelUploads }, { p, v -> p.copy(parallelUploads = v) }))
        add(choice("advanced.overwriteDeleteDefault", "Advanced", "Overwrite before deleting by default", OverwriteDeleteDefault.entries,
            { it.overwriteDeleteDefault }, { p, v -> p.copy(overwriteDeleteDefault = v) }))
        add(unit("advanced.operationHistoryLimit", "Advanced", "Operation history limit",
            read = { JsonPrimitive(it.preferences.operationHistoryLimit) },
            write = { value, source ->
                val json = value.json
                val limit = (json as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                when {
                    json == JsonNull -> applied(source, source.preferences.copy(operationHistoryLimit = null))
                    limit != null && limit in OPERATION_HISTORY_LIMIT_RANGE ->
                        applied(source, source.preferences.copy(operationHistoryLimit = limit))
                    else -> refuse("A whole number from 1 to 10000 or null")
                }
            }))
        add(flag("advanced.requestEmojiFontOnStartup", "Advanced", "Request updated emoji font on startup",
            { it.requestEmojiFontOnStartup }, { p, v -> p.copy(requestEmojiFontOnStartup = v) }))
        add(unit("logs.recording", "Local logging", "Record local log",
            read = { JsonPrimitive(it.recordingLog) },
            write = { value, source ->
                val on = (value.json as? JsonPrimitive)?.booleanOrNull
                if (on == null) refuse("true or false") else applied(source.copy(recordingLog = on))
            }))
    }

    private val byId: Map<String, TransferUnit> = units.associateBy { it.id }
    fun unit(id: String): TransferUnit? = byId[id]

    /** Model fields deliberately not transferred, with the reason. Read by SettingsRegistryCoverageTest. */
    val excluded: Map<String, String> = mapOf(
        "introSeen" to "First-run bookkeeping, not a setting. A reset keeps it too.",
        "subtitleAppearance" to "Carried field by field under Subtitles.",
        "tabs" to "Open tabs are where this device is, not how it is set up.",
        "activeTabId" to "Belongs to tabs.",
        "recent" to "A history, and it rebuilds itself.",
        "preferences" to "The session's wrapper around the fields themselves.",
        "fileAnnotations" to "Tags and comments belong to files on this device.",
    )
}

private fun unit(
    id: String,
    page: String,
    label: String,
    sensitive: Boolean = false,
    read: (TransferSource) -> JsonElement?,
    write: (TransferValue, TransferSource) -> TransferWrite,
    items: ((JsonElement, TransferSource) -> List<TransferItem>)? = null,
    claims: Set<String> = emptySet(),
) = TransferUnit(id, page, label, sensitive, read, write, items, claims)

private fun refuse(why: String): TransferWrite = TransferWrite.Refused(why)
private fun applied(source: TransferSource): TransferWrite = TransferWrite.Applied(source)
private fun applied(source: TransferSource, preferences: Preferences): TransferWrite =
    TransferWrite.Applied(source.copy(preferences = preferences))

private fun Preferences.subtitles(change: (SubtitleAppearance) -> SubtitleAppearance): Preferences =
    copy(subtitleAppearance = change(subtitleAppearance))

private fun flag(
    id: String, page: String, label: String,
    get: (Preferences) -> Boolean, set: (Preferences, Boolean) -> Preferences,
    claims: Set<String> = emptySet(),
) = unit(id, page, label, claims = claims,
    read = { JsonPrimitive(get(it.preferences)) },
    write = { value, source ->
        val on = (value.json as? JsonPrimitive)?.booleanOrNull
        if (on == null) refuse("true or false") else applied(source, set(source.preferences, on))
    })

private fun int(
    id: String, page: String, label: String, range: IntRange,
    get: (Preferences) -> Int, set: (Preferences, Int) -> Preferences,
    claims: Set<String> = emptySet(),
) = unit(id, page, label, claims = claims,
    read = { JsonPrimitive(get(it.preferences)) },
    write = { value, source ->
        val number = (value.json as? JsonPrimitive)?.intOrNull
        if (number == null || number !in range) refuse(describe(range))
        else applied(source, set(source.preferences, number))
    })

private fun text(
    id: String, page: String, label: String,
    get: (Preferences) -> String, set: (Preferences, String) -> Preferences,
    claims: Set<String> = emptySet(),
) = unit(id, page, label, claims = claims,
    read = { JsonPrimitive(get(it.preferences)) },
    write = { value, source ->
        val content = (value.json as? JsonPrimitive)?.contentOrNull
        if (content == null) refuse("Text") else applied(source, set(source.preferences, content))
    })

// Invalid byte counts would make the saved session undecodable.
private fun networkThumbnails(id: String, label: String, provider: String) = unit(id, "Network", label,
    claims = setOf("networkThumbnails"),
    read = {
        val limit = it.preferences.thumbnailsOn(provider)
        JsonPrimitive(if (limit == NetworkThumbnails.ANY) "unlimited" else limit.megabytes.toString())
    },
    write = { value, source ->
        val text = (value.json as? JsonPrimitive)?.contentOrNull
        val limit = when {
            text == "unlimited" -> NetworkThumbnails.ANY
            text == "0" -> NetworkThumbnails.OFF
            else -> text?.toLongOrNull()?.let(NetworkThumbnails::forMegabytes)
        }
        if (limit == null) refuse("Whole megabytes from 1 to ${NetworkThumbnails.MAX_MEGABYTES}, 0, or \"unlimited\"")
        else applied(source, source.preferences.copy(networkThumbnails = source.preferences.networkThumbnails + (provider to limit)))
    })

private fun <E : Enum<E>> choice(
    id: String, page: String, label: String, values: List<E>,
    get: (Preferences) -> E, set: (Preferences, E) -> Preferences,
    claims: Set<String> = emptySet(),
) = unit(id, page, label, claims = claims,
    read = { JsonPrimitive(get(it.preferences).name) },
    write = { value, source ->
        val chosen = values.firstOrNull { it.name == (value.json as? JsonPrimitive)?.contentOrNull }
        if (chosen == null) refuse("One of ${values.joinToString(", ") { it.name }}")
        else applied(source, set(source.preferences, chosen))
    })

private fun <E : Enum<E>> orderedChoices(
    id: String, page: String, label: String, values: List<E>,
    get: (Preferences) -> List<E>, set: (Preferences, List<E>) -> Preferences,
    claims: Set<String>,
): TransferUnit {
    val entries = values.associateBy { it.name }
    val expected = "A list of ${entries.keys.joinToString(", ")}"
    return unit(id, page, label, claims = claims,
        read = { source -> JsonArray(get(source.preferences).map { JsonPrimitive(it.name) }) },
        write = { value, source ->
            val array = value.json as? JsonArray ?: return@unit refuse(expected)
            val selected = array.map { item ->
                val name = (item as? JsonPrimitive)?.takeIf { it.isString }?.content
                entries[name] ?: return@unit refuse(expected)
            }
            applied(source, set(source.preferences, selected.distinct()))
        })
}

private fun explorerMenu(surface: ExplorerSurface): TransferUnit {
    val id = when (surface) {
        ExplorerSurface.LOCATION_MENU -> "explorer.locationMenu"
        ExplorerSurface.SELECTION_MENU -> "explorer.selectionMenu"
        ExplorerSurface.SELECTION_BAR -> "explorer.selectionBar"
        ExplorerSurface.SELECTION_MORE -> "explorer.selectionMore"
        ExplorerSurface.VIEWER_MENU -> "explorer.viewerMenu"
        ExplorerSurface.LOCKBOX_BAR -> "explorer.lockboxBar"
        ExplorerSurface.LOCKBOX_MORE -> "explorer.lockboxMore"
    }
    val available = ExplorerMenus().available(surface).associateBy { it.name }
    val expected = "Invalid layout for ${surface.label}"
    return unit(id, "Explorer actions", surface.label, claims = setOf("explorerMenus"),
        read = { source ->
            val menus = source.preferences.explorerMenus
            val layout = menus.customLayout(surface)
            when {
                layout != null -> TransferCodec.json.encodeToJsonElement(ExplorerMenuLayout.serializer(), layout)
                menus.isCustomized(surface) -> JsonArray(menus.actions(surface).map { JsonPrimitive(it.name) })
                else -> JsonPrimitive("default")
            }
        },
        write = { value, source ->
            val menus = source.preferences.explorerMenus
            val next = when (val json = value.json) {
                JsonPrimitive("default") -> menus.reset(surface)
                is JsonObject -> {
                    if (!surface.supportsSections) return@unit refuse(expected)
                    val layout = try {
                        TransferCodec.json.decodeFromJsonElement(ExplorerMenuLayout.serializer(), json)
                    } catch (_: IllegalArgumentException) {
                        return@unit refuse(expected)
                    }
                    if (!layout.validFor(surface)) return@unit refuse(expected)
                    menus.withLayout(surface, layout)
                }
                is JsonArray -> {
                    if (json.size > available.size) return@unit refuse(expected)
                    val actions = json.map { item ->
                        val name = (item as? JsonPrimitive)?.takeIf { it.isString }?.content
                        available[name] ?: return@unit refuse(expected)
                    }
                    menus.withActions(surface, actions)
                }
                else -> return@unit refuse(expected)
            }
            applied(source, source.preferences.copy(explorerMenus = next))
        })
}

private fun describe(range: IntRange): String = when {
    range.first == Int.MIN_VALUE -> "A whole number"
    range.last == Int.MAX_VALUE -> "A whole number from ${range.first}"
    else -> "A whole number from ${range.first} to ${range.last}"
}
