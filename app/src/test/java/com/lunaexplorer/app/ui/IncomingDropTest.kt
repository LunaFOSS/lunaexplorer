package com.lunaexplorer.app.ui

import android.net.Uri
import android.provider.DocumentsContract
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.DropAction
import com.lunaexplorer.app.storage.FakeShareProvider
import com.lunaexplorer.app.work.TransferVerification
import com.lunaexplorer.core.ConflictPolicy
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

@RunWith(LocalVaultTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class IncomingDropTest {
    @get:Rule val harness = BrowserViewModelHarness()
    private val vm get() = harness.viewModel
    private val state get() = harness.state
    private val graph get() = harness.graph
    private val workerQueue get() = harness.application.graph.queue
    private var releases = 0

    @Before fun setUp() {
        // The application worker has a separate graph and cannot see the harness’s vault session.
        assertTrue(harness.awaitUntil(rounds = 2_000) { workerQueue.execution.tryLock(this) })
        FakeShareProvider.reset()
        Robolectric.buildContentProvider(FakeShareProvider::class.java).create(FakeShareProvider.AUTHORITY)
        assertTrue(harness.awaitUntil { state.ready && state.location != null })
    }

    @After fun releaseWorker() {
        if (workerQueue.execution.holdsLock(this)) workerQueue.execution.unlock(this)
    }

    private fun send(name: String) = Uri.parse("content://${FakeShareProvider.AUTHORITY}/$name").also { uri ->
        shadowOf(harness.application.contentResolver).registerInputStreamSupplier(uri) {
            check(releases == 0)
            ByteArrayInputStream(name.encodeToByteArray())
        }
    }

    @Test fun `a drop queues copies in the chosen folder and releases the grant before conflicts are resolved`() {
        val parent = requireNotNull(state.location).ref
        val target = runBlocking { graph.local.create(parent, "other", directory = true) }.ref
        vm.setPreferences(state.preferences.copy(dropAction = DropAction.MOVE, verifyTransfers = true))
        vm.importDrop(listOf(send("alpha.txt"), send("beta.txt")), target) { releases++ }
        assertTrue(harness.awaitUntil { state.saveIncoming.size == 2 })
        assertEquals(target, state.incomingDropDestination?.first?.ref)
        assertEquals(0, releases)
        val names = listOf("renamed.txt", "beta.txt")
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { vm.saveIncoming(state.saveIncoming, parent, names, false) }
        }
        val id = runBlocking { vm.saveIncoming(state.saveIncoming, target, names, false) }
        assertEquals(1, releases)
        vm.dismissIncomingSave()
        assertNull(state.incomingDropDestination)
        assertEquals(1, releases)
        runBlocking {
            val request = requireNotNull(graph.database.request(id))
            assertEquals(OperationType.COPY, request.type)
            assertEquals(true, request.verify)
            assertEquals(request.sources, request.expectedSources.map { it.ref })
            assertEquals(listOf("alpha.txt", "beta.txt").map { content ->
                java.security.MessageDigest.getInstance("SHA-256").digest(content.encodeToByteArray()).toHexString()
            }, request.expectedSources.map { it.sha256 })
            assertEquals(ConflictPolicy.ASK, request.conflictPolicy)
            assertEquals(target, request.destination)
            assertEquals(names, request.sources.map { graph.incoming.stat(it).name })
            assertEquals(listOf("alpha.txt", "beta.txt"), request.sources.map { ref ->
                graph.incoming.openRead(ref).use { it.readBytes().decodeToString() }
            })
            graph.queue.cancel(id)
        }
    }

    @Test fun `rejecting a folder or dismissing review releases each grant exactly once`() {
        val target = requireNotNull(state.location).ref
        FakeShareProvider.type = DocumentsContract.Document.MIME_TYPE_DIR
        vm.importDrop(listOf(send("directory")), target) { releases++ }
        assertTrue(harness.awaitUntil { releases == 1 })
        assertTrue(state.saveIncoming.isEmpty())
        assertNull(state.incomingDropDestination)
        FakeShareProvider.type = "text/plain"
        vm.importDrop(listOf(send("file")), target) { releases++ }
        assertTrue(harness.awaitUntil { state.saveIncoming.isNotEmpty() })
        vm.dismissIncomingSave()
        vm.dismissIncomingSave()
        assertEquals(2, releases)
    }

    @Test fun `an invalid second item rejects the whole batch and a lock cannot redirect a drop`() {
        val target = requireNotNull(state.location).ref
        vm.importDrop(listOf(send("good"), Uri.fromFile(harness.directory)), target) { releases++ }
        assertTrue(harness.awaitUntil { releases == 1 })
        vm.importDrop(listOf(send("good")), target.copy(provider = "vault-closed")) { releases++ }
        assertTrue(harness.awaitUntil { releases == 2 })
        assertTrue(state.saveIncoming.isEmpty())
        assertNull(state.incomingDropDestination)
        assertTrue(graph.database.queue.value.isEmpty())
    }

    @Test fun `dropping into a vault requires confirmation and locking the vault clears pending review`() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        val backing = harness.directory.resolve("vault").apply { mkdir() }
        val target = runBlocking {
            graph.fileVaults.open(backing, "test".encodeToByteArray(), create = true, cryptomator = true).root.ref
        }
        try {
            val uri = send("private.txt")
            vm.importDrop(listOf(uri), target) { releases++ }
            assertTrue(harness.awaitUntil { state.saveIncoming.size == 1 })
            val files = state.saveIncoming
            val names = listOf("chosen-private-name.txt")
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { vm.saveIncoming(files, target, names, vaultConfirmed = false) }
            }
            val request = runBlocking(TransferVerification(true)) {
                val id = vm.saveIncoming(files, target, names, vaultConfirmed = true)
                requireNotNull(graph.database.request(id))
            }
            assertEquals(1, releases)
            assertEquals(target, request.destination)
            assertTrue(request.sources.single().isVaultEntry)
            assertTrue(request.vaultConfirmed)
            assertNull(request.name)
            val digest = requireNotNull(request.expectedSources.single().sha256)
            assertEquals(names.single(), runBlocking { graph.vaultIncomingInputs.stat(request.sources.single()).name })
            assertEquals("Vault operation", graph.database.queue.value.single().title)
            graph.database.readableDatabase.rawQuery(
                "SELECT payload,title,detail,current_name,conflicts FROM operations WHERE id=?", arrayOf(request.id)
            ).use { row ->
                assertTrue(row.moveToFirst())
                for (column in 0 until row.columnCount) {
                    assertFalse(names.single() in row.getString(column))
                    assertFalse("private.txt" in row.getString(column))
                    assertFalse(uri.toString() in row.getString(column))
                    assertFalse(digest in row.getString(column))
                }
            }
            vm.dismissIncomingSave()
            vm.importDrop(listOf(uri), target) { releases++ }
            assertTrue(harness.awaitUntil { state.saveIncoming.size == 1 })
            vm.lockFileVaults(target.provider)
            assertTrue(harness.awaitUntil { releases == 2 && state.saveIncoming.isEmpty() })
            assertNull(state.incomingDropDestination)
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { vm.saveIncoming(files, target, names, vaultConfirmed = true) }
            }
            assertTrue(harness.awaitUntil { graph.database.queue.value.singleOrNull()?.status == "INTERRUPTED" })
        } finally {
            vm.lockFileVaults(target.provider)
        }
    }
}
