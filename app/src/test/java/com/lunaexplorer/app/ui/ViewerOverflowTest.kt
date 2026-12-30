package com.lunaexplorer.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.ExplorerAction
import com.lunaexplorer.app.model.ExplorerSurface
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class ViewerOverflowTest {
    private val harness = BrowserViewModelHarness().startingWith { File(it, "notes.txt").writeText("Notes") }
    private val compose = createComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(harness).around(compose)
    private var shown by mutableStateOf(true)
    private var holdsChrome = false

    private fun show() {
        val entry = runBlocking {
            val ref = requireNotNull(harness.graph.local.referenceTo(File(harness.directory, "notes.txt").path))
            harness.graph.local.stat(ref)
        }
        compose.setContent {
            MaterialTheme {
                if (shown) ViewerBar(entry.name, {}, entry, harness.viewModel,
                    onOverlayVisibilityChange = { holdsChrome = it })
            }
        }
        compose.waitForIdle()
    }

    @Test fun `a read-only server file keeps share and info but cannot be moved renamed or deleted`() {
        val entry = Entry(NodeRef("webdav", "file"),
            "notes.txt", directory = false, capabilities = setOf(Capability.READ))
        compose.setContent { MaterialTheme { ViewerBar(entry.name, {}, entry, harness.viewModel) } }
        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText("File info").assertExists()
        compose.onNodeWithText("Share").assertExists()
        for (item in listOf("Rename", "Delete", "Move")) compose.onNodeWithText(item).assertDoesNotExist()
    }

    @Test fun viewerRenamesTheFileInItsOwnFolderWhenAnotherFolderIsVisible() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        harness.viewModel.showScreen(com.lunaexplorer.app.model.Screen.BROWSER)
        assertTrue(harness.awaitUntil { harness.state.entries.any { it.name == "notes.txt" } })
        val folder = File(harness.directory, "subfolder").apply { mkdir() }
        val original = File(folder, "notes.txt").apply { writeText("nested") }
        val entry = runBlocking { harness.graph.local.stat(requireNotNull(harness.graph.local.referenceTo(original.path))) }
        harness.viewModel.operations.renameEntry(entry, "changed.txt")
        assertTrue(harness.awaitUntil { harness.state.operations.any { it.title == "Rename notes.txt to changed.txt" } })
        val id = harness.state.operations.first { it.title == "Rename notes.txt to changed.txt" }.id
        val request = runBlocking { requireNotNull(harness.graph.database.request(id)) }
        assertEquals(listOf(entry.ref), request.sources)
        assertEquals(harness.graph.local.referenceTo(folder.path), request.destination)
    }

    @Test fun viewerActionsRespectTheirOwnLayoutAndCopyTheDisplayedFile() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val preferences = harness.state.preferences
        harness.viewModel.setPreferences(preferences.copy(explorerMenus =
            preferences.explorerMenus.withActions(ExplorerSurface.VIEWER_MENU, listOf(ExplorerAction.COPY))))
        show()
        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText("Share").assertDoesNotExist()
        compose.onNodeWithText("File info").assertDoesNotExist()
        compose.onNodeWithText("Copy").performClick()
        assertEquals("notes.txt", harness.state.clipboard?.entries?.single()?.name)
    }

    @Test fun `overflow dialogs keep viewer chrome visible until dismissed`() {
        show()
        for (action in listOf("File info", "Rename", "Delete")) {
            compose.onNodeWithContentDescription("More").performClick()
            compose.waitForIdle()
            assertTrue(holdsChrome)

            compose.onNodeWithText(action).performClick()
            compose.waitForIdle()
            assertTrue("$action must keep its parent toolbar alive", holdsChrome)

            if (action == "File info") compose.onNodeWithContentDescription("Back").performClick()
            else compose.onNodeWithText("Cancel").performClick()
            compose.waitForIdle()
            assertFalse(holdsChrome)
        }
    }

    @Test fun `removing the toolbar releases its menu visibility callback`() {
        show()
        compose.onNodeWithContentDescription("More").performClick()
        compose.waitForIdle()
        assertTrue(holdsChrome)

        compose.runOnIdle { shown = false }
        compose.waitForIdle()

        assertFalse(holdsChrome)
    }
}
