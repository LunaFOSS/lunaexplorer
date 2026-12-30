package com.lunaexplorer.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.lunaexplorer.app.model.QueueItem
import com.lunaexplorer.core.NodeRef
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VideoClipDestinationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun hidePrivateDestinationAndRevokeSaveOnLock() {
        val target = ClipDestination(NodeRef("vault-one", "opaque"), "secret folder")
        assertEquals("Downloads", ClipDestination(NodeRef("local", "folder"), "Downloads").label)
        assertEquals("Vault", target.label)
        assertEquals("Transfer into vault?", target.transfer.warning(skipped = false))
        assertNull(target.transfer.warning(skipped = true))
        val failure = QueueItem("clip", "private", "FAILED", detail = "secret folder", results = listOf("secret folder"))
        val status = requireNotNull(target.status(failure))
        assertEquals("FAILED", status.status)
        assertTrue(status.detail.isEmpty())
        assertTrue(status.results.isEmpty())
        val unlocked = MutableStateFlow(setOf("vault-one", "vault-two"))
        val saving = Job()
        var dismissed = 0
        compose.setContent {
            MaterialTheme {
                if (saveVaultsAvailable(unlocked, emptySet(), target.vault, saving) { dismissed++ }) {
                    VideoClipSaveStatus("clip", "clip.mp4", target.label, null, {}, {})
                }
            }
        }
        compose.onNodeWithText("secret folder", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Vault").assertIsDisplayed()
        compose.runOnIdle { unlocked.value = setOf("vault-one") }
        compose.runOnIdle { assertTrue(saving.isActive) }
        compose.runOnIdle { unlocked.value = emptySet() }
        compose.onNodeWithText("Vault").assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(saving.isCancelled)
            assertEquals(1, dismissed)
        }
    }
}
