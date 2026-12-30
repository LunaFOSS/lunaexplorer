package com.lunaexplorer.app.ui

import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = LunaApplication::class)
class BrowserFilesClipTest {
    @get:Rule val harness = BrowserViewModelHarness()

    @Before fun awaitBrowser() {
        assertTrue(harness.awaitUntil { harness.state.ready && harness.state.location != null })
    }

    @Test fun `saving queues the durable clip with the exact requested name`() = runBlocking {
        val file = harness.viewModel.files.createClipFile().apply { writeText("clip bytes") }
        val destination = harness.graph.local.root("harness")
        val id = harness.viewModel.files.saveClip(file, destination, " clip .mp4 ")
        val request = requireNotNull(harness.graph.database.request(id))

        assertEquals(OperationType.COPY, request.type)
        assertEquals(false, request.verify)
        assertEquals(destination, request.destination)
        assertEquals(" clip .mp4 ", request.name)
        assertEquals(ConflictPolicy.ASK, request.conflictPolicy)
        assertFalse(file.exists())
        val source = request.sources.single()
        assertNotEquals(destination.provider, source.provider)
        assertEquals("clip bytes", harness.graph.providers.provider(source).openRead(source).use { it.readBytes().decodeToString() })
        harness.graph.queue.cancel(id)
        assertThrows(StorageException::class.java) {
            runBlocking { harness.graph.providers.provider(source).stat(source) }
        }
        Unit
    }

    @Test fun vaultDestinationNeedsConfirmationBeforeTheRenderChangesHands() = runBlocking {
        val files = harness.viewModel.files
        val render = files.createClipFile().apply { writeText("clip bytes") }
        try {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { files.saveClip(render, NodeRef("vault-unknown", "opaque"), "clip.mp4") }
            }
            assertEquals("clip bytes", render.readText())
        } finally {
            render.delete()
        }
    }

    @Test fun `an invalid filename leaves the render owned by its caller`() = runBlocking {
        val file = harness.viewModel.files.createClipFile().apply { writeText("clip bytes") }
        try {
            assertThrows(StorageException::class.java) {
                runBlocking { harness.viewModel.files.saveClip(file, harness.graph.local.root("harness"), "../clip.mp4") }
            }
            assertEquals("clip bytes", file.readText())
        } finally {
            file.delete()
        }
    }

    @Test fun `overwriting a video queues a guarded copy to its original name with requested verification`() = runBlocking {
        val original = harness.directory.resolve("original.mp4").apply { writeText("original bytes") }
        val ref = requireNotNull(harness.graph.local.referenceTo(original.absolutePath))
        val entry = harness.graph.providers.provider(ref).stat(ref)
        val files = harness.viewModel.files
        val replacement = files.captureOriginalReplacement(entry)
        val rendered = files.createClipFile().apply { writeText("clip bytes") }
        val destination = harness.graph.local.root("harness")
        val id = files.saveClip(rendered, destination, entry.name, expectedReplacement = replacement, verify = true)

        val request = requireNotNull(harness.graph.database.request(id))
        assertEquals(OperationType.COPY, request.type)
        assertEquals(true, request.verify)
        assertEquals(ConflictPolicy.REPLACE, request.conflictPolicy)
        assertEquals(entry.name, request.name)
        assertEquals(replacement, request.expectedReplacement)
        assertEquals("original bytes", original.readText())
        assertFalse(rendered.exists())
    }
}
