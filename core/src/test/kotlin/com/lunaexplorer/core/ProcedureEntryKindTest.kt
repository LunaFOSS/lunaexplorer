package com.lunaexplorer.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProcedureEntryKindTest {
    private fun file(name: String, mime: String = "application/octet-stream") =
        Entry(NodeRef("test", name), name, directory = false, mimeType = mime)

    @Test fun `media and document groups select individual formats with or without MIME information`() {
        for ((name, kind) in listOf("portrait.HEIC" to ProcedureEntryKind.IMAGES,
            "poster.PSB" to ProcedureEntryKind.IMAGES,
            "movie.Mp4" to ProcedureEntryKind.VIDEOS, "music.FLAC" to ProcedureEntryKind.AUDIO)) {
            assertTrue(kind.matches(file(name)))
            assertTrue(ProcedureEntryKind.MEDIA.matches(file(name)))
            assertFalse(ProcedureEntryKind.MEDIA.matches(file(name).copy(directory = true)))
        }
        for (name in listOf("notes.Md", "notes.txt", "notes.PDF", "data.XLSX", "book.epub")) {
            assertTrue(ProcedureEntryKind.DOCUMENTS.matches(file(name)))
            assertFalse(ProcedureEntryKind.MEDIA.matches(file(name)))
        }
        assertTrue(ProcedureEntryKind.TEXT.matches(file("notes.TxT")))
        assertTrue(ProcedureEntryKind.IMAGES.matches(file("no-extension", "image/avif")))
        assertTrue(ProcedureEntryKind.VIDEOS.matches(file("movie.ts", "video/mp2t")))
        assertTrue(ProcedureEntryKind.CODE.matches(file("view.ts")))
        assertTrue(ProcedureEntryKind.LINKS.matches(file("photo.png", "inode/symlink")))
        assertTrue(ProcedureEntryKind.LINKS.matches(file("shortcut").copy(directory = true, link = true)))
        assertFalse(ProcedureEntryKind.MEDIA.matches(file("photo.png").copy(link = true)))
    }

    @Test fun `extension filters cover the same file groups as matching without a MIME hint`() {
        for (name in listOf("photo.JpG", "poster.PSB", "clip.mp4", "voice.opus", "report.PDF", "slides.odp", "archive.zip", "noext")) {
            for (group in listOf(ProcedureEntryKind.IMAGES, ProcedureEntryKind.VIDEOS, ProcedureEntryKind.AUDIO,
                ProcedureEntryKind.DOCUMENTS, ProcedureEntryKind.MEDIA)) {
                assertEquals(group.matches(file(name)), name.substringAfterLast('.', "").lowercase() in group.extensions)
            }
        }
    }

    @Test fun `a recursive media selection moves matching files and leaves adjacent text and subtitles`() = runBlocking {
        val storage = MemoryStorageProvider("device")
        val source = storage.folder(storage.root, "source")
        val nested = storage.folder(source, "album")
        val destination = storage.folder(storage.root, "output")
        storage.file(source, "book.mp3", "sound")
        storage.file(nested, "movie.MKV", "film")
        val notes = storage.file(nested, "notes.txt", "notes")
        val subtitles = storage.file(nested, "movie.srt", "subtitles")
        val move = ProcedureStep(OperationType.MOVE, listOf(ProcedureSource(
            ProcedureLocation(source), "*", recursive = true, kind = ProcedureEntryKind.MEDIA)), ProcedureLocation(destination))
        val registry = ProviderRegistry(listOf(storage))
        val preview = ProcedurePreview(registry).inspect(listOf(move)).single()
        assertEquals(setOf("book.mp3", "movie.MKV"), preview.targetNames.toSet())
        val request = ProcedurePlanner(registry).plan(move).single()
        assertTrue(OperationEngine(registry).run(request).successful)
        assertEquals("sound", storage.text(requireNotNull(storage.childRef(destination, "book.mp3"))))
        assertEquals("film", storage.text(requireNotNull(storage.childRef(destination, "movie.MKV"))))
        assertTrue(storage.exists(notes) && storage.exists(subtitles))
    }
}
