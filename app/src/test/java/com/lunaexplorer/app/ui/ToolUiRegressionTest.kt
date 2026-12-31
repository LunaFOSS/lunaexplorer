package com.lunaexplorer.app.ui

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.window.SecureFlagPolicy
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.BrowserTab
import com.lunaexplorer.app.model.Clipboard
import com.lunaexplorer.app.model.Crumb
import com.lunaexplorer.app.model.ExplorerAction
import com.lunaexplorer.app.model.ExplorerSurface
import com.lunaexplorer.app.model.Location
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.Screen
import com.lunaexplorer.app.model.View
import com.lunaexplorer.app.storage.InstalledApp
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.FileVersionHistory
import com.lunaexplorer.core.HiddenVersionCursor
import com.lunaexplorer.core.HiddenVersionFile
import com.lunaexplorer.core.HiddenVersionPage
import com.lunaexplorer.core.MemoryStorageProvider
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.SearchFilter
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.StorageRoot
import com.lunaexplorer.core.StorageVersionHistory
import com.lunaexplorer.core.StoredFileVersion
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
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
class ToolUiRegressionTest {
    private val harness = BrowserViewModelHarness().startingWith {
        File(it, "alpha.txt").writeText("a")
        File(it, "beta.txt").writeText("b")
    }.withSession { it.copy(preferences = it.preferences.copy(thumbnails = false)) }
    private val compose = createComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(harness).around(compose)

    private fun listed() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        harness.viewModel.showScreen(Screen.BROWSER)
        assertTrue(harness.awaitUntil { harness.state.entries.size == 2 })
    }

    @Test fun `package extraction uses the chosen writable folder reference`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val storage = MemoryStorageProvider("package-exports")
        val folder = storage.folder(storage.root, "Backups")
        harness.graph.providers.register(object : StorageProvider by storage {
            override suspend fun roots() = listOf(StorageRoot(storage.root, "Export storage"))
        })
        harness.viewModel.refreshAccess()
        assertTrue(harness.awaitUntil { harness.state.roots.any { it.ref == storage.root } })
        val base = File(harness.directory, "base.apk").apply { writeText("base package") }
        val split = File(harness.directory, "split.apk").apply { writeText("split package") }
        val app = InstalledApp("com.example.package", "Example", "1", 1, system = false,
            enabled = true, debuggable = false, minSdk = 26, targetSdk = 36, installed = 0, updated = 0,
            installer = null, uid = 12345, sharedUserId = null, dataDir = null, sourceDir = base.path,
            splitDirs = listOf(split.path), apkBytes = base.length() + split.length(), permissions = emptyList(),
            grantedPermissions = emptySet(), certificates = emptyList())
        compose.setContent { MaterialTheme { AppDetailScreen(app, harness.viewModel) {} } }

        compose.onNodeWithText("Extract as XAPK").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Export storage").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Export storage").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Backups").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Backups").performClick()
        val choose = hasText("Choose this folder") and isEnabled()
        compose.waitUntil(5_000) { compose.onAllNodes(choose).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Verify (SHA-256)").assertIsOff().performClick()
        compose.onNode(choose).performClick()

        assertTrue(harness.awaitUntil { harness.graph.database.queue.value.isNotEmpty() })
        val queued = harness.graph.database.queue.value.single()
        val request = runBlocking { requireNotNull(harness.graph.database.request(queued.id)) }
        assertEquals(folder, request.destination)
        assertEquals("Example-1.xapk", request.name)
        assertEquals(true, request.verify)
        runBlocking {
            ZipInputStream(harness.graph.incoming.openRead(request.sources.single())).use { bundle ->
                val first = requireNotNull(bundle.nextEntry)
                assertEquals("base.apk", first.name)
                assertEquals(ZipEntry.STORED, first.method)
                assertEquals("base package", bundle.readBytes().decodeToString())
            }
        }
    }

    @Test fun `recovering a hidden file offers verification when confirming the chosen version`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val storage = MemoryStorageProvider("versions")
        val hidden = NodeRef(storage.id, "hidden")
        val ref = storage.file(storage.root, "old.txt", "retained")
        val older = StoredFileVersion(runBlocking { storage.stat(ref) }, 100, current = false)
        harness.graph.providers.register(object : StorageProvider by storage, StorageVersionHistory {
            override fun supportsVersionHistory(ref: NodeRef, directory: Boolean) = true
            override suspend fun hiddenVersionFiles(folder: NodeRef, cursor: HiddenVersionCursor?) =
                HiddenVersionPage(listOf(HiddenVersionFile(hidden, "deleted.txt", 200)), next = null)
            override suspend fun versionHistory(ref: NodeRef) =
                FileVersionHistory(ref, listOf(older), current = null, hidden = true, canRestore = true)
            override fun restoreVersion(history: FileVersionHistory, version: StoredFileVersion) =
                OperationRequest(type = OperationType.COPY, sources = listOf(version.entry.ref),
                    destination = storage.root, name = "deleted.txt")
        })
        val overlay = Overlay.VersionHistory(storage.root, "Versions", hiddenFiles = true)
        compose.setContent {
            MaterialTheme { VersionHistoryDialog(overlay, harness.state, harness.viewModel) {} }
        }
        compose.onNodeWithText("deleted.txt").performClick()
        compose.onNodeWithText("Verify (SHA-256)").assertDoesNotExist()
        compose.onNodeWithText("Restore as latest").performClick()
        compose.onNodeWithText("Verify (SHA-256)").assertIsOff().performClick()
        compose.onNodeWithText("Restore").performClick()
        assertTrue(harness.awaitUntil { harness.graph.database.queue.value.isNotEmpty() })
        val queued = harness.graph.database.queue.value.single()
        val request = runBlocking { requireNotNull(harness.graph.database.request(queued.id)) }
        assertEquals(listOf(ref), request.sources)
        assertEquals(true, request.verify)
    }

    @Composable
    private fun Header(state: BrowserState, onBookmark: () -> Unit = {}) {
        PathBar(state, harness.viewModel, wide = false, onMenu = {}, onSearch = {},
            onView = {}, onFilter = {}, onPinPath = {}, onAddBookmarkPath = onBookmark,
            onCreate = {}, onNewFile = {}, onProperties = {}, onGoToPath = {}, onSystemBrowser = {})
    }

    @Test fun `the folder header shows when a vault can be captured`() {
        listed()
        val local = harness.state
        val ref = NodeRef("vault-work", "root")
        val tab = BrowserTab(history = listOf(Location(listOf(Crumb(ref, "Work")))))
        val vault = local.copy(tabs = listOf(tab), activeTabId = tab.id, view = View.Folder(ref, listingRef = ref))
        var state by mutableStateOf(vault)
        var policy by mutableStateOf(VaultScreenshots())
        compose.setContent {
            val window = if (policy.secureBrowser(state)) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit
            CompositionLocalProvider(LocalVaultScreenshots provides policy, LocalVaultWindowPolicy provides window) {
                MaterialTheme { Header(state) }
            }
        }

        val indicator = compose.onNodeWithText("Screenshots allowed", substring = true)
        indicator.assertDoesNotExist()
        compose.runOnIdle { policy = VaultScreenshots(allowed = ref.provider) }
        indicator.assertIsDisplayed()
        compose.runOnIdle {
            state = vault.copy(clipboard = Clipboard(listOf(Entry(NodeRef("vault-other", "entry"), "Other", false)), move = false))
        }
        indicator.assertDoesNotExist()
        compose.runOnIdle {
            policy = VaultScreenshots(block = false)
            state = vault.copy(preferences = vault.preferences.copy(blockVaultScreenshots = false))
        }
        indicator.assertIsDisplayed()
        compose.runOnIdle { state = local }
        indicator.assertDoesNotExist()
    }

    @Test fun `tool page menus retain bookmarks and tabs without hidden-folder actions`() {
        listed()
        var bookmarks = 0
        compose.setContent {
            MaterialTheme {
                val state by harness.viewModel.state.collectAsState()
                Header(state) { bookmarks++ }
            }
        }
        val irrelevant = listOf("New folder", "New file", "Filter this folder", "Filter files", "View and sort",
            "Select all", "Show hidden files", "Hide hidden files", "Forward", "Refresh", "Properties", "Open in system files app")
        for (screen in listOf(Screen.STORAGE, Screen.APPS, Screen.RECYCLE_BIN, Screen.HOME)) {
            compose.runOnIdle { harness.viewModel.showScreen(screen) }
            compose.onNodeWithContentDescription("Page actions").performClick()
            compose.onNodeWithText("Bookmark").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithText("New tab").assertIsDisplayed().assertIsEnabled()
            irrelevant.forEach { compose.onNodeWithText(it).assertDoesNotExist() }
            compose.onNodeWithText("Bookmark").performClick()
        }
        assertEquals("The retained bookmark action must still invoke its callback", 4, bookmarks)

        compose.runOnIdle { harness.viewModel.showScreen(Screen.BROWSER) }
        compose.onNodeWithContentDescription("Folder actions").performClick()
        compose.onNodeWithText("New file").assertExists()
        compose.onNodeWithText("New folder").assertExists()
        compose.onNodeWithText("Properties").assertExists()
    }

    @Test fun `changing to search results dismisses the folder menu and offers result actions`() {
        listed()
        val folder = harness.state
        var state by mutableStateOf(folder)
        compose.setContent { MaterialTheme { Header(state) } }

        compose.onNodeWithContentDescription("Folder actions").performClick()
        compose.onNodeWithText("New file").assertExists()
        compose.onNodeWithText("Forward").assertDoesNotExist()
        compose.runOnIdle { state = folder.copy(view = View.Search(requireNotNull(folder.location).ref, SearchFilter("alpha"))) }

        compose.onNodeWithText("New file").assertDoesNotExist()
        compose.onNodeWithText("Filter files").assertDoesNotExist()
        compose.onNodeWithContentDescription("Results actions").performClick()
        listOf("Filter files", "View and sort", "Refresh").forEach { compose.onNodeWithText(it).assertExists() }
        listOf("New folder", "New file", "Show hidden files", "Hide hidden files", "Properties").forEach {
            compose.onNodeWithText(it).assertDoesNotExist()
        }
    }

    @Test fun `a custom location menu orders chosen actions and still filters by context`() {
        listed()
        val initial = harness.state
        val menus = initial.preferences.explorerMenus.withActions(ExplorerSurface.LOCATION_MENU,
            listOf(ExplorerAction.NEW_TAB, ExplorerAction.NEW_FOLDER, ExplorerAction.REFRESH))
        val folder = initial.copy(preferences = initial.preferences.copy(explorerMenus = menus))
        var state by mutableStateOf(folder)
        compose.setContent { MaterialTheme { Header(state) } }

        compose.onNodeWithContentDescription("Folder actions").performClick()
        val newTab = compose.onNodeWithText("New tab").fetchSemanticsNode().boundsInRoot
        val newFolder = compose.onNodeWithText("New folder").fetchSemanticsNode().boundsInRoot
        assertTrue(newTab.top < newFolder.top)
        compose.onNodeWithText("View and sort").assertDoesNotExist()
        compose.onNodeWithText("Refresh").assertExists()

        compose.runOnIdle { state = folder.copy(view = View.Search(requireNotNull(folder.location).ref, SearchFilter("alpha"))) }
        compose.onNodeWithContentDescription("Results actions").performClick()
        compose.onNodeWithText("New tab").assertExists()
        compose.onNodeWithText("Refresh").assertExists()
        compose.onNodeWithText("New folder").assertDoesNotExist()
        compose.onNodeWithText("View and sort").assertDoesNotExist()
    }

    private lateinit var backDispatcher: OnBackPressedDispatcher

    private fun storageSelections() {
        listed()
        harness.viewModel.showScreen(Screen.STORAGE)
        val rows = harness.state.entries.map { entry ->
            AnalysisRow(entry.ref.key, entry.name, entry.mimeType, entry.size, entry = entry)
        }
        compose.setContent {
            MaterialTheme {
                val state by harness.viewModel.state.collectAsState()
                backDispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
                BackHandler(enabled = harness.viewModel.canGoBack()) { harness.viewModel.back() }
                Column {
                    Header(state)
                    AnalysisFiles(rows.take(1), viewModel = harness.viewModel, onReveal = {}, onDelete = {})
                    AnalysisFiles(rows.drop(1), viewModel = harness.viewModel, onReveal = {}, onDelete = {})
                }
            }
        }
        compose.onNodeWithText("alpha.txt").performTouchInput { longClick() }
        compose.onNodeWithText("beta.txt").performTouchInput { longClick() }
        compose.onAllNodesWithText("Remove 1").assertCountEquals(2)
        compose.runOnIdle { assertTrue(harness.state.toolSelectionActive) }
    }

    private fun assertStorageSelectionsCleared() {
        compose.onNodeWithText("Remove 1").assertDoesNotExist()
        compose.onNodeWithText("Tick none").assertDoesNotExist()
        compose.onNodeWithText("alpha.txt").assertIsDisplayed()
        compose.onNodeWithText("beta.txt").assertIsDisplayed()
        compose.runOnIdle {
            assertFalse(harness.state.toolSelectionActive)
            assertEquals("Back clears all cards before navigating away", Screen.STORAGE, harness.state.screen)
        }
    }

    @Test fun `storage toolbar back clears ticked files across cards before leaving`() {
        storageSelections()
        compose.onNodeWithContentDescription("Back").performClick()
        assertStorageSelectionsCleared()
    }

    @Test fun `storage system back clears ticked files across cards before leaving`() {
        storageSelections()
        compose.runOnIdle { backDispatcher.onBackPressed() }
        assertStorageSelectionsCleared()
    }

    @Test fun `adding a sidebar bookmark leaves the drawer open after cancelling its dialog`() {
        listed()
        val actions = LunaActions(grantFolder = {}, shareFiles = { null }, openWith = { _, _, _ -> },
            shareReport = {}, requestFullAccess = {}, openSystemBrowser = {})
        compose.setContent { LunaApp(harness.viewModel, actions) }
        compose.onNodeWithContentDescription("Locations").performClick()
        val openDrawer = SemanticsMatcher.keyIsDefined(SemanticsProperties.PaneTitle) and
            SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)
        val add = hasText("Add") and hasAnyAncestor(openDrawer)
        compose.onNode(hasScrollAction() and hasAnyAncestor(openDrawer)).performScrollToNode(hasText("Add"))
        compose.onNode(add).performClick()
        compose.onNodeWithText("Add bookmark").assertIsDisplayed()
        compose.runOnIdle { assertTrue(harness.state.overlay is Overlay.AddBookmark) }
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        compose.waitForIdle()
        compose.onNode(hasText("BOOKMARKS") and hasAnyAncestor(openDrawer)).assertIsDisplayed()
        compose.onNode(add).assertIsDisplayed()
    }
}
