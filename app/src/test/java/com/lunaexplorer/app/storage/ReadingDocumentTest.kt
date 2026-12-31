package com.lunaexplorer.app.storage

import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import java.io.File
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ReadingDocumentTest {
    @get:Rule val temporary = TemporaryFolder()

    private val scratch by lazy { temporary.newFolder("viewer-cache") }

    private fun ReadingDocument.diskPackage(section: Int = 0): File =
        (readingPackage(section, scratch) {} as ReadingPackage.OnDisk).file

    @Test fun `small document previews are generated in memory without writing beside the original`() {
        val file = archive("word/document.xml" to """<w:document xmlns:w="urn:w"><w:body><w:p><w:r><w:t>Demo</w:t></w:r></w:p></w:body></w:document>""")
        ReadingDocument.open(file, "docx").use { book ->
            val source = book.readingPackage {} as ReadingPackage.InMemory
            assertSame(source, book.readingPackage {})
            assertEquals(listOf(file), temporary.root.listFiles().orEmpty().toList())
            ZipInputStream(source.bytes.inputStream()).use { input ->
                assertTrue(generateSequence { input.nextEntry }.any { it.name == book.sections.single().path })
            }
        }
        assertTrue(file.exists())
    }

    @Test fun `large generated previews require explicit scratch storage and are removed on close`() {
        val file = temporary.newFile("images.docx")
        val image = ByteArray(4 * 1024 * 1024 + 65536).also(java.util.Random(10)::nextBytes)
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("word/document.xml"))
            zip.write("""<document xmlns="urn:w"><body><p><r><drawing><blip embed="pic"/></drawing></r></p></body></document>""".toByteArray())
            zip.putNextEntry(ZipEntry("word/_rels/document.xml.rels"))
            zip.write("""<Relationships xmlns="urn:r"><Relationship Id="pic" Target="media/picture.png"/></Relationships>""".toByteArray())
            zip.putNextEntry(ZipEntry("word/media/picture.png"))
            zip.write(image)
        }
        val preview = ReadingDocument.open(file, "docx").use { book ->
            assertThrows(ReadingPackageTooLarge::class.java) { book.readingPackage {} }
            assertEquals(listOf(file), temporary.root.listFiles().orEmpty().toList())
            book.diskPackage().also {
                assertEquals(scratch, it.parentFile)
                ZipFile(it).use { zip -> assertEquals(image.size.toLong(), zip.getEntry("word/media/picture.png").size) }
            }
        }
        assertFalse(preview.exists())
        assertTrue(file.exists())
    }

    private fun archive(vararg entries: Pair<String, String>): File = temporary.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, value) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(value.toByteArray())
                zip.closeEntry()
            }
        }
    }

    @Test fun `EPUB follows spine order and navigation names rather than ZIP order`() {
        val file = archive(
            "META-INF/container.xml" to """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="Book/content.opf"/></rootfiles></container>""",
            "Book/content.opf" to """<package xmlns="http://www.idpf.org/2007/opf"><manifest>
                <item id="two" href="second.xhtml" media-type="application/xhtml+xml"/>
                <item id="one" href="chapter%201.xhtml" media-type="application/xhtml+xml"/>
                <item id="nav" href="nav.xhtml" properties="nav" media-type="application/xhtml+xml"/>
                </manifest><spine><itemref idref="one"/><itemref idref="two"/></spine></package>""",
            "Book/second.xhtml" to "<html><body>Second</body></html>",
            "Book/chapter 1.xhtml" to "<html><body>First</body></html>",
            "Book/nav.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><body><nav><a href="chapter%201.xhtml#start">The beginning</a><a href="second.xhtml">Afterwards</a></nav></body></html>""",
        )
        ReadingDocument.open(file, "epub").use { book ->
            assertEquals(listOf("Book/chapter 1.xhtml", "Book/second.xhtml"), book.sections.map { it.path })
            assertEquals(listOf("The beginning", "Afterwards"), book.sections.map { it.title })
            ZipFile(book.diskPackage()).use { preview ->
                assertTrue(preview.getInputStream(preview.getEntry("Book/chapter 1.xhtml")).bufferedReader().use { "First" in it.readText() })
            }
        }
    }

    @Test fun `an EPUB replaced during viewing is not silently reopened as a new chapter`() {
        val file = archive(
            "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""",
            "book.opf" to """<package version="3.0"><manifest><item id="one" href="one.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="one"/></spine></package>""",
            "one.xhtml" to "<html><body>Page</body></html>",
        )
        ReadingDocument.open(file, "epub").use { book ->
            assertEquals(file, (book.readingPackage {} as ReadingPackage.OnDisk).file)
            file.appendText("changed")
            val failure = assertThrows(StorageException::class.java) { book.readingPackage {} }
            assertEquals(StorageError.CONFLICT, failure.reason)
        }
        assertTrue(file.exists())
    }

    @Test fun `archive paths keep unicode plus signs and hidden characters but reject escaping the package`() {
        assertEquals("Book/text/chapter one.xhtml", packagePath("Book/package.opf", "text/chapter%20one.xhtml#title"))
        assertEquals("Book/日本語+\u200b.xhtml", packagePath("Book/package.opf", "日本語+\u200b.xhtml"))
        assertEquals("Book/chapter.xhtml", packagePath("Book/chapter.xhtml", "#one"))
        assertEquals("images/pic.png", packagePath("Book/package.opf", "../images/pic.png"))
        assertNull(packagePath("Book/package.opf", "../../outside"))
        assertNull(packagePath("Book/package.opf", "%2e%2e/%2e%2e/outside"))
        assertNull(packagePath("Book/package.opf", "https://example.org/chapter.xhtml"))
        assertNull(packagePath("Book/package.opf", "//example.org/chapter.xhtml"))
        assertNull(packagePath("Book/package.opf", "file:///data/private"))
        assertNull(packagePath("Book/package.opf", "..\\outside"))
    }

    @Test fun `approved EPUB resources are packaged for their chapter and stylesheet dependencies need their own approval`() {
        val stylesheet = "https://books.example/theme?edition=a&size=2"
        val cover = "https://books.example/cover.png"
        val second = "https://other.example/two.png"
        val nested = "https://cdn.example/css/print.css"
        val font = "https://cdn.example/fonts/reading.otf"
        val source = archive(
            "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""",
            "book.opf" to """<package version="3.0"><manifest><item id="a" href="OPS/a.xhtml" media-type="application/xhtml+xml"/>
                <item id="b" href="OPS/b.xhtml" media-type="application/xhtml+xml"/>
                <item id="c" href="OPS/c.xhtml" media-type="application/xhtml+xml"/><item id="d" href="OPS/d.xhtml" media-type="application/xhtml+xml"/></manifest>
                <spine><itemref idref="a"/><itemref idref="b"/><itemref idref="c"/><itemref idref="d"/></spine></package>""",
            "OPS/a.xhtml" to """<html><head><link rel="stylesheet" href="../theme/local.css"/></head><body>
                <img src="$cover#detail"/><a href="https://link.example/">Link</a><script src="https://script.example/"/>
                </body></html>""",
            "OPS/b.xhtml" to """<html><body><img src="$second"/><img src="$cover"/></body></html>""",
            "OPS/c.xhtml" to """<html><head><link rel="stylesheet" href="plain.css"/></head><body>Local chapter</body></html>""",
            "OPS/d.xhtml" to (1..4097).joinToString("", "<html><body>", "</body></html>") { """<img src="https://example.org/$it"/>""" },
            "OPS/plain.css" to "p {color:navy}",
            "theme/local.css" to """/* url(https://comment.example/) */ @import "$stylesheet";
                p::before {content:'url(https://text.example/)'}""",
        )
        val book = ReadingDocument.open(source, "epub")
        val prepared = book.use {
            assertEquals(setOf(stylesheet, cover), book.externalResources(0) {})
            assertEquals(source, book.diskPackage())
            book.addExternalResource(cover, byteArrayOf(1, 2, 3)) {}
            book.addExternalResource(stylesheet, """@import url('print.css'); @font-face{font-family:Reader;src:url(../fonts/reading.otf)}""".toByteArray(),
                "https://cdn.example/css/theme.css") {}
            assertEquals(setOf(nested, font), book.externalResources(0) {})
            book.addExternalResource(nested, "p {color:red}".toByteArray()) {}
            book.addExternalResource(font, byteArrayOf(4, 5, 6)) {}
            assertTrue(book.externalResources(0) {}.isEmpty())
            val firstPackage = book.diskPackage()
            assertEquals(scratch, firstPackage.parentFile)
            assertTrue(firstPackage.setLastModified(1000L))
            assertTrue(book.externalResources(2) {}.isEmpty())
            assertEquals(1000L, book.diskPackage(2).lastModified())
            assertThrows(IllegalArgumentException::class.java) { book.externalResources(3) {} }
            assertEquals(1000L, book.diskPackage(3).lastModified())
            assertEquals(setOf(second), book.externalResources(1) {})
            book.diskPackage(1).also { file ->
                ZipFile(file).use { zip ->
                    fun part(path: String) = zip.getInputStream(zip.getEntry(path)).use { it.readBytes() }
                    val chapter = part("OPS/a.xhtml").decodeToString()
                    val ref = Regex("""src="([^"]+)#detail"""").find(chapter)!!.groupValues[1]
                    assertArrayEquals(byteArrayOf(1, 2, 3), part(packagePath("OPS/a.xhtml", ref)!!))
                    assertTrue("https://link.example/" in chapter)
                    assertTrue(second in part("OPS/b.xhtml").decodeToString())
                    assertFalse(cover in part("OPS/b.xhtml").decodeToString())
                    val localStyle = part("theme/local.css").decodeToString()
                    assertTrue("p {color:red}" in localStyle)
                    val fontRef = Regex("""src:url\(([^)]+)\)""").find(localStyle)!!.groupValues[1]
                    assertArrayEquals(byteArrayOf(4, 5, 6), part(packagePath("theme/local.css", fontRef)!!))
                }
            }
        }
        assertFalse(prepared.exists())
        assertThrows(IllegalStateException::class.java) { book.diskPackage() }
    }

    @Test fun `cyclic and repeated stylesheet imports keep the approved chapter readable`() {
        val external = "https://book.example/css/main.css"
        val child = "https://book.example/css/styled.css"
        val source = archive(
            "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""",
            "book.opf" to """<package version="3.0"><manifest><item id="c" href="c.xhtml" media-type="application/xhtml+xml"/></manifest>
                <spine><itemref idref="c"/></spine></package>""",
            "c.xhtml" to """<html><head><link rel="stylesheet" href="$external"/></head><body>Chapter text</body></html>""",
        )
        ReadingDocument.open(source, "epub").use { book ->
            assertEquals(setOf(external), book.externalResources(0) {})
            book.addExternalResource(external, """@import "styled.css";""".repeat(300).toByteArray()) {}
            assertEquals(setOf(child), book.externalResources(0) {})
            book.addExternalResource(child, """@import "main.css"; .highlight{color:red}""".toByteArray()) {}
            ZipFile(book.diskPackage()).use { zip ->
                val chapter = zip.getInputStream(zip.getEntry("c.xhtml")).bufferedReader().use { it.readText() }
                assertTrue("Chapter text" in chapter)
                val href = Regex("""href="([^"]+)"""").find(chapter)!!.groupValues[1]
                val css = zip.getInputStream(zip.getEntry(packagePath("c.xhtml", href))).bufferedReader().use { it.readText() }
                val copies = Regex("\\.highlight").findAll(css).count()
                assertTrue(copies in 1 until 300)
            }
        }
    }

    @Test fun `DOCX preserves headings styled escaped text tables and embedded images`() {
        val file = archive(
            "word/document.xml" to """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><w:body>
                <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>Heading</w:t></w:r></w:p>
                <w:p><w:r><w:rPr><w:b/><w:i/></w:rPr><w:t>&lt;script&gt; &amp; content</w:t></w:r><w:r><w:drawing><a:blip r:embed="image1"/></w:drawing></w:r></w:p>
                <w:tbl><w:tr><w:tc><w:p><w:r><w:t>Cell text</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
                </w:body></w:document>""",
            "word/_rels/document.xml.rels" to """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="image1" Target="media/picture.png" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image"/></Relationships>""",
            "word/media/picture.png" to "test-image",
        )
        ReadingDocument.open(file, "docx").use { book ->
            val html = book.sections.single().html!!
            assertTrue(html.contains("<h1"))
            assertTrue(html.contains("font-weight:bold;font-style:italic;"))
            assertTrue(html.contains("&lt;script&gt; &amp; content"))
            assertFalse(html.contains("<script>"))
            assertTrue(html.contains("<table><tr><td"))
            assertTrue(html.contains("Cell text"))
            assertTrue(html.contains("src=\"word/media/picture.png\""))
            ZipFile(book.diskPackage()).use { preview ->
                assertNotNull(preview.getEntry(book.sections.single().path))
                assertNotNull(preview.getEntry("word/media/picture.png"))
                assertNull(preview.getEntry("word/document.xml"))
            }
            assertNotNull(book.notice)
        }
    }

    @Test fun `PPTX respects presentation relationship order and slide positions`() {
        fun slide(text: String) = """<p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><p:cSld><p:spTree><p:sp><p:spPr><a:xfrm><a:off x="100" y="200"/><a:ext cx="5000" cy="3000"/></a:xfrm></p:spPr><p:txBody><a:p><a:r><a:t>$text</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>"""
        val file = archive(
            "ppt/presentation.xml" to """<p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><p:sldIdLst><p:sldId id="256" r:id="rSecond"/><p:sldId id="257" r:id="rFirst"/></p:sldIdLst><p:sldSz cx="9144000" cy="6858000"/></p:presentation>""",
            "ppt/_rels/presentation.xml.rels" to """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rFirst" Target="slides/slide1.xml"/><Relationship Id="rSecond" Target="slides/slide2.xml"/></Relationships>""",
            "ppt/slides/slide1.xml" to slide("Later slide"),
            "ppt/slides/slide2.xml" to slide("First slide"),
        )
        ReadingDocument.open(file, "pptx").use { book ->
            assertEquals(listOf("1. First slide", "2. Later slide"), book.sections.map { it.title })
            val slide = book.sections.first().slide!!
            val first = slide.shapes.single()
            assertEquals(100f / 9144000 * slide.width, first.x, .0001f)
            assertEquals(200f / 6858000 * slide.height, first.y, .0001f)
            assertEquals(5000f / 9144000 * slide.width, first.width, .0001f)
            assertEquals(3000f / 6858000 * slide.height, first.height, .0001f)
            assertTrue(first.html!!.contains("First slide"))
        }
    }

    @Test fun `external relationships do not become document image requests`() {
        val file = archive(
            "word/document.xml" to """<w:document xmlns:w="urn:w" xmlns:a="urn:a" xmlns:r="urn:r"><w:body><w:p><w:r><w:drawing><a:blip r:embed="remote"/></w:drawing></w:r></w:p></w:body></w:document>""",
            "word/_rels/document.xml.rels" to """<Relationships xmlns="urn:r"><Relationship Id="remote" Target="https://example.org/tracking.png" TargetMode="External"/></Relationships>""",
        )
        ReadingDocument.open(file, "docx").use { assertFalse(it.sections.single().html!!.contains("tracking.png")) }
    }

    @Test fun `XML entity cannot expose a local file`() {
        val secret = temporary.newFile().apply { writeText("LOCAL-SECRET-CONTENT") }
        val file = archive("word/document.xml" to """<!DOCTYPE document [<!ENTITY leak SYSTEM "${secret.toURI()}">]><w:document xmlns:w="urn:w"><w:body><w:p><w:r><w:t>&leak;</w:t></w:r></w:p></w:body></w:document>""")
        ReadingDocument.open(file, "docx").use { assertFalse(it.sections.single().html!!.contains("LOCAL-SECRET-CONTENT")) }
    }

    @Test fun `EPUB remote spine entries fail clearly instead of loading the network`() {
        val file = archive(
            "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""",
            "book.opf" to """<package><manifest><item id="one" href="https://example.org/book.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="one"/></spine></package>""",
        )
        val failure = runCatching { ReadingDocument.open(file, "epub") }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure!!.message.orEmpty().contains("outside the book"))
    }

    @Test fun `oversized decompressed parts are rejected before reading`() {
        val file = temporary.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("word/document.xml"))
            val block = ByteArray(1024 * 1024)
            repeat(25) { zip.write(block) }
            zip.closeEntry()
        }
        val failure = runCatching { ReadingDocument.open(file, "docx") }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure!!.message.orEmpty().contains("too large"))
    }

    @Test fun `excessive XML nesting is rejected before building a recursive DOM`() {
        val file = archive("word/document.xml" to "<document>" + "<body>".repeat(150) + "</body>".repeat(150) + "</document>")
        val failure = runCatching { ReadingDocument.open(file, "docx") }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure!!.message.orEmpty().contains("too complex"))
    }
}
