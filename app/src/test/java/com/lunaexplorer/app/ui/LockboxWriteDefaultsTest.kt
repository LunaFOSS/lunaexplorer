package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.lockboxWriteKey
import com.lunaexplorer.app.model.vaultSettingsLabel
import com.lunaexplorer.app.model.withLockboxWriteOverride
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.SavedRemoteVaultCredentials
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.remoteLocationId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(LocalVaultTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class LockboxWriteDefaultsTest {
    private val harness = BrowserViewModelHarness()
    private val compose = createComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(harness).around(compose)
    private val vm get() = harness.viewModel
    private val writes get() = compose.onNodeWithContentDescription("Allow writes for this session")

    @Test fun `the local unlock honors an override and a manual change never edits the default`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val kind = VaultKind.LOCKBOX_LOCAL
        val backing = harness.directory.resolve("Lockbox").apply { mkdir() }
        backing.resolve("head.llb").writeText("test head")
        val key = requireNotNull(kind.lockboxWriteKey(RememberedVault.localId(kind, backing.canonicalPath)))
        val folder = runBlocking { vm.localVaultFolder(backing.path) }
        compose.runOnUiThread { vm.setPreferences(harness.state.preferences.withLockboxWriteOverride(key, true)) }
        compose.setContent { MaterialTheme { FileVaultDialog(folder, vm, existingOnly = true) {} } }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithContentDescription("Allow writes for this session").fetchSemanticsNodes().isNotEmpty()
        }
        writes.assertIsOn().performScrollTo().performClick().assertIsOff()
        assertEquals(true, harness.state.preferences.lockboxWriteOverrides[key])
    }

    @Test fun `changing an SMB destination resets session consent and creation still requires confirmation`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val kind = VaultKind.LOCKBOX_SMB
        val url = "smb://nas/share/Vault"
        val key = requireNotNull(kind.lockboxWriteKey(kind.remoteLocationId(url, "", "", "", "owner")))
        compose.runOnUiThread {
            vm.setPreferences(harness.state.preferences.copy(lockboxWritesByDefault = true).withLockboxWriteOverride(key, false))
        }
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { RemoteVaultSettings(kind, vm, {}) }
            }
        }
        compose.onNodeWithText("Vault folder URL").performScrollTo().performTextInput(url)
        compose.onNodeWithText("Username").performScrollTo().performTextInput("owner")
        writes.assertIsOff().performScrollTo().performClick()
        compose.onNodeWithText("Allow experimental SMB writes?").assertExists()
        compose.onNodeWithText("Allow writes").performClick()
        writes.assertIsOn()
        compose.onNodeWithText("Username").performScrollTo().performTextReplacement("guest")
        writes.assertIsOn().performScrollTo().performClick().assertIsOff()
        compose.onNodeWithText("Vault folder URL").performScrollTo().performTextReplacement("smb://nas/share/Other")
        writes.assertIsOn()
        compose.onNodeWithText("New vault").performScrollTo().performClick()
        writes.assertIsOff()
        compose.onNodeWithText("Existing vault").performScrollTo().performClick()
        writes.assertIsOn()
        assertEquals(false, harness.state.preferences.lockboxWriteOverrides[key])
    }

    @Test fun `a WebDAV bookmark keeps saved write defaults separate from anonymous sessions`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val kind = VaultKind.LOCKBOX_WEBDAV
        val url = "https://dav.example/Vault"
        val id = kind.remoteLocationId(url, "", "", "", "owner")
        val record = RememberedVault(kind, "Private vault", "00".repeat(32), endpoint = url, account = "owner", remoteId = id)
        vm.rememberedVaults.enroll(record) {
            vm.remoteVaultCredentials.save(SavedRemoteVaultCredentials(it, "owner", "server-password", "vault-password"))
        }
        try {
            val key = requireNotNull(kind.lockboxWriteKey(id))
            compose.runOnUiThread { vm.setPreferences(harness.state.preferences.withLockboxWriteOverride(key, true)) }
            compose.setContent { MaterialTheme { RemoteVaultLoginDialog(Overlay.RemoteVaultLogin(record.remoteBookmark), vm, {}) } }
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Use saved credentials").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("Allow writes with anonymous access").assertIsOff()
            compose.onNodeWithContentDescription("Allow writes with saved credentials").assertIsOn()
                .performScrollTo().performClick().assertIsOff()
            compose.onNodeWithText("Username").performScrollTo().performTextInput("owner")
            writes.assertIsOn()
        } finally {
            vm.rememberedVaults.forgetAll()
        }
    }

    @Test fun `the global switch asks before enabling and inherited access removes the individual default`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val key = requireNotNull(VaultKind.LOCKBOX_LOCAL.lockboxWriteKey("ab".repeat(32)))
        compose.runOnUiThread { vm.setPreferences(harness.state.preferences.withLockboxWriteOverride(key, false)) }
        compose.setContent {
            val state by vm.state.collectAsState()
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LockboxWriteSettings(state.preferences, vm, vm::setPreferences)
                }
            }
        }
        val global = compose.onNodeWithContentDescription("Allow LunaLockbox writes by default")
        global.assertIsOff().performClick()
        compose.onNodeWithText("Cancel").performClick()
        global.assertIsOff().performClick()
        compose.onNodeWithText("Allow writes").performClick()
        global.assertIsOn()
        compose.onNodeWithText(vaultSettingsLabel(key)).performScrollTo().performClick()
        compose.onNodeWithText("Use global setting (allow writes)").performScrollTo().performClick()
        assertTrue(harness.state.preferences.lockboxWriteOverrides.isEmpty())
        assertTrue(harness.state.preferences.lockboxWritesByDefault)
    }
}
