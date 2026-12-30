package com.lunaexplorer.app.ui

import androidx.lifecycle.ViewModelStore
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.MemoryStorageProvider
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class VaultMutationTest {
    @get:Rule val harness = BrowserViewModelHarness().startingWith { File(it, "outside").writeText("data") }
    private val vault = MemoryStorageProvider("vault-test")
    private val vm get() = harness.viewModel
    private val operations get() = vm.operations

    private val workerQueue get() = harness.application.graph.queue

    @Before fun holdApplicationWorker() {
        // The worker's separate graph treats the harness's memory-only vault jobs as interrupted.
        assertTrue(harness.awaitUntil(rounds = 2_000) { workerQueue.execution.tryLock(this) })
    }

    @After fun releaseApplicationWorker() {
        if (workerQueue.execution.holdsLock(this)) workerQueue.execution.unlock(this)
    }

    private fun entries(): Pair<Entry, Entry> {
        assertTrue(harness.awaitUntil { harness.state.ready })
        harness.graph.providers.register(vault)
        return runBlocking {
            val ref = requireNotNull(harness.graph.local.referenceTo(File(harness.directory, "outside").path))
            harness.graph.local.stat(ref) to vault.stat(vault.file(vault.root, "inside", "data"))
        }
    }

    private fun requests() = runBlocking {
        harness.graph.database.queue.value.mapNotNull { harness.graph.database.request(it.id) }
    }

    @Test fun `queued permanent deletes keep the selection snapshot and stop if a file changes`() {
        val (local, inside) = entries()
        operations.deleteEntries(listOf(local, inside), toBin = false, vaultConfirmed = true)
        assertTrue(harness.awaitUntil { requests().size == 2 })
        val queued = requests()
        vault.setText(inside.ref, "different")
        File(harness.directory, "outside").writeText("different")
        for (request in queued) {
            val snapshot = request.expectedSources.single()
            val original = if (snapshot.ref == local.ref) local else inside
            assertTrue(snapshot.matches(original))
            val latest = runBlocking { harness.graph.providers.provider(snapshot.ref).stat(snapshot.ref) }
            assertFalse(snapshot.matches(latest))
        }
    }

    @Test fun `a live Luna database is ineligible for source overwrite`() = runBlocking {
        assertTrue(harness.awaitUntil { harness.state.ready })
        harness.graph.appDataVisible = true
        val live = harness.application.getDatabasePath("luna.db")
        assertTrue(live.isFile)
        val ref = requireNotNull(harness.graph.local.referenceTo(live.path))
        assertTrue(operations.canOverwriteEntries(listOf(harness.graph.local.stat(ref))))
        assertFalse(operations.canOverwriteFiles(listOf(ref)))
    }

    @Test fun `import offers source removal and session approval also covers the next export`() {
        val (local, inside) = entries()
        vm.dropInto(listOf(local), vault.root, move = true)
        assertTrue(harness.awaitUntil { operations.vaultPrompt.value != null })
        assertTrue(requireNotNull(operations.vaultPrompt.value).importOptions)
        operations.cancelVaultPrompt()
        assertTrue(requests().isEmpty())

        vm.dropInto(listOf(local), vault.root, move = true)
        assertTrue(harness.awaitUntil { operations.vaultPrompt.value != null })
        operations.confirmVaultPrompt(requireNotNull(operations.vaultPrompt.value),
            move = true, overwrite = true, skipTransfer = true, skipDelete = false, verify = true)
        assertTrue(harness.awaitUntil { requests().size == 1 })
        val imported = requests().single()
        assertEquals(OperationType.MOVE, imported.type)
        assertTrue(imported.overwriteSource)
        assertTrue(imported.vaultConfirmed)
        assertEquals(true, imported.verify)
        vm.dropInto(listOf(local), vault.root, move = true)
        assertTrue(harness.awaitUntil { operations.vaultPrompt.value != null })
        assertTrue(requireNotNull(operations.vaultPrompt.value).importOptions)
        operations.cancelVaultPrompt()
        assertEquals(1, requests().size)
        val outside = runBlocking { harness.graph.local.root("harness") }
        vm.dropInto(listOf(inside), outside, move = false, verify = true)
        assertNull(operations.vaultPrompt.value)
        assertTrue(harness.awaitUntil { requests().any { it.destination == outside && it.type == OperationType.COPY } })
        assertEquals(true, requests().first { it.destination == outside }.verify)

        val fresh = BrowserViewModel(harness.application, harness.graph)
        val store = ViewModelStore().apply { put("fresh", fresh) }
        try {
            assertTrue(harness.awaitUntil { fresh.state.value.ready })
            fresh.dropInto(listOf(inside), outside, move = true)
            assertTrue(harness.awaitUntil { fresh.operations.vaultPrompt.value != null })
        } finally { store.clear() }
    }

    @Test fun `a copy-only drop cannot offer removal of originals in the vault approval dialog`() {
        val (local, _) = entries()
        val source = local.copy(capabilities = setOf(Capability.READ))
        vm.dropInto(listOf(source), vault.root, move = false)
        assertTrue(harness.awaitUntil { operations.vaultPrompt.value != null })
        val prompt = requireNotNull(operations.vaultPrompt.value)
        assertFalse(prompt.importOptions)
        assertEquals(OperationType.COPY, prompt.request.type)
        assertTrue(requests().isEmpty())
    }

    @Test fun `dropping a vault file into an open archive explains the scratch file constraint before queueing`() {
        val (_, inside) = entries()
        vm.dropInto(listOf(inside), NodeRef(harness.graph.insideArchives.id, "open-archive"), move = true)
        assertNull(operations.vaultPrompt.value)
        assertTrue(requests().isEmpty())
        assertTrue(harness.state.message.orEmpty().contains("temporary"))
    }

    @Test fun `vault deletion bypasses the bin only for vault items and its warning has a separate lifetime`() {
        val (local, inside) = entries()
        vm.setPreferences(harness.state.preferences.copy(confirmDelete = false, recycleBin = true))
        vm.requestDelete(listOf(local, inside), alwaysAsk = false)
        assertEquals(Overlay.Delete, harness.state.overlay)
        assertTrue(harness.awaitUntil { harness.state.deleteCheck?.guardKnown == true })
        assertTrue(requests().isEmpty())
        vm.deleteChecked(toBin = true, skipVaultWarning = true)
        vm.dismissOverlay()
        assertTrue(harness.awaitUntil { requests().size == 2 })
        assertEquals(OperationType.DELETE, requests().single { inside.ref in it.sources }.type)
        val recycled = requests().single { local.ref in it.sources }
        assertEquals(OperationType.MOVE, recycled.type)
        assertEquals(".LunaTrash", runBlocking { harness.graph.local.stat(requireNotNull(recycled.destination)).name })
        assertNull(vault.childRef(vault.root, ".LunaTrash"))

        vm.requestDelete(listOf(inside), alwaysAsk = false)
        val queued = harness.awaitUntil { requests().size == 3 }
        assertTrue("Vault deletion was not queued: overlay=${harness.state.overlay}, session=${harness.state.session}, " +
            "check=${harness.state.deleteCheck}, operations=${harness.state.operations}", queued)
        assertNull(harness.state.overlay)
        vm.dropInto(listOf(local), vault.root, move = false)
        assertTrue(harness.awaitUntil { operations.vaultPrompt.value != null })
        val fresh = BrowserViewModel(harness.application, harness.graph)
        val store = ViewModelStore().apply { put("fresh", fresh) }
        try {
            assertTrue(harness.awaitUntil { fresh.state.value.ready })
            fresh.setPreferences(fresh.state.value.preferences.copy(confirmDelete = false))
            fresh.requestDelete(listOf(inside), alwaysAsk = false)
            assertEquals(Overlay.Delete, fresh.state.value.overlay)
        } finally { store.clear() }
    }
}
