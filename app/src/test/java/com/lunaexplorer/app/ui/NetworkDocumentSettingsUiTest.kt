package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.storage.smb.FakeSmbConnector
import com.lunaexplorer.app.storage.smb.SmbAccount
import com.lunaexplorer.core.NodeRef
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class, qualifiers = "w393dp-h852dp-xhdpi")
class NetworkDocumentSettingsUiTest {
    private val connector = FakeSmbConnector().apply { share.mkdir("Photos ") }
    private val account = SmbAccount("home", "NAS", "nas.test", guest = true)
    private val harness = BrowserViewModelHarness().withSmb(connector).withSession { it.copy(smbAccounts = listOf(account)) }
    private val compose = createComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(harness).around(compose)

    private fun show() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    val vm = harness.viewModel
                    DocumentProviderSettings(vm.state.collectAsState().value, vm, vm::setPreferences)
                }
            }
        }
    }

    private fun await(text: String) {
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun `browsing serves exactly one SMB subfolder and allows changing access without moving the grant`() {
        show()
        compose.onNodeWithText("Add a folder").performClick()
        compose.onNodeWithText("Browse").performScrollTo().performClick()
        await("NAS")
        assertEquals(0, connector.connections)
        compose.onNodeWithText("NAS").performClick()
        await("media")
        compose.onNodeWithText("Choose a share").assertIsNotEnabled()
        compose.onNodeWithText("media").performClick()
        await("Photos ")
        compose.onNodeWithText("Photos ").performClick()
        await("No folders in here")
        compose.onNodeWithText("Choose this folder").performClick()
        compose.onNodeWithText("Add").performScrollTo().performClick()
        await("NAS/media/Photos ")
        val saved = harness.state.preferences.servedFolders.single()
        assertEquals(NodeRef("smb", "home:media:Photos "), saved.remote)
        assertNotNull(saved.networkIdentity)
        assertTrue(saved.readOnly)
        compose.onNodeWithText(saved.path).performScrollTo().performClick()
        compose.onNodeWithText("Read only").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Name for ${saved.path}").performScrollTo().performTextReplacement("Library")
        compose.onNodeWithText("Save").performScrollTo().performClick()
        await("Library")
        val changed = harness.state.preferences.servedFolders.single()
        assertEquals(saved.identity, changed.identity)
        assertFalse(changed.readOnly)
        assertTrue(harness.awaitUntil {
            runBlocking { harness.graph.database.loadSession()?.preferences?.servedFolders == listOf(changed) }
        })
        harness.viewModel.smb.save(account.copy(host = "different.test"), password = null)
        await("Connection changed or removed")
        compose.onNodeWithContentDescription("Remove ${saved.path}").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(harness.state.preferences.servedFolders.isEmpty())
    }
}
