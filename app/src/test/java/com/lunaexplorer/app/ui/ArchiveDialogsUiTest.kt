package com.lunaexplorer.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performScrollTo
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.ArchiveOptions
import com.lunaexplorer.app.model.ExtractPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ArchiveDialogsUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `the unlock prompt sends the typed password, waits while verifying and shows a failure`() {
        var error by mutableStateOf<String?>(null)
        var verifying by mutableStateOf(false)
        var sent: String? = null
        compose.setContent {
            MaterialTheme {
                ArchivePasswordDialog("locked.zip", error, verifying, onUnlock = { sent = it }, onDismiss = {})
            }
        }
        compose.onNodeWithText("locked.zip").assertExists()
        compose.onNodeWithText("Unlock").assertIsNotEnabled()
        compose.onNodeWithText("Password").performTextInput("hunter2")
        compose.onNodeWithText("Unlock").assertIsEnabled().performClick()
        assertEquals("hunter2", sent)

        verifying = true
        compose.waitForIdle()
        compose.onNodeWithText("Unlock").assertIsNotEnabled()

        verifying = false
        error = "Wrong password"
        compose.waitForIdle()
        compose.onNodeWithText("Wrong password").assertExists()
        compose.onNodeWithText("Unlock").assertIsEnabled()
    }

    @Test fun `extracting a whole archive passes the folder and the password typed`() {
        val archive = Entry(NodeRef("local", "device:locked.7z"), "locked.7z", directory = false,
            capabilities = setOf(Capability.READ))
        var into: String? = "unset"
        var password: String? = null
        var here: Boolean? = null
        compose.setContent {
            MaterialTheme {
                ExtractDialog(archive, onDismiss = {}) { plan, inPlace ->
                    into = plan.intoFolder; password = plan.password; here = inPlace
                }
            }
        }
        compose.onNodeWithText("Password").performTextInput("Secret1")
        compose.onNodeWithText("Extract here").performClick()
        assertEquals("locked", into)
        assertEquals("Secret1", password)
        assertEquals("Extracting here unpacks into the folder on screen", true, here)

        compose.onAllNodes(isToggleable())[0].performClick()
        compose.onNodeWithText("Extract here").performClick()
        assertNull("Extracting in place passes no folder", into)
        assertEquals("Secret1", password)
    }

    @Test fun `choosing a folder carries the archive instead of unpacking it here`() {
        val archive = Entry(NodeRef("local", "device:bundle.zip"), "bundle.zip", directory = false,
            capabilities = setOf(Capability.READ))
        var into: String? = "unset"
        var here: Boolean? = null
        compose.setContent {
            MaterialTheme {
                ExtractDialog(archive, onDismiss = {}) { plan, inPlace -> into = plan.intoFolder; here = inPlace }
            }
        }
        compose.onNodeWithText("Choose folder").performClick()
        assertEquals("The folder name still travels with it", "bundle", into)
        assertEquals("But it is not unpacked where it sits", false, here)
    }

    @Test fun `a format that cannot be encrypted offers no password field`() {
        val archive = Entry(NodeRef("local", "device:bundle.tar.gz"), "bundle.tar.gz", directory = false,
            capabilities = setOf(Capability.READ))
        var password: String? = null
        compose.setContent {
            MaterialTheme {
                ExtractDialog(archive, onDismiss = {}) { plan, _ -> password = plan.password }
            }
        }
        compose.onNodeWithText("Password").assertDoesNotExist()
        compose.onNodeWithText("Extract here").performClick()
        assertEquals("Tars carry no password for the engine to use", "", password)
    }

    @Test fun `source deletion is carried from the add to archive checkbox`() {
        val source = Entry(NodeRef("local", "source"), "source.txt", directory = false,
            capabilities = setOf(Capability.READ, Capability.DELETE))
        var deleteAfter: Boolean? = null
        var verify: Boolean? = null
        var options: ArchiveOptions? = null
        compose.setContent {
            MaterialTheme {
                ArchiveDialog(listOf(source), onDismiss = {}, verifyByDefault = true) { _, archiveOptions, delete, verifyOutput ->
                    options = archiveOptions
                    deleteAfter = delete
                    verify = verifyOutput
                }
            }
        }

        compose.onNodeWithText("Create").performClick()
        assertEquals(false, deleteAfter)
        assertEquals(true, verify)
        compose.onNodeWithText("Verify (SHA-256)").performScrollTo().performClick()
        compose.onNodeWithText("Delete files after archiving").performScrollTo().performClick()
        compose.onNodeWithText("Create").performClick()
        assertEquals(true, deleteAfter)
        assertEquals(false, verify)
        assertEquals(com.lunaexplorer.core.ArchiveFormat.ZIP, options?.format)
    }

    @Test fun `source archive deletion follows either extraction destination`() {
        val archive = Entry(NodeRef("local", "bundle.zip"), "bundle.zip", directory = false,
            capabilities = setOf(Capability.READ, Capability.DELETE))
        var deleteAfter: Boolean? = null
        var here: Boolean? = null
        compose.setContent {
            MaterialTheme {
                ExtractDialog(archive, onDismiss = {}, overwriteByDefault = true) { plan, inPlace ->
                    here = inPlace
                    deleteAfter = plan.deleteAfter
                    assertEquals(false, plan.overwriteSource)
                }
            }
        }

        compose.onNodeWithText("Extract here").performClick()
        assertEquals(false, deleteAfter)
        compose.onNodeWithText("Delete archive after extraction").performScrollTo().performClick()
        compose.onNodeWithText("Overwrite then delete").assertDoesNotExist()
        compose.onNodeWithText("Choose folder").performClick()
        assertEquals(true, deleteAfter)
        assertEquals(false, here)
        compose.onNodeWithText("Extract here").performClick()
        assertEquals(true, deleteAfter)
        assertEquals(true, here)
    }

    @Test fun `overwrite can be unchecked for an extraction and never runs when the archive is kept`() {
        val archive = Entry(NodeRef("local", "bundle.zip"), "bundle.zip", directory = false,
            capabilities = setOf(Capability.READ, Capability.WRITE, Capability.DELETE))
        var request: ExtractPlan? = null
        compose.setContent {
            MaterialTheme {
                ExtractDialog(archive, onDismiss = {}, canOverwrite = true, overwriteByDefault = true) { plan, _ ->
                    request = plan
                }
            }
        }
        val delete = compose.onNodeWithText("Delete archive after extraction")
        val overwrite = compose.onNodeWithText("Overwrite then delete")
        overwrite.assertDoesNotExist()
        delete.performScrollTo().performClick()
        overwrite.performScrollTo().assertIsOn()
        compose.onNodeWithText("Choose folder").performClick()
        assertEquals(true, request?.overwriteSource)
        overwrite.performClick().assertIsOff()
        compose.onNodeWithText("Extract here").performClick()
        assertEquals(false, request?.overwriteSource)
        assertEquals(true, request?.deleteAfter)
        overwrite.performClick()
        delete.performScrollTo().performClick()
        overwrite.assertDoesNotExist()
        compose.onNodeWithText("Extract here").performClick()
        assertEquals(false, request?.deleteAfter)
        assertEquals(false, request?.overwriteSource)
    }

    @Test fun `keep both follows either extraction destination`() {
        val archive = Entry(NodeRef("local", "bundle.zip"), "bundle.zip", directory = false,
            capabilities = setOf(Capability.READ, Capability.DELETE))
        var keepBoth: Boolean? = null
        var verify: Boolean? = null
        var here: Boolean? = null
        var into: String? = "unset"
        compose.setContent {
            MaterialTheme {
                ExtractDialog(archive, onDismiss = {}) { plan, inPlace ->
                    into = plan.intoFolder
                    here = inPlace
                    keepBoth = plan.keepBoth
                    verify = plan.verify
                }
            }
        }

        compose.onNodeWithText("Rename conflicting files and folders").performScrollTo().performClick()
        compose.onNodeWithText("Verify (SHA-256)").performScrollTo().assertIsOff().performClick()
        compose.onNodeWithText("Choose folder").performClick()
        assertEquals(true, keepBoth)
        assertEquals(true, verify)
        assertEquals(false, here)
        assertEquals("bundle", into)

        compose.onAllNodes(isToggleable())[0].performScrollTo().performClick()
        compose.onNodeWithText("Replaces colliding names.").assertDoesNotExist()
        compose.onNodeWithText("Extract here").performClick()
        assertEquals(true, keepBoth)
        assertEquals(true, here)
        assertEquals(true, verify)
        assertNull(into)

        compose.onNodeWithText("Rename conflicting files and folders").performScrollTo().performClick()
        compose.onNodeWithText("Extract here").performClick()
        assertEquals(false, keepBoth)
    }
}
