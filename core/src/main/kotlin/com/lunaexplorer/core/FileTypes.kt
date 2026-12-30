package com.lunaexplorer.core

import java.net.URLConnection

/** Shared by providers, classification, filters and format-specific tools. */
object FileTypes {
    const val apkMime = "application/vnd.android.package-archive"
    val bundles = setOf("xapk", "apks", "apkm")
    val packages = listOf("apk") + bundles
    val databases = setOf("db", "sqlite", "sqlite3", "db3")
    val markdown = setOf("md", "markdown", "mdown", "mkd")
    val photoshop = setOf("psd", "psb")
    val photoshopMimeTypes = setOf("image/vnd.adobe.photoshop", "image/x-photoshop", "application/x-photoshop",
        "image/x-psb", "application/x-psb")
}

/** Keep provider types, including parameters. Only generic or missing types need a filename guess. */
fun specificMimeType(value: String?): String? {
    if (value == null) return null
    val type = value.substringBefore(';').trim()
    return value.takeIf {
        '/' in type && !type.endsWith("/*") && !type.equals("application/octet-stream", ignoreCase = true) &&
            !type.equals("b2/x-auto", ignoreCase = true)
    }
}

fun mimeTypeForFileName(name: String, reported: String? = null): String =
    specificMimeType(reported) ?: specificMimeType(URLConnection.guessContentTypeFromName(name))
        ?: EXTENSION_TYPES[name.substringAfterLast('.', "").lowercase()]
        ?: "application/octet-stream"

private val EXTENSION_TYPES = mapOf(
    "apk" to FileTypes.apkMime, "webp" to "image/webp", "heic" to "image/heic",
    "heif" to "image/heif", "mkv" to "video/x-matroska", "webm" to "video/webm", "opus" to "audio/opus",
    "flac" to "audio/flac", "m4a" to "audio/mp4", "json" to "application/json",
    "log" to "text/plain", "csv" to "text/csv", "xml" to "application/xml",
    "7z" to "application/x-7z-compressed", "rar" to "application/vnd.rar", "epub" to "application/epub+zip",
) + FileTypes.markdown.associateWith { "text/markdown" } + FileTypes.photoshop.associateWith { "image/vnd.adobe.photoshop" }

enum class FileKind {
    FOLDER, IMAGE, VIDEO, AUDIO, PDF, WORD, SHEET, SLIDES, EBOOK, CODE, DATA, SHELL, DATABASE,
    FONT, SUBTITLE, CERTIFICATE, VAULT, DISK, PACKAGE, LINK, ARCHIVE, TEXT, OTHER,
}

internal val KIND_BY_EXTENSION: Map<String, FileKind> = buildMap {
    fun all(kind: FileKind, vararg extensions: String) = extensions.forEach { put(it, kind) }
    all(FileKind.IMAGE, "jpg", "jpeg", "jpe", "jfif", "png", "apng", "gif", "webp", "bmp", "heic", "heif", "avif",
        "svg", "svgz", "tif", "tiff", "ico", "dng", "jxl", "cr2", "cr3", "nef", "arw", "orf", "raf", "rw2")
    FileTypes.photoshop.forEach { put(it, FileKind.IMAGE) }
    all(FileKind.VIDEO, "mp4", "m4v", "mkv", "mov", "avi", "mpg", "mpeg", "webm", "3gp", "3g2", "m2ts", "mts",
        "flv", "wmv", "ogv", "vob", "asf")
    all(FileKind.AUDIO, "mp3", "m4a", "m4b", "flac", "aac", "ogg", "oga", "opus", "wav", "wma", "amr", "aif",
        "aiff", "alac", "mka", "mid", "midi", "ape", "ac3")
    all(FileKind.TEXT, "txt", "text", "log", "rst", "lst", "diff", "patch", "nfo")
    FileTypes.markdown.forEach { put(it, FileKind.TEXT) }
    all(FileKind.PDF, "pdf")
    all(FileKind.WORD, "doc", "docx", "docm", "odt", "rtf")
    all(FileKind.SHEET, "xls", "xlsx", "xlsm", "ods", "csv", "tsv")
    all(FileKind.SLIDES, "ppt", "pptx", "pptm", "pps", "ppsx", "odp")
    all(FileKind.EBOOK, "epub", "mobi", "azw", "azw3", "fb2", "djvu")
    all(FileKind.CODE, "py", "kt", "kts", "java", "rs", "go", "c", "h", "cpp", "cc", "cxx", "hpp", "hxx", "cs",
        "js", "mjs", "cjs", "ts", "jsx", "tsx", "rb", "php", "swift", "dart", "lua", "pl", "r", "m", "mm", "scala",
        "groovy", "gradle", "sql", "html", "htm", "css", "scss", "sass", "less", "vue", "svelte", "asm", "s", "zig",
        "nim", "ex", "exs", "erl", "hs", "clj", "lisp", "el", "vim")
    all(FileKind.DATA, "json", "jsonl", "yaml", "yml", "toml", "ini", "cfg", "conf", "properties", "env", "xml", "plist")
    all(FileKind.SHELL, "sh", "bash", "zsh", "fish", "ksh", "bat", "cmd", "ps1")
    FileTypes.databases.forEach { put(it, FileKind.DATABASE) }
    all(FileKind.FONT, "ttf", "otf", "ttc", "woff", "woff2")
    all(FileKind.SUBTITLE, "srt", "vtt", "ass", "ssa", "sub")
    all(FileKind.CERTIFICATE, "pem", "crt", "cer", "der", "p12", "pfx", "jks", "keystore")
    all(FileKind.VAULT, "kdbx", "kdb", "luna")
    all(FileKind.DISK, "iso", "img", "dmg")
    FileTypes.packages.forEach { put(it, FileKind.PACKAGE) }
    all(FileKind.ARCHIVE, "zip", "7z", "rar", "tar", "gz", "tgz", "xz", "bz2", "zst", "jar")
}

// Plists may be binary. Tables and playlists are textual even when grouped separately.
val TEXT_FILE_EXTENSIONS = KIND_BY_EXTENSION.filterValues {
    it == FileKind.TEXT || it == FileKind.CODE || it == FileKind.SHELL || it == FileKind.DATA
}.keys - "plist" + setOf("csv", "tsv", "pro", "gitignore", "m3u", "m3u8", "sha256")

// A .ts file can be either MPEG video or TypeScript.
val Entry.fileKind: FileKind
    get() = when {
        directory -> FileKind.FOLDER
        link || mimeType == "inode/symlink" -> FileKind.LINK
        mimeType.startsWith("image/") || mimeType in FileTypes.photoshopMimeTypes -> FileKind.IMAGE
        mimeType.startsWith("video/") -> FileKind.VIDEO
        mimeType.startsWith("audio/") -> FileKind.AUDIO
        else -> KIND_BY_EXTENSION[name.substringAfterLast('.', "").lowercase()] ?: when {
            mimeType == "application/pdf" -> FileKind.PDF
            mimeType == FileTypes.apkMime -> FileKind.PACKAGE
            mimeType.contains("zip") -> FileKind.ARCHIVE
            mimeType.startsWith("text/") -> FileKind.TEXT
            else -> FileKind.OTHER
        }
    }
