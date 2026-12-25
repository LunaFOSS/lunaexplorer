package com.lunaexplorer.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.os.Parcel
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.test.platform.app.InstrumentationRegistry
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class RenameDialogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var saved by mutableStateOf(false)
    private var confirmed: String? = null
    private var remembered: Boolean? = null

    private var verification: Boolean? = null

    private fun show(name: String, directory: Boolean = false, verifyByDefault: Boolean? = null) {
        compose.setContent {
            MaterialTheme {
                RenameDialog(
                    entry = Entry(NodeRef("test", name), name, directory = directory),
                    includeExtension = saved,
                    onRemember = { remembered = it; saved = it },
                    onDismiss = {},
                    verifyByDefault = verifyByDefault,
                    onConfirm = { next, verify -> confirmed = next; verification = verify },
                )
            }
        }
    }

    private fun field() = compose.onNode(hasSetTextAction())
    // The dialog title is also "Rename".
    private fun confirm() = compose.onNode(hasText("Rename") and hasClickAction())
    private fun typed(): String = field().fetchSemanticsNode().config[SemanticsProperties.EditableText].text
    private fun suffixShown(suffix: String): Boolean =
        compose.onAllNodes(hasText(suffix)).fetchSemanticsNodes().isNotEmpty()

    @Test fun `an edited vault filename is absent from activity and dialog saved state`() {
        val publicMarker = "public-restore-control"
        val privateDraft = "private-unsaved-rename"
        val entry = Entry(NodeRef("vault-test", "1"), "original.txt", directory = false)
        compose.setContent {
            rememberSaveable { mutableStateOf(publicMarker) }
            PrivateVaultContent(true) {
                MaterialTheme { RenameDialog(entry, false, {}, {}) { _, _ -> } }
            }
        }
        field().performTextReplacement(privateDraft)
        assertEquals(privateDraft, typed())

        val bytes = compose.runOnIdle {
            val activityState = Bundle()
            InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(compose.activity, activityState)
            val parcel = Parcel.obtain()
            try {
                parcel.writeBundle(activityState)
                parcel.writeBundle(ShadowDialog.getLatestDialog().onSaveInstanceState())
                parcel.marshall()
            } finally {
                parcel.recycle()
            }
        }.asList()
        fun contains(text: String) = listOf(Charsets.UTF_8, Charsets.UTF_16LE).any { encoding ->
            Collections.indexOfSubList(bytes, text.toByteArray(encoding).asList()) >= 0
        }
        assertTrue("The activity saved the public Compose state", contains(publicMarker))
        assertFalse("The edited vault filename was saved", contains(privateDraft))
    }

    @Test fun `copy stays inside the private rename dialog and a partial lock clears it`() {
        val sessions = MutableStateFlow(setOf("vault-first", "vault-second"))
        val entry = Entry(NodeRef("vault-first", "id"), "private-rename.txt", directory = false)
        val system = compose.activity.getSystemService(ClipboardManager::class.java)
        compose.runOnUiThread { system.setPrimaryClip(ClipData.newPlainText("", "public")) }
        compose.setContent {
            CompositionLocalProvider(LocalUnlockedVaults provides sessions) {
                PrivateVaultContent(true) {
                    MaterialTheme { RenameDialog(entry, false, {}, {}) { _, _ -> } }
                }
            }
        }
        fun selectAll() = field().performTextInputSelection(TextRange(0, typed().length))
        selectAll()
        field().performSemanticsAction(SemanticsActions.CopyText)
        compose.runOnIdle { assertEquals("public", system.primaryClip?.getItemAt(0)?.text) }
        field().performTextReplacement("replace")
        selectAll()
        field().performSemanticsAction(SemanticsActions.PasteText)
        assertEquals("private-rename", typed())
        compose.runOnIdle { sessions.value = setOf("vault-second") }
        selectAll()
        field().performSemanticsAction(SemanticsActions.PasteText)
        assertEquals("public", typed())
    }

    @Test fun `a rename that copies the file can opt out of verification`() {
        show("before.txt", verifyByDefault = true)
        field().performTextReplacement("after")
        compose.onNodeWithText("Verify (SHA-256)").assertIsOn().performClick()
        confirm().performClick()
        assertEquals("after.txt", confirmed)
        assertEquals(false, verification)
    }

    @Test fun `the extension waits outside the box and rides along on confirm`() {
        show("myfile.zip")
        compose.onNodeWithText("Verify (SHA-256)").assertDoesNotExist()
        assertEquals("myfile", typed())
        assertTrue("The extension is shown next to the name", suffixShown(".zip"))
        confirm().assertIsNotEnabled()

        field().performTextReplacement("renamed")
        confirm().assertIsEnabled().performClick()
        assertEquals("renamed.zip", confirmed)
    }

    @Test fun `including the extension moves it into the box and back out again with edits kept`() {
        show("myfile.zip")
        compose.onNodeWithText("Include extension").performClick()
        assertEquals("myfile.zip", typed())
        assertTrue("Nothing is left hanging outside the box", !suffixShown(".zip"))

        field().performTextReplacement("myfile.tar.gz")
        compose.onNodeWithText("Include extension").performClick()
        assertEquals("myfile.tar", typed())
        assertTrue(suffixShown(".gz"))
        confirm().performClick()
        assertEquals("myfile.tar.gz", confirmed)
    }

    @Test fun `remember saves the checkbox and settles once the saved value matches`() {
        show("myfile.zip")
        compose.onNodeWithText("Remember").assertIsNotEnabled()
        compose.onNodeWithText("Include extension").performClick()
        compose.onNodeWithText("Remember").assertIsEnabled().performClick()
        assertEquals(true, remembered)
        compose.onNodeWithText("Remember").assertIsNotEnabled()
        compose.onNodeWithText("Include extension").performClick()
        compose.onNodeWithText("Remember").assertIsEnabled()
    }

    @Test fun `a saved preference starts the dialog with the whole name in the box`() {
        saved = true
        show("myfile.zip")
        assertEquals("myfile.zip", typed())
        assertTrue(!suffixShown(".zip"))
        field().performTextReplacement("other.txt")
        confirm().performClick()
        assertEquals("other.txt", confirmed)
    }

    @Test fun `folders and names without an extension have nothing to set aside`() {
        show("My.Documents", directory = true)
        assertEquals("My.Documents", typed())
        compose.onNodeWithText("Include extension").assertDoesNotExist()
        compose.onNodeWithText("Remember").assertDoesNotExist()
        field().performTextReplacement("Archive")
        confirm().performClick()
        assertEquals("Archive", confirmed)
    }

    @Test fun `a dotfile is one name, not an empty base with an extension`() {
        show(".bashrc")
        assertEquals(".bashrc", typed())
        compose.onNodeWithText("Include extension").assertDoesNotExist()
        assertNull(confirmed)
    }

    @Test fun `a name the storage would refuse cannot be confirmed`() {
        show("myfile.zip")
        field().performTextReplacement("bad/name")
        confirm().assertIsNotEnabled()
        field().performTextReplacement("")
        confirm().assertIsNotEnabled()
        assertNull(confirmed)
    }
}
