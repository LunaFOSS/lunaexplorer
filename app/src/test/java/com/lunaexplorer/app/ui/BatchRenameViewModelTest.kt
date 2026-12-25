package com.lunaexplorer.app.ui

import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.FileAnnotation
import com.lunaexplorer.core.MemoryStorageProvider
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.RenameStep
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.StorageRun
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
class BatchRenameViewModelTest {
    @get:Rule val harness = BrowserViewModelHarness().startingWith { dir ->
        File(dir, "a.txt").writeText("a")
        File(dir, "b.txt").writeText("b")
    }

    private val viewModel get() = harness.viewModel
    private val state get() = harness.state

    private fun listed() {
        assertTrue(harness.awaitUntil { state.ready })
        viewModel.showScreen(Screen.BROWSER)
        assertTrue(harness.awaitUntil { state.entries.size == 2 })
    }

    private fun names() = harness.directory.list().orEmpty().sorted()

    @Test fun `batch renames that copy files carry the verification default or the user's override`() {
        listed()
        viewModel.setPreferences(state.preferences.copy(verifyTransfers = true))
        assertNull(viewModel.operations.renameVerification(state.entries))
        val storage = MemoryStorageProvider("prefix")
        val checks = mutableListOf<Boolean>()
        harness.graph.providers.register(object : StorageProvider by storage {
            override val features = storage.features + Feature.PREFIX_FOLDERS
            override suspend fun rename(ref: NodeRef, name: String): Entry {
                checks += requireNotNull(currentCoroutineContext()[StorageRun]).verify
                return storage.rename(ref, name)
            }
        })
        val entries = listOf("one.txt", "two.txt", "three.txt", "four.txt").map { name ->
            runBlocking { storage.stat(storage.file(storage.root, name, "payload")) }
        }
        assertEquals(true, viewModel.operations.renameVerification(entries))
        val rules = listOf(RenameStep.Replace("txt", "md"))
        viewModel.batchRename(entries.take(2), rules, includeExtension = true)
        assertTrue(harness.awaitUntil { state.message == "Renamed 2 items" })
        viewModel.dismissMessage()
        viewModel.batchRename(entries.drop(2), rules, includeExtension = true, verify = false)
        assertTrue(harness.awaitUntil { state.message == "Renamed 2 items" })
        assertEquals(listOf(true, true, false, false), checks)
    }

    @Test fun `annotations follow both files through a name swap`() {
        listed()
        val a = state.entries.single { it.name == "a.txt" }
        val b = state.entries.single { it.name == "b.txt" }
        val store = harness.graph.annotations
        runBlocking {
            store.changeTags(listOf(a.ref), add = setOf("First"), remove = emptySet())
            store.setComment(b.ref, "Second")
        }

        viewModel.batchRename(listOf(b, a), listOf(
            RenameStep.Template("{n}"), RenameStep.Replace("1", "a"), RenameStep.Replace("2", "b"),
        ), includeExtension = false)
        assertTrue(harness.awaitUntil { state.message == "Renamed 2 items" })
        assertEquals("b", File(harness.directory, "a.txt").readText())
        assertEquals("a", File(harness.directory, "b.txt").readText())
        assertEquals(mapOf(a.ref to FileAnnotation(comment = "Second"), b.ref to FileAnnotation(tags = setOf("First"))),
            runBlocking { store.snapshot() })
    }

    @Test fun `with the extension included a replace can change it`() {
        listed()
        viewModel.batchRename(state.entries, listOf(RenameStep.Replace("txt", "md")), includeExtension = true)
        assertTrue("Both files take the new extension", harness.awaitUntil { names() == listOf("a.md", "b.md") })
        assertTrue(harness.awaitUntil { state.message == "Renamed 2 items" })
    }

    @Test fun `with the extension left alone the same replace finds nothing to change`() {
        listed()
        viewModel.batchRename(state.entries, listOf(RenameStep.Replace("txt", "md")), includeExtension = false)
        assertTrue(harness.awaitUntil { state.message == "Nothing to rename" })
        assertEquals(listOf("a.txt", "b.txt"), names())
    }
}
