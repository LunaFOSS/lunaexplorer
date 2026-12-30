package com.lunaexplorer.app.ui

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.SavedRemoteVaultCredentials
import com.lunaexplorer.app.storage.cryptomator.RemoteVaultConnection
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.VaultPasswordTransfer
import com.lunaexplorer.app.storage.vaultPasswordFolderId
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class VaultHubTest {
    private val harness = BrowserViewModelHarness()
    private val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(harness).around(compose)

    @Test fun selectingALocalVaultOffersItsPasswordPromptBeforeUsingTheSavedPassword() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val folder = harness.directory.resolve("Local vault").apply { mkdir() }
        val config = folder.resolve("gocryptfs.conf").apply { writeText("{}") }
        val record = RememberedVault(VaultKind.GOCRYPTFS, folder.name, RememberedVault.digest(config.readBytes()),
            path = folder.canonicalPath)
        val vm = harness.viewModel
        vm.rememberedVaults.save(record)
        vm.fileVaultPasswords.importCredentials(listOf(VaultPasswordTransfer("gocryptfs",
            requireNotNull(vaultPasswordFolderId(record.path)), record.configDigest, "saved password")))
        var hubPrompts = 0
        var passwordPrompts = 0
        compose.setContent {
            val state by vm.state.collectAsState()
            MaterialTheme {
                CompositionLocalProvider(LocalAuthenticateFileVault provides { passwordPrompts++; false }) {
                    when (val overlay = state.overlay) {
                        Overlay.VaultHub -> VaultHubDialog(vm) { hubPrompts++; true }
                        is Overlay.OpenBookmarkedVault -> FileVaultDialog(overlay.folder, vm, existingOnly = true,
                            remembered = overlay.remembered, kind = overlay.kind, dismiss = vm::dismissOverlay)
                        else -> Unit
                    }
                }
            }
        }
        compose.runOnIdle { vm.showOverlay(Overlay.VaultHub) }
        compose.waitUntil(10_000) { compose.onAllNodesWithText(record.title).fetchSemanticsNodes().isNotEmpty() }
        harness.vaultKeys.personPresent = false
        compose.onNodeWithContentDescription("Actions for ${record.title}").performClick()
        compose.onNodeWithText("Open vault").performClick()
        val saved = hasText("Use saved password") and hasClickAction()
        compose.waitUntil(10_000) { compose.onAllNodes(saved).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, hubPrompts)
        assertEquals(0, passwordPrompts)
        compose.onNode(saved).performClick()
        compose.waitUntil(10_000) { passwordPrompts == 1 }
        compose.onNode(saved).assertIsEnabled()
        assertTrue(harness.state.overlay is Overlay.OpenBookmarkedVault)
        assertTrue(vm.unlockedFileVaults.value.isEmpty())
    }

    @Test fun localCryptomatorAndS3LocationsOpenTheirOwnFormsWhenTheHubKeyHasExpired() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val vm = harness.viewModel
        val folder = harness.directory.resolve("Local Cryptomator").apply { mkdir() }
        folder.resolve("vault.cryptomator").createNewFile()
        folder.resolve("masterkey.cryptomator").createNewFile()
        val digest = "00".repeat(32)
        val local = RememberedVault(VaultKind.CRYPTOMATOR, folder.name, digest, path = folder.canonicalPath)
        val remote = RememberedVault(VaultKind.S3, "Remote Cryptomator", digest, region = "us-east-1",
            bucket = "vault-bucket", prefix = "Vault 1", remoteId = "01".repeat(32))
        vm.rememberedVaults.save(local)
        vm.rememberedVaults.save(remote)
        var hubPrompts = 0
        compose.setContent {
            val state by vm.state.collectAsState()
            MaterialTheme {
                CompositionLocalProvider(LocalAuthenticateFileVault provides { error("Unexpected vault credential request") }) {
                    when (val overlay = state.overlay) {
                        Overlay.VaultHub -> VaultHubDialog(vm) { hubPrompts++; harness.vaultKeys.personPresent = true; true }
                        is Overlay.OpenBookmarkedVault -> FileVaultDialog(overlay.folder, vm, existingOnly = true,
                            remembered = overlay.remembered, kind = overlay.kind, dismiss = vm::dismissOverlay)
                        is Overlay.RemoteVaultLogin -> RemoteVaultLoginDialog(overlay, vm, vm::dismissOverlay)
                        else -> Unit
                    }
                }
            }
        }
        fun select(title: String) {
            compose.runOnIdle { vm.showOverlay(Overlay.VaultHub) }
            compose.waitUntil(10_000) { compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
            harness.vaultKeys.personPresent = false
            compose.onNodeWithText(title).performClick()
        }
        select(local.title)
        val password = hasSetTextAction() and hasText("Password")
        compose.waitUntil(10_000) { compose.onAllNodes(password).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Open Cryptomator vault").assertExists()
        select(remote.title)
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Access key ID").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(remote.bucket).assertExists()
        compose.onNodeWithText(remote.prefix).assertExists()
        assertEquals(2, hubPrompts)
        assertTrue(vm.unlockedFileVaults.value.isEmpty())
    }

    @Test fun rememberedLocalLockboxRejectsAReplacementFolderOfAnotherFormat() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val vm = harness.viewModel
        val directory = harness.directory.resolve("Backing folder").apply { mkdir() }
        val record = RememberedVault(VaultKind.LOCKBOX_LOCAL, "Private Lockbox", "00".repeat(32), path = directory.canonicalPath)
        vm.rememberedVaults.save(record)
        directory.resolve("gocryptfs.conf").writeText("{}")
        compose.setContent {
            val state by vm.state.collectAsState()
            MaterialTheme {
                when (val overlay = state.overlay) {
                    Overlay.VaultHub -> VaultHubDialog(vm) { true }
                    is Overlay.OpenBookmarkedVault -> FileVaultDialog(overlay.folder, vm, existingOnly = true,
                        remembered = overlay.remembered, kind = overlay.kind, dismiss = vm::dismissOverlay)
                    else -> Unit
                }
            }
        }
        compose.runOnIdle { vm.showOverlay(Overlay.VaultHub) }
        compose.waitUntil(10_000) { compose.onAllNodesWithText(record.title).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("LunaLockbox · Local").assertExists()
        compose.onNodeWithText(record.title).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Vault format changed").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Use saved password").assertDoesNotExist()
        compose.onNodeWithText("Unlock").assertIsNotEnabled()
        assertTrue(vm.unlockedFileVaults.value.isEmpty())
    }

    @Test fun openingASavedLockboxAsksForAuthenticationAndNeverRestoresWriteAccess() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val vm = harness.viewModel
        val kind = VaultKind.LOCKBOX_SMB
        val url = "smb://nas/share/Vault"
        val remote = RemoteVaultConnection.Lockbox(kind, url, "person", "server-password", writable = true)
        val location = RememberedVault(kind, "Personal lockbox", "00".repeat(32), endpoint = url,
            account = "person", remoteId = remote.locationId)
        vm.rememberedVaults.enroll(location) {
            vm.remoteVaultCredentials.save(SavedRemoteVaultCredentials(it, "person", "server-password", "vault-password"))
        }
        var prompts = 0
        compose.setContent {
            val state by vm.state.collectAsState()
            MaterialTheme {
                CompositionLocalProvider(LocalAuthenticateFileVault provides { prompts++; false }) {
                    when (val overlay = state.overlay) {
                        Overlay.VaultHub -> VaultHubDialog(vm) { true }
                        is Overlay.RemoteVaultLogin -> RemoteVaultLoginDialog(overlay, vm, vm::dismissOverlay)
                        else -> Unit
                    }
                }
            }
        }
        compose.runOnIdle { vm.showOverlay(Overlay.VaultHub) }
        compose.waitUntil(10_000) { compose.onAllNodesWithText(location.title).fetchSemanticsNodes().isNotEmpty() }
        harness.vaultKeys.personPresent = false
        compose.onNodeWithText(location.title).performClick()
        val saved = hasText("Use saved credentials") and hasClickAction()
        compose.waitUntil(10_000) { compose.onAllNodes(saved).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("person").assertExists()
        compose.onNodeWithText("vault-password").assertDoesNotExist()
        compose.onNodeWithText("server-password").assertDoesNotExist()
        compose.onNodeWithContentDescription("Allow writes for this session").assertIsOff()
        assertEquals(0, prompts)
        compose.onNode(saved).performScrollTo().performClick()
        compose.waitUntil(10_000) { prompts == 1 }
        assertTrue(vm.unlockedFileVaults.value.isEmpty())
        compose.onNode(saved).assertIsEnabled()
    }

    @Test fun rememberedNamesRequireAuthenticationOnEachVisitAndDisappearOnBackground() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val vault = RememberedVault(VaultKind.WEBDAV, "Private vault name", "00".repeat(32), endpoint = "https://dav.example/vault", remoteId = "01".repeat(32))
        harness.graph.rememberedVaults.save(vault)
        var decision = CompletableDeferred<Boolean>()
        var requests = 0
        compose.setContent {
            val state by harness.viewModel.state.collectAsState()
            MaterialTheme {
                HomeScreen(state, harness.viewModel, { _, _ -> }, {})
                if (state.overlay == Overlay.VaultHub) {
                    VaultHubDialog(harness.viewModel) { requests++; decision.await() }
                }
            }
        }
        fun open() {
            val hub = hasText("Vault hub") and hasClickAction()
            compose.onNodeWithTag("home-screen").performScrollToNode(hub)
            compose.onNode(hub).performClick()
        }
        open()
        compose.waitUntil(10_000) { requests == 1 }
        compose.onNodeWithText(vault.title).assertDoesNotExist()
        decision.complete(false)
        compose.waitUntil(10_000) { harness.state.overlay == null }
        compose.onNodeWithText(vault.title).assertDoesNotExist()

        decision = CompletableDeferred()
        open()
        compose.waitUntil(10_000) { requests == 2 }
        decision.complete(true)
        compose.waitUntil(10_000) { compose.onAllNodesWithText(vault.title).fetchSemanticsNodes().isNotEmpty() }
        val flags = ShadowDialog.getLatestDialog().window!!.attributes.flags
        assertTrue(flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText(vault.title).assertDoesNotExist()
        assertEquals(null, harness.state.overlay)

        decision = CompletableDeferred()
        open()
        compose.waitUntil(10_000) { requests == 3 }
        compose.onNodeWithText(vault.title).assertDoesNotExist()
        decision.complete(true)
        compose.waitUntil(10_000) { compose.onAllNodesWithText(vault.title).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Actions for ${vault.title}").performClick()
        compose.onNodeWithText("Go to vault directory").assertDoesNotExist()
        compose.onNodeWithText("Forget vault").performClick()
        compose.onNodeWithText("Forget").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("No remembered vaults").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(harness.graph.rememberedVaults.list().isEmpty())
    }

    @Test fun renamingAVaultInSettingsUpdatesTheHubAndItsOpenAction() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val vm = harness.viewModel
        val directory = harness.directory.resolve("Encrypted files").apply { mkdir() }
        directory.resolve("gocryptfs.conf").writeText("{}")
        val record = RememberedVault(VaultKind.GOCRYPTFS, "Old label", "00".repeat(32), path = directory.path)
        vm.rememberedVaults.save(record)
        compose.setContent {
            val state by vm.state.collectAsState()
            MaterialTheme {
                when (val overlay = state.overlay) {
                    is Overlay.ManageVaults -> VaultHubDialog(vm, overlay) { true }
                    Overlay.VaultHub -> VaultHubDialog(vm) { true }
                    else -> Unit
                }
            }
        }
        compose.runOnIdle { vm.showOverlay(Overlay.ManageVaults(fromCredentialSettings = true)) }
        compose.waitUntil(10_000) { compose.onAllNodesWithText(record.title).fetchSemanticsNodes().isNotEmpty() }
        fun rename(old: String, input: String, expected: String) {
            val save = hasText("Save") and hasClickAction()
            // Hold the credential lookup until the user has edited the name.
            synchronized(vm.rememberedVaults) {
                compose.onNodeWithText(old).performClick()
                compose.onNodeWithText("Edit vault").assertExists()
                compose.onNode(save).assertIsNotEnabled()
                compose.onNode(hasText("Name") and hasSetTextAction()).performScrollTo().performTextReplacement(input)
            }
            compose.waitUntil(10_000) { compose.onAllNodes(save and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(save).performScrollTo().performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithContentDescription("Actions for $expected").fetchSemanticsNodes().isNotEmpty()
            }
        }
        rename(record.title, "   ", "   ")
        rename("   ", "", directory.name)
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(Overlay.CredentialSettings, harness.state.overlay)
        compose.runOnIdle { vm.showOverlay(Overlay.VaultHub) }
        compose.waitUntil(10_000) { compose.onAllNodesWithText(directory.name).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Actions for ${directory.name}").performClick()
        compose.onNodeWithText("Open vault").performClick()
        compose.waitUntil(10_000) { harness.state.overlay is Overlay.OpenBookmarkedVault }
        val unlock = harness.state.overlay as Overlay.OpenBookmarkedVault
        assertEquals(directory.name, unlock.title)
        assertEquals(harness.graph.local.refFor(directory.path), unlock.folder.ref)
        assertTrue(unlock.remembered)
    }

    @Test fun localVaultDirectoryShortcutOpensTheEncryptedFolder() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val directory = harness.directory.resolve("Vault 1").apply { mkdir() }
        directory.resolve("gocryptfs.conf").writeText("{}")
        val record = RememberedVault(VaultKind.GOCRYPTFS, directory.name, "00".repeat(32), path = directory.path)
        harness.graph.rememberedVaults.save(record)
        compose.setContent {
            val state by harness.viewModel.state.collectAsState()
            MaterialTheme {
                if (state.overlay == Overlay.VaultHub) VaultHubDialog(harness.viewModel) { true }
            }
        }
        compose.runOnIdle { harness.viewModel.showOverlay(Overlay.VaultHub) }
        val actions = hasContentDescription("Actions for ${record.title}")
        compose.waitUntil(10_000) { compose.onAllNodes(actions).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(actions).performClick()
        compose.onNodeWithText("Go to vault directory").performClick()
        compose.waitUntil(10_000) {
            harness.idle()
            harness.state.overlay == null && harness.state.entries.any { it.name == "gocryptfs.conf" }
        }
        assertEquals(harness.graph.local.refFor(directory.path), harness.state.location?.ref)
        assertTrue(harness.viewModel.unlockedFileVaults.value.isEmpty())
    }

    @Test fun anExtensionlessLunaCryptVaultCanBeBookmarkedFromTheHubAndReopened() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val vm = harness.viewModel
        val file = harness.directory.resolve("Vault 1 ").apply { createNewFile() }
        val record = RememberedVault(VaultKind.LUNACRYPT, "My vault", "", path = file.path)
        vm.rememberedVaults.save(record)
        compose.setContent {
            val state by vm.state.collectAsState()
            MaterialTheme {
                if (state.overlay == Overlay.VaultHub) VaultHubDialog(vm) { true }
            }
        }
        compose.runOnIdle { vm.showOverlay(Overlay.VaultHub) }
        val actions = hasContentDescription("Actions for ${record.title}")
        compose.waitUntil(10_000) { compose.onAllNodes(actions).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(actions).performClick()
        compose.onNodeWithText("Bookmark vault").performClick()
        compose.onNodeWithText("Home").performClick()
        compose.onNodeWithText("Add").performClick()
        val bookmark = harness.state.homeBookmarks.single()
        assertEquals(record.title, bookmark.title)
        assertEquals(Destination.Vault(file.path, containerFile = true), bookmark.destination)
        compose.runOnIdle {
            assertEquals(Overlay.VaultHub, harness.state.overlay)
            vm.dismissOverlay()
            vm.openBookmark(bookmark)
        }
        val opened = harness.awaitUntil(rounds = 2_000) { harness.state.overlay is Overlay.OpenLunaCryptVault }
        assertTrue(harness.state.message, opened)
        val unlock = harness.state.overlay as Overlay.OpenLunaCryptVault
        assertEquals(harness.graph.local.refFor(file.path), unlock.file.ref)
    }
}
