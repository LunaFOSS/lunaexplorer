package com.lunaexplorer.core

enum class ProcedureEntryKind(val label: String, private vararg val kinds: FileKind) {
    FILES("Files"),
    FOLDERS("Folders"),
    ALL("Files and folders"),
    MEDIA("Media files", FileKind.IMAGE, FileKind.VIDEO, FileKind.AUDIO),
    IMAGES("Images", FileKind.IMAGE),
    VIDEOS("Videos", FileKind.VIDEO),
    AUDIO("Audio", FileKind.AUDIO),
    DOCUMENTS("Documents", FileKind.PDF, FileKind.WORD, FileKind.SHEET, FileKind.SLIDES, FileKind.EBOOK, FileKind.TEXT),
    PDF("PDFs", FileKind.PDF),
    WORD("Word documents", FileKind.WORD),
    SPREADSHEETS("Spreadsheets", FileKind.SHEET),
    PRESENTATIONS("Presentations", FileKind.SLIDES),
    EBOOKS("Ebooks", FileKind.EBOOK),
    TEXT("Text files", FileKind.TEXT),
    CODE("Code", FileKind.CODE),
    DATA("Data files", FileKind.DATA),
    SHELL("Shell scripts", FileKind.SHELL),
    DATABASES("Databases", FileKind.DATABASE),
    FONTS("Fonts", FileKind.FONT),
    SUBTITLES("Subtitles", FileKind.SUBTITLE),
    CERTIFICATES("Certificates", FileKind.CERTIFICATE),
    VAULTS("Vaults", FileKind.VAULT),
    DISK_IMAGES("Disk images", FileKind.DISK),
    PACKAGES("App packages", FileKind.PACKAGE),
    LINKS("Links"),
    ARCHIVES("Archives", FileKind.ARCHIVE),
    OTHER("Other files", FileKind.OTHER);

    val extensions: Set<String> get() = KIND_BY_EXTENSION.filterValues { it in kinds }.keys

    fun matches(entry: Entry): Boolean = when (this) {
        FILES -> !entry.directory
        FOLDERS -> entry.directory
        LINKS -> entry.link || entry.mimeType == "inode/symlink"
        ALL -> true
        else -> entry.fileKind in kinds
    }
}
