package com.lunaexplorer.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.core.Entry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(LocalVaultTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class LockboxImportTest {
    private val harness = BrowserViewModelHarness()
    private val compose = createComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(harness).around(compose)

    private fun entry(file: File): Entry = runBlocking {
        val local = harness.graph.local
        local.stat(requireNotNull(local.refFor(file.path)))
    }

    @Test fun sharedTagsKeepTheirSeparatorThroughPreviewAndReview() {
        assumeTrue(System.getProperty("os.name") == "Linux")
        assertTrue(harness.awaitUntil { harness.state.ready })
        val backing = harness.directory.resolve("Vault").apply { mkdir() }
        val cache = harness.directory.resolve("Cache").apply { mkdir() }
        val source = entry(harness.directory.resolve("picture.jpg").apply { writeText("sample") })
        val vm = harness.viewModel
        val root = runBlocking {
            harness.graph.fileVaults.openLocalLockbox(backing, cache, "test password".encodeToByteArray(),
                create = true, writable = true).root
        }
        vm.navigateRoot(root)
        assertTrue(harness.awaitUntil { harness.state.listingRef == root.ref })
        compose.setContent {
            MaterialTheme {
                LockboxImportDialog(root.ref, vm, false, source, onDismiss = {})
            }
        }
        val pasted = "tag a, tag_b, tag c"
        compose.onNodeWithText("Tags").performScrollTo().performTextInput(pasted)
        compose.onNodeWithText("Commas").performScrollTo().performClick()
        compose.onNodeWithText("Preview import").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Import preview").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Change options").performScrollTo().performClick()
        compose.onNodeWithText("Tags").assertTextContains(pasted)
        compose.onNodeWithText("Commas").assertIsSelected()
        compose.onNodeWithText("Continue").performClick()
        assertTrue(harness.awaitUntil { vm.operations.vaultPrompt.value != null })
        val options = requireNotNull(vm.operations.vaultPrompt.value?.request?.tagImportOptions)
        assertEquals(listOf("tag a", "tag_b", "tag c"), options.sharedTags)
        vm.operations.cancelVaultPrompt()
        vm.lockFileVaults(root.ref.provider)
    }

    @Test fun previewAppliesCoverageOptionsAndClosesWithVault() {
        assumeTrue(System.getProperty("os.name") == "Linux")
        assertTrue(harness.awaitUntil { harness.state.ready })
        val backing = harness.directory.resolve("Vault").apply { mkdir() }
        val cache = harness.directory.resolve("Cache").apply { mkdir() }
        val source = harness.directory.resolve("Pictures").apply { mkdir() }
        source.resolve("listed.jpg").writeText("sample")
        source.resolve("other.jpg").writeText("sample")
        val manifest = harness.directory.resolve("tags.csv").apply { writeText("listed.jpg,winter") }
        val vm = harness.viewModel
        val root = runBlocking {
            harness.graph.fileVaults.openLocalLockbox(backing, cache, "test password".encodeToByteArray(),
                create = true, writable = true).root
        }
        val folder = entry(source)
        val tags = entry(manifest)
        var dismissed = false
        compose.setContent {
            MaterialTheme {
                LockboxImportDialog(root.ref, vm, false, folder, tags, onDismiss = { dismissed = true })
            }
        }
        compose.onNodeWithText("Listed files only").performScrollTo().performClick()
        compose.onNodeWithText("Preview import").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Import preview").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Files to copy").assertExists()
        compose.onNodeWithText("Unlisted files").assertExists()
        compose.onNodeWithText("2").assertDoesNotExist()
        assertEquals(0, runBlocking { vm.lockboxCatalog(root.ref.provider).fileCount })
        vm.lockFileVaults(root.ref.provider)
        compose.waitUntil(10_000) { harness.idle(); dismissed }
        compose.onNodeWithText("Import preview").assertDoesNotExist()
    }
}
