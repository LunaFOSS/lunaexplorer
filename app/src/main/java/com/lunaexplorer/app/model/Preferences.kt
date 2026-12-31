package com.lunaexplorer.app.model

import com.lunaexplorer.app.storage.MediaCategory
import com.lunaexplorer.app.storage.ViewerAdvertising
import com.lunaexplorer.core.NodeRef
import kotlinx.serialization.Serializable

enum class SortOrder(val label: String) {
    NATURAL("Natural"),
    NAME("Name"),
    SIZE("Size"),
    MODIFIED("Modified"),
    TYPE("Type"),
    EXTENSION("Extension"),
}

enum class ViewMode(val label: String, val grid: Boolean, val cell: Int) {
    GRID_SMALL("Small grid", true, 84),
    GRID_MEDIUM("Grid", true, 112),
    GRID_LARGE("Large grid", true, 160),
    /** Tile width comes from [Preferences.gridCell]. */
    GRID_CUSTOM("Custom grid", true, 112),
    GALLERY("Gallery", true, 112),
    LIST("List", false, 0),
    COMPACT("Compact", false, 0),
    DETAILED("Detailed", false, 0),
}
enum class ThemeMode { SYSTEM, LIGHT, DARK, CUSTOM }

@Serializable
data class CustomTheme(
    val background: Int = 0xFF26292E.toInt(),
    val cards: Int? = null,
    val accent: Int? = null,
    val text: Int? = null,
) {
    init {
        require(listOfNotNull(background, cards, accent, text).all { it ushr 24 == 255 }) {
            "Theme colors must be opaque"
        }
    }
}

enum class HomeTool(val label: String) {
    TERMINAL("Terminal"),
    STORAGE("Storage analysis"),
    VAULT_HUB("Vault hub"),
    APPLICATIONS("Applications"),
    RECYCLE_BIN("Recycle bin"),
    PROCEDURES("Stored procedures");

    companion object {
        val sidebarDefaults = listOf(STORAGE, APPLICATIONS, PROCEDURES)
    }
}

const val RECENT_LOCATION_LIMIT = 30
internal val OPERATION_HISTORY_LIMIT_RANGE = 1..10_000

enum class VideoExitBehavior(val label: String) {
    PICTURE_IN_PICTURE("Picture in picture"),
    BACKGROUND("Background play"),
    OFF("Off"),
}

enum class PdfDirection(val label: String) {
    HORIZONTAL("Horizontal"), VERTICAL("Vertical"),
}

enum class PdfPageLayout(val label: String) {
    SINGLE("Single page"), CONTINUOUS("Continuous"),
}

/** Capped below 100 so a hidden item can never vanish entirely. */
val HIDDEN_FADE_PERCENT = 0..90

internal val VAULT_THUMBNAIL_CACHE_BUDGETS_MIB = listOf(0, 8, 16, 32)

internal fun vaultSettingsLabel(id: String): String =
    "${id.substringBefore(':')} · ${id.substringAfter(':').take(12)}"

enum class SyntaxScheme(val label: String) {
    DARCULA("Darcula"), GITHUB("GitHub"), ONE("One"),
    SOLARIZED("Solarized"), GRUVBOX("Gruvbox"),
    DRACULA("Dracula"), CATPPUCCIN("Catppuccin"), TOKYO_NIGHT("Tokyo Night"), MONOKAI("Monokai"),
}

@Serializable
data class FolderView(val view: ViewMode, val sort: SortOrder, val descending: Boolean)

/** Cap on saved per-folder views; bounds session size and cold-start parsing. */
const val FOLDER_VIEW_LIMIT = 240

enum class Accent(val label: String) {
    SYSTEM("System"),
    TEAL("Teal"),
    INDIGO("Indigo"),
    VIOLET("Violet"),
    ROSE("Rose"),
    AMBER("Amber"),
    GRAPHITE("Graphite"),
    CUSTOM("Custom"),
}

// For a network folder the path is a display label only.
@Serializable
data class ServedFolder(
    val path: String,
    val name: String = "",
    val remote: NodeRef? = null,
    val readOnly: Boolean = remote != null,
    val networkIdentity: String? = null,
) {
    internal val identity: String get() = remote?.let { "remote:${it.provider}:${it.key}" } ?: path
}

@Serializable
data class Preferences(
    val view: ViewMode = ViewMode.GRID_SMALL,
    val sort: SortOrder = SortOrder.NATURAL,
    val descending: Boolean = false,
    val sections: Boolean = false,
    val showHidden: Boolean = false,
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val customTheme: CustomTheme = CustomTheme(),
    val thumbnails: Boolean = true,
    val vaultThumbnailsMaxMb: Int = 0,
    val vaultThumbnailCacheMiB: Int = 0,
    val vaultThumbnailOverrides: Map<String, Int> = emptyMap(),
    val vaultLockTimeoutMinutes: Int = 5,
    val blockVaultScreenshots: Boolean = true,
    val moveOnVaultImport: Boolean = false,
    val lockboxGalleryByDefault: Boolean = false,
    val lockboxWritesByDefault: Boolean = false,
    val lockboxWriteOverrides: Map<String, Boolean> = emptyMap(),
    val appScreenLock: Boolean = false,
    val appScreenLockTimeoutSeconds: Int = 0,
    val playbackWhileAppLocked: Boolean = true,
    val pipWhileAppLocked: Boolean = true,
    val networkThumbnails: Map<String, NetworkThumbnails> = emptyMap(),
    val showDeviceRoot: Boolean = false,
    val shizuku: Boolean = false,
    val showAppData: Boolean = false,
    val accent: Accent = Accent.SYSTEM,
    val accentSeed: Int = 0xFF2F6F66.toInt(),
    val confirmDelete: Boolean = true,
    val recycleBin: Boolean = true,
    val overwriteDeleteDefault: OverwriteDeleteDefault = OverwriteDeleteDefault.VAULT_IMPORTS,
    val operationHistoryLimit: Int? = null,
    val verifyTransfers: Boolean = false,
    val temporaryCopies: TemporaryCopyMode = TemporaryCopyMode.ALLOW,
    val simultaneousOperations: Int = 3,
    val networkTransfers: Int = 3,
    val localTransfers: Int = 2,
    val vaultTransfers: Int = 2,
    val parallelUploads: Boolean = true,
    /** Applies even when [confirmDelete] is off. */
    val warnLargeDelete: Boolean = false,
    val largeDeleteGb: Int = 10,
    /** 0.7 to 1.6; applied as a density multiplier. */
    val uiScale: Float = 1f,
    val thumbnailPercentages: Map<ThumbnailContext, Int> = emptyMap(),
    val colorfulIcons: Boolean = true,
    /** How far hidden items fade when shown, in percent; 0 leaves them as they are. */
    val hiddenIconFade: Int = 65,
    val hiddenTextFade: Int = 30,
    val syntaxScheme: SyntaxScheme = SyntaxScheme.DARCULA,
    val introSeen: Boolean = false,
    /** Extra extensions per media category, keyed by MediaCategory name. */
    val categoryExtras: Map<String, Set<String>> = emptyMap(),
    val ignoreDotFiles: Boolean = false,
    val includeNomedia: Boolean = false,
    /** Launch screen; reaching it clears the screen back stack. */
    val startScreen: Screen = Screen.HOME,
    /** Launch folder. Blank means [startScreen] is used. */
    val startPath: String = "",
    /** Tile width in dp for [ViewMode.GRID_CUSTOM]. */
    val gridCell: Int = 0,
    val dropAction: DropAction = DropAction.ASK,
    val versionedDelete: VersionedDelete = VersionedDelete.ASK,
    val subtitleAppearance: SubtitleAppearance = SubtitleAppearance(),
    val playerDoubleTap: Boolean = true,
    val playerSwipeSeek: Boolean = true,
    val playerVolumeGesture: Boolean = true,
    val playerBrightnessGesture: Boolean = true,
    val videoExitBehavior: VideoExitBehavior = VideoExitBehavior.PICTURE_IN_PICTURE,
    val audioBackground: Boolean = true,
    val pdfTapToTurn: Boolean = true,
    val pdfSwipeToTurn: Boolean = true,
    val pdfDirection: PdfDirection = PdfDirection.HORIZONTAL,
    val pdfPageLayout: PdfPageLayout = PdfPageLayout.SINGLE,
    val pdfFullScreen: Boolean = false,
    val terminalDisableSuggestions: Boolean = true,
    val terminalTapOpensKeyboard: Boolean = true,
    val renameIncludesExtension: Boolean = false,
    /** [ViewerAdvertising] kind keys. */
    val openWithLuna: Set<String> = ViewerAdvertising.allKeys,
    val offerSaveFiles: Boolean = true,
    val offerSoundPicker: Boolean = true,
    val documentsProvider: Boolean = false,
    val servedFolders: List<ServedFolder> = emptyList(),
    val homeTools: List<HomeTool> = HomeTool.entries,
    val homeCategories: List<MediaCategory> = MediaCategory.entries,
    val sidebarTools: List<HomeTool> = HomeTool.sidebarDefaults,
    val sidebarCategories: List<MediaCategory> = MediaCategory.entries,
    val sidebarRecentCount: Int = 4,
    val inheritTabHistory: Boolean = true,
    val newSystemFilesWindow: Boolean = false,
    val requestEmojiFontOnStartup: Boolean = false,
    val explorerMenus: ExplorerMenus = ExplorerMenus(),
) {
    val overwriteBeforeDelete: Boolean get() = overwriteDeleteDefault == OverwriteDeleteDefault.EVERYWHERE

    internal fun transferLimits() = com.lunaexplorer.core.TransferLimits(simultaneousOperations,
        networkTransfers, localTransfers, vaultTransfers, parallelUploads)

    fun thumbnailsOn(provider: String): NetworkThumbnails = networkThumbnails.on(provider)

    fun vaultThumbnailBytes(vaultId: String): Long =
        (vaultThumbnailOverrides[vaultId] ?: vaultThumbnailsMaxMb).coerceAtLeast(0).toLong() shl 20

    val vaultThumbnailCacheBytes: Int
        get() = if (vaultThumbnailCacheMiB in VAULT_THUMBNAIL_CACHE_BUDGETS_MIB) vaultThumbnailCacheMiB shl 20 else 0

    fun inFolder(own: FolderView?): Preferences =
        if (own == null) this else copy(view = own.view, sort = own.sort, descending = own.descending)
}

/** Not persisted. Null falls back to the value in [Preferences]. */
data class SessionChoices(
    val confirmDelete: Boolean? = null,
    val recycleBin: Boolean? = null,
    val dropAction: DropAction? = null,
    val verifyDrop: Boolean? = null,
    val versionedDelete: VersionedDelete? = null,
    val skipVaultTransferWarning: Boolean = false,
    val skipVaultDeleteWarning: Boolean = false,
    val skipVaultShareWarning: Boolean = false,
)

enum class TemporaryCopyMode(val label: String) {
    ALLOW("Allow"), ASK("Ask every time"), BLOCK("Block")
}

enum class DropAction(val label: String) { ASK("Ask every time"), COPY("Always copy"), MOVE("Always move") }

enum class OverwriteDeleteDefault(val label: String) {
    OFF("Off"), VAULT_IMPORTS("Vault imports only"), EVERYWHERE("Everywhere")
}

enum class VersionedDelete(val label: String) { ASK("Ask every time"), HIDE("Hide, keeping old versions"), PURGE("Delete every version") }
