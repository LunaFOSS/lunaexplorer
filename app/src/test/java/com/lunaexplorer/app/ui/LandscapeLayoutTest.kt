package com.lunaexplorer.app.ui

import android.graphics.Insets
import android.view.DisplayCutout
import android.view.View
import android.view.Window
import android.view.WindowInsets
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.Screen
import com.lunaexplorer.app.model.ViewMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class, qualifiers = "w986dp-h443dp-land-xhdpi")
class LandscapeLayoutTest : RobolectricBrowserUiTest() {
    private fun applyInsets(window: Window, reversed: Boolean = false) {
        compose.runOnUiThread {
            val cutout = with(compose.density) { 66.dp.roundToPx() }
            val buttons = with(compose.density) { 48.dp.roundToPx() }
            val insets = WindowInsets.Builder()
                .setDisplayCutout(DisplayCutout.Builder().setSafeInsets(
                    if (reversed) Insets.of(0, 0, cutout, 0) else Insets.of(cutout, 0, 0, 0)
                ).build())
                .setInsets(WindowInsets.Type.navigationBars(),
                    if (reversed) Insets.of(buttons, 0, 0, 0) else Insets.of(0, 0, buttons, 0))
                .build()
            window.findViewById<View>(android.R.id.content).dispatchApplyWindowInsets(insets)
        }
        compose.waitForIdle()
    }

    private fun openStorage() = compose.run {
        runOnUiThread { ViewModelProvider(activity)[BrowserViewModel::class.java].showScreen(Screen.STORAGE) }
        onNode(hasScrollAction() and hasAnyDescendant(hasText("Duplicate files"))).getBoundsInRoot()
    }

    @Test fun browserPagesStartAtTheDividerAndToolbarAvoidsSystemButtons() {
        awaitListing()
        val width = compose.onRoot().getBoundsInRoot().right
        val back = compose.onNodeWithContentDescription("Back")
        val actions = compose.onNodeWithContentDescription("Folder actions")
        val home = compose.onNode(hasText("Home") and hasClickAction())
        val start = fileList().getBoundsInRoot().left
        applyInsets(compose.activity.window)
        assertEquals(start.value, fileList().getBoundsInRoot().left.value, 1f)
        assertTrue(home.getBoundsInRoot().left >= 66.dp)
        assertTrue(actions.getBoundsInRoot().right <= width - 48.dp)
        assertTrue(fileList().getBoundsInRoot().left <= back.getBoundsInRoot().left)
        compose.runOnUiThread {
            val model = ViewModelProvider(compose.activity)[BrowserViewModel::class.java]
            model.setPreferences(model.state.value.preferences.copy(view = ViewMode.GRID_SMALL))
        }
        compose.onNodeWithContentDescription("Select alpha").assertDoesNotExist()
        assertEquals(start.value, fileList().getBoundsInRoot().left.value, 1f)
        applyInsets(compose.activity.window, reversed = true)
        assertTrue(home.getBoundsInRoot().left >= 48.dp)
        assertTrue(actions.getBoundsInRoot().right <= width - 66.dp)
        home.performClick()
        val page = compose.onNodeWithTag("home-screen").getBoundsInRoot()
        assertEquals(start.value, page.left.value, 1f)
        assertEquals((width - 66.dp).value, page.right.value, 1f)
        val storage = openStorage()
        assertEquals(page.left, storage.left)
        assertEquals(page.right, storage.right)
    }

    @Test @Config(qualifiers = "w393dp-h852dp-port-xhdpi")
    fun portraitStorageAndFileListReserveTheBottomNavigationBarOnce() {
        awaitListing()
        val window = compose.onRoot().getBoundsInRoot()
        compose.runOnUiThread {
            val bottom = with(compose.density) { 48.dp.roundToPx() }
            val insets = WindowInsets.Builder()
                .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, bottom))
                .build()
            compose.activity.findViewById<View>(android.R.id.content).dispatchApplyWindowInsets(insets)
        }
        val files = fileList().getBoundsInRoot()
        assertEquals(window.bottom - 48.dp, files.bottom)
        assertEquals(window.left, files.left)
        assertEquals(window.right, files.right)
        assertEquals(files.bottom, openStorage().bottom)
    }

    @Test @Config(qualifiers = "w770dp-h360dp-land-xhdpi")
    fun compactLandscapeKeepsBothToolbarEndsAndListingInsideSafeArea() {
        awaitListing()
        val width = compose.onRoot().getBoundsInRoot().right
        applyInsets(compose.activity.window)
        assertTrue(compose.onNodeWithContentDescription("Locations").getBoundsInRoot().left >= 66.dp)
        assertTrue(compose.onNodeWithContentDescription("Folder actions").getBoundsInRoot().right <= width - 48.dp)
        assertEquals(66f, fileList().getBoundsInRoot().left.value, 1f)
        assertEquals((width - 48.dp).value, fileList().getBoundsInRoot().right.value, 1f)
    }

    @Test fun settingsCoversBrowserAndKeepsActionsClearOfSystemBars() {
        awaitListing()
        val window = compose.onRoot().getBoundsInRoot()
        openSettingsPage("About")
        val dialog = requireNotNull(ShadowDialog.getLatestDialog().window)
        assertEquals(0, dialog.attributes.fitInsetsTypes and WindowInsets.Type.systemBars())
        applyInsets(dialog)
        val page = compose.onNode(isDialog()).getBoundsInRoot()
        assertEquals(window, page)
        val back = compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog()))
        assertTrue(back.getBoundsInRoot().left >= 66.dp)
        assertTrue(compose.onNodeWithContentDescription("Search settings").getBoundsInRoot().right <= window.right - 48.dp)
        compose.onNode(hasText("Open source licenses") and hasClickAction()).performScrollTo().performClick()
        compose.waitForIdle()
        val licenses = requireNotNull(ShadowDialog.getLatestDialog().window)
        assertEquals(0, licenses.attributes.fitInsetsTypes and WindowInsets.Type.systemBars())
        applyInsets(licenses)
        assertTrue(compose.onNodeWithText("Third-party notices").getBoundsInRoot().left >= 66.dp)
        compose.onNodeWithContentDescription("Close").performClick()
        back.performClick()
        compose.onNodeWithText("Search settings").assertIsDisplayed()
        back.performClick()
        compose.onNodeWithContentDescription("Folder actions").assertIsDisplayed()
    }
}
