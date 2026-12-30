package com.lunaexplorer.app.ui

import android.os.Build
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Image as ImageIcon
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.ui.graphics.vector.ImageVector
import com.lunaexplorer.app.model.ViewerKind
import com.lunaexplorer.app.storage.isPsd
import com.lunaexplorer.app.storage.isSvg
import com.lunaexplorer.core.ArchiveEngine
import com.lunaexplorer.core.BROWSABLE_ARCHIVE_EXTENSIONS
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.FileTypes
import com.lunaexplorer.core.TEXT_FILE_EXTENSIONS
import com.lunaexplorer.core.isVaultEntry

/**
 * Eligibility always checks the real file, including for saved defaults and "All viewers".
 * "Open as" changes only the MIME type used to match and recommend eligible viewers.
 */
internal class InternalTarget(
    val kind: ViewerKind,
    val key: String,
    val title: String,
    val detail: String,
    private val iconProvider: () -> ImageVector,
    val priority: Int? = null,
    val available: (Entry, ArchiveEngine?) -> Boolean = { _, _ -> true },
    val matches: (Entry) -> Boolean = { true },
) {
    val icon: ImageVector get() = iconProvider()
}

private val textAvailable: (Entry, ArchiveEngine?) -> Boolean = { entry, _ ->
    !isJson(entry.name, entry.mimeType) || fitsTextViewer(entry)
}

private fun archiveAvailable(entry: Entry, archives: ArchiveEngine?): Boolean =
    !entry.ref.isVaultEntry && (archives?.canBrowse(entry)
        ?: (entry.name.substringAfterLast('.', "").lowercase() in BROWSABLE_ARCHIVE_EXTENSIONS))

internal fun isGalleryImage(entry: Entry): Boolean =
    !isPsd(entry) && (entry.mimeType.startsWith("image/", ignoreCase = true) || isSvg(entry) || isEditablePhoto(entry))

// Declaration order is the chooser order. Lower priorities win recommendations, null means manual only.
private val targets = listOf(
    InternalTarget(ViewerKind.CHECKSUM_MANIFEST, "luna:sha256", "Verify checksums", "", { Icons.Outlined.Description },
        priority = 0, available = { entry, _ -> isChecksumManifest(entry.name) }),
    InternalTarget(ViewerKind.MARKDOWN, "luna:markdown", "Markdown viewer", "", { Icons.AutoMirrored.Outlined.MenuBook },
        priority = 4, matches = { isMarkdown(it.name, it.mimeType) }),
    InternalTarget(ViewerKind.RTF, "luna:rtf", "RTF viewer", "", { Icons.AutoMirrored.Outlined.MenuBook },
        priority = 5, matches = { isRtf(it.name, it.mimeType) }),
    InternalTarget(ViewerKind.JSON, "luna:json", "JSON editor", "", { Icons.Outlined.Code },
        priority = 6, matches = { isJson(it.name, it.mimeType) }),
    InternalTarget(ViewerKind.TEXT, "luna:text", "Text editor", "Edit as text", { Icons.Outlined.Description },
        priority = 10, available = textAvailable, matches = { isTextual(it.name, it.mimeType) }),
    InternalTarget(ViewerKind.CODE, "luna:code", "Code editor", "Edit with syntax highlighting", { Icons.Outlined.Code },
        available = textAvailable, matches = { isTextual(it.name, it.mimeType) }),
    InternalTarget(ViewerKind.PSD, "luna:psd", "PSD viewer", "", { Icons.Outlined.ImageIcon },
        priority = 7, available = { entry, _ -> isPsd(entry) }, matches = ::isPsd),
    InternalTarget(ViewerKind.IMAGE, "luna:image", "Image viewer", "Show as a picture", { Icons.Outlined.ImageIcon },
        priority = 8, available = { entry, _ -> !isPsd(entry) }, matches = ::isGalleryImage),
    InternalTarget(ViewerKind.MEDIA, "luna:media", "Player", "Play as audio or video", { Icons.Outlined.PlayArrow },
        priority = 9, matches = {
            it.mimeType.startsWith("audio/", ignoreCase = true) || it.mimeType.startsWith("video/", ignoreCase = true)
        }),
    InternalTarget(ViewerKind.PDF, "luna:pdf", "PDF viewer", "Read PDF pages", { Icons.Outlined.PictureAsPdf },
        priority = 2, available = { entry, _ -> !entry.ref.isVaultEntry || Build.VERSION.SDK_INT >= 30 },
        matches = { documentExtension(it) == "pdf" }),
    InternalTarget(ViewerKind.DOCUMENT, "luna:document", "Book and document viewer",
        "Read EPUB, Word (.docx) and PowerPoint (.pptx)", { Icons.AutoMirrored.Outlined.MenuBook },
        priority = 3, available = { entry, _ -> !entry.ref.isVaultEntry },
        matches = { documentExtension(it)?.let { extension -> extension != "pdf" } == true }),
    InternalTarget(ViewerKind.NONE, "luna:archive", "Archive browser", "Look inside", { Icons.Outlined.FolderZip },
        available = ::archiveAvailable),
    // The SQLite header is checked on open.
    InternalTarget(ViewerKind.DATABASE, "luna:sqlite", "Database", "Tables and rows", { Icons.Outlined.Storage },
        priority = 1, available = { entry, _ ->
            !entry.ref.isVaultEntry && entry.name.substringAfterLast('.', "").lowercase() in FileTypes.databases
        }),
    InternalTarget(ViewerKind.HEX, "luna:hex", "Hex viewer", "Show as bytes", { Icons.Outlined.Memory }),
)

private val recommendedTargets = targets.filter { it.priority != null }.sortedBy { it.priority }

private val Entry.readableFile: Boolean get() = !directory && Capability.READ in capabilities

internal fun internalTargets(entry: Entry, archives: ArchiveEngine? = null): List<InternalTarget> =
    if (entry.readableFile) targets.filter { it.available(entry, archives) } else emptyList()

fun viewerFor(entry: Entry): ViewerKind = recommendedViewer(entry, entry)

internal fun recommendedViewer(entry: Entry, declared: Entry): ViewerKind {
    if (!entry.readableFile) return ViewerKind.NONE
    return recommendedTargets.firstOrNull { it.available(entry, null) && it.matches(declared) }?.kind ?: ViewerKind.NONE
}

/** An EPUB can be browsed as a zip, but is normally opened as a book. */
internal fun opensAsArchive(entry: Entry, archives: ArchiveEngine): Boolean =
    entry.readableFile && archiveAvailable(entry, archives) && viewerFor(entry) == ViewerKind.NONE

private val TEXT_MIME_TYPES = setOf("application/xml", "application/x-sh", "application/javascript")

internal fun isJson(name: String, mimeType: String): Boolean {
    val type = mimeType.substringBefore(';').trim().lowercase()
    return name.endsWith(".json", ignoreCase = true) || type == "application/json" ||
        (type.startsWith("application/") && type.endsWith("+json"))
}

/** [mimeType] may be one the user picked under "Open as" rather than the file's own. */
internal fun isTextual(name: String, mimeType: String): Boolean =
    mimeType.startsWith("text/", ignoreCase = true) || mimeType.substringBefore(';').trim().lowercase() in TEXT_MIME_TYPES ||
        isJson(name, mimeType) || isSubtitleFile(name) || isMarkdown(name, mimeType) ||
        name.substringAfterLast('.', "").lowercase() in TEXT_FILE_EXTENSIONS
