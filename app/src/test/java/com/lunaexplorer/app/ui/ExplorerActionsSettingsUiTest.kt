package com.lunaexplorer.app.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.ExplorerAction.*
import com.lunaexplorer.app.model.ExplorerSurface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class, qualifiers = "w393dp-h1100dp-xhdpi")
class ExplorerActionsSettingsUiTest : RobolectricBrowserUiTest() {
    private val dialog = hasAnyAncestor(isDialog())

    @Test
    fun editsAndResetsAnIndividualExplorerLayout() {
        awaitListing()
        openSettingsPage("Explorer actions")
        openLayout("Selection bar")

        action("Reorder Share").performScrollTo().performClick()
        compose.onNodeWithText("Move up").performClick()
        val share = compose.onNode(hasText("Share") and dialog).getUnclippedBoundsInRoot()
        val move = compose.onNode(hasText("Move") and dialog).getUnclippedBoundsInRoot()
        assertTrue(share.top < move.top)
        action("Remove Copy").performScrollTo().performClick()
        action("Add Copy").assertExists()
        action("Add Look inside").performScrollTo().performClick()
        action("Remove Look inside").assertExists()

        action("Back").performClick()
        openLayout("More actions")
        action("Remove Open").performScrollTo().performClick()
        action("Add Open").assertExists()
        action("Back").performClick()

        openLayout("Selection bar")
        compose.onNode(hasText("Reset defaults") and dialog).performScrollTo().performClick()
        action("Remove Copy").assertExists()
        action("Add Look inside").assertExists()
        action("Back").performClick()
        openLayout("More actions")
        action("Add Open").assertExists()
    }

    @Test
    fun draggingAHandleChangesTheSelectionBarOrder() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Explorer actions")
        openLayout("Selection bar")

        val share = action("Reorder Share").performScrollTo()
        val move = action("Reorder Move")
        val distance = move.fetchSemanticsNode().boundsInRoot.center.y - share.fetchSemanticsNode().boundsInRoot.center.y
        share.performTouchInput { swipe(center, center + Offset(0f, distance), durationMillis = 400L) }

        compose.runOnIdle {
            val shown = viewModel.state.value.preferences.explorerMenus.actions(ExplorerSurface.SELECTION_BAR)
            assertEquals(listOf(COPY, EXTRACT_MEMBERS, SHARE, MOVE, RENAME, DELETE), shown)
        }
    }

    @Test
    fun holdingAHandleAtTheEdgeScrollsAndSavesTheOrderOnRelease() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val surface = ExplorerSurface.LOCATION_MENU
        fun savedOrder() = viewModel.state.value.preferences.explorerMenus.actions(surface)
        openSettingsPage("Explorer actions")
        openLayout("Folder and page menu")

        val original = savedOrder()
        val handle = action("Reorder New folder").performScrollTo().fetchSemanticsNode().boundsInRoot
        val scroller = compose.onNode(hasScrollAction() and dialog)
        fun scrolled() = scroller.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        val before = scrolled()
        val viewport = scroller.fetchSemanticsNode().boundsInRoot
        val start = handle.center - viewport.topLeft
        val reach = viewport.height - start.y - handle.height / 4f

        compose.mainClock.autoAdvance = false
        val (heldScroll, heldOrder) = try {
            scroller.performTouchInput {
                down(start)
                moveBy(Offset(0f, reach))
            }
            try {
                // The number of folder actions determines how long the drag must be held.
                val range = scroller.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
                compose.mainClock.advanceTimeUntil(timeoutMillis = 5_000L) { range.value() >= range.maxValue() }
                scrolled() to savedOrder()
            } finally {
                scroller.performTouchInput { up() }
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }

        assertTrue(heldScroll > before)
        assertEquals(original, heldOrder)
        compose.runOnIdle { assertEquals(original.drop(1) + NEW_FOLDER, savedOrder()) }
    }

    @Test
    fun settingSearchOpensTheSelectionBarEditor() {
        awaitListing()
        openSettingsPage("Files and folders")
        action("Search settings").performClick()
        val query = compose.onNodeWithTag("settingsSearchQuery")
        query.performTextReplacement("quick actions")
        openLayout("Selection bar")
        action("Remove Copy").assertExists()
        action("Back").performClick()
        query.assertTextContains("quick actions")
        action("Back").performClick()
        compose.onNode(hasText("Default view", ignoreCase = true) and dialog).assertExists()
    }

    @Test
    fun moreLayoutKeepsSplitSectionsAndLetsYouMoveASectionTogether() {
        awaitListing()
        val surface = ExplorerSurface.SELECTION_MORE
        val viewModel = compose.runOnUiThread {
            ViewModelProvider(compose.activity)[BrowserViewModel::class.java].also {
                val preferences = it.state.value.preferences
                val ordered = listOf(COPY, SHARE, PROPERTIES, MOVE, DELETE)
                it.setPreferences(preferences.copy(explorerMenus = preferences.explorerMenus.withActions(surface, ordered)))
            }
        }
        openSettingsPage("Explorer actions")
        openLayout("More actions")

        val transfers = compose.onAllNodes(hasText("Transfer and share") and dialog)
        val details = compose.onAllNodes(hasText("File details") and dialog).onFirst().getUnclippedBoundsInRoot()
        assertTrue(transfers[0].getUnclippedBoundsInRoot().top < details.top)
        assertTrue(details.top < transfers[1].getUnclippedBoundsInRoot().top)
        compose.onAllNodes(hasContentDescription("Reorder Transfer and share section") and dialog)
            .onFirst().performScrollTo().performClick()
        compose.onNodeWithText("Move section up").assertIsNotEnabled()
        compose.onNodeWithText("Move section down").performClick()
        compose.runOnIdle {
            assertEquals(listOf(PROPERTIES, COPY, SHARE, MOVE, DELETE),
                viewModel.state.value.preferences.explorerMenus.actions(surface))
        }
    }

    @Test
    fun createsMovesAndRenamesASectionWithACustomDefault() {
        awaitListing()
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val surface = ExplorerSurface.LOCATION_MENU
        openSettingsPage("Explorer actions")
        openLayout(surface.label)
        compose.onNode(hasText("New section") and dialog).performScrollTo().performClick()
        val field = compose.onNode(hasSetTextAction() and dialog)
        field.performTextInput("Actions")
        action("Save section").assertIsNotEnabled()
        field.performTextReplacement("Shortcuts")
        action("Save section").performClick()
        action("Move New folder to section").performScrollTo().performClick()
        compose.onNode(hasText("Shortcuts") and hasAnyAncestor(isPopup())).performClick()
        action("Collapse Shortcuts by default").performScrollTo().performClick()
        action("Edit Shortcuts section").performScrollTo().performClick()
        compose.onNodeWithText("Move section up").performClick()
        action("Edit Shortcuts section").performScrollTo().performClick()
        compose.onNodeWithText("Rename section").performClick()
        field.performScrollTo().performTextReplacement("Create")
        action("Save section").performScrollTo().performClick()
        compose.runOnIdle {
            val sections = model.state.value.preferences.explorerMenus.layout(surface).sections
            val created = sections[sections.lastIndex - 1]
            assertEquals("Create", created.title)
            assertTrue(created.collapsed)
            assertEquals(listOf(NEW_FOLDER), created.actions)
        }
        action("Edit Create section").performScrollTo().performClick()
        compose.onNodeWithText("Remove section").performClick()
        action("Remove New folder").assertExists()
        action("Edit Create section").assertDoesNotExist()
    }

    private fun openLayout(title: String) {
        compose.onNode(hasText(title) and hasClickAction() and dialog).performScrollTo().performClick()
    }

    private fun action(label: String) = compose.onNode(hasContentDescription(label) and dialog)
}
