package com.lunaexplorer.app.ui

import androidx.activity.OnBackPressedDispatcherOwner
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.*
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.MediaCategory
import com.lunaexplorer.app.storage.cryptomator.WebDavTlsIdentity
import com.lunaexplorer.app.storage.cryptomator.WebDavTlsServer
import com.lunaexplorer.app.storage.cryptomator.serveWebDavVault
import com.lunaexplorer.app.storage.lockbox.LocalLockboxStore
import com.lunaexplorer.app.storage.lockbox.MemoryLockboxStore
import com.lunaexplorer.app.storage.lockbox.NativeLockbox
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(LocalVaultTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class BrowserSettingsUiTest : RobolectricBrowserUiTest() {

    @Test fun advancedSettingsChangePlaybackAndOverwriteIndependently() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Advanced")
        val background = compose.onNodeWithContentDescription("Allow background playback while Luna is locked")
        val pip = compose.onNodeWithContentDescription("Allow picture in picture while Luna is locked")
        background.performScrollTo().performClick().assertIsOff()
        pip.performScrollTo().assertIsOn().performClick().assertIsOff()
        background.performScrollTo().performClick().assertIsOn()
        compose.onNodeWithContentDescription("Overwrite before deleting by default").performScrollTo().performClick()
        compose.onNodeWithText("Everywhere").performScrollTo().performClick()
        compose.runOnIdle {
            val preferences = vm.state.value.preferences
            assertTrue(preferences.playbackWhileAppLocked)
            assertTrue(!preferences.pipWhileAppLocked)
            assertTrue(preferences.overwriteBeforeDelete)
        }
    }

    @Test fun thumbnailQualityAppliesOnceTheDragEnds() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Appearance")
        compose.onNodeWithText("Thumbnail quality").performScrollTo().performClick()
        val context = ThumbnailContext.FILE_LIST
        val slider = compose.onNodeWithContentDescription(context.label).performScrollTo()
        slider.performTouchInput {
            down(percentOffset(.2f, .5f))
            moveTo(center)
            moveTo(percentOffset(.8f, .5f))
        }
        val preview = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current.toInt()
        assertTrue(preview > 150)
        compose.onNodeWithText("$preview%").assertIsDisplayed()
        assertTrue(context !in vm.state.value.preferences.thumbnailPercentages)
        slider.performTouchInput { up() }
        compose.runOnIdle { assertEquals(preview, vm.state.value.preferences.thumbnailPercentages[context]) }
    }

    @Test fun thumbnailQualityCanBeChangedAndResetIndependentlyOfTheGalleryToggle() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Appearance")
        compose.onNodeWithText("Thumbnail quality").performScrollTo().performClick()
        fun change(context: ThumbnailContext, percent: Int) {
            compose.onNodeWithContentDescription(context.label).performScrollTo()
                .performSemanticsAction(SemanticsActions.SetProgress) { it(percent.toFloat()) }
            compose.onNodeWithText("$percent%").assertExists()
        }
        change(ThumbnailContext.FILE_GRID, 93)
        change(ThumbnailContext.LOCKBOX_GALLERY, 137)
        compose.runOnIdle {
            assertEquals(mapOf(ThumbnailContext.FILE_GRID to 93, ThumbnailContext.LOCKBOX_GALLERY to 137),
                vm.state.value.preferences.thumbnailPercentages)
        }
        compose.onNodeWithText("Reset thumbnail quality").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(vm.state.value.preferences.thumbnailPercentages.isEmpty()) }
        compose.onNodeWithText("150%").assertExists()
    }

    @Test fun lockboxGalleryDefaultLivesWithTheWriteDefaults() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Vaults")
        compose.onNodeWithText("LunaLockbox").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Open Lockbox searches in gallery view").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Allow LunaLockbox writes by default").performScrollTo().assertIsOff()
        compose.runOnIdle { assertTrue(vm.state.value.preferences.lockboxGalleryByDefault) }
    }

    @Test fun vaultSettingsAllowMoveAsTheInitialImportChoice() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Vaults")
        compose.onNodeWithContentDescription("Move by default when importing").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(vm.state.value.preferences.moveOnVaultImport) }
    }

    @Test
    fun startupEmojiRequestsCanBeEnabledAndDisabledFromAdvancedSettings() {
        awaitListing()
        openSettingsPage("Advanced")
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val toggle = compose.onNodeWithText("Request updated emoji font on startup")
        toggle.performScrollTo().performClick()
        awaitCondition("Emoji font request enabled", 10_000) { viewModel.state.value.preferences.requestEmojiFontOnStartup }
        toggle.performClick()
        awaitCondition("Emoji font request disabled", 10_000) { !viewModel.state.value.preferences.requestEmojiFontOnStartup }
    }

    @Test
    fun appLockTimeoutCombinesHoursMinutesAndSeconds() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread {
            viewModel.setPreferences(viewModel.state.value.preferences.copy(appScreenLockTimeoutSeconds = 90))
        }
        openSettingsPage("Advanced")
        val hours = compose.onNodeWithText("Hours")
        val minutes = compose.onNodeWithText("Minutes")
        val seconds = compose.onNodeWithText("Seconds")
        hours.performScrollTo().performTextReplacement("2")
        assertEquals(7_290, viewModel.state.value.preferences.appScreenLockTimeoutSeconds)
        minutes.performTextReplacement("15")
        seconds.performTextReplacement("42")
        assertEquals(8_142, viewModel.state.value.preferences.appScreenLockTimeoutSeconds)
        hours.performTextReplacement("99999999")
        assertEquals(8_142, viewModel.state.value.preferences.appScreenLockTimeoutSeconds)
        hours.performTextClearance()
        minutes.performTextClearance()
        seconds.performTextClearance()
        assertEquals(0, viewModel.state.value.preferences.appScreenLockTimeoutSeconds)
        compose.onNodeWithText("Immediate").assertExists()
    }

    @Test
    fun customHistoryLimitOnlyTakesEffectWhenApplied() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Advanced")
        val menu = compose.onNodeWithContentDescription("Operation history limit")
        menu.performScrollTo().performClick()
        compose.onNodeWithText("Keep latest 250").performScrollTo().performClick()
        menu.performClick()
        compose.onNodeWithText("Custom…").performScrollTo().performClick()
        val entries = compose.onNodeWithText("Entries")
        val apply = compose.onNodeWithText("Apply")
        entries.performScrollTo().performTextReplacement("10001")
        apply.assertIsNotEnabled()
        entries.performTextReplacement("3")
        assertEquals(250, viewModel.state.value.preferences.operationHistoryLimit)
        entries.performTextReplacement("347")
        apply.performScrollTo().performClick()
        assertEquals(347, viewModel.state.value.preferences.operationHistoryLimit)
        menu.performScrollTo().performClick()
        compose.onNodeWithText("Keep all").performScrollTo().performClick()
        assertEquals(null, viewModel.state.value.preferences.operationHistoryLimit)
    }

    private fun cryptomatorStorage(storage: String) {
        openSettingsPage("Vaults")
        compose.onNodeWithText("Cryptomator").performScrollTo().performClick()
        compose.onNode(hasText(storage) and hasClickAction()).performScrollTo().performClick()
    }

    private fun lockboxStorage(storage: String) {
        openSettingsPage("Vaults")
        compose.onNodeWithText("LunaLockbox").performScrollTo().performClick()
        compose.onNode(hasText(storage) and hasClickAction()).performScrollTo().performClick()
    }

    @Test fun localLockboxSettingsChooseAnExistingVaultWithoutRemoteCredentials() {
        awaitListing()
        val backing = fixture.directory.resolve("Local Lockbox").apply { mkdir() }
        backing.resolve("head.llb").writeText("test head")
        lockboxStorage("Local")
        awaitText("Choose a LunaLockbox folder")
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Test fixture").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Test fixture").onLast().performClick()
        fun visit(name: String) {
            val folder = hasText(name) and hasClickAction() and hasAnyAncestor(isDialog())
            compose.waitUntil(10_000) { compose.onAllNodes(folder).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(folder).performClick()
        }
        visit(fixture.token)
        visit(backing.name)
        val choose = hasText("Choose this folder") and isEnabled()
        compose.waitUntil(10_000) { compose.onAllNodes(choose).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(choose).performClick()
        awaitText("Unlock")
        compose.onNodeWithText("Open LunaLockbox vault").assertExists()
        compose.onNodeWithText("Username").assertDoesNotExist()
        compose.onNodeWithText("Server password").assertDoesNotExist()
        compose.onNodeWithContentDescription("Allow writes for this session").assertIsOff()
    }

    @Test fun lockboxSmbCreationRequiresExplicitWriteConsentForThisDestination() {
        awaitListing()
        lockboxStorage("SMB")
        awaitText("Vault folder URL")
        val dialog = ShadowDialog.getLatestDialog()
        assertTrue(dialog.window!!.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
        val writes = compose.onNodeWithContentDescription("Allow writes for this session")
        writes.assertIsOff()
        compose.onNodeWithText("New vault").performScrollTo().performClick()
        compose.onNodeWithText("XChaCha20-Poly1305").performScrollTo().performClick()
        compose.onNode(hasText("AES-256-GCM-SIV") and hasAnyAncestor(isPopup())).performClick()
        for ((field, text) in listOf("Vault folder URL" to "smb://nas/share/vault", "Username" to "owner",
            "Server password" to "server-secret", "Vault password" to "vault-password", "Confirm password" to "vault-password")) {
            compose.onNodeWithText(field).performScrollTo().performTextInput(text)
        }
        val create = compose.onNodeWithText("Create")
        create.assertIsNotEnabled()
        writes.performScrollTo().performClick()
        compose.onNodeWithText("Allow writes").performClick()
        create.assertIsEnabled()
        compose.onNodeWithText("Vault folder URL").performScrollTo().performTextReplacement("smb://nas/share/other")
        writes.assertIsOff()
        create.assertIsNotEnabled()
    }

    private fun withReadOnlyLockbox(tag: String = "private-tag", untagged: String = "other.jpg",
        test: (BrowserViewModel, String, WebDavTlsServer) -> Unit) {
        org.junit.Assume.assumeTrue(System.getProperty("os.name") == "Linux")
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val store = MemoryLockboxStore()
        NativeLockbox(store).use {
            it.open("vault-password".encodeToByteArray(), create = true)
            it.add("private/photo.jpg", 1L, byteArrayOf(0).inputStream(), listOf(tag, "category:pet"))
            it.add("private/$untagged", 1L, byteArrayOf(65).inputStream())
        }
        WebDavTlsServer { request ->
            val data = store.objects[request.requestURI.path.removePrefix("/vault/")]
            if (request.requestMethod != "GET" || data == null) request.sendResponseHeaders(404, -1)
            else {
                request.sendResponseHeaders(200, data.size.toLong())
                request.responseBody.write(data)
            }
        }.use { server ->
            lockboxStorage("WebDAV")
            compose.onNodeWithText("Vault folder URL").performScrollTo().performTextInput(server.url)
            compose.onNodeWithText("Vault password").performScrollTo().performTextInput("vault-password")
            compose.onNodeWithText("Unlock").performScrollTo().performClick()
            awaitText("Trust for this session")
            compose.onNodeWithText("Trust for this session").performScrollTo().performClick()
            awaitText("private")
            val mount = vm.unlockedFileVaults.value.single()
            try {
                test(vm, mount, server)
                assertTrue(server.requests.all { it.first == "GET" })
            } finally {
                compose.runOnUiThread { vm.lockFileVaults(mount) }
            }
        }
    }

    @Test fun lockboxDetailsShowTheUnlockedCatalogAndOpenTheEncryptedTagList() {
        withReadOnlyLockbox { _, _, server ->
            openVaultChoices()
            compose.onNode(hasText("Bookmark vault") and hasAnyAncestor(isPopup())).assertExists()
            compose.onNodeWithText("Vault details").performScrollTo().performClick()
            awaitText("XChaCha20-Poly1305")
            val dialog = ShadowDialog.getLatestDialog()
            assertTrue(dialog.window!!.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
            compose.onNodeWithText(server.origin, substring = true).assertDoesNotExist()
            fun check(label: String, value: String) {
                compose.onNode(hasText(label) and hasText(value)).performScrollTo().assertIsDisplayed()
            }
            check("Format", "LunaLockbox v1")
            check("Protocol", "WebDAV")
            check("Access", "Read-only")
            check("Files", "2")
            check("Folders", "1")
            check("Content size", "2 B")
            check("Distinct tags", "2")
            check("Tagged files", "1")
            check("Untagged files", "1")
            compose.onNodeWithText("Browse tags").performClick()
            awaitText("private-tag")
            compose.onNodeWithText("category:pet").assertExists()
            compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog())).performClick()
            awaitText("XChaCha20-Poly1305")
            compose.onNodeWithText("Tag query").assertDoesNotExist()
        }
    }

    @Test fun lockboxDetailsDisappearWhenTheVaultLocks() {
        withReadOnlyLockbox { vm, mount, _ ->
            openVaultChoices()
            compose.onNodeWithText("Vault details").performScrollTo().performClick()
            awaitText("XChaCha20-Poly1305")
            compose.runOnUiThread { vm.lockFileVaults(mount) }
            awaitCondition("Catalog dismissed", 10_000) {
                compose.onAllNodesWithText("XChaCha20-Poly1305").fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithText("Browse tags").assertDoesNotExist()
        }
    }

    @Test fun lockboxTagSearchRevealsTheFileAndItsPrivateTagsDisappearOnLock() {
        withReadOnlyLockbox { vm, mount, _ ->
            openVaultChoices()
            compose.onNodeWithText("Search Lockbox tags").performScrollTo().performClick()
            compose.onNodeWithText("Tag query").performTextInput("private-tag ext:jpg")
            compose.onNode(hasText("Search") and hasAnyAncestor(isDialog())).performClick()
            awaitText("private/photo.jpg")
            compose.onNodeWithText("private/other.jpg").assertDoesNotExist()
            compose.onNodeWithText("private/photo.jpg").performClick()
            awaitCondition("Search result selected", 10_000) { vm.state.value.selectedEntries.singleOrNull()?.name == "photo.jpg" }
            compose.onNodeWithContentDescription("Selection actions").performClick()
            compose.onNode(hasText("Lockbox tags") and hasAnyAncestor(isPopup())).performScrollTo().performClick()
            awaitText("private-tag")
            compose.onNodeWithText("New tags").assertDoesNotExist()
            compose.onNodeWithText("Save").assertDoesNotExist()
            compose.runOnUiThread { vm.lockFileVaults(mount) }
            awaitCondition("Tag dialog dismissed", 10_000) {
                compose.onAllNodesWithText("private-tag").fetchSemanticsNodes().isEmpty()
            }
        }
    }

    private fun openLockboxBrowser() {
        compose.onNodeWithText("Search tags").performClick()
        awaitText("2 found")
    }

    @Test fun lockboxBackReturnsToThePageThatOpenedTheTagList() {
        withReadOnlyLockbox { _, _, _ ->
            compose.onNodeWithText("Tag list").performClick()
            awaitText("Find a tag")
            val dialog = ShadowDialog.getLatestDialog() as OnBackPressedDispatcherOwner
            compose.runOnUiThread { dialog.onBackPressedDispatcher.onBackPressed() }
            awaitCondition("Tag list closed", 10_000) {
                compose.onAllNodesWithText("Find a tag").fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithText("Tag query").assertDoesNotExist()
            openLockboxBrowser()
            compose.onNodeWithText("Tag query").performTextInput("private-tag")
            compose.onNodeWithText("Browse tags").performClick()
            awaitText("Find a tag")
            compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog())).performClick()
            awaitText("1 found")
            compose.onNodeWithText("Tag query").assertTextContains("private-tag")
        }
    }

    @Test fun lockboxDefaultGalleryStaysVisibleWhileTypingAndTogglesInOneTap() {
        withReadOnlyLockbox { vm, _, _ ->
            compose.runOnUiThread { vm.setPreferences(vm.state.value.preferences.copy(lockboxGalleryByDefault = true)) }
            openLockboxBrowser()
            compose.onNodeWithContentDescription("List view").assertExists()
            compose.onNodeWithText("Tag query").performTextInput("category:pet")
            awaitText("1 found")
            compose.onNodeWithText("photo.jpg").assertExists()
            compose.onNodeWithText("private/photo.jpg").assertDoesNotExist()
            compose.onNodeWithContentDescription("Collapse search").performClick()
            compose.onNodeWithText("Tag query").assertDoesNotExist()
            compose.onNodeWithText("Browse tags").assertDoesNotExist()
            compose.onNodeWithText("photo.jpg").assertExists()
            compose.onNodeWithText("other.jpg").assertDoesNotExist()
            compose.onNodeWithContentDescription("Expand search").performClick()
            compose.onNodeWithText("Tag query").assertTextContains("category:pet")
            compose.onNodeWithContentDescription("List view").performClick()
            awaitText("private/photo.jpg")
            compose.onNodeWithContentDescription("Grid view").performClick()
            awaitText("photo.jpg")
        }
    }

    @Test fun lockboxVisualQueriesUseRelatedTagsAndNarrowToUntaggedFiles() {
        withReadOnlyLockbox { _, _, server ->
            openLockboxBrowser()
            val requests = server.requests.size
            compose.onNodeWithText("Browse tags").performClick()
            awaitText("category:pet")
            compose.onNodeWithContentDescription("Exclude category:pet").performClick()
            awaitText("Show 1")
            compose.onNodeWithText("In results").performClick()
            awaitText("No tags")
            compose.onNodeWithText("All tags").performClick()
            awaitText("category:pet")
            compose.onNodeWithContentDescription("Any category:pet").performClick()
            compose.onNodeWithContentDescription("Require private-tag").performClick()
            awaitText("Show 1")
            compose.onNodeWithText("Show 1").performClick()
            awaitText("private/photo.jpg")
            compose.onNodeWithText("private/other.jpg").assertDoesNotExist()
            compose.onNodeWithContentDescription("Clear search").performClick()
            awaitText("2 found")
            compose.onNodeWithText("Filters").performClick()
            compose.onNodeWithText("Minimum size").performScrollTo().performTextInput("2")
            compose.onNodeWithText("Maximum size").performScrollTo().performTextInput("1")
            compose.onNodeWithText("Apply").assertIsNotEnabled()
            compose.onNodeWithText("Minimum size").performTextReplacement("1")
            compose.onNodeWithText("Untagged").performScrollTo().performClick()
            compose.onNodeWithText("Apply").performClick()
            awaitText("private/other.jpg")
            compose.onNodeWithText("private/photo.jpg").assertDoesNotExist()
            assertEquals(requests, server.requests.size)
            compose.onNodeWithContentDescription("Grid view").performClick()
            compose.onNodeWithText("other.jpg").performClick()
            awaitText("1 of 1")
            compose.onNodeWithContentDescription("Lockbox tags").assertIsDisplayed()
        }
    }

    private fun untaggedGrid() {
        openLockboxBrowser()
        compose.onNodeWithContentDescription("Grid view").performClick()
        compose.onNodeWithText("Filters").performClick()
        compose.onNodeWithText("Untagged").performScrollTo().performClick()
        compose.onNodeWithText("Apply").performClick()
        awaitText("1 found")
        compose.onNodeWithText("photo.jpg").assertDoesNotExist()
    }

    @Test fun untaggedGridOpensTheFileAndKeepsDetailsSeparate() {
        withReadOnlyLockbox(untagged = "note.txt") { vm, _, _ ->
            untaggedGrid()
            compose.onNodeWithText("note.txt").performClick()
            awaitCondition("Untagged text result opened in Luna", 10_000) {
                (vm.state.value.overlay as? Overlay.Viewer)?.let { it.kind == ViewerKind.TEXT && it.entry.name == "note.txt" } == true
            }
            compose.onNodeWithContentDescription("Close").performClick()
            awaitText("1 found")
            compose.onNodeWithContentDescription("File details").performScrollTo().performClick()
            awaitText("File details")
            compose.onNodeWithText("Go to location").assertExists()
        }
    }

    @Test fun unknownGridFileOffersOnlyInternalViewers() {
        withReadOnlyLockbox(untagged = "unknown.opaque") { vm, mount, _ ->
            untaggedGrid()
            compose.onNodeWithText("unknown.opaque").performClick()
            awaitText("IN LUNA")
            compose.onNodeWithText("APPS").assertDoesNotExist()
            compose.onNodeWithText("Archive browser").assertDoesNotExist()
            compose.runOnUiThread { vm.lockFileVaults(mount) }
            awaitCondition("Viewer choices removed on lock", 10_000) {
                compose.onAllNodesWithText("IN LUNA").fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithText("Tag query").assertDoesNotExist()
        }
    }

    @Test fun lockboxHelpAndCompletionUseTheCatalogWithoutSavingSearches() {
        withReadOnlyLockbox("private-tag (series)") { vm, mount, _ ->
            openLockboxBrowser()
            compose.onNodeWithContentDescription("Search syntax").performClick()
            compose.onNodeWithText("snow night").performScrollTo().performClick()
            awaitText("No matching files")
            compose.onNodeWithText("Tag query").performTextReplacement("-priv")
            awaitText("private-tag (series)  1")
            compose.onNodeWithText("private-tag (series)  1").performClick()
            compose.onNodeWithText("Tag query").assertTextContains("-tag=\"private-tag (series)\" ")
            awaitText("private/other.jpg")
            compose.onNodeWithText("private/photo.jpg").assertDoesNotExist()
            compose.runOnUiThread { vm.lockFileVaults(mount) }
            awaitCondition("Tag query dismissed", 10_000) {
                compose.onAllNodesWithText("Tag query").fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithText("private-tag", substring = true).assertDoesNotExist()
        }
    }

    @Test fun lockboxGridGalleryUsesOnlyMatchingFilesAndOpensPrivateTagDetails() {
        withReadOnlyLockbox { vm, mount, _ ->
            openLockboxBrowser()
            compose.onNodeWithText("Tag query").performTextInput("category:pet")
            compose.onNode(hasText("Search") and hasAnyAncestor(isDialog())).performClick()
            awaitText("1 found")
            compose.onNodeWithContentDescription("Grid view").performClick()
            compose.onNodeWithText("photo.jpg").performClick()
            awaitText("1 of 1")
            compose.onNodeWithContentDescription("Lockbox tags").assertIsDisplayed().performClick()
            awaitText("private-tag")
            compose.onNodeWithText("private-tag").performClick()
            compose.onNodeWithText("Search (1)").performClick()
            awaitText("1 found")
            compose.onNodeWithText("Tag query").assertTextContains("private-tag")
            compose.onNodeWithContentDescription("List view").assertExists()
            compose.onNode(hasContentDescription("Back") and hasAnySibling(hasText("Lockbox"))).performClick()
            awaitText("1 of 1")
            compose.onNodeWithText("Tag query").assertTextContains("category:pet")
            compose.onNode(hasContentDescription("File details") and hasAnySibling(hasContentDescription("Close"))).performClick()
            awaitText("category:pet")
            compose.onNodeWithText("Edit tags").assertDoesNotExist()
            compose.runOnUiThread { vm.lockFileVaults(mount) }
            awaitCondition("Results and tag details dismissed", 10_000) {
                compose.onAllNodesWithText("category:pet").fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithText("Tag query").assertDoesNotExist()
        }
    }

    @Test fun lockboxUsesCustomActionsWithoutGrantingWritesOrSkippingShareConsent() {
        withReadOnlyLockbox { vm, _, _ ->
            compose.runOnUiThread {
                val prefs = vm.state.value.preferences
                vm.setPreferences(prefs.copy(explorerMenus = prefs.explorerMenus
                    .withActions(ExplorerSurface.LOCKBOX_BAR, listOf(ExplorerAction.COPY))
                    .withActions(ExplorerSurface.LOCKBOX_MORE, listOf(ExplorerAction.DELETE, ExplorerAction.SHARE))))
            }
            openLockboxBrowser()
            compose.onNodeWithText("Select all").performClick()
            awaitText("2 selected")
            compose.onNodeWithText("Share").assertDoesNotExist()
            compose.onNodeWithText("Copy").assertExists()
            compose.onNode(hasContentDescription("More") and hasAnyAncestor(isDialog())).performClick()
            awaitText("Share")
            val popup = hasAnyAncestor(isPopup())
            compose.onNode(hasText("Delete") and popup).assertDoesNotExist()
            compose.onNode(hasText("Properties") and popup).assertDoesNotExist()
            compose.onNode(hasText("Share") and popup).performClick()
            awaitText("Share outside vault?")
            assertEquals(2, vm.state.value.vaultShare?.size)
            compose.onNodeWithText("Cancel").performClick()
        }
    }

    @Test fun lockboxReadOnlySelectionSharesAndCopiesOnlyTheChosenFiles() {
        withReadOnlyLockbox { vm, mount, _ ->
            openLockboxBrowser()
            compose.onNodeWithContentDescription("Grid view").performClick()
            compose.onNodeWithText("Select all").performClick()
            awaitText("2 selected")
            for (action in listOf("Move", "Edit tags", "Delete")) compose.onNodeWithText(action).assertDoesNotExist()
            compose.onNodeWithText("Share").performClick()
            awaitText("Share outside vault?")
            val pending = requireNotNull(vm.state.value.vaultShare)
            assertEquals(setOf("other.jpg", "photo.jpg"), pending.map { it.name }.toSet())
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("other.jpg").performClick()
            awaitText("1 selected")
            compose.onNode(hasContentDescription("More") and hasAnyAncestor(isDialog())).performClick()
            val popup = hasAnyAncestor(isPopup())
            awaitText("Properties")
            compose.onNode(hasText("Rename") and popup).assertDoesNotExist()
            compose.onNode(hasText("Move via clipboard") and popup).assertDoesNotExist()
            compose.onNode(hasText("Properties") and popup).performClick()
            awaitText("Type")
            compose.onNode(hasContentDescription("Back") and hasAnySibling(hasText("photo.jpg"))).performClick()
            compose.onNodeWithText("Copy").performClick()
            awaitCondition("Only the remaining file copied", 10_000) {
                vm.state.value.clipboard?.entries?.singleOrNull()?.name == "photo.jpg"
            }
            val clip = requireNotNull(vm.state.value.clipboard)
            assertTrue(clip.expectedSources.single().matches(clip.entries.single()))
            assertEquals(null, vm.state.value.vaultShare)
            compose.runOnUiThread { vm.goTo(fixture.directory.path) }
            awaitCondition("Local destination", 10_000) { vm.state.value.directoryPath == fixture.directory.path }
            compose.runOnUiThread { vm.operations.paste() }
            awaitCondition("Export waits for approval", 10_000) { vm.operations.vaultPrompt.value != null }
            val request = requireNotNull(vm.operations.vaultPrompt.value).request
            assertEquals(clip.expectedSources, request.expectedSources)
            assertEquals(clip.entries.single().ref, request.sources.single())
            assertTrue(!fixture.directory.resolve("photo.jpg").exists())
            compose.runOnUiThread { vm.lockFileVaults(mount) }
            awaitCondition("Clear export and clipboard on lock", 10_000) {
                vm.operations.vaultPrompt.value == null && vm.state.value.clipboard == null
            }
        }
    }

    @Test fun lockboxGalleryRenamesOnlyTheSelectedMatchInItsOwnFolder() {
        org.junit.Assume.assumeTrue(System.getProperty("os.name") == "Linux")
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val backing = fixture.directory.resolve("Art box").apply { mkdir() }
        val cache = fixture.directory.resolve("Cache").apply { mkdir() }
        NativeLockbox(LocalLockboxStore(backing, writable = true)).use { vault ->
            vault.open("test password".encodeToByteArray(), create = true)
            vault.add("one/a.jpg", 1, byteArrayOf(1).inputStream(), listOf("draft"))
            vault.add("two/a.jpg", 1, byteArrayOf(2).inputStream(), listOf("keep"))
        }
        val root = kotlinx.coroutines.runBlocking {
            fixture.graph.fileVaults.openLocalLockbox(backing, cache, "test password".encodeToByteArray(),
                create = false, writable = true).root
        }
        try {
            compose.runOnUiThread { vm.navigateRoot(root) }
            awaitText("one")
            openLockboxBrowser()
            compose.onNodeWithText("Tag query").performTextInput("draft")
            compose.onNode(hasText("Search") and hasAnyAncestor(isDialog())).performClick()
            awaitText("1 found")
            compose.onNodeWithContentDescription("Grid view").performClick()
            compose.onNodeWithText("a.jpg").performTouchInput { longClick() }
            awaitText("1 selected")
            compose.onNode(hasContentDescription("More") and hasAnyAncestor(isDialog())).performClick()
            awaitText("Rename")
            compose.onNode(hasText("Rename") and hasAnyAncestor(isPopup())).performClick()
            compose.onNodeWithText("Name").performTextReplacement("renamed")
            compose.onNode(hasText("Rename") and hasClickAction()).performClick()
            awaitText("renamed.jpg")
            val paths = kotlinx.coroutines.runBlocking {
                vm.browseLockbox(root.ref.provider, "", 0, null).files.map { it.first }.toSet()
            }
            assertEquals(setOf("one/renamed.jpg", "two/a.jpg"), paths)
            compose.onNodeWithText("Select all").performClick()
            compose.onNode(hasContentDescription("More") and hasAnyAncestor(isDialog())).performClick()
            awaitText("Move via clipboard")
            compose.onNodeWithText("Move via clipboard").performScrollTo().performClick()
            awaitCondition("Move selected result", 10_000) { vm.state.value.clipboard?.move == true }
            assertEquals("renamed.jpg", vm.state.value.clipboard?.entries?.single()?.name)
        } finally {
            compose.runOnUiThread { vm.lockFileVaults(root.ref.provider) }
        }
    }

    @Test fun lockboxGallerySharesAndCopiesOnlyTheSettledImageInReadOnlyMode() {
        withReadOnlyLockbox { vm, mount, _ ->
            openLockboxBrowser()
            compose.onNodeWithContentDescription("Grid view").performClick()
            compose.onNodeWithText("other.jpg").performClick()
            awaitText("1 of 2")
            compose.onNode(isDialog() and hasAnyDescendant(hasText("1 of 2"))).performTouchInput { swipeLeft() }
            awaitText("2 of 2")
            val more = hasContentDescription("More") and hasAnyAncestor(isDialog())
            val popup = hasAnyAncestor(isPopup())
            compose.onNode(more).performClick()
            compose.onNode(hasText("File info") and popup).assertExists()
            for (label in listOf("Move", "Rename", "Delete")) {
                compose.onNode(hasText(label) and popup).assertDoesNotExist()
            }
            compose.onNode(hasText("Share") and popup).performScrollTo().performClick()
            awaitText("Share outside vault?")
            val pending = requireNotNull(vm.state.value.vaultShare).single()
            assertEquals("photo.jpg", pending.name)
            assertEquals(mount, pending.ref.provider)
            compose.onNodeWithText("Cancel").performClick()
            compose.onNode(more).performClick()
            assertEquals(null, vm.state.value.vaultShare)
            compose.onNode(hasText("Copy") and popup).performScrollTo().performClick()
            awaitCondition("Copy returns to the browser", 10_000) {
                vm.state.value.clipboard != null && compose.onAllNodesWithText("Tag query").fetchSemanticsNodes().isEmpty()
            }
            val clipboard = requireNotNull(vm.state.value.clipboard)
            assertTrue(!clipboard.move)
            assertEquals(pending.ref, clipboard.entries.single().ref)
            compose.onNodeWithText("2 of 2").assertDoesNotExist()
            compose.runOnUiThread { vm.lockFileVaults(mount) }
            awaitCondition("Lock removes copied vault entries", 10_000) { vm.state.value.clipboard == null }
        }
    }

    @Test fun lockboxWritableImageViewerConfirmsChangesAndMovesThroughTheBrowser() {
        org.junit.Assume.assumeTrue(System.getProperty("os.name") == "Linux")
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val backing = fixture.directory.resolve("Art box").apply { mkdir() }
        val cache = fixture.directory.resolve("Cache").apply { mkdir() }
        val root = kotlinx.coroutines.runBlocking {
            fixture.graph.fileVaults.openLocalLockbox(backing, cache, "test password".encodeToByteArray(),
                create = true, writable = true).root
        }
        try {
            kotlinx.coroutines.runBlocking {
                val provider = fixture.graph.providers.provider(root.ref)
                val file = provider.create(root.ref, "drawing.jpg", directory = false)
                provider.openWrite(file.ref).use { it.write(1) }
            }
            compose.runOnUiThread { vm.navigateRoot(root) }
            awaitText("drawing.jpg")
            val picture = vm.state.value.entries.single()
            compose.runOnUiThread { vm.showOverlay(Overlay.Viewer(picture, ViewerKind.IMAGE)) }
            fun choose(label: String) {
                compose.onNode(hasContentDescription("More") and hasAnyAncestor(isDialog())).performClick()
                compose.onNode(hasText(label) and hasAnyAncestor(isPopup())).performScrollTo().performClick()
            }
            choose("Rename")
            compose.onNodeWithText("Name").assertTextContains("drawing", substring = true)
            compose.onNodeWithText("Cancel").performClick()
            choose("Delete")
            awaitText("Delete 1 item?")
            assertEquals(picture.ref, vm.state.value.deleteCheck?.entries?.single()?.ref)
            compose.onNodeWithText("Cancel").performClick()
            compose.runOnUiThread { vm.operations.copyLockboxEntries(listOf(picture), move = true) }
            compose.onNodeWithContentDescription("Lockbox tags").performClick()
            awaitText("New tags")
            compose.onNodeWithText("New tags").performTextInput("retagged")
            compose.onNodeWithText("Save").performClick()
            awaitCondition("Tag edit updated the viewer", 10_000) {
                compose.onAllNodesWithText("New tags").fetchSemanticsNodes().isEmpty() &&
                    compose.onAllNodesWithText("retagged").fetchSemanticsNodes().isNotEmpty()
            }
            choose("Move")
            awaitCondition("Move closes the viewer", 10_000) {
                vm.state.value.overlay == null && vm.state.value.clipboard?.move == true
            }
            val moved = requireNotNull(vm.state.value.clipboard)
            val actual = kotlinx.coroutines.runBlocking { fixture.graph.providers.provider(root.ref).stat(picture.ref) }
            assertTrue(actual.version != picture.version)
            assertEquals(actual, moved.entries.single())
            assertTrue(moved.expectedSources.single().matches(actual))
            assertEquals(null, vm.state.value.deleteCheck)
        } finally {
            compose.runOnUiThread { vm.lockFileVaults(root.ref.provider) }
        }
    }

    @Test fun lockboxOrdinaryImageSearchUsesExactLabelsAndReturnsToImage() {
        withReadOnlyLockbox("private-tag (series)") { vm, mount, _ ->
            compose.onNodeWithText("private").performClick()
            awaitText("photo.jpg")
            compose.runOnUiThread {
                val photo = vm.state.value.entries.single { it.name == "photo.jpg" }
                vm.showOverlay(Overlay.Viewer(photo, ViewerKind.IMAGE))
            }
            awaitCondition("Image tag shortcut", 10_000) {
                compose.onAllNodesWithContentDescription("Lockbox tags").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription("Lockbox tags").performClick()
            awaitText("Compact")
            compose.onNodeWithText("Compact").performClick()
            compose.onNodeWithText("private-tag (series)").performClick().assertIsOn()
            compose.onNodeWithText("category:pet").performClick().assertIsOn()
            compose.onNodeWithText("List").performClick()
            compose.onNodeWithText("private-tag (series)").assertIsOn()
            compose.onNodeWithText("category:pet").assertIsOn()
            compose.onNodeWithText("Save").assertDoesNotExist()
            compose.onNodeWithText("Search (2)").performClick()
            awaitText("1 found")
            compose.onNodeWithText("Tag query").assertTextContains("""tag="private-tag (series)" category:pet""")
            compose.onNode(hasContentDescription("Back") and hasAnySibling(hasText("Lockbox"))).performClick()
            compose.onNodeWithText("Tag query").assertDoesNotExist()
            compose.onNodeWithContentDescription("Lockbox tags").performClick()
            awaitText("Compact")
            compose.onNodeWithText("category:pet").assertIsOff()
            compose.runOnUiThread { vm.lockFileVaults(mount) }
            awaitCondition("Image tag selection removed", 10_000) {
                compose.onAllNodesWithText("private-tag (series)", substring = true).fetchSemanticsNodes().isEmpty()
            }
        }
    }

    @Test fun lockboxImageOpensTagsDirectlyAndClosesOnLock() {
        withReadOnlyLockbox { vm, mount, _ ->
            compose.onNodeWithText("Tag list").performClick()
            awaitText("category:pet")
            compose.onNodeWithContentDescription("Require category:pet").performClick()
            awaitText("Show 1")
            compose.onNodeWithText("Show 1").performClick()
            awaitText("1 found")
            compose.onNodeWithContentDescription("Grid view").performClick()
            compose.onNodeWithText("photo.jpg").performClick()
            awaitText("1 of 1")
            compose.onNodeWithContentDescription("Lockbox tags").performClick()
            awaitText("private-tag")
            compose.onNodeWithText("Save").assertDoesNotExist()
            compose.runOnUiThread { vm.lockFileVaults(mount) }
            awaitCondition("Image tags dismissed", 10_000) {
                compose.onAllNodesWithText("private-tag", substring = true).fetchSemanticsNodes().isEmpty()
            }
        }
    }

    @Test fun lockboxSelectionMovesTagsAndDeletesOnlyReviewedMatches() {
        org.junit.Assume.assumeTrue(System.getProperty("os.name") == "Linux")
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val directory = fixture.directory.resolve("Art box").apply { mkdir() }
        NativeLockbox(LocalLockboxStore(directory, writable = true)).use { vault ->
            vault.open("test password".encodeToByteArray(), create = true)
            vault.add("one/a.jpg", 1, byteArrayOf(1).inputStream(), listOf("draft", "portrait"))
            vault.add("two/b.jpg", 1, byteArrayOf(2).inputStream(), listOf("draft", "landscape"))
            vault.add("other/c.jpg", 1, byteArrayOf(3).inputStream(), listOf("keep"))
            vault.add("front.jpg", 1, byteArrayOf(4).inputStream())
            vault.add("back.jpg", 1, byteArrayOf(5).inputStream())
        }
        compose.runOnUiThread { vm.goTo(directory.path) }
        awaitCondition("Vault folder loaded", 10_000) { vm.state.value.directoryPath == directory.path && !vm.state.value.loading }
        openFolderActions()
        awaitText("LunaLockbox vault")
        compose.onNodeWithText("LunaLockbox vault").performScrollTo().performClick()
        awaitText("Password")
        compose.onNodeWithText("Password").performTextInput("test password")
        compose.onNodeWithContentDescription("Allow writes for this session").performScrollTo().performClick()
        compose.onNodeWithText("Unlock").performClick()
        awaitText("Search tags")
        val mount = vm.unlockedFileVaults.value.single()
        try {
            awaitText("front.jpg")
            compose.runOnUiThread {
                vm.selectAllFiles()
                vm.operations.copySelection(false)
                val clip = requireNotNull(vm.state.value.clipboard)
                assertEquals(2, clip.expectedSources.size)
                assertTrue(clip.entries.all { entry -> clip.expectedSources.any { it.matches(entry) } })
                vm.operations.clearClipboard()
                vm.selectAllFiles()
            }
            compose.onNodeWithContentDescription("Selection actions").performClick()
            compose.onNode(hasText("Lockbox tags") and hasAnyAncestor(isPopup())).performScrollTo().performClick()
            awaitText("Tags")
            compose.onNodeWithText("Tags").performScrollTo().performTextInput("cover, front page")
            compose.onNodeWithText("Commas").performScrollTo().performClick().assertIsSelected()
            compose.onNodeWithText("Review").performClick()
            awaitText("Apply 2")
            compose.onNodeWithText("cover").assertExists()
            compose.onNodeWithText("front page").assertExists()
            compose.onNodeWithText("Apply 2").performClick()
            awaitCondition("Selection tagged", 10_000) { vm.state.value.selected.isEmpty() }
            compose.onNodeWithText("Search tags").performClick()
            awaitText("Tag query")
            fun query(text: String) {
                compose.onNodeWithText("Tag query").performTextReplacement(text)
                compose.onNode(hasText("Search") and hasAnyAncestor(isDialog())).performClick()
            }
            query("cover")
            awaitText("2 found")
            compose.onNode(hasText("back.jpg") and hasAnyAncestor(isDialog())).assertExists()
            query("draft")
            awaitText("one/a.jpg")
            compose.onNodeWithText("Select all").performClick()
            compose.onNodeWithText("Move").performClick()
            awaitText("Destination folder")
            compose.onNodeWithText("Destination folder").performTextInput("archive")
            compose.onNodeWithText("Add tags").performScrollTo().performClick()
            compose.onNodeWithText("Tags").performScrollTo().performTextInput("""tag="ready now"""")
            compose.onNodeWithText("CURRENT TAGS").performScrollTo()
            compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText("CURRENT TAGS"))).performScrollToIndex(1)
            awaitText("portrait")
            awaitText("landscape")
            compose.onNode(hasText("portrait") and hasText("one/a.jpg")).performClick()
            awaitText("Lockbox tags")
            awaitCondition("All tags for the selected file", 10_000) {
                compose.onAllNodesWithText("portrait").fetchSemanticsNodes().size == 2
            }
            compose.onNodeWithText("New tags").assertDoesNotExist()
            compose.onNode(hasContentDescription("Back") and hasAnySibling(hasText("Lockbox tags"))).performClick()
            compose.onNodeWithText("Review").performClick()
            awaitText("→ archive/one/a.jpg")
            compose.onNodeWithText("Move 2").performClick()
            awaitText("archive/one/a.jpg")
            query("""tag="ready now"""")
            awaitText("archive/two/b.jpg")
            compose.onNodeWithText("Select all").performClick()
            compose.onNodeWithText("archive/two/b.jpg").performClick()
            compose.onNodeWithText("1 selected").assertExists()
            compose.onNodeWithText("Delete").performClick()
            awaitText("Delete 1")
            compose.onNodeWithText("Delete 1").performClick()
            awaitText("1 found")
            compose.onNodeWithText("archive/two/b.jpg").assertExists()
            query("keep")
            awaitText("other/c.jpg")
            compose.onNodeWithContentDescription("Grid view").performClick()
            compose.onNodeWithText("c.jpg").performClick()
            awaitText("1 of 1")
            compose.onNodeWithContentDescription("Lockbox tags").performClick()
            awaitText("New tags")
            compose.onNodeWithText("Select tags").performClick()
            val keep = hasText("keep") and isToggleable()
            compose.onNode(keep).assertIsOff().performClick()
            compose.onNodeWithText("Search (1)").assertIsEnabled()
            compose.onNodeWithText("Edit tags").performClick()
            compose.onNode(keep).assertIsOn()
            compose.onNodeWithText("Save").assertIsNotEnabled()
            val pasted = "viewed, tag a, tag_b, tag c"
            compose.onNodeWithText("Spaces").assertIsSelected()
            compose.onNodeWithText("New tags").performTextInput(pasted)
            compose.onNodeWithText("Commas").performClick().assertIsSelected()
            compose.onNodeWithText("New tags").assertTextContains(pasted)
            compose.onNodeWithText("Save").performClick()
            awaitCondition("Refresh tags and keep the matching image open", 10_000) {
                compose.onAllNodesWithText("viewed", substring = true).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText("New tags").fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithText("1 of 1").assertExists()
            compose.onNodeWithContentDescription("Lockbox tags").performClick()
            awaitText("New tags")
            for (tag in listOf("keep", "viewed", "tag a", "tag_b", "tag c")) {
                compose.onNode(hasText(tag) and isToggleable()).assertIsOn()
            }
            compose.onNodeWithText("Spaces").assertIsSelected()
        } finally {
            compose.runOnUiThread { vm.lockFileVaults(mount) }
        }
    }

    @Test fun lockboxWebDavUsesTheSharedCertificateReviewBeforeCredentialsAreSent() {
        org.junit.Assume.assumeTrue(System.getProperty("os.name") == "Linux")
        awaitListing()
        WebDavTlsServer().use { server ->
            lockboxStorage("WebDAV")
            compose.onNodeWithText("Vault folder URL").performScrollTo().performTextInput(server.url)
            compose.onNodeWithText("Username").performScrollTo().performTextInput("owner")
            compose.onNodeWithText("Server password").performScrollTo().performTextInput("server-secret")
            compose.onNodeWithText("Vault password").performScrollTo().performTextInput("vault-password")
            compose.onNodeWithText("Unlock").performScrollTo().performClick()
            awaitText("Trust for this session")
            assertTrue(server.requests.isEmpty())
            compose.onNodeWithText("Remember approval").performScrollTo().performClick()
            awaitCondition("Approved Lockbox read", 15_000) { server.requests.any { it.second != null } }
            assertTrue(server.requests.all { it.first in listOf("GET", "HEAD", "PROPFIND") })
            compose.onNode(hasText(server.origin) and hasClickAction()).performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    fun vaultSettingsCanChooseALocalFolderAndItsFormat() {
        awaitListing()
        val backing = fixture.directory.resolve(" New vault folder ")
        val otherFormat = fixture.directory.resolve("Other format").apply { mkdir() }
        otherFormat.resolve("gocryptfs.conf").writeText("{}")
        val cryptomator = fixture.directory.resolve("Recognized vault").apply { mkdir() }
        cryptomator.resolve("vault.cryptomator").writeText("config")
        cryptomator.resolve("masterkey.cryptomator").writeText("key")
        val hidden = fixture.directory.resolve("Looks empty").apply { mkdir() }
        hidden.resolve(".existing").writeText("")
        cryptomatorStorage("Local")
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Test fixture").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Test fixture").onLast().performClick()
        val testDirectory = hasText(fixture.token) and hasClickAction() and hasAnyAncestor(isDialog())
        compose.waitUntil(10_000) { compose.onAllNodes(testDirectory).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(testDirectory).performClick()
        val choose = compose.onNodeWithText("Choose this folder")
        fun visit(name: String) {
            awaitText(name)
            compose.onNode(hasText(name) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        }
        visit(hidden.name)
        awaitText("Folder must be empty to create a vault")
        choose.assertIsNotEnabled()
        compose.onNodeWithContentDescription("Up").performClick()
        visit(otherFormat.name)
        awaitText("gocryptfs vault · Cryptomator required")
        choose.assertIsNotEnabled()
        compose.onNodeWithContentDescription("Up").performClick()
        visit(cryptomator.name)
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Choose this folder") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Cryptomator vault").assertExists()
        val newFolder = hasContentDescription("New folder") and hasAnyAncestor(isDialog())
        compose.onNode(newFolder).assertDoesNotExist()
        compose.onNodeWithContentDescription("Up").performClick()
        awaitCondition("Create folder action", 10_000) { compose.onAllNodes(newFolder).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(newFolder).performClick()
        val folderName = compose.onNodeWithText("Folder name")
        folderName.performTextInput(hidden.name)
        compose.onNodeWithText("Create").performClick()
        awaitText("An item named ${hidden.name} already exists here")
        folderName.performTextReplacement(backing.name)
        compose.onNodeWithText("Create").performClick()
        awaitCondition("Created vault folder", 30_000) { backing.isDirectory }
        awaitText(backing.name)
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("Choose this folder") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Choose this folder").performClick()
        awaitText("Create Cryptomator vault")
        compose.onNodeWithText("Confirm password").assertExists()
    }

    @Test
    fun webDavCredentialsAreSentOnlyAfterTrustingThePresentedCertificate() {
        awaitListing()
        val identity = WebDavTlsIdentity()
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(identity.certificate.encoded)
            .joinToString(":") { "%02X".format(it) }
        serveWebDavVault(identity).use { server ->
            cryptomatorStorage("WebDAV")
            compose.onNodeWithText("Vault folder URL").performScrollTo().performTextInput(server.url)
            compose.onNodeWithText("Username").performScrollTo().performTextInput("reader")
            fun unlock() {
                compose.onNodeWithText("Server password").performScrollTo().performTextInput("server-secret")
                compose.onNodeWithText("Vault password").performScrollTo().performTextInput("interop")
                compose.onNodeWithText("Unlock").performScrollTo().performClick()
                awaitText("Trust for this session")
            }
            unlock()
            compose.onNodeWithText(server.origin).assertExists()
            compose.onNodeWithText(fingerprint, ignoreCase = true).assertExists()
            compose.onNodeWithText("View certificate").performScrollTo().performClick()
            awaitCondition("Certificate details", 15_000) {
                compose.onAllNodesWithTag("certificateRows").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("certificateRows").performScrollToNode(hasText("WebDAV test server", substring = true))
            compose.onNodeWithText("PEM").performClick()
            awaitText("-----BEGIN CERTIFICATE-----")
            val rows = compose.onNodeWithTag("certificateRows")
            val pem = Base64.getEncoder().encodeToString(identity.certificate.encoded).chunked(64)
            for (line in listOf("-----BEGIN CERTIFICATE-----") + pem + "-----END CERTIFICATE-----") {
                rows.performScrollToNode(hasText(line))
            }
            val dialog = ShadowDialog.getLatestDialog() as OnBackPressedDispatcherOwner
            compose.runOnUiThread { dialog.onBackPressedDispatcher.onBackPressed() }
            assertTrue(server.requests.isEmpty())
            compose.onNodeWithText("Cancel").performScrollTo().performClick()
            compose.onNodeWithText("Unlock").assertIsNotEnabled()
            unlock()
            assertTrue(server.requests.isEmpty())
            compose.onNodeWithText("Trust for this session").performScrollTo().performClick()
            awaitCondition("Decrypted WebDAV folder is visible", 15_000) {
                compose.onAllNodesWithContentDescription("Select Folder").fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    @Test
    fun rememberedWebDavApprovalCanBeInspectedAndForgottenAfterAnUnlockError() {
        awaitListing()
        WebDavTlsServer().use { server ->
            cryptomatorStorage("WebDAV")
            compose.onNodeWithText("Vault folder URL").performScrollTo().performTextInput(server.url)
            fun unlock() {
                compose.onNodeWithText("Vault password").performScrollTo().performTextInput("vault-password")
                compose.onNodeWithText("Unlock").performScrollTo().performClick()
            }
            fun awaitMissingFile(after: Int) = awaitCondition("Missing WebDAV vault file", 15_000) {
                server.requests.size > after &&
                    compose.onAllNodesWithText("HTTP 404", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            unlock()
            awaitText("Remember approval")
            compose.onNodeWithText("Remember approval").performScrollTo().performClick()
            awaitMissingFile(0)
            val requests = server.requests.size
            unlock()
            awaitMissingFile(requests)
            compose.onNode(hasText(server.origin) and hasClickAction()).performScrollTo().performClick()
            compose.onNodeWithText("PEM").performClick()
            awaitText("-----BEGIN CERTIFICATE-----")
            compose.onNodeWithText("Forget approval").performClick()
            awaitCondition("Approval removed", 15_000) {
                compose.onAllNodes(hasText(server.origin) and hasClickAction()).fetchSemanticsNodes().isEmpty()
            }
            val beforeUnlock = server.requests.size
            unlock()
            awaitText("Trust for this session")
            assertEquals(beforeUnlock, server.requests.size)
        }
    }

    @Test
    fun remoteVaultFormsKeepDraftsAcrossBackgroundingAndDiscardThemWhenClosed() {
        awaitListing()
        fun setField(label: String, value: String) = compose.onNode(hasText(label) and hasSetTextAction())
            .performSemanticsAction(SemanticsActions.SetText) { set -> set(androidx.compose.ui.text.AnnotatedString(value)) }
        for (kind in listOf(VaultKind.WEBDAV, VaultKind.S3)) {
            cryptomatorStorage(kind.storageName)
            compose.onNodeWithText("New vault").performScrollTo().performClick()
            if (kind == VaultKind.WEBDAV) {
                setField("Vault folder URL", "https://example.test/vault")
            } else {
                setField("Bucket", "vault")
                setField("Access key ID", "account")
                setField("Secret access key", "key")
            }
            setField("Vault password", "secret")
            val dialog = ShadowDialog.getLatestDialog()
            assertTrue(dialog.window!!.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
            compose.onNodeWithText("Create").assertIsNotEnabled()
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            setField("Confirm password", "secret")
            compose.onNodeWithText("Create").assertIsEnabled()
            val back = compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog()))
            back.performClick()
            compose.onNode(hasText(kind.storageName) and hasClickAction()).performScrollTo().performClick()
            val field = compose.onNodeWithText("Vault password").fetchSemanticsNode()
            assertEquals("", field.config[SemanticsProperties.EditableText].text)
            compose.onNodeWithText("Confirm password").assertDoesNotExist()
            back.performClick()
            back.performClick()
            back.performClick()
            back.performClick()
        }
    }

    @Test
    fun settingsCanEditAndRemoveAThumbnailOverrideForAClosedVault() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val id = "gocryptfs:" + "ab".repeat(32)
        compose.runOnUiThread {
            vm.setPreferences(vm.state.value.preferences.copy(vaultThumbnailsMaxMb = 8, vaultThumbnailOverrides = mapOf(id to 0)))
        }
        openSettingsPage("Vaults")
        val row = compose.onNodeWithText(vaultSettingsLabel(id))
        row.performScrollTo().performClick()
        compose.onNodeWithText("Custom").performScrollTo().performClick()
        compose.onNodeWithText("Limit (MB)").performScrollTo().performTextReplacement("24")
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(24L shl 20, vm.state.value.preferences.vaultThumbnailBytes(id)) }
        row.performScrollTo().performClick()
        compose.onNodeWithText("Use global setting (8 MB)").performScrollTo().performClick()
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(id !in vm.state.value.preferences.vaultThumbnailOverrides)
            assertEquals(8L shl 20, vm.state.value.preferences.vaultThumbnailBytes(id))
        }
    }
    @Test
    fun settingsSearchReturnsToTheResultsAndThenToTheStartingPage() {
        awaitListing()
        openSettingsPage("Terminal")
        compose.onNodeWithContentDescription("Search settings").performClick()
        val query = compose.onNodeWithTag("settingsSearchQuery")
        query.performTextReplacement("no-such-setting")
        compose.onNodeWithText("No matching settings").assertExists()
        query.performTextReplacement("B2 thumbnails")
        compose.onNodeWithText("Network thumbnails").performClick()
        compose.onNodeWithText("Add a B2 account").assertExists()
        val dialog = ShadowDialog.getLatestDialog() as OnBackPressedDispatcherOwner
        compose.runOnUiThread { dialog.onBackPressedDispatcher.onBackPressed() }
        query.assertTextContains("B2 thumbnails")
        query.performTextReplacement("optional thumbnails")
        compose.onNodeWithText("Vault thumbnails").performClick()
        compose.onNodeWithText("Background vault lock timeout (minutes)").assertExists()
        val back = compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog()))
        back.performClick()
        query.assertTextContains("optional thumbnails")
        back.performClick()
        compose.onNodeWithText("Disable keyboard suggestions").assertExists()
        compose.onNodeWithContentDescription("Search settings").performClick()
        compose.onNodeWithText("Appearance").assertExists()
    }

    @Test
    fun searchingForCredentialExportOpensItsCategory() {
        awaitListing()
        openSettingsPage("Vaults")
        compose.onNodeWithContentDescription("Search settings").performClick()
        compose.onNodeWithTag("settingsSearchQuery").performTextReplacement("export vault credentials")
        compose.onNodeWithText("Saved vault passwords").performClick()
        compose.onNodeWithText("Vault thumbnail file size (MB)").assertExists()
        compose.onNodeWithText("Background vault lock timeout (minutes)").assertExists()
    }

    @Test
    fun vaultSettingsEditTheBackgroundTimeoutAndThumbnailLimit() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Vaults")
        compose.onNodeWithText("Background vault lock timeout (minutes)").performScrollTo().performTextReplacement("7")
        val thumbnails = compose.onNodeWithContentDescription("Vault thumbnails")
        thumbnails.performScrollTo().performClick()
        compose.onNodeWithText("Maximum vault file size (MB)").performScrollTo().performTextReplacement("23")
        compose.runOnIdle {
            assertEquals(7, vm.state.value.preferences.vaultLockTimeoutMinutes)
            assertEquals(23, vm.state.value.preferences.vaultThumbnailsMaxMb)
        }
        thumbnails.performScrollTo().performClick()
        compose.onNodeWithText("Maximum vault file size (MB)").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, vm.state.value.preferences.vaultThumbnailsMaxMb) }
    }

    @Test
    fun vaultSettingsCanSetAndDisableTheThumbnailMemoryBudget() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Vaults")
        val budget = compose.onNodeWithContentDescription("Thumbnail memory budget")
        budget.performScrollTo().performClick()
        compose.onNodeWithText("16 MiB").performClick()
        compose.runOnIdle { assertEquals(16 shl 20, vm.state.value.preferences.vaultThumbnailCacheBytes) }
        budget.performClick()
        compose.onNodeWithText("Off").performClick()
        compose.runOnIdle { assertEquals(0, vm.state.value.preferences.vaultThumbnailCacheBytes) }
    }

    @Test
    @Config(qualifiers = "w393dp-h852dp-xhdpi")
    fun settingsListsTheFoldersThatKeepAViewOfTheirOwnAndCanForgetOne() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.folderKey != null }
        val name = requireNotNull(viewModel.state.value.directoryPath).substringAfterLast('/')
        compose.runOnUiThread {
            viewModel.setViewOptions(
                viewModel.state.value.preferences.copy(view = ViewMode.GRID_LARGE), thisFolderOnly = true)
        }
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.folderViews.isNotEmpty() }

        openSettingsPage("Files and folders")
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("Per-folder display settings").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("One folder keeps a layout or ordering of its own").assertExists()
        compose.onNodeWithText("Per-folder display settings").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Large grid · Natural").assertExists()

        compose.onNodeWithContentDescription("Forget $name").performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.folderViews.isEmpty() }
        assertTrue("The folder goes back to the layout everything else has",
            viewModel.state.value.folderViews.isEmpty())
    }

    @Test
    @Config(qualifiers = "w393dp-h852dp-xhdpi")
    fun settingsCarriesTheDefaultLayoutAndOrdering() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Files and folders")

        compose.onNodeWithText("Compact").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            viewModel.state.value.preferences.view == ViewMode.COMPACT
        }
        compose.onNodeWithText("Ascending").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.preferences.descending }
        compose.onNodeWithText("Descending").assertExists()

        compose.onNodeWithText("Sections").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.preferences.sections }

        assertEquals(ViewMode.COMPACT, viewModel.state.value.preferences.view)
        assertTrue("And it is the default, not this folder's own",
            viewModel.state.value.folderViews.isEmpty())
    }

    @Test
    fun networkThumbnailBudgetAcceptsCustomAmountsAndRejectsInvalidInput() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Network")
        compose.onNodeWithText("SMB").performClick()
        compose.onNodeWithText("Custom").performScrollTo().performClick()
        compose.onNodeWithText("MB per thumbnail").performTextReplacement("0")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        assertEquals(NetworkThumbnails.MB_25, viewModel.state.value.preferences.thumbnailsOn("smb"))

        compose.onNodeWithText("MB per thumbnail").performTextReplacement("999999999999999999999")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("MB per thumbnail").performTextReplacement("75")
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            viewModel.state.value.preferences.thumbnailsOn("smb").bytes == (75L shl 20)
        }
        compose.onNodeWithText("Custom: 75 MB").assertIsSelected()
        assertEquals("Each provider keeps its own", NetworkThumbnails.MB_25, viewModel.state.value.preferences.thumbnailsOn("b2"))
    }

    @Test
    fun eachNetworkProviderHasAPageOfItsOwnAndBackLeavesThroughTheNetworkPage() {
        awaitListing()
        openSettingsPage("Network")
        compose.onNodeWithText("Discard the vault").assertDoesNotExist()

        compose.onNodeWithText("Backblaze B2").performClick()
        compose.onNodeWithText("Add a B2 account").assertExists()
        compose.onNodeWithText("Add an SMB server").assertDoesNotExist()
        compose.onNodeWithText("Network thumbnails").performScrollTo().assertExists()

        // The browser behind the settings window has a Back of its own.
        val back = hasContentDescription("Back") and hasAnyAncestor(isDialog())
        compose.onNodeWithText("Credential vault").performScrollTo().performClick()
        compose.onNodeWithText("Manage network credentials").assertExists()
        compose.onNode(back).performClick()
        compose.onNodeWithText("Add a B2 account").assertExists()
        compose.onNode(back).performClick()
        compose.onNodeWithText("SMB").performClick()
        compose.onNodeWithText("Add an SMB server").assertExists()

        compose.onNode(back).performClick()
        compose.onNode(back).performClick()
        compose.onNodeWithText("Storage access").assertExists()
    }

    @Test
    fun aMessageRaisedWhileSettingsIsOpenIsShownOverSettings() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Network")

        compose.runOnUiThread { viewModel.showMessage("Set a screen lock on this device first") }

        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodes(hasText("Set a screen lock on this device first") and hasAnyAncestor(isDialog()))
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun subtitleAppearanceCanBeChangedFromTheVideoPlayerPage() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        fun appearance() = viewModel.state.value.preferences.subtitleAppearance
        openSettingsPage("Video player")

        compose.onNodeWithText("Custom appearance").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); appearance().enabled }
        compose.onNodeWithText("Bold text").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); appearance().bold }
        compose.onNodeWithText("Keep emphasis").performScrollTo().performClick()
        compose.onNodeWithText("Keep relative text sizes").performScrollTo().performClick()
        compose.onNodeWithText("Keep text colors").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            !appearance().preserveEmphasis && !appearance().preserveRelativeSizes && !appearance().preserveColors
        }

        compose.onNodeWithText("Reset appearance").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); appearance() == SubtitleAppearance() }
    }

    @Test
    fun mediaCategoriesIsAPageWhereAnExtensionCanBeAdded() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Files and folders")
        compose.onNodeWithText("Media categories").performScrollTo().performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Extension").performScrollTo().performTextReplacement(".M4B")
        compose.onNodeWithText("Add").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            viewModel.state.value.preferences.categoryExtras["AUDIO"] == setOf("m4b")
        }

        // The browser behind the settings dialog has a Back of its own; the dialog's is the last.
        compose.onAllNodesWithContentDescription("Back").onLast().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Files and folders").assertExists()
    }

    @Test
    fun anAddedExtensionCanBeTakenBackAndABuiltInOneCannot() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread {
            viewModel.setPreferences(viewModel.state.value.preferences.copy(
                categoryExtras = mapOf("PACKAGES" to setOf("obb"))))
            viewModel.showCategory(MediaCategory.PACKAGES)
        }
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("OBB").fetchSemanticsNodes().isNotEmpty()
        }

        compose.onNodeWithText("APK").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
        val added = compose.onNodeWithText("OBB")
        added.assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick))
        added.performTouchInput { longClick() }

        compose.waitUntil(10_000) {
            compose.waitForIdle()
            viewModel.state.value.preferences.categoryExtras["PACKAGES"].orEmpty().isEmpty()
        }
        assertTrue("The chip goes with what it stood for",
            compose.onAllNodesWithText("OBB").fetchSemanticsNodes().isEmpty())
    }

    @Test
    @Config(qualifiers = "w393dp-h640dp-xhdpi")
    fun theCustomGridTakesASizeWhicheverScopeTheSheetIsIn() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread { viewModel.showOverlay(Overlay.ViewOptions) }
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("Custom grid").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Custom grid").performScrollTo().performClick()

        val field = hasContentDescription("Tile size") and hasSetTextAction()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodes(field).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodes(field).onFirst().performScrollTo().performTextReplacement("151")
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.preferences.gridCell == 151 }

        compose.onNodeWithText("This folder").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.folderHasOwnView() }
        compose.onAllNodes(field).onFirst().performScrollTo().performTextReplacement("197")
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.preferences.gridCell == 197 }

        assertEquals("A size set with the folder's own layout showing must still be kept",
            197, viewModel.state.value.preferences.gridCell)
        assertEquals("And the layout stays the folder's", ViewMode.GRID_CUSTOM,
            viewModel.state.value.folderViews[viewModel.state.value.folderKey]?.view)

        // The sheet is taller than this short screen; its last setting must still be reachable.
        compose.onNodeWithText("Hidden files").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.preferences.showHidden }

        dragTheSheetUpAndPressBack()
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.overlay == null }
    }

    /**
     * Expands the sheet, then presses Back through the sheet's own dialog dispatcher. Waiting for
     * the Collapse action proves a partial-height stop exists, so a Back that only collapses fails.
     */
    private fun dragTheSheetUpAndPressBack() {
        val canExpand = SemanticsMatcher.keyIsDefined(SemanticsActions.Expand)
        val canCollapse = SemanticsMatcher.keyIsDefined(SemanticsActions.Collapse)
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodes(canExpand).fetchSemanticsNodes().isNotEmpty() ||
                compose.onAllNodes(canCollapse).fetchSemanticsNodes().isNotEmpty()
        }
        if (compose.onAllNodes(canExpand).fetchSemanticsNodes().isNotEmpty()) {
            compose.onAllNodes(canExpand).onFirst().performSemanticsAction(SemanticsActions.Expand)
        }
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodes(canCollapse).fetchSemanticsNodes().isNotEmpty()
        }
        val dialog = ShadowDialog.getLatestDialog() as OnBackPressedDispatcherOwner
        compose.runOnUiThread { dialog.onBackPressedDispatcher.onBackPressed() }
    }
}
