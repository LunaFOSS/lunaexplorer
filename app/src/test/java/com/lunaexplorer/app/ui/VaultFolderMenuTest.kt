package com.lunaexplorer.app.ui

import androidx.compose.ui.test.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class VaultFolderMenuTest : RobolectricBrowserUiTest() {
    @Test fun localVaultPasswordEntryContinuesAfterReturningToTheApp() {
        awaitListing()
        val directory = fixture.directory.resolve("unfinished vault").apply { mkdir() }
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread { vm.goTo(directory.path) }
        awaitCondition("Empty folder loaded", 10_000) { vm.state.value.directoryPath == directory.path && !vm.state.value.loading }
        openVaultChoices()
        awaitText("Cryptomator vault")
        compose.onNodeWithText("Cryptomator vault").performScrollTo().performClick()
        awaitText("Password")
        compose.onNodeWithText("Password").performTextInput("vault draft")

        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)

        compose.onNodeWithText("Confirm password").performTextInput("vault draft")
        compose.onNodeWithText("Create").assertIsEnabled()
    }

    @Test fun vaultActionAppearsInAnEmptyFolderAndRecognizesAnExistingVault() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val directory = fixture.directory.resolve("vault menu").apply { mkdir() }
        val action = "gocryptfs vault"
        openFolderActions()
        compose.onNodeWithText(action).assertDoesNotExist()
        compose.onNodeWithText("LunaLockbox vault").assertDoesNotExist()
        compose.onNodeWithText("Refresh").performScrollTo().performClick()
        compose.runOnUiThread { vm.goTo(directory.path) }
        awaitCondition("Empty folder loaded", 10_000) { vm.state.value.directoryPath == directory.path && !vm.state.value.loading }

        fun openVaultPrompt(create: Boolean) {
            if (create) openVaultChoices() else openFolderActions()
            awaitText(action)
            compose.onNodeWithText(action).performScrollTo().performClick()
            awaitText("Password")
        }
        openVaultChoices()
        awaitText("Cryptomator vault")
        compose.onNodeWithText("Cryptomator vault").performScrollTo().performClick()
        awaitText("Password")
        compose.onNodeWithText("Create Cryptomator vault").assertExists()
        compose.onNodeWithText("Confirm password").assertExists()
        compose.onNodeWithText("Cancel").performClick()

        openVaultChoices()
        awaitText("LunaLockbox vault")
        compose.onNodeWithText("LunaLockbox vault").performScrollTo().performClick()
        awaitText("Create LunaLockbox vault")
        compose.onNodeWithText("XChaCha20-Poly1305").assertExists()
        compose.onNodeWithText("Cancel").performClick()

        openVaultPrompt(create = true)
        compose.onNodeWithText("Confirm password").assertExists()
        compose.onNodeWithText("Cancel").performClick()

        javaClass.getResourceAsStream("/gocryptfs/gocryptfs.conf")!!.use {
            directory.resolve("gocryptfs.conf").writeBytes(it.readBytes())
        }
        openVaultPrompt(create = false)
        compose.onNodeWithText("Unlock").assertExists()
        compose.onNodeWithText("Confirm password").assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()
        check(directory.resolve("gocryptfs.conf").delete())
        val head = directory.resolve("head.llb").apply { writeText("test head") }
        openFolderActions()
        awaitText("LunaLockbox vault")
        compose.onNodeWithText(action).assertDoesNotExist()
        compose.onNodeWithText("Cryptomator vault").assertDoesNotExist()
        compose.onNodeWithText("LunaLockbox vault").performScrollTo().performClick()
        awaitText("Password")
        compose.onNodeWithText("Unlock").assertExists()
        compose.onNodeWithText("Open LunaLockbox vault").assertExists()
        compose.onNodeWithContentDescription("Allow writes for this session").assertIsOff().performScrollTo().performClick().assertIsOn()
        compose.onNodeWithText("Confirm password").assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()
        check(head.delete())

        directory.resolve("vault.cryptomator").writeText("test config")
        directory.resolve("masterkey.cryptomator").writeText("test key")
        openFolderActions()
        awaitText("Cryptomator vault")
        compose.onNodeWithText(action).assertDoesNotExist()
        compose.onNodeWithText("LunaLockbox vault").assertDoesNotExist()
        compose.onNodeWithText("Cryptomator vault").performScrollTo().performClick()
        awaitText("Password")
        compose.onNodeWithText("Unlock").assertExists()
        compose.onNodeWithText("Open Cryptomator vault").assertExists()
        compose.onNodeWithText("Confirm password").assertDoesNotExist()
    }
}
