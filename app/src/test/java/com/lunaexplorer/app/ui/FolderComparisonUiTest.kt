package com.lunaexplorer.app.ui

import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.lunaexplorer.app.LunaApplication
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class, qualifiers = "w393dp-h852dp-xhdpi")
class FolderComparisonUiTest : RobolectricBrowserUiTest() {
    @Test
    fun comparesFromTheFolderMenuAndQueuesOnlyTheSelectedFile() {
        awaitListing()
        val source = File(fixture.directory, "alpha")
        val destination = File(fixture.directory, "mirror").apply { mkdir() }
        File(source, "unticked.txt").writeText("Keep out of mirror")
        openAlphaFolder()
        awaitText("alpha-note.txt")

        openFolderActions()
        compose.onNode(hasText("Tools") and hasAnyAncestor(isPopup())).performScrollTo().performClick()
        val compare = compose.onNode(hasText("Compare folders") and hasAnyAncestor(isPopup()))
        runCatching { compare.performScrollTo() }
        compare.performClick()
        choose("Test fixture")
        choose(fixture.token)
        choose("mirror")
        awaitText(destination.absolutePath)
        choose("Choose this folder")
        awaitText("Only on left")
        choose("alpha-note.txt")
        choose("Verify (SHA-256)")
        compose.onNodeWithText("Copy (1)").performClick()

        val file = File(destination, "alpha-note.txt")
        awaitCondition("Compared file copied", 15_000) {
            file.isFile && fixture.graph.database.queue.value.any { it.title == "Copy compared files" && it.status == "SUCCEEDED" }
        }
        assertEquals(File(source, file.name).readText(), file.readText())
        assertFalse(File(destination, "unticked.txt").exists())
        val id = fixture.graph.database.queue.value.first { it.title == "Copy compared files" }.id
        assertEquals(true, runBlocking { fixture.graph.database.request(id)?.verify })
    }

    private fun choose(text: String) {
        val choice = hasText(text) and hasAnyAncestor(isDialog()) and isEnabled()
        awaitCondition("Available: $text", 10_000) { compose.onAllNodes(choice).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(choice).performClick()
    }
}
