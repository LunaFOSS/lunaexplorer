package com.lunaexplorer.app.ui

import com.lunaexplorer.app.model.ViewerKind
import com.lunaexplorer.core.ArchiveEngine
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.ProviderRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentRoutingTest {
    private fun entry(name: String, mime: String = "application/octet-stream") = Entry(
        NodeRef("smb", "nas:share:$name"), name, directory = false, mimeType = mime,
        capabilities = setOf(Capability.READ),
    )

    @Test fun `PDF and book formats route internally even with a generic provider MIME type`() {
        assertEquals(ViewerKind.PDF, viewerFor(entry("manual.PDF")))
        for (name in listOf("novel.epub", "report.docx", "slides.pptx")) {
            assertEquals(name, ViewerKind.DOCUMENT, viewerFor(entry(name)))
        }
    }

    @Test fun `document MIME types work without an extension`() {
        assertEquals(ViewerKind.PDF, viewerFor(entry("manual", "application/pdf")))
        assertEquals(ViewerKind.DOCUMENT, viewerFor(entry("book", "application/epub+zip")))
        assertEquals(ViewerKind.DOCUMENT, viewerFor(entry("document", "application/vnd.openxmlformats-officedocument.wordprocessingml.document")))
    }

    @Test fun `open choices agree with recommendations for generic and parameterized MIME types`() {
        for ((file, kind) in listOf(
            entry("large.PSB") to ViewerKind.PSD,
            entry("report", "Application/PDF; charset=binary") to ViewerKind.PDF,
            entry("book", "APPLICATION/EPUB+ZIP; charset=binary") to ViewerKind.DOCUMENT,
            entry("track", "Audio/Flac; rate=44100") to ViewerKind.MEDIA,
            entry("data.JSON") to ViewerKind.JSON,
        )) {
            assertEquals(file.name, kind, viewerFor(file))
            val choices = internalTargets(file)
            assertTrue(file.name, choices.any { it.kind == kind && it.matches(file) })
            if (kind == ViewerKind.PSD) assertFalse(choices.any { it.kind == ViewerKind.IMAGE })
        }
    }

    @Test fun `vault files cannot be routed to an archive database or office viewer`() {
        val archives = ArchiveEngine(ProviderRegistry(emptyList()))
        for (name in listOf("test.zip", "test.db", "test.docx")) {
            val file = entry(name).copy(ref = NodeRef("vault-test", "opaque"))
            val choices = internalTargets(file, archives).map { it.kind }
            assertFalse(ViewerKind.NONE in choices)
            assertFalse(ViewerKind.DATABASE in choices)
            assertFalse(ViewerKind.DOCUMENT in choices)
            assertEquals(ViewerKind.NONE, viewerFor(file))
            assertFalse(opensAsArchive(file, archives))
        }
    }

    @Test fun `text and code formats classified by core have a text viewer even without a MIME hint`() {
        for (name in listOf("screen.tsx", "feature.jsx", "code.scala", "script.ps1", "readme.nfo", "logs.jsonl")) {
            assertEquals(name, ViewerKind.TEXT, viewerFor(entry(name)))
        }
        assertEquals(ViewerKind.MEDIA, viewerFor(entry("movie.ts", "video/mp2t")))
    }

    @Test fun `an open-as override never bypasses viewer eligibility`() {
        val file = entry("huge.json").copy(size = 92L * 1024 * 1024)
        val choices = internalTargets(file).map { it.kind }
        assertFalse(ViewerKind.TEXT in choices)
        assertFalse(ViewerKind.CODE in choices)
        assertEquals(ViewerKind.JSON, recommendedViewer(file, file.copy(mimeType = "text/plain")))
        assertTrue(internalTargets(file.copy(capabilities = emptySet())).isEmpty())
    }

    @Test fun `JSON recommends the JSON editor`() {
        assertEquals(ViewerKind.JSON, viewerFor(entry("payload.JSON")))
        assertEquals(ViewerKind.JSON, viewerFor(entry("response", "application/problem+json; charset=utf-8")))
        assertEquals(ViewerKind.JSON, viewerFor(entry("response", "application/json")))
        assertEquals(ViewerKind.TEXT, viewerFor(entry("response.jsonl", "text/plain")))
        assertEquals(ViewerKind.JSON, viewerFor(entry("huge.json").copy(size = 92L * 1024 * 1024)))
    }

    @Test fun `a book opens in the reader although it is also a browsable zip`() {
        val archives = ArchiveEngine(ProviderRegistry(emptyList()))
        assertTrue("The archive browser can still be chosen for it", archives.canBrowse(entry("novel.epub")))
        assertFalse(opensAsArchive(entry("novel.epub"), archives))
        assertTrue(opensAsArchive(entry("photos.zip"), archives))
    }

    @Test fun `conversion supports each input family and requires readable files`() {
        for (name in listOf("pic.jpg", "table.csv", "clip.wav", "song.mp3", "movie.mp4", "subtitles.vtt")) {
            assertTrue(name, canConvertFile(entry(name)))
            assertFalse(name, canConvertFile(entry(name).copy(directory = true)))
            assertFalse(name, canConvertFile(entry(name).copy(capabilities = emptySet())))
        }
        assertFalse(canConvertFile(entry("unsupported.unknown")))
    }

    @Test fun `document-looking directories and unreadable files have no built-in viewer`() {
        assertEquals(ViewerKind.NONE, viewerFor(entry("folder.pdf").copy(directory = true)))
        assertEquals(ViewerKind.NONE, viewerFor(entry("private.docx").copy(capabilities = emptySet())))
    }
}
