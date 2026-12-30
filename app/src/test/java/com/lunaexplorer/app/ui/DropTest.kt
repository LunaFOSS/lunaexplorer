package com.lunaexplorer.app.ui

import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.MemoryStorageProvider
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import com.lunaexplorer.app.model.*

@RunWith(RobolectricTestRunner::class)
@Config(application = LunaApplication::class)
class DropTest {
    @get:Rule val harness = BrowserViewModelHarness().startingWith { dir ->
        File(dir, "target").mkdirs()
        File(dir, "dragged.txt").writeText("payload")
    }

    private val viewModel get() = harness.viewModel
    private val state get() = harness.state

    /** Returns (folder, file). */
    private fun listed(): Pair<Entry, Entry> {
        assertTrue(harness.awaitUntil { state.ready })
        viewModel.showScreen(Screen.BROWSER)
        assertTrue("The harness folder never listed", harness.awaitUntil { state.entries.size == 2 })
        return state.entries.first { it.directory } to state.entries.first { !it.directory }
    }

    @Test fun `an answer kept for the session stops the question`() {
        val (folder, file) = listed()
        viewModel.rememberForSession(dropAction = DropAction.MOVE, verifyDrop = true)

        viewModel.dropOnto(listOf(file), folder.ref, folder.name)
        assertNull("Answered already, so nothing to ask", state.overlay)
        assertTrue("The move must reach the ordinary queue",
            harness.awaitUntil { state.operations.any { it.title.startsWith("Move") } })
        val id = state.operations.first { it.title.startsWith("Move") }.id
        assertEquals(true, runBlocking { harness.graph.database.request(id)?.verify })
    }

    @Test fun `remembered moves still ask before copying read-only sources`() {
        val (folder, file) = listed()
        viewModel.rememberForSession(dropAction = DropAction.MOVE)
        val readOnly = file.copy(capabilities = setOf(Capability.READ))
        viewModel.dropOnto(listOf(readOnly), folder.ref, folder.name)
        assertTrue(harness.awaitUntil { state.overlay is Overlay.Drop })
        assertTrue(state.operations.isEmpty())
        viewModel.dropInto(listOf(readOnly), folder.ref, move = true)
        assertTrue(harness.awaitUntil { state.message != null })
        assertTrue(state.operations.isEmpty())
    }

    @Test fun `dropping onto a folder without create access does not queue a copy`() {
        val (_, file) = listed()
        val source = MemoryStorageProvider("read-only")
        source.deniedCapabilities[source.root] = setOf(Capability.CREATE)
        harness.graph.providers.register(source)
        viewModel.rememberForSession(dropAction = DropAction.COPY)
        viewModel.dropOnto(listOf(file), source.root, "Restricted")
        assertTrue(harness.awaitUntil { state.message != null })
        assertNull(state.overlay)
        assertTrue(state.operations.isEmpty())
    }

    @Test fun `a late destination check cannot open the drop dialog in another tab`() {
        val (_, file) = listed()
        val delayed = MemoryStorageProvider("delayed")
        val resume = CompletableDeferred<Unit>()
        harness.graph.providers.register(object : StorageProvider by delayed {
            override suspend fun stat(ref: NodeRef): Entry {
                resume.await()
                return delayed.stat(ref)
            }
        })
        val checking = requireNotNull(viewModel.dropOnto(listOf(file), delayed.root, "Delayed"))
        try {
            viewModel.newTab()
        } finally {
            resume.complete(Unit)
        }
        assertTrue(harness.awaitUntil { checking.isCompleted })
        assertNull(state.overlay)
        assertTrue(state.operations.isEmpty())
    }

    @Test fun `a mixed drag cannot silently drop unreadable items or submit only the remainder`() {
        val (folder, file) = listed()
        viewModel.rememberForSession(dropAction = DropAction.COPY)
        val unreadable = file.copy(ref = file.ref.copy(key = "restricted"), capabilities = emptySet())
        viewModel.dropOnto(listOf(file, unreadable), folder.ref, folder.name)
        assertTrue(harness.awaitUntil { state.message != null })
        assertNull(state.overlay)
        assertTrue(state.operations.isEmpty())
    }

    @Test fun `a standing preference answers it too`() {
        val (folder, file) = listed()
        viewModel.setPreferences(state.preferences.copy(dropAction = DropAction.COPY))

        viewModel.dropOnto(listOf(file), folder.ref, folder.name)
        assertNull(state.overlay)
        assertTrue(harness.awaitUntil { state.operations.any { it.title.startsWith("Copy") } })
    }

    @Test fun `picking something up selects it and carries everything selected`() {
        val (folder, file) = listed()

        assertEquals("With nothing selected, the press picks up what it is on",
            listOf(file.ref), viewModel.beginDrag(file).map { it.ref })
        assertEquals("And selects it, so what travels is what is shown as picked",
            setOf(file.ref), state.selected)

        assertEquals("Picking up a second thing carries both",
            setOf(file.ref, folder.ref), viewModel.beginDrag(folder).map { it.ref }.toSet())
        assertEquals(setOf(file.ref, folder.ref), state.selected)

        assertEquals("And picking up something already selected carries the selection unchanged",
            setOf(file.ref, folder.ref), viewModel.beginDrag(file).map { it.ref }.toSet())
        assertEquals(setOf(file.ref, folder.ref), state.selected)
    }

    @Test fun `a missing vault row cannot send the rest of the selection outside Luna`() {
        val (_, file) = listed()
        val missing = file.copy(ref = file.ref.copy(provider = "vault-closed"))
        viewModel.toggleSelection(file.ref)
        assertTrue(viewModel.beginDrag(missing).isEmpty())
        assertEquals(setOf(file.ref), state.selected)
        viewModel.toggleSelection(missing.ref)
        assertTrue(viewModel.beginDrag(file).isEmpty())
    }

    @Test fun `a folder dropped onto itself is refused rather than queued`() {
        val (folder, _) = listed()
        viewModel.dropOnto(listOf(folder), folder.ref, folder.name)

        assertNull("Nothing to ask about", state.overlay)
        assertNotNull("And it says why", state.message)
        assertTrue("Nothing may be queued", state.operations.isEmpty())
    }
}
