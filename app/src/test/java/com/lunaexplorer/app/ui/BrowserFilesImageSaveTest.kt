package com.lunaexplorer.app.ui

import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertThrows
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.RandomAccessFile

@RunWith(RobolectricTestRunner::class)
@Config(application = LunaApplication::class)
class BrowserFilesImageSaveTest {
    @get:Rule val harness = BrowserViewModelHarness()

    @Test fun `a category photo uses live milliseconds and guards the precise version for overwrite`() = runBlocking {
        val file = harness.directory.resolve("photo.jpg").apply {
            writeText("original photo")
            assertTrue(setLastModified(1_700_000_000_456L))
        }
        val live = requireNotNull(harness.graph.local.child(harness.graph.local.root("harness"), file.name))
        val indexed = live.copy(modified = 1_700_000_000_000L, version = null)
        val files = harness.viewModel.files
        files.photoInput(indexed).use { input ->
            val (original, expected) = files.directPhotoRevision(indexed, input)
            assertEquals(live.modified, original.modified)
            assertEquals(live.version, original.version)
            assertTrue(expected.matches(live))
            assertNotNull(files.originalReplacementFolder(original))
            file.appendText(" modified")
            val changed = files.currentEntry(live.ref)
            assertFalse(expected.matches(changed))
            assertThrows(StorageException::class.java) { runBlocking { files.directPhotoRevision(indexed, input) } }
        }
        Unit
    }

    @Test fun `streamed image saves retain the finished data for queued publication`() = runBlocking {
        assertTrue(harness.awaitUntil { harness.state.ready && harness.state.location != null })
        val graph = harness.graph
        val parent = graph.local.root("harness")
        val name = " new photo.png "
        val data = byteArrayOf(1, 2, 3, 4)
        val id = harness.viewModel.files.saveEditedPhoto(Entry(parent, "photo.png", false), parent,
            name, "image/png", confirmed = false) { output, checkCancelled ->
            output.write(data, 0, 2)
            checkCancelled()
            output.write(data, 2, 2)
        }
        val request = requireNotNull(graph.database.request(id))
        assertEquals(OperationType.COPY, request.type)
        assertEquals(parent, request.destination)
        assertEquals(name, request.name)
        val source = request.sources.single()
        val provider = graph.providers.provider(source)
        assertEquals("image/png", provider.stat(source).mimeType)
        assertArrayEquals(data, provider.openRead(source).use { it.readBytes() })
    }

    @Test fun `a changed large PSD cannot publish a mixed revision`() {
        val failure = assertThrows(StorageException::class.java) {
            runBlocking {
                val graph = harness.graph
                val parent = graph.local.root("harness")
                val file = harness.directory.resolve("large.psd")
                RandomAccessFile(file, "rw").use { output ->
                    output.writeBytes("8BPS")
                    output.writeShort(1)
                    output.write(ByteArray(6))
                    output.writeShort(3)
                    output.writeInt(6_000)
                    output.writeInt(12_000)
                    output.writeShort(8)
                    output.writeShort(3)
                    repeat(3) { output.writeInt(0) }
                    output.writeShort(0)
                    output.setLength(output.filePointer + 216_000_000L)
                }
                val entry = requireNotNull(graph.local.child(parent, file.name))
                val files = harness.viewModel.files
                files.withPsdDocument(entry) { _, _, verifyUnchanged, _ ->
                    files.saveEditedPhoto(entry, parent, "edited.psd", "image/vnd.adobe.photoshop", confirmed = false) { output, _ ->
                        verifyUnchanged()
                        output.write(1)
                        RandomAccessFile(file, "rw").use { it.setLength(it.length() + 1) }
                        verifyUnchanged()
                    }
                }
            }
        }
        assertEquals(StorageError.CONFLICT, failure.reason)
        runBlocking { assertTrue(harness.graph.database.queue.first().isEmpty()) }
    }
}
