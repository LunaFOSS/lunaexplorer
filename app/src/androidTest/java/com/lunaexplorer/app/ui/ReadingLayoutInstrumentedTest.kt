package com.lunaexplorer.app.ui

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lunaexplorer.app.model.PdfDirection
import com.lunaexplorer.app.model.PdfPageLayout
import com.lunaexplorer.app.storage.DocumentResourceResult
import com.lunaexplorer.app.storage.ReadingDocument
import com.lunaexplorer.app.storage.ReadingPackage
import com.lunaexplorer.core.RichTextFormat
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReadingLayoutInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun markdownRendersGfmOffline() = withoutRemoteRequests { origin ->
        val bytes = """
            # Markdown sample

            | Language | Greeting |
            | -------- | -------- |
            | English  | Hello    |

            **Styled** text.

            ![External]($origin/picture.png)
        """.trimIndent().toByteArray()
        ReadingLayout.open(bytes, "text/markdown", 360, 640, 100) {}.use { layout ->
            val frame = layout.readPage(0, 360)
            try {
                assertTrue(frame.text.contains("Markdown sample"))
                assertTrue(frame.text.contains("Language"))
                assertTrue(frame.text.contains("Styled text."))
                assertFalse(frame.text.contains("# Markdown sample"))
                assertFalse(frame.text.contains("**Styled**"))
            } finally {
                frame.bitmap.recycle()
            }
        }
    }

    @Test fun wideMarkdownTableRendersItsRightmostCells() {
        val bytes = """
            | Material scope | Pairs | Median absolute difference | Within 3 percentage points | Median local runs |
            |---|---:|---:|---:|---:|
            | Main free quests, including Ordeal Call | 561 | 0.24 pp | 95.9% | 2,782 |
        """.trimIndent().toByteArray()
        ReadingLayout.open(bytes, "text/markdown", 300, 640, 100) {}.use { layout ->
            val frame = layout.readPage(0, 300)
            try {
                assertTrue(frame.bitmap.width > 300)
                assertTrue(frame.text.contains("runs"))
                assertTrue(frame.text.contains("2,782"))
                assertTrue((300 until frame.bitmap.width).any { x ->
                    (0 until frame.bitmap.height).any { y ->
                        val pixel = frame.bitmap.getPixel(x, y)
                        Color.alpha(pixel) > 128 && Color.red(pixel) < 128 && Color.green(pixel) < 128 && Color.blue(pixel) < 128
                    }
                })
            } finally {
                frame.bitmap.recycle()
            }
        }
    }

    @Test fun richTextDocumentRendersConvertedTextAndColor() {
        val bytes = RichTextFormat.toHtml(
            """{\rtf1\ansi{\colortbl;\red17\green85\blue221;}\cf1\fs48 RTF sample\par}""".toByteArray())
        ReadingLayout.open(bytes, "text/html", 360, 640, 100) {}.use { layout ->
            val frame = layout.readPage(0, 360)
            try {
                assertTrue(frame.text.contains("RTF sample"))
                assertTrue(frame.bitmap.containsColor(0xff1155dd.toInt()))
            } finally {
                frame.bitmap.recycle()
            }
        }
    }

    @Test fun epubLoadsExternalContentOnlyAfterApprovalForThisOpening() {
        val css = "https://styles.example/reading.css"
        val image = "https://pictures.example/cover.png"
        val skipped = "https://pictures.example/portrait.png"
        val calls = CopyOnWriteArrayList<String>()
        val parts = mapOf(
            "mimetype" to "application/epub+zip".toByteArray(),
            "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""".toByteArray(),
            "book.opf" to """<package version="3.0"><metadata/><manifest><item id="ch" href="chapter.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="ch"/></spine></package>""".toByteArray(),
            "chapter.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><head><link rel="stylesheet" href="$css"/></head><body>
                <h1>Consent sample</h1><p class="offline">Offline marker</p><img src="$image" width="36" height="36"/><img src="$skipped"/></body></html>""".toByteArray(),
        )
        archiveFile("epub", parts) { file ->
            val opened = mutableStateOf<ReadingDocument?>(null)
            compose.setContent {
                MaterialTheme {
                    opened.value?.let { book ->
                        ReadingPages(book, Modifier.size(300.dp, 440.dp).testTag("reader")) { url, approved ->
                            check(url in approved)
                            calls.add(url)
                            val bytes = when (url) {
                                css -> ".offline{display:none}h1{color:#1155dd}".toByteArray()
                                image -> picture()
                                else -> error("Unexpected resource")
                            }
                            DocumentResourceResult.Downloaded(url, bytes)
                        }
                    }
                }
            }
            fun waitForText(label: String) {
                compose.waitUntil(10_000) { compose.onAllNodesWithText(label, substring = true).fetchSemanticsNodes().isNotEmpty() }
            }
            ReadingDocument.open(file, "epub").use { book ->
                compose.runOnIdle { opened.value = book }
                waitForText("Load external content?")
                compose.onNodeWithText(css).assertExists()
                compose.onNodeWithText(image).assertExists()
                assertTrue(calls.isEmpty())
                compose.onNodeWithText("Keep offline").performClick()
                waitForText("Offline marker")
                assertTrue(calls.isEmpty())
                compose.onNodeWithContentDescription("External content").performClick()
                compose.onNodeWithText(skipped).performClick()
                compose.onNodeWithText("Load selected").performClick()
                compose.waitUntil(10_000) {
                    calls.size == 2 && compose.onAllNodesWithText("Consent", substring = true).fetchSemanticsNodes().isNotEmpty() &&
                        compose.onAllNodesWithText("Offline marker", substring = true).fetchSemanticsNodes().isEmpty()
                }
                assertEquals(setOf(css, image), calls.toSet())
                val bitmap = compose.onNodeWithTag("reader").captureToImage().asAndroidBitmap()
                assertTrue("Approved image is visible", bitmap.containsColor(0xfff80c14.toInt()))
                assertTrue("Approved stylesheet colors the heading", bitmap.containsColor(0xff1155dd.toInt()))
                compose.runOnIdle { opened.value = null }
                compose.waitForIdle()
            }
            ReadingDocument.open(file, "epub").use { book ->
                compose.runOnIdle { opened.value = book }
                waitForText("Load external content?")
                compose.onNodeWithText("Keep offline").performClick()
                waitForText("Offline marker")
                assertEquals(2, calls.size)
                compose.runOnIdle { opened.value = null }
                compose.waitForIdle()
            }
        }
    }

    @Test fun epubUsesPackagedCssAndImagesAndFollowsOnlyInternalLinks() = withoutRemoteRequests { origin ->
        val first = """<html xmlns="http://www.w3.org/1999/xhtml"><head><link rel="stylesheet" type="text/css" href="theme.css"/>
            <link rel="stylesheet" type="text/css" href="$origin/remote.css"/></head>
            <body><p class="headline">Local headline</p><img src="picture.png" width="40" height="40"/>
            <img src="$origin/remote.png" height="20" width="20"/><p><a href="two.xhtml#here">Next</a></p><p><a href="https://luna.invalid/">Outside</a></p></body></html>"""
        val font = File("/system/fonts/Roboto-Regular.ttf")
        val resources = mutableMapOf(
            "mimetype" to "application/epub+zip".toByteArray(),
            "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""".toByteArray(),
            "book.opf" to """<package version="3.0"><metadata/><manifest>
                <item id="one" href="OPS/one.xhtml" media-type="application/xhtml+xml"/>
                <item id="two" href="OPS/two.xhtml" media-type="application/xhtml+xml"/>
                </manifest><spine><itemref idref="one"/><itemref idref="two"/></spine></package>""".toByteArray(),
            "OPS/one.xhtml" to first.toByteArray(),
            "OPS/two.xhtml" to """<html><body><p id="here">Destination</p></body></html>""".toByteArray(),
            "OPS/picture.png" to picture(),
            "OPS/theme.css" to """@font-face{font-family:local;src:url(local.ttf)}.headline{font:20pt local,sans-serif;color:#1155dd}""".toByteArray(),
        )
        if (font.isFile) resources["OPS/local.ttf"] = font.readBytes()
        archive("epub", resources) { book ->
            ReadingLayout.open(book, 0, 360, 640, 100) {}.use { layout ->
                val frame = layout.readPage(0, 360)
                assertTrue(frame.text.contains("Local headline"))
                assertTrue("Packaged image is visible", frame.bitmap.containsColor(0xfff80c14.toInt()))
                assertTrue("Text uses the packaged CSS", frame.bitmap.containsColor(0xff1155dd.toInt()))
                val link = frame.links.single()
                val target = layout.destination(link)!!
                assertEquals(1, target.section)
                val selected = layout.select(0, link.bounds.center, link.bounds.center, true)
                assertEquals("Next", selected?.text?.trim())
                val activated = AtomicInteger(-1)
                val viewport = PdfViewportState(List(layout.pageCount) { layout.pageSize }, PdfDirection.VERTICAL, PdfPageLayout.CONTINUOUS)
                compose.setContent { MaterialTheme { ReadingViewport(layout, viewport) { activated.set(it.section) } } }
                compose.waitUntil(5000) { compose.onAllNodesWithContentDescription("Next").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithContentDescription("Outside").assertDoesNotExist()
                compose.onNodeWithContentDescription("Next").performSemanticsAction(SemanticsActions.OnClick)
                compose.waitUntil(5000) { activated.get() == 1 }
            }
            ReadingLayout.open(book, 1, 360, 640, 150) {}.use { layout ->
                assertTrue(layout.readPage(0, 360).text.contains("Destination"))
            }
        }
    }

    @Test fun wordShowsItsTableTextAndEmbeddedImageFromMemory() {
        val word = """<w:document xmlns:w="urn:w" xmlns:a="urn:a" xmlns:r="urn:r"><w:body>
            <w:tbl><w:tr><w:tc><w:p><w:r><w:t>Cell text</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
            <w:p><w:r><w:drawing><a:blip r:embed="pic"/></w:drawing></w:r></w:p></w:body></w:document>"""
        archive("docx", mapOf(
            "word/document.xml" to word.toByteArray(),
            "word/_rels/document.xml.rels" to """<Relationships><Relationship Id="pic" Target="media/picture.png"/></Relationships>""".toByteArray(),
            "word/media/picture.png" to picture(),
        )) { book ->
            assertTrue(book.readingPackage {} is ReadingPackage.InMemory)
            ReadingLayout.open(book, 0, 360, 640, 100) {}.use { layout ->
                val frame = layout.readPage(0, 360)
                assertTrue(frame.text.contains("Cell text"))
                assertTrue(frame.bitmap.containsColor(0xfff80c14.toInt()))
            }
        }
    }

    @Test fun scrollAndDragSelectTextAcrossTwoRenderedPages() {
        val marker = System.nanoTime().toString(36)
        val paragraphs = (1..60).joinToString("") { "<p><a href='#start'>Passage $it.$marker</a></p>" }
        val parts = mapOf(
            "mimetype" to "application/epub+zip".toByteArray(),
            "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""".toByteArray(),
            "book.opf" to """<package version="3.0"><metadata/><manifest><item id="one" href="chapter.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="one"/></spine></package>""".toByteArray(),
            "chapter.xhtml" to "<html><body id='start'>$paragraphs</body></html>".toByteArray(),
        )
        archive("epub", parts) { book ->
            ReadingLayout.open(book, 0, 320, 160, 100) {}.use { layout ->
                assertTrue(layout.pageCount > 2)
                val head = layout.readPage(0, 320)
                val next = layout.readPage(1, 320)
                val all = ReadingRange(ReadingBoundary(0, Offset.Zero), ReadingBoundary(1, Offset(320f, 160f)))
                val copied = layout.copy(all) {}
                for (page in listOf(head, next)) {
                    page.text.lineSequence().filter(String::isNotBlank).forEach { line ->
                        assertTrue("The cross-page copy omitted $line", copied.contains(line.trim()))
                    }
                }
                val viewport = PdfViewportState(List(layout.pageCount) { layout.pageSize }, PdfDirection.VERTICAL, PdfPageLayout.CONTINUOUS)
                compose.setContent {
                    MaterialTheme {
                        Box(Modifier.size(240.dp, 220.dp).testTag("reading viewport")) {
                            ReadingViewport(layout, viewport) {}
                        }
                    }
                }
                val view = compose.onNodeWithTag("reading viewport")
                view.performTouchInput { swipeUp() }
                compose.waitUntil(5000) { viewport.page > 0 }
                compose.runOnIdle { viewport.goToPage(0) }
                fun location(page: Int, point: Offset): Offset {
                    val box = viewport.bounds(page)
                    return Offset(box.left + point.x * box.width / layout.pageSize.width,
                        box.top + point.y * box.height / layout.pageSize.height)
                }
                val start = compose.runOnIdle { location(0, head.links.minBy { it.bounds.top }.bounds.centerLeft + Offset(1f, 0f)) }
                val end = compose.runOnIdle { location(1, next.links.minBy { it.bounds.top }.bounds.centerRight) }
                view.performTouchInput {
                    down(start)
                    moveTo(start, delayMillis = 800)
                    moveTo(end, delayMillis = 50)
                    up()
                }
                compose.onNodeWithText("Copy").performClick()
                val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
                val lastWord = next.text.trim().lineSequence().first { it.isNotBlank() }.trim()
                compose.waitUntil(5000) { clipboard.primaryClip?.getItemAt(0)?.text?.contains(lastWord) == true }
                assertTrue(clipboard.primaryClip!!.getItemAt(0).text.contains("Passage 1.$marker"))
            }
        }
    }

    @Test fun powerPointPositionsPicturesTextAndShapeFillsOnTheSlide() {
        val slide = """<p:sld xmlns:p="urn:p" xmlns:a="urn:a" xmlns:r="urn:r"><p:cSld><p:spTree>
            <p:pic><p:blipFill><a:blip r:embed="broken"/></p:blipFill><p:spPr><a:xfrm><a:off x="850" y="350"/><a:ext cx="100" cy="100"/></a:xfrm></p:spPr></p:pic>
            <p:sp><p:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="480" cy="240"/></a:xfrm><a:solidFill><a:srgbClr val="11aabb"/></a:solidFill></p:spPr>
            <p:txBody><a:p><a:r><a:t>Slide text</a:t></a:r></a:p></p:txBody></p:sp>
            <p:pic><p:blipFill><a:blip r:embed="pic"/></p:blipFill><p:spPr><a:xfrm><a:off x="600" y="200"/><a:ext cx="120" cy="120"/></a:xfrm></p:spPr></p:pic>
            <p:pic><p:blipFill><a:blip r:embed="logo"/></p:blipFill><p:spPr><a:xfrm><a:off x="750" y="100"/><a:ext cx="100" cy="100"/></a:xfrm></p:spPr></p:pic>
            <p:pic><p:blipFill><a:blip r:embed="pic"/></p:blipFill><p:spPr><a:xfrm><a:off x="20" y="300"/><a:ext cx="60" cy="60"/></a:xfrm></p:spPr></p:pic>
            <p:pic><p:blipFill><a:blip r:embed="logo"/></p:blipFill><p:spPr><a:xfrm><a:off x="300" y="300"/><a:ext cx="50" cy="50"/></a:xfrm></p:spPr></p:pic>
            </p:spTree></p:cSld></p:sld>"""
        archive("pptx", mapOf(
            "ppt/presentation.xml" to """<p:presentation xmlns:p="urn:p" xmlns:r="urn:r"><p:sldIdLst><p:sldId id="256" r:id="s"/></p:sldIdLst><p:sldSz cx="960" cy="480"/></p:presentation>""".toByteArray(),
            "ppt/_rels/presentation.xml.rels" to """<Relationships><Relationship Id="s" Target="slides/one.xml"/></Relationships>""".toByteArray(),
            "ppt/slides/one.xml" to slide.toByteArray(),
            "ppt/slides/_rels/one.xml.rels" to """<Relationships><Relationship Id="pic" Target="../media/picture.png"/><Relationship Id="logo" Target="../media/logo.svg"/><Relationship Id="broken" Target="../media/broken.svg"/></Relationships>""".toByteArray(),
            "ppt/media/picture.png" to picture(),
            "ppt/media/broken.svg" to """<svg xmlns="http://www.w3.org/2000/svg"><rect></svg>""".toByteArray(),
            "ppt/media/logo.svg" to """<svg xmlns="http://www.w3.org/2000/svg" width="80" height="80" viewBox="0 0 80 80"><rect width="80" height="80" fill="#7744ee"/><image width="20" height="20" href="picture.png"/></svg>""".toByteArray(),
        )) { book ->
            ReadingLayout.open(book, 0, 360, 640, 100) {}.use { layout ->
                val frame = layout.readPage(0, 960)
                assertTrue(frame.text.contains("Slide text"))
                assertEquals(0xff11aabb.toInt(), frame.bitmap.getPixel(440, 200))
                assertEquals(0xfff80c14.toInt(), frame.bitmap.getPixel(660, 260))
                assertEquals(0xff7744ee.toInt(), frame.bitmap.getPixel(800, 150))
                assertEquals(0xfff80c14.toInt(), frame.bitmap.getPixel(758, 108))
                assertEquals(0xfff80c14.toInt(), frame.bitmap.getPixel(50, 330))
                assertEquals(0xff7744ee.toInt(), frame.bitmap.getPixel(325, 325))
                assertEquals(Color.WHITE, frame.bitmap.getPixel(900, 400))
            }
        }
    }

    private fun ReadingLayout.readPage(index: Int, width: Int): ReadingFrame = runBlocking { render(index, width) }

    private fun withoutRemoteRequests(render: (String) -> Unit) {
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val connections = AtomicInteger(0)
        val responder = thread(name = "document-network-test", isDaemon = true) {
            try {
                while (!server.isClosed) {
                    server.accept().use { client ->
                        connections.incrementAndGet()
                        client.getOutputStream().write("HTTP/1.0 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    }
                }
            } catch (failure: SocketException) {
                if (!server.isClosed) throw failure
            }
        }
        try {
            render("http://127.0.0.1:${server.localPort}")
        } finally {
            server.close()
            responder.join(5000)
        }
        assertEquals("Offline rendering contacted an external server", 0, connections.get())
    }

    private fun Bitmap.containsColor(color: Int): Boolean {
        val row = IntArray(width)
        for (y in 0 until height) {
            getPixels(row, 0, width, 0, y, width, 1)
            if (color in row) return true
        }
        return false
    }

    private fun picture(): ByteArray {
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(0xfff80c14.toInt())
            ByteArrayOutputStream().use { output ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
                output.toByteArray()
            }
        } finally { bitmap.recycle() }
    }

    private fun archive(extension: String, parts: Map<String, ByteArray>, read: (ReadingDocument) -> Unit) {
        archiveFile(extension, parts) { ReadingDocument.open(it, extension).use(read) }
    }

    private fun archiveFile(extension: String, parts: Map<String, ByteArray>, read: (File) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File.createTempFile("reading-test", ".$extension", context.cacheDir)
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                for ((name, bytes) in parts) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
            read(file)
        } finally { file.delete() }
    }
}
