package com.lunaexplorer.app.ui

import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.ExplorerAction
import com.lunaexplorer.app.model.ExplorerMenuLayout
import com.lunaexplorer.app.model.ExplorerSection
import com.lunaexplorer.app.model.ExplorerSurface
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class BrowserSelectionMenuUiTest : RobolectricBrowserUiTest() {
    @Test fun topMenuActsOnTheSelectedFile() {
        awaitListing()
        compose.onNodeWithContentDescription("Select beta.txt").performClick()
        compose.onNodeWithContentDescription("Selection actions").performClick()
        val popup = hasAnyAncestor(isPopup())
        for (action in listOf("Open", "Copy", "Share", "Rename", "Properties")) {
            compose.onNode(hasText(action) and popup).assertExists()
        }
        for (action in listOf("View and sort", "New folder", "Show hidden files", "Hide hidden files")) {
            compose.onNode(hasText(action) and popup).assertDoesNotExist()
        }
        compose.onNode(hasText("Properties") and popup).performScrollTo().performClick()
        val dialog = hasAnyAncestor(isDialog())
        compose.onAllNodes(hasText("beta.txt") and dialog).onFirst().assertIsDisplayed()
        compose.onNode(hasContentDescription("Back") and dialog).performClick()

        compose.onNodeWithContentDescription("Selection actions").performClick()
        compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java].clearSelection() }
        compose.onNode(hasText("Properties") and popup).assertDoesNotExist()
        openFolderActions()
        compose.onNode(hasText("View and sort") and popup).assertDoesNotExist()
        compose.onNode(hasText("View and filter") and popup).performScrollTo().performClick()
        compose.onNode(hasText("View and sort") and popup).assertExists()
        compose.onNode(hasText("hidden files", substring = true) and popup).assertExists()
    }

    @Test fun selectionSectionsRespectCapabilitiesAndReopenWithConfiguredExpansion() {
        awaitListing()
        compose.runOnUiThread {
            val model = ViewModelProvider(compose.activity)[BrowserViewModel::class.java]
            val prefs = model.state.value.preferences
            val layout = ExplorerMenuLayout(listOf(
                ExplorerSection("Inspect", listOf(ExplorerAction.PROPERTIES), collapsed = true),
                ExplorerSection("Vault files", listOf(ExplorerAction.LOCKBOX_TAGS)),
            ))
            model.setPreferences(prefs.copy(explorerMenus = prefs.explorerMenus.withLayout(ExplorerSurface.SELECTION_MENU, layout)))
        }
        compose.onNodeWithContentDescription("Select beta.txt").performClick()
        compose.onNodeWithContentDescription("Selection actions").performClick()
        val popup = hasAnyAncestor(isPopup())
        compose.onNode(hasText("Vault files") and popup).assertDoesNotExist()
        compose.onNode(hasText("Properties") and popup).assertDoesNotExist()
        compose.onNode(hasText("More actions") and popup).assertExists()
        compose.onNode(hasText("Inspect") and popup).performClick()
        compose.onNode(hasText("Properties") and popup).performClick()
        compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithContentDescription("Selection actions").performClick()
        compose.onNode(hasText("Inspect") and popup).assertExists()
        compose.onNode(hasText("Properties") and popup).assertDoesNotExist()
    }

    @Test fun topMenuCanOpenMoreForAMultipleSelection() {
        awaitListing()
        compose.onNodeWithContentDescription("Select beta.txt").performClick()
        compose.onNodeWithContentDescription("Select gamma.txt").performClick()
        compose.onNodeWithContentDescription("Selection actions").performClick()
        val popup = hasAnyAncestor(isPopup())
        compose.onNode(hasText("Open") and popup).assertDoesNotExist()
        compose.onNode(hasText("More actions") and popup).performScrollTo().performClick()

        awaitText("Add to archive")
        compose.onNodeWithText("Archives").assertExists()
        compose.onNodeWithText("File details").assertExists()
        compose.onNodeWithText("Look inside").assertDoesNotExist()
        compose.onNodeWithText("Go to location").assertDoesNotExist()
        compose.onNodeWithText("Properties").performScrollTo().performClick()
        compose.onNode(hasText("2 items") and hasAnyAncestor(isDialog())).assertIsDisplayed()
    }

    @Test fun promotedActionsWorkFromTheSelectionBarAndPopup() {
        awaitListing()
        compose.runOnUiThread {
            val viewModel = ViewModelProvider(compose.activity)[BrowserViewModel::class.java]
            val prefs = viewModel.state.value.preferences
            val menus = prefs.explorerMenus
                .withActions(ExplorerSurface.SELECTION_BAR, listOf(ExplorerAction.PROPERTIES))
                .withActions(ExplorerSurface.SELECTION_MENU, listOf(ExplorerAction.ADD_TO_ARCHIVE))
            viewModel.setPreferences(prefs.copy(explorerMenus = menus))
        }
        compose.onNodeWithContentDescription("Select beta.txt").performClick()
        compose.onNodeWithText("Copy").assertDoesNotExist()
        compose.onNodeWithText("More").assertIsDisplayed()
        compose.onNodeWithText("Properties").performClick()
        val dialog = hasAnyAncestor(isDialog())
        compose.onAllNodes(hasText("beta.txt") and dialog).onFirst().assertIsDisplayed()
        compose.onNode(hasContentDescription("Back") and dialog).performClick()

        compose.onNodeWithContentDescription("Selection actions").performClick()
        val popup = hasAnyAncestor(isPopup())
        compose.onNode(hasText("Rename") and popup).assertDoesNotExist()
        compose.onNode(hasText("Add to archive") and popup).performClick()
        compose.onNode(hasText("Add to archive") and dialog).assertIsDisplayed()
    }

    @Test fun moreLabelsVisibleGroupsInTheChosenOrder() {
        awaitListing()
        compose.runOnUiThread {
            val viewModel = ViewModelProvider(compose.activity)[BrowserViewModel::class.java]
            val preferences = viewModel.state.value.preferences
            val actions = listOf(ExplorerAction.PROPERTIES, ExplorerAction.ADD_TO_ARCHIVE, ExplorerAction.SHARE_WITHOUT_METADATA)
            viewModel.setPreferences(preferences.copy(explorerMenus = preferences.explorerMenus.withActions(ExplorerSurface.SELECTION_MORE, actions)))
        }
        compose.onNodeWithContentDescription("Select beta.txt").performClick()
        compose.onNodeWithText("More").performClick()
        awaitText("File details")
        val details = compose.onNodeWithText("File details").getUnclippedBoundsInRoot()
        val archives = compose.onNodeWithText("Archives").getUnclippedBoundsInRoot()
        assertTrue(details.top < archives.top)
        compose.onNodeWithText("Transfer and share").assertDoesNotExist()
        compose.onNodeWithText("Open").assertDoesNotExist()
    }

    @Test fun moreCanArrangeSelectedPdfsForMerging() {
        awaitListing()
        for (name in listOf("01-first.pdf", "02-second.pdf")) fixture.directory.resolve(name).writeText("%PDF-1.7")
        compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java].refresh() }
        awaitText("02-second.pdf")
        compose.onNodeWithContentDescription("Select 01-first.pdf").performClick()
        compose.onNodeWithContentDescription("Select 02-second.pdf").performClick()
        compose.onNodeWithText("More").performClick()
        compose.onNodeWithText("Merge PDFs").performScrollTo().performClick()

        val dialog = hasAnyAncestor(isDialog())
        compose.onNode(hasText("1. 01-first.pdf") and dialog).assertExists()
        compose.onNode(hasContentDescription("Move 02-second.pdf up") and dialog).performClick()
        compose.onNode(hasText("1. 02-second.pdf") and dialog).assertExists()
        compose.onNode(hasText("2. 01-first.pdf") and dialog).assertExists()
    }
}
