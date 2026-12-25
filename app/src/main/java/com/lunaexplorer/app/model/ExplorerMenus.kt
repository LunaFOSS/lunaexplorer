package com.lunaexplorer.app.model

import com.lunaexplorer.app.model.ExplorerAction.*
import kotlinx.serialization.Serializable

enum class ExplorerSurface(val label: String) {
    LOCATION_MENU("Folder and page menu"),
    SELECTION_MENU("Selection menu"),
    SELECTION_BAR("Selection bar"),
    SELECTION_MORE("More actions"),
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
    VAULT_THUMBNAILS("Vault thumbnails"),
    VAULT_CONFIG("Vault configuration"),
    VAULT_SCREENSHOTS("Vault screenshot permission"),
    BOOKMARK_VAULT("Bookmark vault"),
    LOCK_VAULT("Lock vault"),
    GOCRYPTFS_VAULT("gocryptfs vault"),
    CRYPTOMATOR_VAULT("Cryptomator vault"),
    OPEN("Open"),
    COPY("Copy"),
    COPY_ARCHIVE_MEMBERS("Copy archive members"),
    EXTRACT_MEMBERS("Extract archive members"),
    EXTRACT_ARCHIVE("Extract archive"),
    MOVE("Move"),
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
    VERSION_HISTORY("Version history"),
    RECOVER_HIDDEN_FILES("Recover hidden files"),
    CONVERT_FILE("Convert file"),
    REDUCE_FILE_SIZE("Reduce file size"),
}

@Serializable
data class ExplorerMenus(
    val layouts: Map<ExplorerSurface, List<ExplorerAction>> = emptyMap(),
    private val locationVersion: Int = 0,
) {
    fun actions(surface: ExplorerSurface): List<ExplorerAction> {
        val saved = layouts[surface] ?: return defaultActions(surface)
        // Older custom menus predate procedure shortcuts and could not explicitly hide them.
        val upgraded = if (surface == ExplorerSurface.LOCATION_MENU && locationVersion == 0) saved + STORED_PROCEDURES else saved
        return normalize(surface, upgraded)
    }

    fun available(surface: ExplorerSurface): List<ExplorerAction> = when (surface) {
        ExplorerSurface.LOCATION_MENU -> locationActions
        else -> selectionActions
    }

    fun withActions(surface: ExplorerSurface, actions: List<ExplorerAction>): ExplorerMenus =
        copy(layouts = layouts + (surface to normalize(surface, actions)),
            locationVersion = if (surface == ExplorerSurface.LOCATION_MENU) 1 else locationVersion)

    fun reset(surface: ExplorerSurface): ExplorerMenus = copy(layouts = layouts - surface,
        locationVersion = if (surface == ExplorerSurface.LOCATION_MENU) 0 else locationVersion)

    fun isCustomized(surface: ExplorerSurface): Boolean = surface in layouts

    private fun normalize(surface: ExplorerSurface, actions: List<ExplorerAction>): List<ExplorerAction> {
        val allowed = available(surface).toSet()
        return actions.filter { it in allowed }.distinct()
    }
}

private val locationActions = listOf(NEW_FOLDER, NEW_FILE, IMPORT_VAULT, FILTER, VIEW_SORT, HIDDEN_FILES,
    SELECT_ALL, REFRESH, FORWARD, BOOKMARK, PIN_HOME, NEW_TAB, PROPERTIES, COMPARE_FOLDERS, STORED_PROCEDURES,
    RECOVER_HIDDEN_FILES, SYSTEM_FILES, TERMINAL_HERE, TERMINAL,
    VAULT_THUMBNAILS, VAULT_CONFIG, VAULT_SCREENSHOTS, BOOKMARK_VAULT, LOCK_VAULT, GOCRYPTFS_VAULT, CRYPTOMATOR_VAULT)

private val selectionActions = listOf(OPEN, GO_TO_LOCATION, TERMINAL_HERE, COPY, COPY_ARCHIVE_MEMBERS, MOVE,
    MOVE_TO_VAULT, SHARE, DRAG_OUTSIDE_VAULT, SHARE_WITHOUT_METADATA, COPY_TO_CLIPBOARD, LOOK_INSIDE, EXTRACT_MEMBERS, EXTRACT_ARCHIVE,
    ADD_TO_ARCHIVE, MERGE_PDFS, RENAME, EDIT_METADATA, EDIT_FILE_TAGS, VERSION_HISTORY, CONVERT_FILE, REDUCE_FILE_SIZE, PROPERTIES,
    DELETE, OVERWRITE_DELETE)

private fun defaultActions(surface: ExplorerSurface): List<ExplorerAction> =
    when (surface) {
        ExplorerSurface.LOCATION_MENU -> locationActions
        ExplorerSurface.SELECTION_MENU -> listOf(OPEN, COPY, EXTRACT_MEMBERS, MOVE, SHARE, DRAG_OUTSIDE_VAULT, RENAME, EDIT_FILE_TAGS, VERSION_HISTORY, PROPERTIES, DELETE)
        ExplorerSurface.SELECTION_BAR -> listOf(COPY, EXTRACT_MEMBERS, MOVE, SHARE, RENAME, DELETE)
        ExplorerSurface.SELECTION_MORE -> listOf(OPEN, GO_TO_LOCATION, TERMINAL_HERE, COPY_ARCHIVE_MEMBERS, MOVE_TO_VAULT,
            DRAG_OUTSIDE_VAULT, COPY_TO_CLIPBOARD, SHARE_WITHOUT_METADATA, LOOK_INSIDE, EXTRACT_ARCHIVE, ADD_TO_ARCHIVE, MERGE_PDFS, CONVERT_FILE,
            REDUCE_FILE_SIZE, EDIT_METADATA,
            EDIT_FILE_TAGS, VERSION_HISTORY, PROPERTIES, OVERWRITE_DELETE)
    }
