package com.lunaexplorer.app.model

import com.lunaexplorer.app.model.ExplorerAction.*
import kotlinx.serialization.Serializable

enum class ExplorerSurface(val label: String) {
    LOCATION_MENU("Folder and page menu"),
    SELECTION_MENU("Selection menu"),
    SELECTION_BAR("Selection bar"),
    SELECTION_MORE("More actions"),
    VIEWER_MENU("File viewer menu"),
    LOCKBOX_BAR("Lockbox selection bar"),
    LOCKBOX_MORE("Lockbox more actions");

    val supportsSections get() = this == LOCATION_MENU || this == SELECTION_MENU
}

enum class ExplorerAction(val label: String) {
    NEW_FOLDER("New folder"),
    NEW_FILE("New file"),
    IMPORT_VAULT("Import files and folders"),
    FILTER("Filter files"),
    VIEW_SORT("View and sort"),
    HIDDEN_FILES("Hidden files"),
    SELECT_ALL("Select all"),
    REFRESH("Refresh"),
    FORWARD("Forward"),
    BOOKMARK("Bookmark"),
    PIN_HOME("Pin to home screen"),
    NEW_TAB("New tab"),
    PROPERTIES("Properties"),
    COMPARE_FOLDERS("Compare folders"),
    STORED_PROCEDURES("Stored procedures"),
    SYSTEM_FILES("Open in system files app"),
    TERMINAL_HERE("Open terminal here"),
    TERMINAL("Terminal"),
    SEARCH_LOCKBOX_TAGS("Search Lockbox tags"),
    IMPORT_LOCKBOX_TAGS("Import tags into this folder"),
    EXPORT_LOCKBOX_TAGS("Export vault tags"),
    VAULT_THUMBNAILS("Vault thumbnails"),
    VAULT_CONFIG("Vault configuration"),
    VAULT_SCREENSHOTS("Vault screenshot permission"),
    BOOKMARK_VAULT("Bookmark vault"),
    LOCK_VAULT("Lock vault"),
    GOCRYPTFS_VAULT("gocryptfs vault"),
    CRYPTOMATOR_VAULT("Cryptomator vault"),
    LOCKBOX_VAULT("LunaLockbox vault"),
    OPEN("Open"),
    COPY("Copy"),
    COPY_ARCHIVE_MEMBERS("Copy archive members"),
    EXTRACT_MEMBERS("Extract archive members"),
    EXTRACT_ARCHIVE("Extract archive"),
    MOVE("Move"),
    MOVE_WITHIN_LOCKBOX("Move within Lockbox"),
    SHARE("Share"),
    DRAG_OUTSIDE_VAULT("Drag to another app"),
    RENAME("Rename"),
    DELETE("Delete"),
    GO_TO_LOCATION("Go to location"),
    MOVE_TO_VAULT("Move to vault"),
    COPY_TO_CLIPBOARD("Copy to clipboard"),
    SHARE_WITHOUT_METADATA("Share without metadata"),
    LOOK_INSIDE("Look inside"),
    ADD_TO_ARCHIVE("Add to archive"),
    EDIT_METADATA("Edit or clear metadata"),
    OVERWRITE_DELETE("Overwrite then delete"),
    MERGE_PDFS("Merge PDFs"),
    EDIT_FILE_TAGS("Edit file tags"),
    LOCKBOX_TAGS("Lockbox tags"),
    VERSION_HISTORY("Version history"),
    RECOVER_HIDDEN_FILES("Recover hidden files"),
    CONVERT_FILE("Convert file"),
    REDUCE_FILE_SIZE("Reduce file size"),
}

@Serializable
data class ExplorerSection(
    val title: String,
    val actions: List<ExplorerAction>,
    val collapsed: Boolean = false,
)

@Serializable
data class ExplorerMenuLayout(val sections: List<ExplorerSection>) {
    val actions get() = sections.flatMap { it.actions }

    fun validFor(surface: ExplorerSurface): Boolean {
        if (!surface.supportsSections || sections.isEmpty()) return false
        val allowed = ExplorerMenus().available(surface) - LOCK_VAULT
        if (sections.size > allowed.size) return false
        val titles = mutableSetOf<String>()
        val used = mutableSetOf<ExplorerAction>()
        return sections.all { section ->
            section.title.isNotBlank() && section.title.length <= 48 && section.title.none(Char::isISOControl) &&
                titles.add(section.title.lowercase()) && section.actions.all { it in allowed && used.add(it) }
        }
    }

    fun replace(index: Int, updated: ExplorerSection) =
        copy(sections = sections.toMutableList().apply { this[index] = updated })

    fun moveSection(index: Int, destination: Int) =
        copy(sections = sections.toMutableList().apply { add(destination, removeAt(index)) })

    fun removeSection(index: Int): ExplorerMenuLayout {
        require(sections.size > 1)
        val remaining = sections.toMutableList()
        val removed = remaining.removeAt(index)
        val neighbor = (index - 1).coerceAtLeast(0)
        val group = remaining[neighbor]
        remaining[neighbor] = group.copy(actions = if (index == 0) removed.actions + group.actions else group.actions + removed.actions)
        return copy(sections = remaining)
    }

    fun remove(action: ExplorerAction) = copy(sections = sections.map { it.copy(actions = it.actions - action) })

    fun moveTo(action: ExplorerAction, destination: Int): ExplorerMenuLayout {
        val others = remove(action)
        val group = others.sections[destination]
        return others.replace(destination, group.copy(actions = group.actions + action))
    }

    fun reorder(from: Int, to: Int): ExplorerMenuLayout {
        val order = actions
        val moving = order[from]
        val anchor = order[to]
        val destination = sections.indexOfFirst { anchor in it.actions }
        val others = remove(moving)
        val group = others.sections[destination]
        val position = group.actions.indexOf(anchor) + if (to > from) 1 else 0
        return others.replace(destination, group.copy(actions = group.actions.toMutableList().apply { add(position, moving) }))
    }
}

@Serializable
data class ExplorerMenus(
    val layouts: Map<ExplorerSurface, List<ExplorerAction>> = emptyMap(),
    private val locationVersion: Int = 0,
    private val grouped: Map<ExplorerSurface, ExplorerMenuLayout> = emptyMap(),
) {
    fun customLayout(surface: ExplorerSurface) = grouped[surface]?.takeIf { it.validFor(surface) }

    fun layout(surface: ExplorerSurface): ExplorerMenuLayout {
        customLayout(surface)?.let { return it }
        if (surface in layouts) {
            return ExplorerMenuLayout(listOf(ExplorerSection("Actions", actions(surface) - LOCK_VAULT)))
        }
        return when (surface) {
            ExplorerSurface.LOCATION_MENU -> folderMenu
            ExplorerSurface.SELECTION_MENU -> selectionMenu
            else -> error("Only popup menus have sections")
        }
    }

    fun actions(surface: ExplorerSurface): List<ExplorerAction> {
        customLayout(surface)?.let { return it.actions }
        val saved = layouts[surface] ?: return defaultActions(surface)
        // Older custom menus predate procedure shortcuts and could not explicitly hide them.
        val upgraded = if (surface == ExplorerSurface.LOCATION_MENU && locationVersion == 0) saved + STORED_PROCEDURES else saved
        return normalize(surface, upgraded)
    }

    fun available(surface: ExplorerSurface): List<ExplorerAction> = when (surface) {
        ExplorerSurface.LOCATION_MENU -> locationActions
        ExplorerSurface.VIEWER_MENU -> sharedFileActions
        ExplorerSurface.LOCKBOX_BAR -> lockboxShortcuts
        ExplorerSurface.LOCKBOX_MORE -> lockboxActions
        ExplorerSurface.SELECTION_MENU, ExplorerSurface.SELECTION_BAR, ExplorerSurface.SELECTION_MORE -> selectionActions
    }

    fun withActions(surface: ExplorerSurface, actions: List<ExplorerAction>): ExplorerMenus =
        copy(layouts = layouts + (surface to normalize(surface, actions)), grouped = grouped - surface,
            locationVersion = if (surface == ExplorerSurface.LOCATION_MENU) 1 else locationVersion)

    fun withLayout(surface: ExplorerSurface, layout: ExplorerMenuLayout): ExplorerMenus {
        require(layout.validFor(surface))
        return reset(surface).copy(grouped = grouped + (surface to layout))
    }

    fun reset(surface: ExplorerSurface): ExplorerMenus = copy(layouts = layouts - surface, grouped = grouped - surface,
        locationVersion = if (surface == ExplorerSurface.LOCATION_MENU) 0 else locationVersion)

    fun isCustomized(surface: ExplorerSurface): Boolean = surface in layouts || customLayout(surface) != null

    private fun normalize(surface: ExplorerSurface, actions: List<ExplorerAction>): List<ExplorerAction> {
        val allowed = available(surface).toSet()
        return actions.filter { it in allowed }.distinct()
    }
}

private val locationActions = listOf(NEW_FOLDER, NEW_FILE, IMPORT_VAULT, FILTER, VIEW_SORT, HIDDEN_FILES,
    SELECT_ALL, REFRESH, FORWARD, BOOKMARK, PIN_HOME, NEW_TAB, PROPERTIES, COMPARE_FOLDERS, STORED_PROCEDURES,
    RECOVER_HIDDEN_FILES, SYSTEM_FILES, TERMINAL_HERE, TERMINAL,
    SEARCH_LOCKBOX_TAGS, IMPORT_LOCKBOX_TAGS, EXPORT_LOCKBOX_TAGS, VAULT_THUMBNAILS, VAULT_CONFIG, VAULT_SCREENSHOTS, BOOKMARK_VAULT, LOCK_VAULT, GOCRYPTFS_VAULT, CRYPTOMATOR_VAULT, LOCKBOX_VAULT)

private val sharedFileActions = listOf(PROPERTIES, COPY, MOVE, RENAME, SHARE, SHARE_WITHOUT_METADATA, EDIT_METADATA,
    CONVERT_FILE, REDUCE_FILE_SIZE, DELETE)

private val lockboxShortcuts = listOf(COPY, SHARE, LOCKBOX_TAGS, MOVE_WITHIN_LOCKBOX, DELETE)
private val lockboxMenu = listOf(OPEN, GO_TO_LOCATION, RENAME, MOVE) +
    (sharedFileActions - lockboxShortcuts.toSet() - RENAME - MOVE) + MERGE_PDFS
private val lockboxActions = lockboxMenu + lockboxShortcuts

private val selectionActions = listOf(OPEN, GO_TO_LOCATION, TERMINAL_HERE) + sharedFileActions + listOf(
    COPY_ARCHIVE_MEMBERS, MOVE_TO_VAULT, DRAG_OUTSIDE_VAULT, COPY_TO_CLIPBOARD, LOOK_INSIDE, EXTRACT_MEMBERS,
    EXTRACT_ARCHIVE, ADD_TO_ARCHIVE, MERGE_PDFS, EDIT_FILE_TAGS, LOCKBOX_TAGS, VERSION_HISTORY, OVERWRITE_DELETE)

private val folderMenu = ExplorerMenuLayout(listOf(
    ExplorerSection("Actions", listOf(NEW_FOLDER, NEW_FILE, IMPORT_VAULT, NEW_TAB, FORWARD, REFRESH, SELECT_ALL,
        PROPERTIES, STORED_PROCEDURES)),
    ExplorerSection("View and filter", listOf(VIEW_SORT, FILTER, HIDDEN_FILES), collapsed = true),
    ExplorerSection("Tools", listOf(BOOKMARK, PIN_HOME, COMPARE_FOLDERS, RECOVER_HIDDEN_FILES, SYSTEM_FILES,
        TERMINAL_HERE, TERMINAL), collapsed = true),
    ExplorerSection("Vault", listOf(SEARCH_LOCKBOX_TAGS, IMPORT_LOCKBOX_TAGS, EXPORT_LOCKBOX_TAGS, VAULT_THUMBNAILS,
        VAULT_CONFIG, VAULT_SCREENSHOTS, BOOKMARK_VAULT, GOCRYPTFS_VAULT, CRYPTOMATOR_VAULT, LOCKBOX_VAULT), collapsed = true),
))

private val selectionMenu = ExplorerMenuLayout(listOf(
    ExplorerSection("Actions", listOf(OPEN, COPY, EXTRACT_MEMBERS, MOVE, SHARE, RENAME, LOCKBOX_TAGS, PROPERTIES, DELETE)),
    ExplorerSection("File tools", listOf(DRAG_OUTSIDE_VAULT, EDIT_FILE_TAGS, VERSION_HISTORY), collapsed = true),
))

private fun defaultActions(surface: ExplorerSurface): List<ExplorerAction> =
    when (surface) {
        ExplorerSurface.LOCATION_MENU -> folderMenu.actions
        ExplorerSurface.VIEWER_MENU -> sharedFileActions
        ExplorerSurface.LOCKBOX_BAR -> lockboxShortcuts
        ExplorerSurface.LOCKBOX_MORE -> lockboxMenu
        ExplorerSurface.SELECTION_MENU -> selectionMenu.actions
        ExplorerSurface.SELECTION_BAR -> listOf(COPY, EXTRACT_MEMBERS, MOVE, SHARE, RENAME, DELETE)
        ExplorerSurface.SELECTION_MORE -> listOf(OPEN, GO_TO_LOCATION, TERMINAL_HERE, COPY_ARCHIVE_MEMBERS, MOVE_TO_VAULT,
            DRAG_OUTSIDE_VAULT, COPY_TO_CLIPBOARD, SHARE_WITHOUT_METADATA, LOOK_INSIDE, EXTRACT_ARCHIVE, ADD_TO_ARCHIVE, MERGE_PDFS, CONVERT_FILE,
            REDUCE_FILE_SIZE, EDIT_METADATA,
            EDIT_FILE_TAGS, LOCKBOX_TAGS, VERSION_HISTORY, PROPERTIES, OVERWRITE_DELETE)
    }
