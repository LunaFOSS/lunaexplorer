package com.lunaexplorer.app.ui

import android.net.Uri
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.ExplorerSurface
import com.lunaexplorer.app.storage.FakeShareProvider
import java.io.ByteArrayInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(LocalVaultTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class VaultDragApprovalTest : RobolectricBrowserUiTest() {
    @Test fun droppedFileIsCopiedIntoTheVaultOnlyAfterReview() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        awaitListing()
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val graph = fixture.graph
        val backing = fixture.directory.resolve("vault").apply { mkdir() }
        val root = runBlocking { graph.fileVaults.open(backing, "fixture".encodeToByteArray(), create = true, cryptomator = true).root }
        try {
            FakeShareProvider.reset()
            Robolectric.buildContentProvider(FakeShareProvider::class.java).create(FakeShareProvider.AUTHORITY)
            val name = "from elsewhere.txt"
            val uri = Uri.parse("content://${FakeShareProvider.AUTHORITY}").buildUpon().appendPath(name).build()
            val bytes = ByteArray(130_000) { it.toByte() }
            var releases = 0
            compose.runOnUiThread {
                shadowOf(compose.activity.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(bytes) }
                model.importDrop(listOf(uri), root.ref) { releases++ }
            }
            awaitText("Transfer into vault?")
            assertEquals(0, releases)
            assertTrue(graph.database.queue.value.isEmpty())
            compose.onNode(hasText("Save") and hasAnyAncestor(isDialog())).performClick()
            awaitCondition("Completed vault import", 30_000) {
                graph.database.queue.value.singleOrNull()?.status in setOf("SUCCEEDED", "FAILED", "INTERRUPTED", "PARTIAL")
            }
            val result = graph.database.queue.value.single()
            assertEquals(result.detail, "SUCCEEDED", result.status)
            assertEquals("Vault operation", result.title)
            assertEquals(1, releases)
            runBlocking {
                val provider = graph.providers.provider(root.ref)
                val copy = requireNotNull(provider.child(root.ref, name))
                assertArrayEquals(bytes, provider.openRead(copy.ref).use { it.readBytes() })
            }
        } finally {
            compose.runOnUiThread { model.lockFileVaults(root.ref.provider) }
        }
    }

    @Test fun lockVaultStaysVisibleEvenWithAnEmptyCustomMenu() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        awaitListing()
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val backing = fixture.directory.resolve("vault").apply { mkdir() }
        val root = runBlocking {
            fixture.graph.fileVaults.open(backing, "fixture".encodeToByteArray(), create = true, cryptomator = true).root
        }
        try {
            compose.runOnUiThread {
                val prefs = model.state.value.preferences
                val menus = prefs.explorerMenus.withActions(ExplorerSurface.LOCATION_MENU, emptyList())
                model.setPreferences(prefs.copy(explorerMenus = menus))
                model.navigateRoot(root)
            }
            awaitCondition("Vault open", 10_000) { model.state.value.listingRef == root.ref }
            openFolderActions()
            val popup = hasAnyAncestor(isPopup())
            compose.onNode(hasText("No actions here") and popup).assertDoesNotExist()
            compose.onNode(hasText("Lock vault") and popup).assertIsDisplayed().performClick()
            awaitCondition("Vault locked", 10_000) { root.ref.provider !in model.unlockedFileVaults.value }
        } finally {
            compose.runOnUiThread { model.lockFileVaults(root.ref.provider) }
        }
    }

    @Test fun approvalOnlyPreparesOneVaultDragAndLockClosesTheHandle() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        awaitListing()
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val graph = fixture.graph
        val backing = fixture.directory.resolve("vault").apply { mkdir() }
        val root = runBlocking { graph.fileVaults.open(backing, "fixture".encodeToByteArray(), create = true, cryptomator = true).root }
        val name = "Private file.txt"
        try {
            runBlocking {
                val provider = graph.providers.provider(root.ref)
                val entry = provider.create(root.ref, name, directory = false)
                provider.openWrite(entry.ref).use { it.write("private".encodeToByteArray()) }
            }
            compose.runOnUiThread { model.navigateRoot(root) }
            awaitText(name)
            compose.onNodeWithContentDescription("Select $name").performClick()
            fun ask() {
                compose.onNodeWithContentDescription("Selection actions").performClick()
                compose.onNode(hasText("Drag to another app") and hasAnyAncestor(isPopup())).performScrollTo().performClick()
                awaitText("Drag outside vault?")
                compose.onNodeWithText("Hold and drag to another app").assertDoesNotExist()
                compose.onNodeWithText("Preparing files…").assertDoesNotExist()
                assertEquals(null, model.state.value.vaultShare)
            }
            ask()
            compose.onNodeWithText("Cancel").performClick()
            ask()
            compose.onNodeWithText("Allow once").performClick()
            awaitText("Hold and drag to another app")
            compose.onNodeWithText("Cancel").performClick()
            ask()
            compose.onNodeWithText("Allow once").performClick()
            awaitText("Hold and drag to another app")
            compose.runOnUiThread { model.lockFileVaults(root.ref.provider) }
            awaitCondition("The vault drag handle closes when its mount is removed", 10_000) {
                compose.onAllNodesWithText("Hold and drag to another app").fetchSemanticsNodes().isEmpty()
            }
        } finally {
            compose.runOnUiThread { model.lockFileVaults(root.ref.provider) }
        }
    }
}
