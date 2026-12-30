package com.lunaexplorer.app.ui

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.view.WindowManager
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.Screen
import com.lunaexplorer.app.model.ViewerKind
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FileVaultInstrumentedTest : BrowserUiTest() {
    @Test fun rememberedLocalVaultUnlocksWithTheEnteredPassword() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val backing = fixture.directory.resolve("Remembered vault").apply { check(mkdir()) }
        val ref = requireNotNull(fixture.graph.local.refFor(backing.path))
        val password = "local vault passphrase"
        val alreadyOpen = vm.unlockedFileVaults.value
        try {
            runBlocking { withContext(Dispatchers.Main) { vm.openFileVault(ref, password.encodeToByteArray(), create = true) } }
            val mount = requireNotNull(vm.state.value.location).ref.provider
            compose.runOnUiThread { vm.lockFileVaults(mount) }
            awaitCondition("Vault closed", 10_000) {
                mount !in vm.unlockedFileVaults.value && vm.state.value.location?.ref?.isVaultEntry != true
            }
            val folder = runBlocking { fixture.graph.providers.provider(ref).stat(ref) }
            compose.runOnUiThread { vm.showOverlay(Overlay.OpenBookmarkedVault(folder, remembered = true, kind = VaultKind.GOCRYPTFS)) }
            awaitText("Password")
            compose.onNode(hasSetTextAction() and hasText("Password")).performTextInput(password)
            compose.onNode(hasText("Unlock") and hasAnyAncestor(isDialog())).performClick()
            awaitCondition("Remembered vault opened", 30_000) { vm.state.value.directory?.ref?.isVaultEntry == true }
        } finally { compose.runOnUiThread { (vm.unlockedFileVaults.value - alreadyOpen).forEach(vm::lockFileVaults) } }
    }

    @Test fun cryptomatorFolderActionsCreateLockAndReopenTheSameVault() {
        exerciseLocalFolderVault("Cryptomator", "vault.cryptomator")
    }

    @Test fun lockboxFolderActionsCreateLockAndReopenReadOnlyOnExternalStorage() {
        exerciseLocalFolderVault("LunaLockbox", "head.llb")
    }

    private fun exerciseLocalFolderVault(format: String, header: String) {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val backing = fixture.directory.resolve("$format folder").apply { check(mkdir()) }
        fun prompt(create: Boolean) {
            compose.runOnUiThread { vm.goTo(backing.path) }
            awaitCondition("Encrypted folder loaded", 10_000) {
                vm.state.value.directoryPath == backing.path && !vm.state.value.loading
            }
            if (create) openVaultChoices() else openFolderActions()
            awaitText("$format vault")
            compose.onNodeWithText("$format vault").performScrollTo().performClick()
            awaitText("Password")
            compose.onNode(hasSetTextAction() and hasText("Password")).performTextInput("test passphrase")
        }
        fun mount(button: String): String {
            compose.onNode(hasText(button) and hasAnyAncestor(isDialog())).performClick()
            awaitCondition("$format mount", 30_000) { vm.state.value.directory?.ref?.isVaultEntry == true }
            return requireNotNull(vm.state.value.directory).ref.provider
        }
        fun lock(mount: String) {
            compose.runOnUiThread { vm.lockFileVaults(mount) }
            awaitCondition("$format locked", 10_000) {
                mount !in vm.unlockedFileVaults.value && vm.state.value.directory?.ref?.isVaultEntry != true
            }
        }
        prompt(create = true)
        compose.onNode(hasSetTextAction() and hasText("Confirm password")).performTextInput("test passphrase")
        val created = mount("Create")
        try {
            assertTrue(backing.resolve(header).isFile)
            assertFalse(backing.resolve("gocryptfs.conf").exists())
            if (format == "LunaLockbox") assertTrue(vm.canSetLockboxTags(created))
            assertTrue(compose.runOnUiThread {
                compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
            })
        } finally { lock(created) }
        prompt(create = false)
        compose.onNodeWithText("Confirm password").assertDoesNotExist()
        val reopened = mount("Unlock")
        try {
            if (format == "LunaLockbox") {
                assertTrue(vm.isLockbox(reopened))
                assertFalse(vm.canSetLockboxTags(reopened))
            }
        } finally { lock(reopened) }
    }

    @Test fun moveFromVaultSelectionToAnotherVaultSubfolder() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        fun createVault(name: String): NodeRef {
            val backing = fixture.directory.resolve(name).apply { check(mkdir()) }
            val local = requireNotNull(fixture.graph.local.refFor(backing.path))
            runBlocking { withContext(Dispatchers.Main) { vm.openFileVault(local, name.toByteArray(), create = true) } }
            return requireNotNull(vm.state.value.location?.ref)
        }
        val destination = createVault("Destination vault")
        val source = createVault("Source vault")
        try {
            val target = fixture.graph.providers.provider(destination)
            val origin = fixture.graph.providers.provider(source)
            val folder = runBlocking { target.create(destination, "Inbox", true) }
            val bytes = "moved content".encodeToByteArray()
            runBlocking {
                val file = origin.create(source, "Selected file", false)
                origin.openWrite(file.ref).use { it.write(bytes) }
            }
            compose.runOnUiThread { vm.refresh() }
            awaitText("Selected file")
            compose.onNodeWithContentDescription("Select Selected file").performClick()
            compose.onNodeWithText("More").performClick()
            compose.onNodeWithText("Move to vault").performScrollTo().performClick()
            fun choose(label: String) {
                val row = hasText(label) and hasAnyAncestor(isDialog()) and hasClickAction() and isEnabled()
                awaitCondition("Destination choice: $label", 10_000) { compose.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(row).performClick()
            }
            choose("Destination vault")
            choose("Inbox")
            choose("Choose this folder")
            awaitText("Transfer between vaults?")
            assertNotNull(runBlocking { origin.child(source, "Selected file") })
            choose("Continue")
            awaitCondition("Source removed", 30_000) { runBlocking { origin.child(source, "Selected file") == null } }
            val moved = runBlocking { requireNotNull(target.child(folder.ref, "Selected file")) }
            assertArrayEquals(bytes, runBlocking { target.openRead(moved.ref).use { it.readBytes() } })
        } finally { compose.runOnUiThread { vm.lockFileVaults(source.provider); vm.lockFileVaults(destination.provider) } }
    }

    @Test fun importSelectedFileAndFolderIntoTheVaultFolder() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val backing = fixture.directory.resolve("Import vault").apply { check(mkdir()) }
        val local = requireNotNull(fixture.graph.local.refFor(backing.path))
        runBlocking { withContext(Dispatchers.Main) { vm.openFileVault(local, "test".toByteArray(), create = true) } }
        val root = requireNotNull(vm.state.value.location?.ref)
        try {
            val vault = fixture.graph.providers.provider(root)
            val folder = runBlocking { vault.create(root, "Inbox", directory = true) }
            compose.runOnUiThread { vm.refresh() }
            awaitText("Inbox")
            compose.onNode(hasText("Inbox") and hasAnyDescendant(hasContentDescription("Select Inbox"))).performClick()
            awaitCondition("Vault destination folder", 10_000) { vm.state.value.directory?.ref == folder.ref }
            openFolderActions()
            compose.onNodeWithText("Import files and folders").performScrollTo().performClick()
            fun choose(label: String) {
                val inPicker = hasText(label) and hasAnyAncestor(isDialog()) and hasClickAction()
                awaitCondition("Picker row: $label", 10_000) { compose.onAllNodes(inPicker).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(inPicker).performClick()
            }
            choose("Test fixture")
            choose(fixture.token)
            choose("gamma.txt")
            compose.onNode(hasContentDescription("Select alpha") and hasAnyAncestor(isDialog())).performClick()
            choose("Import (2)")
            choose("Move")
            awaitText("Overwrite then delete")
            choose("Import")
            val original = fixture.directory.resolve("gamma.txt")
            awaitCondition("Imported and removed source", 30_000) {
                !original.exists() && !fixture.directory.resolve("alpha").exists() &&
                    vm.state.value.entries.any { it.name == "gamma.txt" }
            }
            val imported = vm.state.value.entries.single { it.name == "gamma.txt" }
            assertEquals("Second visible file\n", runBlocking { vault.openRead(imported.ref).bufferedReader().use { it.readText() } })
            val nested = runBlocking {
                val alpha = requireNotNull(vault.child(folder.ref, "alpha"))
                val note = requireNotNull(vault.child(alpha.ref, "alpha-note.txt"))
                vault.openRead(note.ref).bufferedReader().use { it.readText() }
            }
            assertEquals("Nested folder fixture\n", nested)
        } finally { compose.runOnUiThread { vm.lockFileVaults(root.provider) } }
    }

    @Test fun moveIntoLocalVaultThenLockAndReopen() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val folder = fixture.directory.resolve("test-vault")
        check(folder.mkdir())
        compose.runOnUiThread { vm.refresh() }
        awaitText(folder.name)
        val source = fixture.directory.resolve("beta.txt")
        val content = source.readBytes()
        compose.onNodeWithContentDescription("Select beta.txt").performClick()
        compose.onNodeWithText("Move").performClick()
        compose.onNode(hasText(folder.name) and hasAnyDescendant(hasContentDescription("Select ${folder.name}"))).performClick()
        fun enterPassword(create: Boolean) {
            val label = if (create) "Create" else "Unlock"
            awaitText("Password")
            compose.onNode(hasSetTextAction() and hasText("Password")).performTextInput("sample passphrase")
            if (create) compose.onNode(hasSetTextAction() and hasText("Confirm password")).performTextInput("sample passphrase")
            compose.onNode(hasText(label) and hasAnyAncestor(isDialog())).performClick()
            awaitCondition("Vault tab", 30_000) { vm.state.value.directory?.ref?.isVaultEntry == true }
        }
        openVaultChoices()
        compose.onNodeWithText("gocryptfs vault").performScrollTo().performClick()
        enterPassword(true)
        fun blocksScreenshots() = compose.runOnUiThread {
            compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        }
        assertTrue(blocksScreenshots())
        val captureStatus = compose.onNodeWithText("Screenshots allowed", substring = true)
        captureStatus.assertDoesNotExist()
        openVaultChoices()
        compose.onNodeWithText("Allow screenshots temporarily").performScrollTo().performClick()
        compose.waitForIdle()
        assertFalse(blocksScreenshots())
        captureStatus.assertIsDisplayed()
        compose.onNodeWithText("Paste here").performClick()
        awaitText("Transfer into vault?")
        assertTrue(source.exists())
        compose.onNode(hasText("Move") and hasAnyAncestor(isDialog())).performClick()
        awaitCondition("Verified move", 30_000) { !source.exists() && vm.state.value.entries.any { it.name == "beta.txt" } }
        assertFalse(folder.resolve("beta.txt").exists())
        val moved = vm.state.value.entries.single { it.name == "beta.txt" }
        compose.onNodeWithContentDescription("Select beta.txt").performClick()
        compose.onNodeWithText("Share").performClick()
        awaitText("Share outside vault?")
        compose.onNodeWithContentDescription("Skip share warnings this session").performClick()
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        assertFalse(vm.state.value.session.skipVaultShareWarning)
        compose.runOnUiThread { vm.clearSelection() }
        compose.runOnUiThread { vm.showOverlay(Overlay.Viewer(moved, ViewerKind.HEX)) }
        compose.onNode(hasText("Screenshots allowed", substring = true) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val chooser = instrumentation.addMonitor(IntentFilter(Intent.ACTION_CHOOSER),
            Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true)
        try {
            fun shareFromViewer() {
                compose.onNode(hasContentDescription("More") and hasAnyAncestor(isDialog())).performClick()
                compose.onNodeWithText("Share").performClick()
            }
            shareFromViewer()
            awaitText("Share outside vault?")
            assertEquals(0, chooser.hits)
            compose.onNodeWithContentDescription("Skip share warnings this session").performClick()
            compose.onNode(hasText("Share") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
            awaitCondition("Confirmed share opened the chooser", 10_000) { chooser.hits == 1 }
            shareFromViewer()
            awaitCondition("Session choice opened the chooser", 10_000) { chooser.hits == 2 }
        } finally { instrumentation.removeMonitor(chooser) }
        compose.onNode(hasContentDescription("Close") and hasAnyAncestor(isDialog())).performClick()
        openVaultChoices()
        compose.onNodeWithText("Bookmark vault").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("Name")).performTextReplacement("My test vault")
        compose.onNode(hasText("Home") and hasAnyAncestor(isDialog())).performClick()
        compose.onNode(hasText("Add") and hasAnyAncestor(isDialog())).performClick()
        awaitCondition("Vault bookmark saved", 10_000) { vm.state.value.homeBookmarks.any { it.title == "My test vault" } }
        val mounted = vm.state.value.directory?.ref
        compose.runOnUiThread { vm.showScreen(Screen.HOME) }
        compose.onNodeWithContentDescription("Options for My test vault").performClick()
        compose.onNodeWithText("Go to vault directory").performClick()
        awaitCondition("Encrypted directory reached", 10_000) { vm.state.value.directoryPath == folder.path }
        openFolderActions()
        compose.onNodeWithText("gocryptfs vault").performScrollTo().performClick()
        awaitCondition("Already open vault reached", 10_000) { vm.state.value.directory?.ref == mounted }
        assertTrue(blocksScreenshots())
        captureStatus.assertDoesNotExist()
        compose.onNode(hasSetTextAction() and hasText("Password")).assertDoesNotExist()
        openFolderActions()
        compose.onNodeWithText("Lock vault").performScrollTo().performClick()
        awaitCondition("Vault closed", 10_000) { vm.state.value.directory?.ref?.isVaultEntry == false }
        compose.runOnUiThread { vm.showScreen(Screen.HOME) }
        awaitText("My test vault")
        compose.onNode(hasClickAction() and hasText("My test vault")).performClick()
        enterPassword(false)
        try {
            awaitText("beta.txt")
            val entry = vm.state.value.entries.single { it.name == "beta.txt" }
            val provider = fixture.graph.providers.provider(entry.ref)
            assertArrayEquals(content, runBlocking { provider.openRead(entry.ref).use { it.readBytes() } })
            openVaultChoices()
            compose.onNodeWithText("Vault configuration").performScrollTo().performClick()
            awaitText("gocryptfs.conf")
            awaitCondition("Vault configuration loaded", 10_000) {
                compose.onAllNodesWithText("Luna Explorer", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        } finally { compose.runOnUiThread { vm.state.value.location?.ref?.let { vm.lockFileVaults(it.provider) } } }
    }
}
