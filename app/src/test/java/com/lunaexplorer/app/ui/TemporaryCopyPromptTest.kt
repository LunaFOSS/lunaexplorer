package com.lunaexplorer.app.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.lunaexplorer.app.model.TemporaryCopyMode
import com.lunaexplorer.app.storage.TemporaryCopies
import com.lunaexplorer.core.StorageException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TemporaryCopyPromptTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `a visible prompt allows one use and can decline the next`() {
        val policy = TemporaryCopies { TemporaryCopyMode.ASK }
        compose.setContent { MaterialTheme { TemporaryCopyPrompt(policy) } }
        compose.waitForIdle()
        val reason = "The viewer needs a local copy while the file is open."
        runBlocking {
            suspend fun choose(action: String): Boolean {
                val request = async(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        policy.requireCopy(reason)
                        true
                    } catch (_: StorageException) {
                        false
                    }
                }
                compose.onNodeWithText(reason).assertIsDisplayed()
                compose.onNodeWithText(action).performClick()
                val allowed = withTimeout(5000) { request.await() }
                compose.onNodeWithText(reason).assertDoesNotExist()
                return allowed
            }
            assertTrue(choose("Allow once"))
            assertFalse(choose("Cancel"))
        }
    }
}
