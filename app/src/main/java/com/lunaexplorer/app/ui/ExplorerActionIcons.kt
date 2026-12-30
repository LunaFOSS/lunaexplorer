package com.lunaexplorer.app.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.CompareArrows
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.automirrored.outlined.Label
import androidx.compose.material.icons.automirrored.outlined.MergeType
import androidx.compose.material.icons.automirrored.outlined.NoteAdd
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.ui.graphics.vector.ImageVector
import com.lunaexplorer.app.model.ExplorerAction
import com.lunaexplorer.app.model.ExplorerAction.*

internal val ExplorerAction.actionIcon: ImageVector get() = when (this) {
    NEW_FOLDER -> Icons.Outlined.CreateNewFolder
    NEW_FILE -> Icons.AutoMirrored.Outlined.NoteAdd
    IMPORT_VAULT, IMPORT_LOCKBOX_TAGS -> Icons.Outlined.FileDownload
    EXPORT_LOCKBOX_TAGS -> Icons.Outlined.FileUpload
    FILTER -> Icons.Outlined.FilterAlt
    VIEW_SORT -> Icons.Outlined.Tune
    HIDDEN_FILES -> Icons.Outlined.Visibility
    SELECT_ALL -> Icons.Outlined.SelectAll
    REFRESH -> Icons.Outlined.Refresh
    FORWARD -> Icons.AutoMirrored.Outlined.ArrowForward
    BOOKMARK, BOOKMARK_VAULT -> Icons.Outlined.BookmarkAdd
    PIN_HOME -> Icons.Outlined.PushPin
    NEW_TAB -> Icons.Outlined.Add
    PROPERTIES, VAULT_CONFIG -> Icons.Outlined.Info
    COMPARE_FOLDERS -> Icons.AutoMirrored.Outlined.CompareArrows
    STORED_PROCEDURES -> Icons.Outlined.AccountTree
    SYSTEM_FILES, OPEN -> Icons.AutoMirrored.Outlined.OpenInNew
    TERMINAL_HERE, TERMINAL -> Icons.Outlined.Terminal
    VAULT_THUMBNAILS -> Icons.Outlined.Image
    VAULT_SCREENSHOTS -> Icons.Outlined.Screenshot
    LOCK_VAULT -> Icons.Outlined.Lock
    GOCRYPTFS_VAULT, CRYPTOMATOR_VAULT, LOCKBOX_VAULT -> Icons.Outlined.LockOpen
    COPY, COPY_ARCHIVE_MEMBERS -> Icons.Outlined.ContentCopy
    EXTRACT_MEMBERS, EXTRACT_ARCHIVE -> Icons.Outlined.Unarchive
    MOVE, MOVE_WITHIN_LOCKBOX, MOVE_TO_VAULT -> Icons.AutoMirrored.Outlined.DriveFileMove
    SHARE, SHARE_WITHOUT_METADATA -> Icons.Outlined.Share
    DRAG_OUTSIDE_VAULT -> Icons.Outlined.TouchApp
    RENAME, EDIT_METADATA -> Icons.Outlined.Edit
    DELETE -> Icons.Outlined.DeleteOutline
    GO_TO_LOCATION -> Icons.Outlined.MyLocation
    COPY_TO_CLIPBOARD -> Icons.Outlined.ContentPaste
    LOOK_INSIDE -> Icons.Outlined.FolderZip
    ADD_TO_ARCHIVE -> Icons.Outlined.Archive
    MERGE_PDFS -> Icons.AutoMirrored.Outlined.MergeType
    OVERWRITE_DELETE -> Icons.Outlined.DeleteForever
    SEARCH_LOCKBOX_TAGS -> Icons.Outlined.Search
    EDIT_FILE_TAGS, LOCKBOX_TAGS -> Icons.AutoMirrored.Outlined.Label
    VERSION_HISTORY, RECOVER_HIDDEN_FILES -> Icons.Outlined.History
    CONVERT_FILE -> Icons.Outlined.SwapHoriz
    REDUCE_FILE_SIZE -> Icons.Outlined.Compress
}
