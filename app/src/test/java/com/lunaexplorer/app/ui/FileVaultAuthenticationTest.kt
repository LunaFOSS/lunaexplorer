package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.storage.FileVaultPasswords
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.SavedRemoteVaultCredentials
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.cryptomator.LocalVaultFd
import com.lunaexplorer.app.storage.cryptomator.WebDavTlsIdentity
import com.lunaexplorer.app.storage.cryptomator.serveWebDavVault
import com.lunaexplorer.app.storage.cryptomator.RemoteVaultConnection
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptArgon2id
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptCreation
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptCreationOutcome
import com.lunaexplorer.core.LocalVaultBacking
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.MemoryStorageProvider
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.protectVaultBacking
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.junit.runners.model.FrameworkMethod
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.internal.bytecode.InstrumentationConfiguration
import java.io.File
import java.security.MessageDigest

class LocalVaultTestRunner(testClass: Class<*>) : RobolectricTestRunner(testClass) {
    // JNI libraries can only be loaded by one class loader, shared with the host provider tests.
    override fun createClassLoaderConfig(method: FrameworkMethod): InstrumentationConfiguration =
        InstrumentationConfiguration.Builder(super.createClassLoaderConfig(method))
            .doNotAcquireClass(LocalVaultFd::class.java)
            .doNotAcquireClass(com.lunaexplorer.app.storage.gocryptfs.NativeVolume::class.java)
            .doNotAcquireClass(com.lunaexplorer.app.storage.lunacrypt.NativeLunaCrypt::class.java)
            .doNotAcquireClass(com.lunaexplorer.app.storage.lunacrypt.LunaCryptNativeEntry::class.java)
            .doNotAcquireClass(com.lunaexplorer.app.storage.lunacrypt.LunaCryptNativeException::class.java)
            .doNotAcquireClass(com.lunaexplorer.app.storage.lockbox.LockboxBridge::class.java)
            .doNotAcquireClass(com.lunaexplorer.app.storage.lockbox.LocalLockboxBridge::class.java)
            .build()
}

@RunWith(LocalVaultTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class FileVaultAuthenticationTest {
    private val harness = BrowserViewModelHarness()
    private val compose = createComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(harness).around(compose)

    private var prompts = 0
    private var dismissed = false
    private var approve = false
    private suspend fun authenticate(): Boolean {
        prompts++
        if (approve) harness.vaultKeys.personPresent = true
        return approve
    }

    @Test fun `vault actions use actual directory contents including hidden files`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val backing = harness.directory.resolve("checking vault").apply { mkdir() }
        val ref = requireNotNull(harness.graph.local.refFor(backing.path))
        fun action() = runBlocking { harness.viewModel.fileVaultAction(ref) }
        assertEquals(FileVaultAction.CREATE, action())
        backing.resolve(".hidden").writeText("private")
        assertNull(action())
        val config = backing.resolve("gocryptfs.conf")
        assertTrue(config.mkdir())
        assertNull(action())
        assertTrue(config.delete())
        javaClass.getResourceAsStream("/gocryptfs/gocryptfs.conf")!!.use { config.writeBytes(it.readBytes()) }
        assertEquals(FileVaultAction.UNLOCK, action())
    }

    @Test fun `opening a mounted folder enters the vault without prompting for a password`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val backing = harness.directory.resolve("already open").apply { mkdir() }
        val memory = MemoryStorageProvider("vault-existing")
        val provider = object : StorageProvider by memory, LocalVaultBacking {
            override val backingDirectory = backing
        }
        harness.graph.providers.register(provider)
        try {
            val root = runBlocking { provider.roots().single() }
            val ref = requireNotNull(harness.graph.local.refFor(backing.path))
            val folder = runBlocking { harness.graph.providers.provider(ref).stat(ref) }
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalAuthenticateFileVault provides ::authenticate) {
                        FileVaultDialog(folder, harness.viewModel) { dismissed = true }
                    }
                }
            }
            compose.waitUntil(10_000) { dismissed }
            compose.onNode(hasSetTextAction() and hasText("Password")).assertDoesNotExist()
            assertEquals(root.ref, harness.state.location?.ref)
            assertNull(harness.state.message)
            assertEquals(0, prompts)
        } finally { harness.graph.providers.unregister(provider) }
    }

    private fun show(backing: File, readyLabel: String = "Password", remembered: Boolean = false, kind: VaultKind? = null) {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val ref = requireNotNull(harness.graph.local.refFor(backing.path))
        val folder = runBlocking { harness.graph.providers.provider(ref).stat(ref) }
        var showing by mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    if (showing) CompositionLocalProvider(LocalAuthenticateFileVault provides ::authenticate) {
                        FileVaultDialog(folder, harness.viewModel, remembered = remembered, kind = kind) {
                            dismissed = true
                            showing = false
                        }
                    }
                }
            }
        }
        compose.runOnIdle { showing = true }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(readyLabel).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun type(label: String, value: String) = compose.onNode(hasSetTextAction() and hasText(label))
        .performSemanticsAction(SemanticsActions.SetText) { set -> set(AnnotatedString(value)) }

    private fun assertDenied() {
        assertEquals(1, prompts)
        assertFalse(dismissed)
        assertTrue(harness.graph.fileVaults.unlocked.value.isEmpty())
    }

    @Test fun `cancelling password enrollment leaves an empty folder untouched and permits manual creation`() {
        val backing = harness.directory.resolve("new vault").apply { mkdir() }
        show(backing)
        type("Password", "first")
        type("Confirm password", "first")
        compose.onNodeWithText("Name (optional)").assertDoesNotExist()
        compose.onNodeWithContentDescription("Save password").assertDoesNotExist()
        compose.onNodeWithContentDescription("Remember vault").performScrollTo().performClick()
        type("Name (optional)", "  Trip archive  ")
        compose.onNodeWithContentDescription("Save password").performScrollTo().performClick()
        compose.onNodeWithText("Create").performClick()
        assertDenied()
        assertTrue(backing.listFiles()!!.isEmpty())
        assertFalse(harness.graph.fileVaultPasswords.hasSaved(backing))
        compose.onNodeWithText("Name (optional)").assert(hasText("  Trip archive  "))
        compose.onNodeWithText("Create").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Remember vault").performScrollTo().performClick()
        compose.onNodeWithText("Name (optional)").assertDoesNotExist()
        compose.onNodeWithContentDescription("Save password").assertDoesNotExist()
        type("Password", "manual")
        type("Confirm password", "manual")
        compose.onNodeWithText("Create").assertIsEnabled()
    }

    private fun existingVault(): File {
        val backing = harness.directory.resolve("existing vault").apply { mkdir() }
        for (name in listOf("gocryptfs.conf", "gocryptfs.diriv")) {
            javaClass.getResourceAsStream("/gocryptfs/$name")!!.use { backing.resolve(name).writeBytes(it.readBytes()) }
        }
        return backing
    }

    @Test fun `a mixed share waits for consent and locking the vault cancels the entire pending share`() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        assertTrue(harness.awaitUntil { harness.state.ready })
        val backing = existingVault()
        val encrypted = "mGj2_hdnHe34Sp0iIQUwuw"
        javaClass.getResourceAsStream("/gocryptfs/$encrypted")!!.use { backing.resolve(encrypted).writeBytes(it.readBytes()) }
        val vm = harness.viewModel
        runBlocking {
            vm.openFileVault(requireNotNull(harness.graph.local.refFor(backing.path)), "test".encodeToByteArray(), create = false)
            val root = requireNotNull(harness.state.location).ref
            val sent = mutableListOf<List<Entry>>()
            val collector = launch(start = CoroutineStart.UNDISPATCHED) { vm.shareRequests.toList(sent) }
            try {
                val plain = harness.directory.resolve("public.txt").apply { writeText("public") }
                assertTrue(harness.awaitUntil { harness.state.listingRef == root && harness.state.entries.isNotEmpty() })
                val entries = listOf(harness.graph.local.stat(requireNotNull(harness.graph.local.refFor(plain.path))), harness.state.entries.single())
                vm.shareEntries(entries)
                assertEquals(entries, harness.state.vaultShare)
                vm.dismissVaultShare()
                vm.confirmVaultShare(entries, skip = true)
                yield()
                assertTrue(sent.isEmpty())
                assertFalse(harness.state.session.skipVaultShareWarning)
                vm.shareEntries(entries)
                vm.confirmVaultShare(entries, skip = false)
                yield()
                assertEquals(listOf(entries), sent)
                vm.shareEntries(entries)
                vm.lockFileVaults(root.provider)
                assertTrue(harness.awaitUntil { harness.state.vaultShare == null })
                vm.confirmVaultShare(entries, skip = true)
                yield()
                assertEquals(listOf(entries), sent)
            } finally { collector.cancel(); vm.lockFileVaults(root.provider) }
        }
    }

    @Test fun `manual unlock keeps the remembered name when device authentication expires during entry`() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        val backing = existingVault()
        val config = backing.resolve("gocryptfs.conf").readBytes()
        val record = RememberedVault(VaultKind.GOCRYPTFS, "  Family files  ", RememberedVault.digest(config), path = backing.canonicalPath)
        val vm = harness.viewModel
        vm.rememberedVaults.save(record)
        try {
            show(backing)
            compose.onNodeWithContentDescription("Remember vault").assertIsOn()
            harness.vaultKeys.personPresent = false
            type("Password", "test")
            compose.onNodeWithText("Unlock").performClick()
            compose.waitUntil(30_000) { harness.idle(); dismissed }
            val ref = requireNotNull(harness.state.location).ref
            assertEquals(record.title, harness.state.roots.single { it.ref == ref }.title)
            assertEquals(record.title, vm.bookmarks.vaultProposal(ref)?.title)
            assertFalse(vm.fileVaultPasswords.hasSaved(backing))
            assertEquals(0, prompts)
        } finally {
            harness.graph.fileVaults.lock()
            vm.rememberedVaults.forgetAll()
        }
    }

    @Test fun `creating a remembered local vault uses its chosen name in Storage and bookmarks`() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        val backing = harness.directory.resolve("encrypted files").apply { mkdir() }
        val name = "  Trip archive  "
        val vm = harness.viewModel
        approve = true
        try {
            show(backing, kind = VaultKind.CRYPTOMATOR)
            type("Password", "creation password")
            type("Confirm password", "creation password")
            compose.onNodeWithContentDescription("Remember vault").performScrollTo().performClick()
            type("Name (optional)", name)
            compose.onNodeWithText("Create").performClick()
            compose.waitUntil(30_000) { harness.idle(); dismissed }
            assertTrue(backing.resolve("vault.cryptomator").isFile)
            val location = vm.rememberedVaults.list().single()
            assertEquals(backing.canonicalPath, location.path)
            assertEquals(name, location.title)
            val ref = requireNotNull(harness.state.location).ref
            assertEquals(name, harness.state.roots.single { it.ref == ref }.title)
            val bookmark = requireNotNull(vm.bookmarks.vaultProposal(ref))
            assertEquals(Destination.Vault(backing.canonicalPath), bookmark.destination)
            assertEquals(name, bookmark.title)
        } finally {
            harness.graph.fileVaults.lock()
            vm.rememberedVaults.forgetAll()
        }
    }

    @Test fun `changing the Lockbox password revokes the session and its saved password only after success`() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        val vm = harness.viewModel
        val backing = harness.directory.resolve("Lockbox").apply { mkdir() }
        val kind = VaultKind.LOCKBOX_LOCAL
        approve = true
        try {
            show(backing, "Create LunaLockbox vault", kind = kind)
            type("Password", "vault password")
            type("Confirm password", "vault password")
            compose.onNodeWithContentDescription("Remember vault").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Save password").performScrollTo().performClick()
            compose.onNodeWithText("Create").performClick()
            compose.waitUntil(30_000) { harness.idle(); dismissed }
            val id = vm.unlockedFileVaults.value.single()
            fun change(current: String): Boolean {
                val before = current.encodeToByteArray()
                val after = "changed password".encodeToByteArray()
                val result = runCatching { runBlocking { vm.changeLockboxPassword(id, before, after) } }
                assertTrue(before.all { it == 0.toByte() })
                assertTrue(after.all { it == 0.toByte() })
                return result.isSuccess
            }
            assertFalse(change("wrong password"))
            assertTrue(id in vm.unlockedFileVaults.value)
            assertTrue(vm.fileVaultPasswords.hasSaved(backing, kind))
            assertTrue(change("vault password"))
            assertTrue(vm.unlockedFileVaults.value.isEmpty())
            assertFalse(vm.fileVaultPasswords.hasSaved(backing, kind))
        } finally {
            harness.graph.fileVaults.lock()
            vm.rememberedVaults.forgetAll()
        }
    }

    @Test fun `a local LunaLockbox can be created and reopened read only from a bookmark with its saved password`() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        assertTrue(harness.awaitUntil { harness.state.ready })
        val backing = harness.directory.resolve("Lockbox").apply { mkdir() }
        val vm = harness.viewModel
        val kind = VaultKind.LOCKBOX_LOCAL
        val folder = runBlocking { vm.localVaultFolder(backing.path) }
        var showing by mutableStateOf(true)
        var creating by mutableStateOf(true)
        approve = true
        try {
            compose.setContent {
                MaterialTheme {
                    if (showing) CompositionLocalProvider(LocalAuthenticateFileVault provides ::authenticate) {
                        FileVaultDialog(folder, vm, existingOnly = !creating, kind = kind.takeIf { creating }) { showing = false }
                    }
                }
            }
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Create LunaLockbox vault").fetchSemanticsNodes().isNotEmpty() }
            type("Password", "vault password")
            type("Confirm password", "vault password")
            compose.onNodeWithText("XChaCha20-Poly1305").performScrollTo().performClick()
            compose.onNode(hasText("AES-256-GCM-SIV") and hasAnyAncestor(isPopup())).performClick()
            compose.onNodeWithContentDescription("Remember vault").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Save password").performScrollTo().performClick()
            compose.onNodeWithText("Create").performClick()
            compose.waitUntil(30_000) { harness.idle(); !showing }
            val root = requireNotNull(harness.state.location).ref
            val catalog = runBlocking { vm.lockboxCatalog(root.provider) }
            assertTrue(catalog.writable)
            assertEquals(kind, catalog.kind)
            assertEquals(1, catalog.formatVersion)
            assertEquals(LockboxCipher.AES.code, catalog.cipher)
            assertEquals(kind, vm.rememberedVaults.list().single().kind)
            assertTrue(vm.fileVaultPasswords.hasSaved(backing, kind))
            assertFalse(vm.fileVaultPasswords.hasSaved(backing))
            val bookmark = requireNotNull(vm.bookmarks.vaultProposal(root))
            assertEquals(Destination.Vault(backing.canonicalPath), bookmark.destination)
            vm.lockFileVaults(root.provider)
            assertTrue(harness.awaitUntil {
                if (harness.state.location?.ref == root) return@awaitUntil false
                try {
                    harness.graph.providers.protectVaultBacking(folder.ref)
                    true
                } catch (_: StorageException) { false }
            })
            harness.vaultKeys.personPresent = false
            assertEquals(FileVaultAction.LOCKBOX_UNLOCK, runBlocking { vm.fileVaultAction(folder.ref) })
            vm.openBookmark(bookmark)
            assertTrue(harness.awaitUntil { (harness.state.overlay as? Overlay.OpenBookmarkedVault)?.folder?.ref == folder.ref })
            compose.runOnIdle { creating = false; showing = true }
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Use saved password").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Open LunaLockbox vault").assertExists()
            compose.onNodeWithContentDescription("Allow writes for this session").assertIsOff()
            approve = false
            compose.onNodeWithText("Use saved password").performClick()
            compose.waitUntil(10_000) { prompts == 2 }
            assertTrue(vm.unlockedFileVaults.value.isEmpty())
            approve = true
            compose.onNodeWithText("Use saved password").performClick()
            compose.waitUntil(30_000) { harness.idle(); !showing }
            val reopened = runBlocking { vm.lockboxCatalog(vm.unlockedFileVaults.value.single()) }
            assertEquals(kind, reopened.kind)
            assertEquals(catalog.formatVersion, reopened.formatVersion)
            assertFalse(reopened.writable)
            assertEquals(3, prompts)
        } finally {
            harness.graph.fileVaults.lock()
            vm.rememberedVaults.forgetAll()
        }
    }

    private fun localPasswords() = FileVaultPasswords(harness.application.noBackupFilesDir.resolve("vault-passwords"), harness.vaultKeys) {
        MessageDigest.getInstance("SHA-256").digest(it.resolve("gocryptfs.conf").readBytes())
    }

    @Test fun `a LunaCrypt saved password unlocks from the dialog after device authentication`() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        assertTrue(harness.awaitUntil { harness.state.ready })
        val vm = harness.viewModel
        val folder = requireNotNull(harness.state.location).ref
        val backing = harness.directory.resolve("Travel vault")
        val password = "test vault password"
        val creation = LunaCryptCreation(4L * 1024 * 1024, catalogCapacity = 1L shl 20,
            argon2id = LunaCryptArgon2id(memoryKiB = 8 * 1024, passes = 1, lanes = 1))
        val file = runBlocking {
            assertEquals(LunaCryptCreationOutcome.CREATED, vm.createLunaCryptVault(folder, backing.name, password.encodeToByteArray(), creation))
            vm.localLunaCryptFile(backing.path)
        }
        fun lock() {
            vm.unlockedFileVaults.value.forEach(vm::lockFileVaults)
            assertTrue(harness.awaitUntil {
                try {
                    harness.graph.providers.protectVaultBacking(file.ref)
                    true
                } catch (_: StorageException) { false }
            })
            harness.vaultKeys.personPresent = false
        }
        var showing by mutableStateOf(true)
        try {
            lock()
            approve = true
            compose.setContent {
                MaterialTheme {
                    if (showing) CompositionLocalProvider(LocalAuthenticateFileVault provides ::authenticate) {
                        LunaCryptVaultDialog(file, vm, creating = false) { showing = false }
                    }
                }
            }
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("Password") and hasSetTextAction() and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            type("Password", password)
            compose.onNodeWithContentDescription("Remember vault").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Save password").performScrollTo().performClick()
            compose.onNodeWithText("Unlock").performClick()
            compose.waitUntil(30_000) { harness.idle(); !showing }
            assertTrue(vm.fileVaultPasswords.hasSaved(backing, containerFile = true))
            assertEquals(1, prompts)

            lock()
            approve = false
            compose.runOnIdle { showing = true }
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Use saved password").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Use saved password").performClick()
            compose.waitUntil(10_000) { prompts == 2 }
            assertTrue(vm.unlockedFileVaults.value.isEmpty())
            compose.onNodeWithText("Enter password").assertIsDisplayed()

            approve = true
            compose.onNodeWithText("Use saved password").performClick()
            compose.waitUntil(30_000) { harness.idle(); !showing }
            assertEquals(3, prompts)
            assertTrue(vm.unlockedFileVaults.value.isNotEmpty())
        } finally {
            vm.unlockedFileVaults.value.forEach(vm::lockFileVaults)
        }
    }

    @Test fun `saving a password from the hub authenticates before mounting`() {
        show(existingVault(), remembered = true)
        type("Password", "test")
        compose.onNodeWithContentDescription("Save password").performScrollTo().performClick()
        compose.onNodeWithText("Unlock").performClick()
        assertDenied()
    }

    @Test fun `opening a mounted local vault from the hub still offers its unlock form`() {
        val backing = existingVault()
        val provider = object : StorageProvider by MemoryStorageProvider("open-local-vault"), LocalVaultBacking {
            override val backingDirectory = backing
        }
        harness.graph.providers.register(provider)
        try {
            show(backing, remembered = true)
            type("Password", "test")
            compose.onNodeWithText("Unlock").assertIsEnabled()
            assertFalse(dismissed)
            assertEquals(0, prompts)
            assertNotEquals(provider.id, harness.state.location?.ref?.provider)
        } finally { harness.graph.providers.unregister(provider) }
    }

    @Test fun `denying a saved password keeps the existing vault closed and manual unlock available`() {
        val backing = existingVault()
        val config = backing.resolve("gocryptfs.conf")
        val before = config.readBytes()
        val records = localPasswords()
        val location = RememberedVault(VaultKind.GOCRYPTFS, backing.name, RememberedVault.digest(before), path = backing.canonicalPath)
        harness.graph.rememberedVaults.enroll(location) { records.save(backing, before, "test".encodeToByteArray()) }
        try {
            show(backing, readyLabel = "Use saved password")
            compose.onNode(hasSetTextAction() and hasText("Password")).assertDoesNotExist()
            compose.onNodeWithText("Use saved password").performClick()
            assertDenied()
            assertArrayEquals(before, config.readBytes())
            assertArrayEquals("test".encodeToByteArray(), records.read(backing).password)
            compose.onNodeWithText("Use saved password").assertIsEnabled()
            compose.onNodeWithText("Enter password").performClick()
            type("Password", "manual")
            compose.onNodeWithText("Unlock").assertIsEnabled()
            approve = true
            compose.onNodeWithText("Forget saved credential").performScrollTo().performClick()
            compose.onNodeWithText("Forget").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Use saved password").fetchSemanticsNodes().isEmpty() }
            assertFalse(records.hasSaved(backing))
            compose.onNodeWithText("Unlock").assertIsEnabled()
        } finally { records.forget(backing) }
    }

    @Test fun `the hub uses the local saved password and keeps the location when the password is forgotten`() {
        val backing = existingVault()
        val config = backing.resolve("gocryptfs.conf").readBytes()
        val local = localPasswords()
        val catalog = harness.graph.rememberedVaults
        val hub = RememberedVault(VaultKind.GOCRYPTFS, backing.name, RememberedVault.digest(config), path = backing.canonicalPath)
        catalog.enroll(hub) { local.save(backing, config, "test".encodeToByteArray()) }
        try {
            show(backing, readyLabel = "Use saved password", remembered = true)
            assertEquals(0, prompts)
            compose.onNodeWithText("Use saved password").performClick()
            assertDenied()
            compose.onNodeWithText("Enter password").performClick()
            compose.onNodeWithContentDescription("Replace saved password").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Remember vault").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Replace saved password").assertDoesNotExist()
            compose.onNodeWithText("Use saved password").assertDoesNotExist()
            compose.onNodeWithContentDescription("Remember vault").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Replace saved password").assertIsOff()
            approve = true
            compose.onNodeWithText("Forget saved credential").performScrollTo().performClick()
            compose.onNodeWithText("Forget").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Use saved password").fetchSemanticsNodes().isEmpty() }
            assertFalse(local.hasSaved(backing))
            assertEquals(hub, catalog.list().single())
        } finally {
            local.forget(backing)
            catalog.forget(hub.id)
        }
    }

    @Test fun `entering a WebDAV URL and account offers its remembered login`() {
        val url = "https://dav.example/Vault 1"
        val id = RemoteVaultConnection.WebDav(url, "reader", "").locationId
        val location = RememberedVault(VaultKind.WEBDAV, "Vault 1", "00".repeat(32), endpoint = url, remoteId = id, account = "reader")
        checkRemoteForm(location, listOf("Vault folder URL" to url), "Username", "reader")
    }

    @Test fun `entering an S3 location and access key offers its remembered login`() {
        val id = RemoteVaultConnection.S3.locationId("", "us-east-1", "bucket", "vault", "access")
        val location = RememberedVault(VaultKind.S3, "vault", "00".repeat(32), region = "us-east-1", bucket = "bucket",
            prefix = "vault", remoteId = id, account = "access")
        checkRemoteForm(location, listOf("Bucket" to "bucket", "Folder prefix" to "vault"), "Access key ID", "access")
    }

    private fun checkRemoteForm(location: RememberedVault, fields: List<Pair<String, String>>, accountLabel: String, account: String) {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val store = harness.graph.remoteVaultCredentials
        harness.graph.rememberedVaults.enroll(location) {
            store.save(SavedRemoteVaultCredentials(location, account, "server-secret", "vault-password"))
        }
        harness.vaultKeys.personPresent = false
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalAuthenticateFileVault provides ::authenticate) {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            RemoteVaultSettings(location.kind, harness.viewModel, { dismissed = true })
                        }
                    }
                }
            }
            compose.onNodeWithContentDescription("Remember vault").assertIsOff()
            compose.onNodeWithContentDescription("Save credentials").assertDoesNotExist()
            compose.onNodeWithContentDescription("Remember vault").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Save credentials").assertIsOff()
            compose.onNodeWithContentDescription("Save credentials").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Remember vault").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Save credentials").assertDoesNotExist()
            fields.forEach { (label, value) -> type(label, value) }
            type(accountLabel, "other")
            compose.onNodeWithText("Use saved credentials").assertDoesNotExist()
            type(accountLabel, account)
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Use saved credentials").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(0, prompts)
            compose.onNodeWithText("Use saved credentials").performScrollTo().performClick()
            assertDenied()
            compose.onNodeWithText("Forget saved credential").performScrollTo().performClick()
            compose.onNodeWithText("Forget").performClick()
            compose.waitForIdle()
            assertTrue(store.hasSaved(location.id))
            approve = true
            compose.onNodeWithText("Forget saved credential").performScrollTo().performClick()
            compose.onNodeWithText("Forget").performClick()
            compose.waitUntil(10_000) { !store.hasSaved(location.id) }
        } finally { store.forget(location.id) }
    }
    @Test fun `editing the vault password retains the WebDAV login and verifies without opening a browser mount`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val vm = harness.viewModel
        val catalog = vm.rememberedVaults
        serveWebDavVault(WebDavTlsIdentity()).use { server ->
            val account = "reader"
            val record = RememberedVault(VaultKind.WEBDAV, "Test vault", "00".repeat(32), endpoint = server.url,
                remoteId = RemoteVaultConnection.WebDav(server.url, account, "").locationId, account = account)
            catalog.enroll(record) {
                vm.remoteVaultCredentials.save(SavedRemoteVaultCredentials(record, account, "server-secret", "expired"))
            }
            var updated: RememberedVault? = null
            try {
                compose.setContent {
                    MaterialTheme {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            RememberedVaultEditor(record, vm, { prompts++; true }, { updated = it }, {})
                        }
                    }
                }
                compose.waitUntil(10_000) { compose.onAllNodesWithText("Forget saved credential").fetchSemanticsNodes().isNotEmpty() }
                type("Vault password", "interop")
                compose.onNodeWithText("Save").performScrollTo().performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithText("Trust for this session").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Trust for this session").performScrollTo().performClick()
                compose.waitUntil(10_000) { harness.idle(); updated != null }
                assertEquals(1, prompts)
                val stored = catalog.readRemoteCredential(record.id)
                assertEquals(updated, stored.location)
                assertEquals("interop", stored.password)
                assertEquals("server-secret", stored.serverPassword)
                assertTrue(vm.unlockedFileVaults.value.isEmpty())
            } finally { catalog.forget(record.id) }
        }
    }

    @Test fun `the vault editor never sends a saved login to a changed endpoint`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val vm = harness.viewModel
        val catalog = vm.rememberedVaults
        val old = "https://old.example/Vault"
        val record = RememberedVault(VaultKind.WEBDAV, "Private", "00".repeat(32), endpoint = old,
            remoteId = RemoteVaultConnection.WebDav(old, "reader", "").locationId, account = "reader")
        val login = SavedRemoteVaultCredentials(record, "reader", "server-secret", "vault-password")
        catalog.enroll(record) { vm.remoteVaultCredentials.save(login) }
        try {
            serveWebDavVault(WebDavTlsIdentity()).use { other ->
                compose.setContent {
                    MaterialTheme {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            RememberedVaultEditor(record, vm, { prompts++; false }, {}, {})
                        }
                    }
                }
                compose.waitUntil(10_000) { compose.onAllNodesWithText("Forget saved credential").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Test connection").performScrollTo().performClick()
                assertEquals(1, prompts)
                type("Vault folder URL", other.url)
                compose.onNodeWithText("Test connection").assertIsNotEnabled()
                type("Vault password", "manual")
                compose.onNodeWithText("Test connection").performScrollTo().performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithText("Trust for this session").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Trust for this session").performScrollTo().performClick()
                compose.waitUntil(10_000) { other.requests.isNotEmpty() }
                assertTrue(other.requests.all { it.second == okhttp3.Credentials.basic("reader", "") })
                assertEquals(1, prompts)
                assertEquals(listOf(record), catalog.list())
                assertEquals(login, catalog.readRemoteCredential(record.id))
                assertTrue(vm.unlockedFileVaults.value.isEmpty())
            }
        } finally { catalog.forget(record.id) }
    }

}
