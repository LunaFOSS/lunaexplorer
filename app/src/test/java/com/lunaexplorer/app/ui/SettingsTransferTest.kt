package com.lunaexplorer.app.ui

import android.net.Uri
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.data.*
import com.lunaexplorer.app.storage.vaultPasswordFolderId
import com.lunaexplorer.app.storage.VaultPasswordTransfer
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.SavedRemoteVaultCredentials
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.b2.B2Account
import com.lunaexplorer.app.storage.cryptomator.RemoteVaultConnection
import com.lunaexplorer.app.storage.smb.SmbAccount
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.StorageException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import com.lunaexplorer.app.model.*

@RunWith(RobolectricTestRunner::class)
@Config(application = LunaApplication::class)
class SettingsTransferTest {
    @get:Rule val harness = BrowserViewModelHarness().startingWith { dir ->
        File(dir, "kept").mkdirs()
    }

    private val viewModel get() = harness.viewModel
    private val state get() = harness.state
    private val transfer get() = viewModel.transfer

    private fun ready() = assertTrue(harness.awaitUntil { state.ready })

    private fun exportAll(name: String = "out.json"): File {
        val ids = SettingsRegistry.units.mapTo(HashSet()) { it.id }
        return writeExport(ids, name, withPasswords = false)
    }

    private fun writeExport(ids: Set<String>, name: String, withPasswords: Boolean): File =
        File(harness.directory, name).apply {
            val document = runBlocking { transfer.createExportDocument(ids, withPasswords) }
            writeText(TransferCodec.encode(document))
        }

    @Test fun `a folder export only queues credential data after authorization and keeps it in memory`() {
        ready()
        val graph = harness.graph
        val folder = requireNotNull(graph.local.refFor(File(harness.directory, "kept").absolutePath))
        val credentials = setOf(VAULT_PASSWORDS)
        val location = RememberedVault(VaultKind.GOCRYPTFS, "Local", "eb".repeat(32), path = harness.directory.path)
        val record = VaultPasswordTransfer("gocryptfs", requireNotNull(vaultPasswordFolderId(location.path)),
            location.configDigest, "private-folder-export-password")
        val workerQueue = harness.application.graph.queue
        assertTrue(harness.awaitUntil(rounds = 2_000) { workerQueue.execution.tryLock(this) })
        try {
            graph.rememberedVaults.save(location)
            graph.fileVaultPasswords.importCredentials(listOf(record))
            var written: Boolean? = null
            transfer.exportToFolder(folder, "settings.json", credentials, withPasswords = true) { written = it }
            assertTrue(harness.awaitUntil { written == false })
            assertTrue(graph.database.queue.value.isEmpty())

            written = null
            assertTrue(transfer.unlockForExport(credentials))
            harness.vaultKeys.personPresent = false
            transfer.exportToFolder(folder, "settings.json", credentials, withPasswords = true) { written = it }
            assertTrue(harness.awaitUntil { written == false })
            assertTrue(graph.database.queue.value.isEmpty())

            written = null
            harness.vaultKeys.personPresent = true
            assertTrue(transfer.unlockForExport(credentials))
            transfer.exportToFolder(folder, "settings.json", credentials, withPasswords = true, verify = true) { written = it }
            assertTrue(harness.awaitUntil { graph.database.queue.value.isNotEmpty() })
            val id = graph.database.queue.value.single().id
            val request = requireNotNull(runBlocking { graph.database.request(id) })
            assertEquals(OperationType.COPY, request.type)
            assertEquals(folder, request.destination)
            assertEquals(true, request.verify)
            val input = request.sources.single()
            val provider = graph.providers.provider(input)
            assertTrue(runBlocking { provider.roots().isEmpty() })
            assertTrue(runBlocking { provider.openRead(input).bufferedReader().use { record.password in it.readText() } })
            val report = File(harness.directory, "operation-report.txt")
            runBlocking { graph.database.exportReport(id, report) }
            assertFalse(record.password in report.readText())

            runBlocking { graph.queue.cancel(id) }
            assertTrue(harness.awaitUntil { written == false })
            assertThrows(StorageException::class.java) { runBlocking { provider.stat(input) } }
        } finally {
            workerQueue.execution.unlock(this)
            graph.fileVaultPasswords.forgetAll()
        }
    }

    @Test fun `remembered vault locations travel only after authentication on export and import`() {
        ready()
        val endpoint = "https://dav.example/private/vault"
        val username = "private-reader"
        val record = RememberedVault(VaultKind.WEBDAV, "Private label", "eb".repeat(32),
            endpoint = endpoint, account = username, remoteId = RemoteVaultConnection.WebDav(endpoint, username, "").locationId)
        val credentials = SavedRemoteVaultCredentials(record, username, "dav-secret", "vault-secret")
        val ids = setOf(REMEMBERED_VAULTS)
        val catalog = harness.graph.rememberedVaults
        val saved = harness.graph.remoteVaultCredentials
        try {
            catalog.save(record)
            catalog.importRemoteCredentials(listOf(credentials))
            val ordinary = exportAll().readText()
            assertFalse(ordinary.contains(record.endpoint))
            assertFalse(ordinary.contains(credentials.serverPassword))
            assertFalse(ordinary.contains(credentials.password))
            assertTrue(transfer.unlockForExport(ids))
            val file = writeExport(ids, "locations.json", withPasswords = true)
            val exported = file.readText()
            assertTrue(username in exported)
            for (secret in listOf(credentials.serverPassword, credentials.password)) assertFalse(secret in exported)
            saved.forgetAll()
            catalog.forgetAll()
            transfer.openForImport(Uri.fromFile(file)) { }
            assertTrue(harness.awaitUntil { transfer.preview.value != null })
            val row = requireNotNull(transfer.preview.value).rows.single()
            assertEquals(record.title, row.items.single().label)
            assertTrue(transfer.needsAuthentication(ids, emptyMap()))
            transfer.import(ids, emptyMap()) { }
            harness.idle()
            assertFalse(catalog.hasAny())
            var imported = false
            transfer.import(ids, emptyMap(), authenticated = true) { imported = true }
            assertTrue(harness.awaitUntil { imported })
            assertEquals(record, catalog.list().single())
            assertFalse(saved.hasAny())
        } finally {
            catalog.forgetAll()
            saved.forgetAll()
        }
    }

    @Test fun `remote credentials restore only after their matching location is remembered`() {
        ready()
        val endpoint = "https://dav.example/photos"
        val username = "private-reader"
        val location = RememberedVault(VaultKind.WEBDAV, "Photos", "cd".repeat(32),
            endpoint = endpoint, account = username, remoteId = RemoteVaultConnection.WebDav(endpoint, username, "").locationId)
        val credentials = SavedRemoteVaultCredentials(location, username, "dav-secret", "vault-secret")
        val saved = harness.graph.remoteVaultCredentials
        val ids = setOf(REMOTE_VAULT_CREDENTIALS)
        val catalog = harness.graph.rememberedVaults
        try {
            catalog.save(location)
            catalog.importRemoteCredentials(listOf(credentials))
            assertThrows(IllegalStateException::class.java) {
                runBlocking { transfer.createExportDocument(ids, withPasswords = true) }
            }
            assertTrue(transfer.unlockForExport(ids))
            val target = Uri.fromFile(writeExport(ids, "remote-credentials.json", withPasswords = true))
            catalog.forget(location.id)
            transfer.openForImport(target) { }
            assertTrue(harness.awaitUntil { transfer.preview.value != null })
            val preview = requireNotNull(transfer.preview.value)
            assertFalse(REMOTE_VAULT_CREDENTIALS in preview.suggested)
            assertTrue(transfer.needsAuthentication(ids, emptyMap()))
            transfer.import(ids, emptyMap()) { }
            harness.idle()
            assertFalse(saved.hasAny())
            var imported = false
            transfer.import(ids, emptyMap(), authenticated = true) { imported = true }
            assertTrue(harness.awaitUntil { imported })
            assertFalse(saved.hasAny())
            assertFalse(catalog.hasAny())
            catalog.save(location)
            transfer.openForImport(target) { }
            assertTrue(harness.awaitUntil { transfer.preview.value != null })
            imported = false
            transfer.import(ids, emptyMap(), authenticated = true) { imported = true }
            assertTrue(harness.awaitUntil { imported })
            assertEquals(listOf(credentials), catalog.exportRemoteCredentials())
        } finally { catalog.forgetAll() }
    }

    @Test fun `an old credential file cannot repopulate a dismissed or replaced import preview`() {
        ready()
        val document = TransferCodec.export(TransferSource(vaultPasswords = listOf(
            VaultPasswordTransfer("gocryptfs", "ab".repeat(32), "fe".repeat(32), "private-password"))),
            setOf(VAULT_PASSWORDS), "stale", 0)
        val bytes = TransferCodec.encode(document).encodeToByteArray()
        val uri = Uri.parse("content://test.documents/delayed")
        for (replace in listOf(false, true)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            shadowOf(harness.application.contentResolver).registerInputStreamSupplier(uri) {
                entered.countDown()
                check(release.await(20, TimeUnit.SECONDS))
                ByteArrayInputStream(bytes)
            }
            val old = transfer.openForImport(uri) { }
            try {
                assertTrue(harness.awaitUntil { entered.count == 0L })
                if (replace) {
                    val replacement = File(harness.directory, "other.json").apply {
                        writeText("""{"luna":1,"app":"newer","values":{}}""")
                    }
                    transfer.openForImport(Uri.fromFile(replacement)) { }
                    assertTrue(harness.awaitUntil { transfer.preview.value?.document?.app == "newer" })
                } else transfer.dropImport()
            } finally { release.countDown() }
            assertTrue(harness.awaitUntil { old.isCompleted })
            assertEquals(if (replace) "newer" else null, transfer.preview.value?.document?.app)
        }
    }

    @Test fun `an export carries the settings as they are and reads back as no change`() {
        ready()
        viewModel.setPreferences(state.preferences.copy(
            theme = ThemeMode.DARK, uiScale = 1.25f, confirmDelete = false,
            warnLargeDelete = true, largeDeleteGb = 7,
        ))
        harness.idle()

        val written = exportAll()
        assertTrue("The file must exist", written.exists())
        val document = requireNotNull(TransferCodec.decode(written.readText()))
        assertEquals(TRANSFER_FORMAT, document.luna)
        val expected = SettingsRegistry.units.filter { it.read(transfer.snapshot()) != null }.map { it.id }
        assertEquals("Every setting that had something to say was written",
            emptyList<String>(), expected.filterNot { it in document.values.keys })

        var opened = false
        transfer.openForImport(Uri.fromFile(written)) { opened = it }
        assertTrue(harness.awaitUntil { opened && transfer.preview.value != null })
        val preview = requireNotNull(transfer.preview.value)
        val changing = preview.changing
        assertTrue("A file just written here must propose no changes: ${changing.map { it.id }}",
            changing.isEmpty())
        transfer.dropImport()
    }

    @Test fun `importing puts the settings from the file into effect`() {
        ready()
        viewModel.setPreferences(state.preferences.copy(theme = ThemeMode.DARK, largeDeleteGb = 7,
            warnLargeDelete = true, videoExitBehavior = VideoExitBehavior.BACKGROUND, audioBackground = false))
        harness.idle()
        val written = exportAll()

        viewModel.setPreferences(state.preferences.copy(theme = ThemeMode.LIGHT, largeDeleteGb = 3,
            warnLargeDelete = false, videoExitBehavior = VideoExitBehavior.OFF, audioBackground = true))
        harness.idle()

        var opened = false
        transfer.openForImport(Uri.fromFile(written)) { opened = it }
        assertTrue(harness.awaitUntil { opened && transfer.preview.value != null })
        val preview = requireNotNull(transfer.preview.value)
        assertTrue("The theme must be offered as a replacement",
            preview.rows.any { it.id == "appearance.theme" && it.verdict == TransferVerdict.REPLACES })

        var done = false
        transfer.import(preview.suggested, emptyMap()) { done = true }
        assertTrue(harness.awaitUntil { done })

        assertEquals(ThemeMode.DARK, state.preferences.theme)
        assertEquals(7, state.preferences.largeDeleteGb)
        assertTrue(state.preferences.warnLargeDelete)
        assertEquals(VideoExitBehavior.BACKGROUND, state.preferences.videoExitBehavior)
        assertFalse(state.preferences.audioBackground)
        assertNull("The file is put down once it has been read", transfer.preview.value)
    }

    @Test fun `only the ticked settings are taken`() {
        ready()
        viewModel.setPreferences(state.preferences.copy(theme = ThemeMode.DARK, sections = true))
        harness.idle()
        val written = exportAll()

        viewModel.setPreferences(state.preferences.copy(theme = ThemeMode.LIGHT, sections = false))
        harness.idle()

        var opened = false
        transfer.openForImport(Uri.fromFile(written)) { opened = it }
        assertTrue(harness.awaitUntil { opened && transfer.preview.value != null })

        var done = false
        transfer.import(setOf("appearance.theme"), emptyMap()) { done = true }
        assertTrue(harness.awaitUntil { done })

        assertEquals("The one that was ticked", ThemeMode.DARK, state.preferences.theme)
        assertFalse("And nothing else", state.preferences.sections)
    }

    @Test fun `a bookmark whose folder is not here still imports, and says so`() {
        ready()
        viewModel.bookmarks.add("Gone", "/nowhere/at/all/on/this/device")
        val vault = Destination.Vault("/nowhere/stored vault ")
        viewModel.bookmarks.addVault("Portable", vault, BookmarkList.SIDEBAR)
        assertTrue(harness.awaitUntil { state.bookmarks.any { it.title == "Gone" } })
        val written = exportAll()
        viewModel.bookmarks.remove(state.bookmarks.single { it.destination == vault })

        var opened = false
        transfer.openForImport(Uri.fromFile(written)) { opened = it }
        assertTrue(harness.awaitUntil { opened && transfer.preview.value != null })

        val rows = requireNotNull(transfer.preview.value).rows
        val row = rows.first { it.id == "bookmarks.sidebar" }
        val vaultRow = rows.first { it.id == "vaults.sidebarBookmarks" }
        assertTrue("The warning the file cannot give itself",
            row.missing.any { it.label == "Gone" })
        assertTrue(vaultRow.missing.any { it.label == "Portable" })
        assertTrue("But it is still offered, not refused", row.usable && vaultRow.usable)
        var done = false
        transfer.import(setOf(row.id, vaultRow.id), emptyMap()) { done = true }
        assertTrue(harness.awaitUntil { done })
        assertEquals(vault, state.bookmarks.single { it.title == "Portable" }.destination)
    }

    @Test fun `a single entry can be left behind`() {
        ready()
        viewModel.bookmarks.add("First", harness.directory.absolutePath)
        viewModel.bookmarks.add("Second", File(harness.directory, "kept").absolutePath)
        assertTrue(harness.awaitUntil { state.bookmarks.size == 2 })
        val written = exportAll()

        val dropped = state.bookmarks.first { it.title == "Second" }.id
        viewModel.bookmarks.remove(state.bookmarks.first { it.title == "First" })
        viewModel.bookmarks.remove(state.bookmarks.first { it.title == "Second" })
        assertTrue(harness.awaitUntil { state.bookmarks.isEmpty() })

        var opened = false
        transfer.openForImport(Uri.fromFile(written)) { opened = it }
        assertTrue(harness.awaitUntil { opened && transfer.preview.value != null })

        var done = false
        transfer.import(setOf("bookmarks.sidebar"),
            mapOf("bookmarks.sidebar" to (requireNotNull(transfer.preview.value)
                .rows.first { it.id == "bookmarks.sidebar" }
                .items.map { it.key }.filterNot { it == dropped }.toSet()))) { done = true }
        assertTrue(harness.awaitUntil { done })

        assertEquals("Only the entry that stayed ticked", listOf("First"), state.bookmarks.map { it.title })
    }

    @Test fun `a value the app would never produce is refused rather than saved`() {
        ready()
        // uiScale is otherwise clamped only by its slider; a bad networkThumbnails would throw while
        // the session is decoded and lose every other setting.
        val hostile = """
            {"luna":1,"app":"hand written","written":0,"values":{
              "appearance.uiScale": 40.0,
              "network.smbThumbnails": "not a number",
              "deleting.largeDeleteGb": 0,
              "appearance.theme": "DARK"
            }}
        """.trimIndent()
        val file = File(harness.directory, "hostile.json").apply { writeText(hostile) }

        var opened = false
        transfer.openForImport(Uri.fromFile(file)) { opened = it }
        assertTrue(harness.awaitUntil { opened && transfer.preview.value != null })
        val preview = requireNotNull(transfer.preview.value)

        listOf("appearance.uiScale", "network.smbThumbnails", "deleting.largeDeleteGb").forEach { id ->
            val row = preview.rows.first { it.id == id }
            assertEquals("$id must be refused", TransferVerdict.UNREADABLE, row.verdict)
            assertTrue("And say what it would have taken", row.refusal.isNotBlank())
        }
        assertFalse("A refused row cannot be ticked by default", preview.suggested.contains("appearance.uiScale"))

        var done = false
        transfer.import(preview.suggested, emptyMap()) { done = true }
        assertTrue(harness.awaitUntil { done })
        assertEquals(ThemeMode.DARK, state.preferences.theme)
        assertEquals("The hostile size never reached the model", 1f, state.preferences.uiScale, 0.001f)
        assertEquals(NetworkThumbnails.MB_25, state.preferences.thumbnailsOn("smb"))
    }

    @Test fun `the vault lock is only ever changed by rewriting the vault`() {
        ready()
        // With no screen lock the vault cannot be rewritten under the protected key, so setLocked refuses.
        harness.vaultKeys.screenLock = false
        // vaultLocked names the key the vault file is sealed with; setting it without rewriting the
        // vault would leave every password undecryptable.
        val claim = """
            {"luna":1,"app":"another device","written":0,"values":{"network.vaultLocked": true}}
        """.trimIndent()
        val file = File(harness.directory, "locked.json").apply { writeText(claim) }

        var opened = false
        transfer.openForImport(Uri.fromFile(file)) { opened = it }
        assertTrue(harness.awaitUntil { opened && transfer.preview.value != null })

        var done = false
        transfer.import(setOf("network.vaultLocked"), emptyMap()) { done = true }
        assertTrue(harness.awaitUntil { done })

        assertFalse("The flag may not run ahead of the vault it describes", state.vaultLocked)
        assertNotNull("And the refusal is reported rather than swallowed", state.message)
    }

    @Test fun `a file that is not an export is refused without a preview`() {
        ready()
        val file = File(harness.directory, "notes.txt").apply { writeText("just some text") }
        var opened = true
        transfer.openForImport(Uri.fromFile(file)) { opened = it }
        assertTrue(harness.awaitUntil { !opened })
        assertNull(transfer.preview.value)
        assertNotNull("And it says so", state.message)
    }

    @Test fun `a plain JSON file is not mistaken for an export`() {
        ready()
        // The format stamp must not default, or any JSON object would decode as an export.
        val file = File(harness.directory, "other.json").apply { writeText("""{"hello":"world"}""") }
        var opened = true
        transfer.openForImport(Uri.fromFile(file)) { opened = it }
        assertTrue(harness.awaitUntil { !opened })
        assertNull(transfer.preview.value)
    }

    @Test fun `an SMB server travels without its password unless it was asked for`() {
        ready()
        viewModel.smb.save(SmbAccount(id = "server-1", name = "Vault", host = "example.test"), password = null)
        assertTrue(harness.awaitUntil { state.smbAccounts.any { it.id == "server-1" } })

        val written = exportAll()
        val document = requireNotNull(TransferCodec.decode(written.readText()))

        assertNotNull("The server itself travels", document.values["network.smb"])
        assertNull("But the file carries no passwords key at all without authentication",
            document.values["network.smbPasswords"])
    }

    @Test fun `a B2 account travels without a field for its application key`() {
        ready()
        viewModel.b2.save(B2Account(id = "cloud-1", name = "Cloud", keyId = "0012ab"), key = null)
        assertTrue(harness.awaitUntil { state.b2Accounts.any { it.id == "cloud-1" } })

        val written = exportAll()
        val document = requireNotNull(TransferCodec.decode(written.readText()))

        assertNotNull("The account itself travels", document.values["network.b2"])
        assertFalse("With no application key tucked inside it", written.readText().contains("applicationKey"))
    }
}
