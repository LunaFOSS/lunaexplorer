package com.lunaexplorer.app.storage

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.DOMException
import org.w3c.dom.Element
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import org.xmlpull.v1.XmlPullParserFactory

internal sealed interface ReadingPackage {
    class OnDisk(val file: File) : ReadingPackage
    class InMemory(val bytes: ByteArray) : ReadingPackage
}

internal class ReadingPackageTooLarge : java.io.IOException("This document needs a temporary preview file.")

private class ReadingBuffer : ByteArrayOutputStream() {
    private val limit = 4 * 1024 * 1024

    override fun write(value: Int) {
        if (count >= limit) throw ReadingPackageTooLarge()
        super.write(value)
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        if (length > limit - count) throw ReadingPackageTooLarge()
        super.write(buffer, offset, length)
    }
}

internal class ReadingDocument private constructor(
    val source: ViewerInput,
    private val archive: ZipFile,
    val sections: List<Section>,
    val notice: String?,
    private val needsReadingPackage: Boolean = false,
    private val wordImages: Set<String>? = null,
    private val convertImages: Boolean = false,
    private val epubResources: EpubResources? = null,
) : Closeable {
    data class Section(val title: String, val path: String, val html: String? = null, val slide: Slide? = null)
    data class Slide(val width: Float, val height: Float, val background: Int, val shapes: List<Shape>)
    data class Shape(
        val x: Float, val y: Float, val width: Float, val height: Float,
        val fill: Int?, val html: String?, val image: String?,
    )

    private var prepared: ReadingPackage? = null
    private var preparedRevision = -1
    private var closed = false

    @Synchronized
    fun externalResources(section: Int, checkActive: () -> Unit): Set<String> {
        check(!closed)
        return epubResources?.pending(sections[section].path, checkActive).orEmpty()
    }

    @Synchronized
    fun addExternalResource(url: String, bytes: ByteArray, finalUrl: String = url, checkActive: () -> Unit) {
        check(!closed)
        checkActive()
        checkNotNull(epubResources).add(url, bytes, finalUrl)
    }

    @Synchronized
    fun image(path: String): ByteArray? = archive.getEntry(path)?.takeUnless { it.isDirectory }?.let {
        readerImage(path, readPart(archive, path))
    }

    @Synchronized
    fun slideSvg(path: String, checkActive: () -> Unit): ByteArray? {
        if (archive.getEntry(path)?.isDirectory != false) return null
        val source = readPart(archive, path)
        val root = try {
            xml(source)
        } catch (_: XmlPullParserException) {
            null
        } catch (_: DOMException) {
            null
        } ?: return null
        var expanded = source.size.toLong()
        var changed = false
        for (element in root.descendants("image")) {
            checkActive()
            val href = element.getAttributeNodeNS("http://www.w3.org/1999/xlink", "href")
                ?: element.getAttributeNode("href") ?: continue
            if (href.value.startsWith("data:") || href.value.startsWith("#")) continue
            changed = true
            val bytes = packagePath(path, href.value)?.let(::image)
            val mime = when {
                bytes == null || bytes.size < 4 -> null
                bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
                    bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte() -> "image/png"
                bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte() -> "image/jpeg"
                else -> null
            }
            if (bytes == null || mime == null) {
                element.removeAttributeNode(href)
            } else {
                expanded += 4L * ((bytes.size + 2) / 3) + 24
                require(expanded <= MAX_PART_BYTES) { "A document part is too large to preview." }
                href.value = "data:$mime;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
            }
        }
        if (!changed) return source
        return xmlBytes(root)
    }

    @Synchronized
    fun readingPackage(section: Int = 0, directory: File? = null, checkActive: () -> Unit): ReadingPackage {
        check(!closed)
        source.checkUnchanged()
        val resources = epubResources
        resources?.prepare(sections[section].path, checkActive)
        val revision = resources?.revision ?: 0
        if (!needsReadingPackage && !convertImages && revision == 0) return ReadingPackage.OnDisk(source.file)
        prepared?.let { if (preparedRevision == revision) return it }
        val file = directory?.let {
            check(it.isDirectory || it.mkdirs()) { "Could not open the viewer cache." }
            File.createTempFile("reading-", ".epub", it)
        }
        try {
            val buffer = if (file == null) ReadingBuffer() else null
            ZipOutputStream(buffer ?: checkNotNull(file).outputStream().buffered()).use { output ->
                var expanded = 0L
                fun write(name: String, bytes: ByteArray) {
                    expanded += bytes.size
                    require(expanded <= MAX_EXPANDED_BYTES) { "This document is too large to preview." }
                    output.putNextEntry(ZipEntry(name))
                    output.write(bytes)
                    output.closeEntry()
                }
                write("mimetype", "application/epub+zip".toByteArray())
                val generated = sections.filter { it.html != null }.associateBy { it.path }
                if (needsReadingPackage) {
                    var packageName = "__luna_book.opf"
                    while (archive.getEntry(packageName) != null) packageName = "_$packageName"
                    write("META-INF/container.xml", """<container><rootfiles><rootfile full-path="$packageName"/></rootfiles></container>""".toByteArray())
                    val manifest = buildString {
                        append("""<package version="3.0"><metadata/><manifest>""")
                        sections.forEachIndexed { index, section ->
                            val href = escapeHtml(resourceUrl(section.path))
                            append("""<item id="s$index" href="$href" media-type="application/xhtml+xml"/>""")
                        }
                        append("</manifest><spine>")
                        for (index in sections.indices) append("""<itemref idref="s$index"/>""")
                        append("</spine></package>")
                    }
                    write(packageName, manifest.toByteArray())
                    generated.values.forEach { write(it.path, it.html!!.toByteArray()) }
                }
                for (part in archive.entries()) {
                    checkActive()
                    if (part.isDirectory || part.name in generated || part.name == "mimetype" ||
                        (needsReadingPackage && part.name == "META-INF/container.xml")) continue
                    if (wordImages != null && part.name !in wordImages) continue
                    val bytes = readerImage(part.name, readPart(archive, part.name))
                    write(part.name, resources?.rewriteLocal(part.name, bytes, checkActive) ?: bytes)
                }
                resources?.writeDownloaded(checkActive) { path, bytes -> write(path, readerImage(path, bytes)) }
            }
            val built = if (file == null) ReadingPackage.InMemory(checkNotNull(buffer).toByteArray())
                else ReadingPackage.OnDisk(file)
            (prepared as? ReadingPackage.OnDisk)?.file?.delete()
            prepared = built
            preparedRevision = revision
            return built
        } catch (error: Throwable) {
            file?.delete()
            throw error
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        epubResources?.clear()
        try { archive.close() } finally {
            (prepared as? ReadingPackage.OnDisk)?.file?.delete()
            prepared = null
        }
    }

    companion object {
        const val MAX_FILE_BYTES = 256L * 1024 * 1024
        private const val MAX_PART_BYTES = 24L * 1024 * 1024
        private const val MAX_EXPANDED_BYTES = 384L * 1024 * 1024
        private const val MAX_PREVIEW_CHARS = 16 * 1024 * 1024
        private const val MAX_PARTS = 20_000

        fun open(file: File, extension: String): ReadingDocument = open(ViewerInput.borrowed(file), extension)

        fun open(source: ViewerInput, extension: String): ReadingDocument {
            val archive = ZipFile(source.file)
            try {
                source.checkUnchanged()
                require(archive.size() <= MAX_PARTS) { "This document contains too many parts to preview." }
                var expanded = 0L
                val names = HashSet<String>()
                val entries = archive.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    require(names.add(entry.name)) { "This document has duplicate package parts." }
                    require(entry.size >= 0 && entry.size <= MAX_PART_BYTES) {
                        "A part of this document is too large to preview."
                    }
                    expanded += entry.size
                    require(expanded <= MAX_EXPANDED_BYTES) { "This document is too large to preview." }
                }
                val format = extension.lowercase().ifBlank {
                    when {
                        archive.getEntry("META-INF/container.xml") != null -> "epub"
                        archive.getEntry("word/document.xml") != null -> "docx"
                        archive.getEntry("ppt/presentation.xml") != null -> "pptx"
                        else -> ""
                    }
                }
                return when (format) {
                    "epub" -> epub(source, archive)
                    "docx" -> word(source, archive)
                    "pptx" -> presentation(source, archive)
                    else -> error("This document format is not supported by the built-in reader.")
                }
            } catch (failure: Throwable) {
                archive.close()
                throw failure
            }
        }

        private fun epub(source: ViewerInput, zip: ZipFile): ReadingDocument {
            val container = xml(zip, "META-INF/container.xml")
            val packageName = container.descendants("rootfile").firstOrNull()?.attr("full-path")
                ?.let { packagePath("", it) } ?: error("The EPUB has no readable package document.")
            val opf = xml(zip, packageName)
            val manifest = opf.descendants("manifest").firstOrNull()?.children("item").orEmpty()
                .associateBy { it.attr("id") }
            var needsPackage = opf.attr("version").isEmpty()
            val sections = opf.descendants("spine").firstOrNull()?.children("itemref").orEmpty()
                .mapIndexed { index, ref ->
                    var item = manifest[ref.attr("idref")] ?: error("An EPUB chapter is missing from its manifest.")
                    val visited = mutableSetOf<String>()
                    while (item.attr("media-type") !in setOf("application/xhtml+xml", "text/html", "image/svg+xml")) {
                        needsPackage = true
                        require(visited.add(item.attr("id"))) { "The EPUB contains a cyclic chapter fallback." }
                        item = manifest[item.attr("fallback")] ?: error("This EPUB uses an unsupported chapter format.")
                    }
                    val path = packagePath(packageName, item.attr("href"))
                        ?: error("The EPUB references a chapter outside the book.")
                    require(zip.getEntry(path) != null) { "An EPUB chapter is missing: $path" }
                    Section("Chapter ${index + 1}", path)
                }
            require(sections.isNotEmpty()) { "The EPUB has no chapters." }
            if (zip.getEntry("META-INF/encryption.xml") != null) {
                val methods = xml(zip, "META-INF/encryption.xml").descendants("EncryptionMethod")
                require(methods.all { it.attr("Algorithm") in setOf(
                    "http://www.idpf.org/2008/embedding", "http://ns.adobe.com/pdf/enc#RC",
                ) }) { "This EPUB is protected by DRM. Open it in the app that unlocks this book." }
            }
            val labels = mutableMapOf<String, String>()
            manifest.values.firstOrNull { "nav" in it.attr("properties").split(' ') }?.let { nav ->
                packagePath(packageName, nav.attr("href"))?.let { path ->
                    runCatching { xml(zip, path) }.getOrNull()?.descendants("a")?.forEach { link ->
                        packagePath(path, link.attr("href"))?.let { target ->
                            labels.putIfAbsent(target, link.textContent.trim())
                        }
                    }
                }
            }
            manifest.values.firstOrNull { it.attr("media-type") == "application/x-dtbncx+xml" }?.let { ncx ->
                packagePath(packageName, ncx.attr("href"))?.let { path ->
                    runCatching { xml(zip, path) }.getOrNull()?.descendants("navPoint")?.forEach { point ->
                        val href = point.children("content").firstOrNull()?.attr("src").orEmpty()
                        val label = point.children("navLabel").firstOrNull()?.textContent?.trim().orEmpty()
                        packagePath(path, href)?.let { labels.putIfAbsent(it, label) }
                    }
                }
            }
            return ReadingDocument(source, zip, sections.map { it.copy(title = labels[it.path]?.takeIf(String::isNotBlank) ?: it.title) }, null, needsPackage,
                convertImages = zip.entries().asSequence().any { usesPlatformDecoder(it.name) },
                epubResources = EpubResources(zip, manifest.values.mapNotNull { item ->
                    packagePath(packageName, item.attr("href"))?.let { it to item.attr("media-type") }
                }.toMap()))
        }

        private fun word(source: ViewerInput, zip: ZipFile): ReadingDocument {
            val main = mainPart(zip, "word/document.xml")
            val document = xml(zip, main)
            val relationships = relationships(zip, main)
            val body = document.descendants("body").firstOrNull() ?: error("The Word document has no body.")
            val content = wordBlocks(body, relationships)
            val html = htmlPage("Word document", content)
            require(html.length <= MAX_PREVIEW_CHARS) { "This document is too large to preview." }
            val imageIds = document.descendants("blip").map { it.attr("embed") } + document.descendants("imagedata").map { it.attr("id") }
            return ReadingDocument(source, zip, listOf(Section("Document", "__luna_document.html", html)),
                "Reading preview · Complex page layout, tracked changes, charts and embedded objects may differ.", needsReadingPackage = true,
                wordImages = imageIds.mapNotNull(relationships::get).toSet())
        }

        private fun wordBlocks(parent: Element, rels: Map<String, String>): String = buildString {
            for (child in parent.children()) when (child.tag()) {
                "p" -> {
                    val properties = child.children("pPr").firstOrNull()
                    val style = properties?.children("pStyle")?.firstOrNull()?.attr("val").orEmpty()
                    val heading = Regex("(?i)heading([1-6])").matchEntire(style)?.groupValues?.get(1)
                    val tag = if (heading != null) "h$heading" else "p"
                    val align = properties?.children("jc")?.firstOrNull()?.attr("val")
                    val css = when (align) { "center", "right" -> "text-align:$align;"; "both" -> "text-align:justify;"; else -> "" }
                    append("<$tag style=\"$css\">")
                    if (properties?.children("numPr")?.isNotEmpty() == true) append("<span>• </span>")
                    append(wordInline(child, rels)).append("</$tag>")
                }
                "tbl" -> {
                    append("<table>")
                    for (row in child.children("tr")) {
                        append("<tr>")
                        for (cell in row.children("tc")) {
                            val span = cell.children("tcPr").firstOrNull()?.children("gridSpan")?.firstOrNull()
                                ?.attr("val")?.toIntOrNull()?.coerceIn(1, 100) ?: 1
                            append("<td colspan=\"$span\">").append(wordBlocks(cell, rels)).append("</td>")
                        }
                        append("</tr>")
                    }
                    append("</table>")
                }
                "sdt" -> child.children("sdtContent").firstOrNull()?.let { append(wordBlocks(it, rels)) }
            }
        }

        private fun wordInline(parent: Element, rels: Map<String, String>): String = buildString {
            for (child in parent.children()) when (child.tag()) {
                "r" -> {
                    val properties = child.children("rPr").firstOrNull()
                    val css = buildString {
                        if (properties?.enabled("b") == true) append("font-weight:bold;")
                        if (properties?.enabled("i") == true) append("font-style:italic;")
                        if (properties?.enabled("u") == true) append("text-decoration:underline;")
                        if (properties?.enabled("strike") == true) append("text-decoration:line-through;")
                        properties?.children("sz")?.firstOrNull()?.attr("val")?.toIntOrNull()
                            ?.takeIf { it in 8..192 }?.let { append("font-size:${it / 2.0}pt;") }
                        properties?.children("color")?.firstOrNull()?.attr("val")?.takeIf(::isColor)
                            ?.let { append("color:#$it;") }
                    }
                    append("<span style=\"$css\">").append(wordInline(child, rels)).append("</span>")
                }
                "t" -> append(escapeHtml(child.textContent))
                "tab" -> append("&emsp;")
                "br", "cr" -> append("<br>")
                "drawing", "pict" -> {
                    val image = child.descendants("blip").firstOrNull()?.attr("embed")
                        ?: child.descendants("imagedata").firstOrNull()?.attr("id")
                    rels[image]?.let { append("<img alt=\"Document image\" src=\"").append(escapeHtml(resourceUrl(it))).append("\">") }
                }
                "hyperlink", "smartTag", "sdtContent", "ins" -> append(wordInline(child, rels))
                "sdt" -> child.children("sdtContent").firstOrNull()?.let { append(wordInline(it, rels)) }
            }
        }

        private fun presentation(source: ViewerInput, zip: ZipFile): ReadingDocument {
            val main = mainPart(zip, "ppt/presentation.xml")
            val presentation = xml(zip, main)
            val rels = relationships(zip, main)
            val size = presentation.descendants("sldSz").firstOrNull()
            val width = size?.attr("cx")?.toDoubleOrNull()?.takeIf { it > 0 } ?: 9144000.0
            val height = size?.attr("cy")?.toDoubleOrNull()?.takeIf { it > 0 } ?: 6858000.0
            var previewChars = 0L
            val sections = presentation.descendants("sldIdLst").firstOrNull()?.children("sldId").orEmpty()
                .mapIndexed { index, id ->
                    val relation = (0 until id.attributes.length).map { id.attributes.item(it) }
                        .firstOrNull { it.localName == "id" && !it.prefix.isNullOrEmpty() }?.nodeValue.orEmpty()
                    val path = rels[relation] ?: error("A slide is missing from the presentation.")
                    val slide = xml(zip, path)
                    val slideRels = relationships(zip, path)
                    val shapes = slide.descendants("spTree").firstOrNull()?.children().orEmpty()
                    val scale = 960.0 / width
                    fun units(value: Double): Float = (value * scale).toFloat().also {
                        require(it.isFinite() && it in -1_000_000f..1_000_000f) { "This slide has unsupported dimensions." }
                    }
                    val background = slide.descendants("bgPr").firstOrNull()?.children("solidFill")?.firstOrNull()
                        ?.children("srgbClr")?.firstOrNull()?.attr("val")?.takeIf(::isColor)?.toInt(16) ?: 0xffffff
                    var fallbackY = 0.0
                    val items = shapes.mapNotNull { shape ->
                        if (shape.tag() !in setOf("sp", "pic", "graphicFrame")) return@mapNotNull null
                        val transform = shape.descendants("xfrm").firstOrNull()
                        val off = transform?.children("off")?.firstOrNull()
                        val extent = transform?.children("ext")?.firstOrNull()
                        val x = off?.attr("x")?.toDoubleOrNull() ?: (width * .05)
                        val y = off?.attr("y")?.toDoubleOrNull() ?: fallbackY
                        val w = extent?.attr("cx")?.toDoubleOrNull()?.takeIf { it > 0 } ?: (width * .9)
                        val h = extent?.attr("cy")?.toDoubleOrNull()?.takeIf { it > 0 } ?: (height * .25)
                        fallbackY = y + h
                        val fill = shape.children("spPr").firstOrNull()?.children("solidFill")?.firstOrNull()
                            ?.children("srgbClr")?.firstOrNull()?.attr("val")?.takeIf(::isColor)?.toInt(16)
                        val image = slideRels[shape.descendants("blip").firstOrNull()?.attr("embed")]
                        val html = when (shape.tag()) {
                            "pic" -> null
                            "graphicFrame" -> buildString {
                                append("<table>")
                                shape.descendants("tr").forEach { row ->
                                    append("<tr>")
                                    row.children("tc").forEach { cell -> append("<td>").append(slideText(cell)).append("</td>") }
                                    append("</tr>")
                                }
                                append("</table>")
                            }
                            else -> slideText(shape)
                        }
                        previewChars += (html?.length ?: 0) + 64
                        require(previewChars <= MAX_PREVIEW_CHARS) { "This presentation is too large to preview." }
                        Shape(units(x), units(y), units(w), units(h), fill, html, image)
                    }
                    val title = slide.descendants("t").firstOrNull()?.textContent?.trim()?.take(80)
                        ?.takeIf(String::isNotBlank) ?: "Slide ${index + 1}"
                    Section("${index + 1}. $title", path, slide = Slide(960f, units(height).coerceAtLeast(1f), background, items))
                }
            require(sections.isNotEmpty()) { "The presentation has no slides." }
            return ReadingDocument(source, zip, sections,
                "Slide preview · Fonts, themes, diagrams and complex layouts may differ. Animations and embedded media are not played.")
        }

        private fun slideText(shape: Element): String = buildString {
            shape.descendants("p").forEach { paragraph ->
                val align = paragraph.children("pPr").firstOrNull()?.attr("algn")
                append("<p style=\"margin:0 0 .3em;text-align:${when (align) { "ctr" -> "center"; "r" -> "right"; else -> "left" }}\">")
                for (part in paragraph.children()) when (part.tag()) {
                    "r", "fld" -> {
                        val props = part.children("rPr").firstOrNull()
                        val css = buildString {
                            props?.attr("sz")?.toIntOrNull()?.takeIf { it in 100..40_000 }
                                ?.let { append("font-size:${it / 100.0 * 96 / 72}px;") }
                            if (props?.attr("b") in setOf("1", "true")) append("font-weight:bold;")
                            if (props?.attr("i") in setOf("1", "true")) append("font-style:italic;")
                            props?.children("solidFill")?.firstOrNull()?.children("srgbClr")?.firstOrNull()
                                ?.attr("val")?.takeIf(::isColor)?.let { append("color:#$it;") }
                        }
                        append("<span style=\"$css\">")
                        part.children("t").forEach { append(escapeHtml(it.textContent)) }
                        append("</span>")
                    }
                    "br" -> append("<br>")
                }
                append("</p>")
            }
        }

        private fun mainPart(zip: ZipFile, fallback: String): String =
            if (zip.getEntry("_rels/.rels") == null) fallback else {
                val root = xml(zip, "_rels/.rels")
                root.descendants("Relationship").firstOrNull { it.attr("Type").endsWith("/officeDocument") }
                    ?.takeUnless { it.attr("TargetMode").equals("External", true) }
                    ?.attr("Target")?.let { packagePath("", it) } ?: fallback
            }

        private fun relationships(zip: ZipFile, part: String): Map<String, String> {
            val directory = part.substringBeforeLast('/', "")
            val relPath = (if (directory.isEmpty()) "" else "$directory/") + "_rels/${part.substringAfterLast('/')}.rels"
            if (zip.getEntry(relPath) == null) return emptyMap()
            return xml(zip, relPath).descendants("Relationship")
                .filterNot { it.attr("TargetMode").equals("External", true) }
                .mapNotNull { rel -> packagePath(part, rel.attr("Target"))?.let { rel.attr("Id") to it } }.toMap()
        }

        private fun usesPlatformDecoder(path: String): Boolean = when (path.substringAfterLast('.').lowercase()) {
            "webp", "avif", "heic", "heif" -> true
            else -> false
        }

        private fun readerImage(path: String, bytes: ByteArray): ByteArray {
            if (!usesPlatformDecoder(path)) return bytes
            val sizing = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, sizing)
            if (sizing.outWidth <= 0 || sizing.outHeight <= 0) return bytes
            var sample = 1
            while (maxOf(sizing.outWidth, sizing.outHeight) / sample > 8192 ||
                (sizing.outWidth / sample).coerceAtLeast(1).toLong() * (sizing.outHeight / sample).coerceAtLeast(1) > 4_000_000L) {
                sample *= 2
            }
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return bytes
            return try {
                ByteArrayOutputStream().use { buffer ->
                    if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer)) buffer.toByteArray() else bytes
                }
            } finally { bitmap.recycle() }
        }

        internal fun readPart(zip: ZipFile, path: String): ByteArray {
            val part = zip.getEntry(path) ?: error("A required document part is missing: $path")
            require(part.size in 0..MAX_PART_BYTES) { "A document part is too large to preview." }
            return zip.getInputStream(part).use { stream ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    require(output.size().toLong() + count <= MAX_PART_BYTES) { "A document part is too large to preview." }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        }

        internal fun xmlBytes(root: Element): ByteArray {
            val output = object : ByteArrayOutputStream() {
                override fun write(value: Int) {
                    require(count < MAX_PART_BYTES) { "A document part is too large to preview." }
                    super.write(value)
                }
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    require(count.toLong() + length <= MAX_PART_BYTES) { "A document part is too large to preview." }
                    super.write(bytes, offset, length)
                }
            }
            TransformerFactory.newInstance().newTransformer().transform(DOMSource(root), StreamResult(output))
            return output.toByteArray()
        }

        private fun xml(zip: ZipFile, path: String): Element {
            require((zip.getEntry(path)?.size ?: 0) <= 8L * 1024 * 1024) { "This document is too complex to preview." }
            return xml(readPart(zip, path)) ?: error("A document part is empty: $path")
        }

        internal fun xml(bytes: ByteArray, relaxed: Boolean = false): Element? {
            require(bytes.size <= 8 * 1024 * 1024) { "This document is too complex to preview." }
            // Android's DOM parser has no depth or entity limits, so build the DOM from a bounded
            // pull parser. DOCDECL processing is off; a plain EPUB DOCTYPE is still accepted.
            val parser = XmlPullParserFactory.newInstance().newPullParser().apply {
                if (relaxed) setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true)
                setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
                setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
                setInput(bytes.inputStream(), null)
            }
            val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument()
            val stack = mutableListOf<Element>()
            var count = 0
            while (true) {
                val event = parser.nextToken()
                if (event == XmlPullParser.END_DOCUMENT) break
                require(++count <= 200_000) { "This document is too complex to preview." }
                when (event) {
                    XmlPullParser.START_TAG -> {
                        require(stack.size < 100) { "This document is too complex to preview." }
                        count += parser.attributeCount
                        require(count <= 200_000) { "This document is too complex to preview." }
                        val name = parser.prefix?.takeIf(String::isNotEmpty)?.let { "$it:${parser.name}" } ?: parser.name
                        val element = document.createElementNS(parser.namespace?.takeIf(String::isNotEmpty), name)
                        for (index in 0 until parser.attributeCount) {
                            val local = parser.getAttributeName(index)
                            val attr = parser.getAttributePrefix(index)?.takeIf(String::isNotEmpty)?.let { "$it:$local" } ?: local
                            element.setAttributeNS(parser.getAttributeNamespace(index)?.takeIf(String::isNotEmpty),
                                attr, parser.getAttributeValue(index))
                        }
                        if (stack.isEmpty()) document.appendChild(element) else stack.last().appendChild(element)
                        stack += element
                    }
                    XmlPullParser.END_TAG -> stack.removeAt(stack.lastIndex)
                    XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF -> {
                        parser.text?.let { text -> stack.lastOrNull()?.appendChild(document.createTextNode(text)) }
                    }
                }
            }
            return document.documentElement
        }
    }
}

/** Resolve an archive URI without permitting traversal above its root or remote resources. */
internal fun packagePath(base: String, reference: String): String? = runCatching {
    if (reference.contains('\\') || reference.contains('\u0000')) return null
    val uri = URI(reference.replace(" ", "%20"))
    if (uri.isAbsolute || uri.rawAuthority != null) return null
    val rawPath = uri.rawPath.orEmpty()
    if (rawPath.isEmpty()) return base.takeIf(String::isNotEmpty)
    val decoded = URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
    if (decoded.contains('\\') || decoded.contains('\u0000')) return null
    val joined = if (decoded.startsWith('/')) decoded.drop(1)
        else base.substringBeforeLast('/', "").let { if (it.isEmpty()) decoded else "$it/$decoded" }
    val components = mutableListOf<String>()
    for (part in joined.split('/')) when (part) {
        "", "." -> Unit
        ".." -> if (components.isEmpty()) return null else components.removeAt(components.lastIndex)
        else -> components += part
    }
    components.joinToString("/").takeIf(String::isNotEmpty)
}.getOrNull()

private fun resourceUrl(path: String): String =
    URI(null, null, "/$path", null).rawPath.removePrefix("/")

private fun Element.tag(): String = localName ?: tagName.substringAfter(':')
private fun Element.attr(name: String): String = (0 until attributes.length).asSequence()
    .map { attributes.item(it) }.firstOrNull { (it.localName ?: it.nodeName.substringAfter(':')) == name }?.nodeValue.orEmpty()
private fun Element.children(name: String? = null): List<Element> = (0 until childNodes.length).mapNotNull {
    (childNodes.item(it) as? Element)?.takeIf { element -> name == null || element.tag() == name }
}
private fun Element.descendants(name: String): List<Element> = buildList {
    if (tag() == name) add(this@descendants)
    val nodes = getElementsByTagNameNS("*", name)
    for (index in 0 until nodes.length) add(nodes.item(index) as Element)
}
private fun Element.enabled(name: String): Boolean = children(name).firstOrNull()?.let {
    it.attr("val") !in setOf("0", "false", "off", "none")
} ?: false
private fun isColor(value: String): Boolean = value.matches(Regex("[0-9A-Fa-f]{6}"))
private fun escapeHtml(value: String): String = value.replace("&", "&amp;").replace("<", "&lt;")
    .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
private fun htmlPage(title: String, body: String): String = """
    <!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
    <title>${escapeHtml(title)}</title><style>
    body{margin:20px;color:#191919;background:#fff;font:18px/1.55 sans-serif;overflow-wrap:break-word}
    body>main{display:block;max-width:100%;margin:auto}main{max-width:55em}
    p{white-space:pre-wrap;min-height:1em}img{max-width:100%;height:auto}table{border-collapse:collapse;max-width:100%}
    td{border:1px solid #bbb;padding:.35em;vertical-align:top}td p{margin:.2em}h1,h2,h3{line-height:1.2}
    </style></head><body><main>$body</main></body></html>
""".trimIndent()
