package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.Crumb
import com.lunaexplorer.app.model.Location
import com.lunaexplorer.app.storage.LocalRoot
import com.lunaexplorer.app.storage.LocalStorageProvider
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.MemoryStorageProvider
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.PathAddressable
import com.lunaexplorer.core.RootKind
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.StorageRoot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class, qualifiers = "w393dp-h852dp-xhdpi")
class FolderDestinationChooserTest {
    private val harness = BrowserViewModelHarness().startingWith { File(it, "Clips").mkdir() }
    private val compose = createComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(harness).around(compose)
    private var chosen: Pair<Entry, String>? = null

    private fun show(sameFolder: Location? = null, onOverwrite: (() -> Unit)? = null) {
        assertTrue(harness.awaitUntil { harness.state.ready })
        compose.setContent {
            MaterialTheme {
                FolderDestinationChooser(harness.viewModel, false, onDismiss = {},
                    sameFolder = sameFolder, onOverwrite = onOverwrite,
                    onChoose = { entry, path -> chosen = entry to path })
            }
        }
    }

    private fun choose(name: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(name).performClick()
    }

    @Test
    @Config(sdk = [28])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `local import thumbnails load even when every browser decoder is waiting on another provider`() = runBlocking {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val image = File(harness.directory, "local.png")
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        image.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        val slow = MemoryStorageProvider("slow")
        val arrived = CountDownLatch(4)
        val release = CompletableDeferred<Unit>()
        harness.graph.providers.register(object : StorageProvider by slow {
            override suspend fun openRead(ref: NodeRef): java.io.InputStream {
                arrived.countDown()
                release.await()
                return slow.openRead(ref)
            }
        })
        val loader = harness.viewModel.thumbnails
        val pending = List(4) { index ->
            val entry = slow.stat(slow.file(slow.root, "$index.png", "slow")).copy(mimeType = "image/png")
            launch(Dispatchers.Default) { loader.load(entry, 128) }
        }
        try {
            assertTrue(arrived.await(5, TimeUnit.SECONDS))
            compose.setContent {
                MaterialTheme {
                    VaultImportChooser(harness.viewModel, false, NodeRef("vault-destination", "folder"), onDismiss = {}) { _, _ -> }
                }
            }
            choose("Harness")
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag("pickerThumbnail", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
        } finally {
            pending.forEach { it.cancel() }
            release.complete(Unit)
        }
    }

    @Test
    @Config(sdk = [28])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `the import picker prepares only a few local pictures beyond the visible rows`() = runBlocking {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val provider = harness.graph.local
        val pictures = List(48) { index ->
            val file = File(harness.directory, "photo$index.png")
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            provider.stat(requireNotNull(provider.referenceTo(file.path)))
        }
        val loader = harness.viewModel.thumbnails
        compose.setContent {
            MaterialTheme {
                VaultImportChooser(harness.viewModel, false, NodeRef("vault-destination", "folder"), onDismiss = {}) { _, _ -> }
            }
        }
        choose("Harness")
        compose.waitUntil(5_000) {
            val visible = compose.onAllNodesWithTag("pickerCheckbox", useUnmergedTree = true).fetchSemanticsNodes().size
            visible > 1 && pictures.take(visible + 1).all { loader.cached(it, 1) != null }
        }
        assertTrue(pictures.takeLast(12).all { loader.cached(it, 1) == null })
    }

    @Test
    @Config(sdk = [28])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `import previews follow the thumbnail switch and preserve selection`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val image = File(harness.directory, "flower.png")
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        image.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        harness.viewModel.setPreferences(harness.state.preferences.copy(thumbnails = false))
        compose.setContent {
            val preferences = harness.viewModel.state.collectAsState().value.preferences
            CompositionLocalProvider(LocalThumbnails provides harness.viewModel.thumbnails.takeIf { preferences.thumbnails }) {
                MaterialTheme {
                    VaultImportChooser(harness.viewModel, false, NodeRef("vault-destination", "folder"), onDismiss = {}) { _, _ -> }
                }
            }
        }
        choose("Harness")
        choose(image.name)
        val row = compose.onNodeWithText(image.name)
        fun previewShown() = compose.onAllNodesWithTag("pickerThumbnail", useUnmergedTree = true)
            .fetchSemanticsNodes().isNotEmpty()
        assertFalse(previewShown())
        compose.onNodeWithContentDescription("Show thumbnails").performClick()
        compose.waitUntil(5_000) { previewShown() }
        assertFalse(harness.state.preferences.thumbnails)
        val folderLabel = compose.onNodeWithText("Clips", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val fileLabel = compose.onNodeWithText(image.name, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(fileLabel.left, folderLabel.left, 0.5f)
        val checkboxes = compose.onAllNodesWithTag("pickerCheckbox", useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals(2, checkboxes.size)
        assertEquals(checkboxes[0].boundsInRoot.center.x, checkboxes[1].boundsInRoot.center.x, 0.5f)
        compose.onNodeWithContentDescription("Hide thumbnails").performClick()
        compose.waitUntil(5_000) { !previewShown() }
        row.assertIsOn()
    }

    @Test fun `import keeps files selected across folders and includes read-only source storage`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val source = MemoryStorageProvider("archive-source")
        val first = source.file(source.root, "first", "one")
        val subfolder = source.folder(source.root, "Subfolder")
        val second = source.file(subfolder, " second ", "two")
        harness.graph.providers.register(object : StorageProvider by source {
            override suspend fun roots() = listOf(StorageRoot(source.root, "Read-only source", readOnly = true))
        })
        harness.viewModel.refreshAccess()
        assertTrue(harness.awaitUntil { harness.state.roots.any { it.ref == source.root } })
        var chosen = emptyList<Entry>()
        compose.setContent {
            MaterialTheme {
                VaultImportChooser(harness.viewModel, false, NodeRef("vault-destination", "folder"), onDismiss = {}) { files, _ -> chosen = files }
            }
        }
        choose("Read-only source")
        choose("Subfolder")
        choose(" second ")
        compose.onNodeWithContentDescription("Up").performClick()
        choose("first")
        choose("Import (2)")
        assertEquals(setOf(first, second), chosen.map { it.ref }.toSet())
    }

    @Test fun `a selected folder includes previous and subsequent selections beneath it`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        File(harness.directory, "Clips/clip.txt").writeText("clip")
        var chosen = emptyList<Entry>()
        compose.setContent {
            MaterialTheme {
                VaultImportChooser(harness.viewModel, false, NodeRef("vault-destination", "folder"),
                    onDismiss = {}) { files, _ -> chosen = files }
            }
        }
        choose("Harness")
        choose("Clips")
        choose("clip.txt")
        compose.onNodeWithContentDescription("Up").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("Select Clips").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Select Clips").performClick()
        compose.onNodeWithText("Tag manifest…").assertDoesNotExist()
        choose("Clips")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("clip.txt").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("clip.txt").assertIsOn()
        choose("Import (1)")
        assertEquals(listOf("Clips"), chosen.map { it.name })
        assertTrue(chosen.single().directory)
    }

    @Test fun `Lockbox manifest stays separate from the single source folder and can be changed or removed`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        File(harness.directory, "tags.jsonl").writeText("")
        File(harness.directory, "other.jsonl").writeText("")
        var imported = emptyList<Entry>()
        var attached: Entry? = null
        compose.setContent {
            MaterialTheme {
                VaultImportChooser(harness.viewModel, false, NodeRef("vault-destination", "folder"),
                    onDismiss = {}, allowTagManifest = true) { files, manifest ->
                    imported = files
                    attached = manifest
                }
            }
        }
        choose("Harness")
        choose("tags.jsonl")
        compose.onNodeWithText("Tag manifest…").assertDoesNotExist()
        choose("tags.jsonl")
        compose.onNodeWithContentDescription("Select Clips").performClick()
        choose("Tag manifest…")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("tags.jsonl").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Clips").assertDoesNotExist()
        choose("tags.jsonl")
        compose.onNodeWithContentDescription("Select all").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Remove tag manifest").performClick()
        compose.onNodeWithContentDescription("Select all").assertIsEnabled()
        choose("Tag manifest…")
        choose("tags.jsonl")
        compose.onNodeWithContentDescription("Change tag manifest").performClick()
        choose("Cancel")
        compose.onNodeWithText("Tag manifest · tags.jsonl").assertExists()
        compose.onNodeWithContentDescription("Change tag manifest").performClick()
        choose("other.jsonl")
        choose("Import (1)")
        assertEquals(listOf("Clips"), imported.map { it.name })
        assertEquals("other.jsonl", attached?.name)
    }

    @Test fun `a save destination can be unlocked in place and requires a successful retry`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val vault = harness.viewModel.vault
        assertTrue(vault.setLocked(true))
        vault.close()
        harness.vaultKeys.personPresent = false
        val remote = MemoryStorageProvider("remote-save")
        harness.graph.providers.register(object : StorageProvider by remote {
            override val features = setOf(Feature.NETWORK)
            override suspend fun roots() = listOf(StorageRoot(remote.root, "Save server", kind = RootKind.NETWORK))
            override fun list(parent: NodeRef, complete: Boolean) = flow {
                if (!vault.isOpen) throw StorageException(StorageError.AUTH, "Credentials are locked")
                emitAll(remote.list(parent, complete))
            }
        })
        harness.viewModel.refreshAccess()
        assertTrue(harness.awaitUntil { harness.state.roots.any { it.ref == remote.root } })
        var unlock: ((Boolean) -> Unit)? = null
        compose.setContent {
            CompositionLocalProvider(LocalUnlockCredentialVault provides { unlock = it }) {
                MaterialTheme {
                    FolderDestinationChooser(harness.viewModel, false, onDismiss = {}) { entry, path ->
                        chosen = entry to path
                    }
                }
            }
        }
        choose("Save server")
        choose("Unlock")
        compose.onNodeWithText("Choose this folder").assertIsNotEnabled()
        compose.runOnIdle {
            harness.vaultKeys.personPresent = true
            requireNotNull(unlock)(true)
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("No folders in here").fetchSemanticsNodes().isNotEmpty() }
        choose("Choose this folder")
        assertEquals(remote.root, chosen?.first?.ref)
    }

    @Test fun `import unlocks a network folder in place and keeps prior selections`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val vault = harness.viewModel.vault
        assertTrue(vault.setLocked(true))
        vault.close()
        harness.vaultKeys.personPresent = false
        val source = MemoryStorageProvider("network-source")
        val earlier = source.file(source.root, "Earlier.txt", "already selected")
        val remoteFolder = source.folder(source.root, "Remote folder")
        val later = source.file(remoteFolder, "Later.txt", "behind credentials")
        harness.graph.providers.register(object : StorageProvider by source {
            override val features = setOf(Feature.NETWORK)
            override suspend fun roots() = listOf(StorageRoot(source.root, "Network source", kind = RootKind.NETWORK))
            override fun list(parent: NodeRef, complete: Boolean) = flow {
                if (parent == remoteFolder && !vault.isOpen) throw StorageException(StorageError.AUTH, "Credentials are locked")
                emitAll(source.list(parent, complete))
            }
        })
        harness.viewModel.refreshAccess()
        assertTrue(harness.awaitUntil { harness.state.roots.any { it.ref == source.root } })
        var unlock: ((Boolean) -> Unit)? = null
        var imported = emptyList<Entry>()
        compose.setContent {
            CompositionLocalProvider(LocalUnlockCredentialVault provides { unlock = it }) {
                MaterialTheme {
                    VaultImportChooser(harness.viewModel, false, NodeRef("vault-destination", "folder"), onDismiss = {}) { files, _ ->
                        imported = files
                    }
                }
            }
        }

        choose("Network source")
        choose("Earlier.txt")
        choose("Remote folder")
        choose("Unlock")
        compose.onNodeWithText("Unlock").assertIsNotEnabled()
        compose.runOnIdle {
            requireNotNull(unlock)(false)
            unlock = null
        }
        compose.onNodeWithText("Unlock").assertIsEnabled()
        compose.onNodeWithText("Import (1)").assertIsEnabled()
        assertFalse(vault.isOpen)

        choose("Unlock")
        compose.runOnIdle {
            harness.vaultKeys.personPresent = true
            requireNotNull(unlock)(true)
        }
        choose("Later.txt")
        choose("Import (2)")
        assertEquals(setOf(earlier, later), imported.map { it.ref }.toSet())
    }

    @Test fun `import select all adds selectable entries in the current folder`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val source = MemoryStorageProvider("bulk-source")
        val earlier = source.file(source.root, "Outside.txt", "outside")
        val folder = source.folder(source.root, "Photos")
        val photo = source.file(folder, "Photo.txt", "photo")
        val nested = source.folder(folder, "Nested")
        source.file(nested, "Other.txt", "other")
        source.file(folder, ".hidden", "hidden")
        val unreadable = source.file(folder, "Unreadable.txt", "unreadable")
        source.deniedCapabilities[unreadable] = setOf(Capability.READ)
        harness.graph.providers.register(object : StorageProvider by source {
            override suspend fun roots() = listOf(StorageRoot(source.root, "Bulk source"))
        })
        harness.viewModel.refreshAccess()
        assertTrue(harness.awaitUntil { harness.state.roots.any { it.ref == source.root } })
        var chosen = emptyList<Entry>()
        compose.setContent {
            MaterialTheme {
                VaultImportChooser(harness.viewModel, false, NodeRef("vault-destination", "folder"),
                    onDismiss = {}) { files, _ -> chosen = files }
            }
        }
        choose("Bulk source")
        choose("Outside.txt")
        choose("Photos")
        choose("Nested")
        choose("Other.txt")
        compose.onNodeWithContentDescription("Up").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Photo.txt").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Select all").performClick()
        choose("Import (3)")
        assertEquals(setOf(earlier, photo, nested), chosen.map { it.ref }.toSet())
    }

    @Test fun `the import picker reads a PDF that only its source provider can open`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val pdf = File(harness.directory, "scan.pdf").apply { writeText("%PDF-1.4\n") }
        val source = LocalStorageProvider(listOf(LocalRoot("docs", "Scanned documents", harness.directory)), id = "assisted-source")
        val document = requireNotNull(source.referenceTo(pdf.path))
        val opened = AtomicBoolean()
        harness.graph.providers.register(object : StorageProvider by source, PathAddressable by source {
            override fun pathOf(ref: NodeRef): String? = null
            override suspend fun openRead(ref: NodeRef) = error("PDF previews must not stage a stream")
            override suspend fun openChannel(ref: NodeRef) = source.openChannel(ref).also {
                if (ref == document && it != null) opened.set(true)
            }
        })
        harness.viewModel.refreshAccess()
        assertTrue(harness.awaitUntil { harness.state.roots.any { it.ref.provider == source.id } })
        compose.setContent {
            CompositionLocalProvider(LocalThumbnails provides harness.viewModel.thumbnails) {
                VaultImportChooser(harness.viewModel, false, NodeRef("vault-destination", "folder"), onDismiss = {}) { _, _ -> }
            }
        }
        choose("Scanned documents")
        compose.waitUntil(5_000) { opened.get() }
    }

    @Test fun `opaque destinations return the storage and complete chosen folder trail`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val storage = MemoryStorageProvider("network")
        val shared = storage.folder(storage.root, "Shared media")
        val clips = storage.folder(shared, " clips ")
        harness.graph.providers.register(object : StorageProvider by storage {
            override suspend fun roots() = listOf(StorageRoot(storage.root, "NAS"))
        })
        harness.viewModel.refreshAccess()
        assertTrue(harness.awaitUntil { harness.state.roots.any { it.ref == storage.root } })
        show()
        choose("NAS")
        choose("Shared media")
        choose(" clips ")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("No folders in here").fetchSemanticsNodes().isNotEmpty() }
        choose("Choose this folder")

        assertEquals(clips, chosen?.first?.ref)
        assertEquals("NAS / Shared media /  clips ", chosen?.second)
    }

    @Test fun `local destinations return the displayed absolute path`() {
        show()
        choose("Harness")
        choose("Clips")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("No folders in here").fetchSemanticsNodes().isNotEmpty() }
        choose("Choose this folder")

        assertEquals(File(harness.directory, "Clips").absolutePath, chosen?.second)
    }

    @Test fun `the same folder shortcut opens its trail and allows choosing the parent`() {
        assertTrue(harness.awaitUntil { harness.state.ready })
        val storage = MemoryStorageProvider("shortcut")
        val shared = storage.folder(storage.root, "Shared media")
        val clips = storage.folder(shared, "Clips")
        storage.deniedCapabilities[clips] = setOf(Capability.CREATE)
        harness.graph.providers.register(object : StorageProvider by storage {
            override suspend fun roots() = listOf(StorageRoot(storage.root, "NAS"))
        })
        harness.viewModel.refreshAccess()
        assertTrue(harness.awaitUntil { harness.state.roots.any { it.ref == storage.root } })
        show(Location(listOf(Crumb(storage.root, "NAS"), Crumb(shared, "Shared media"), Crumb(clips, "Clips"))))

        choose("Go to same folder")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("No folders in here").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("NAS / Shared media / Clips").assertExists()
        compose.onNodeWithText("Choose this folder").assertIsNotEnabled()
        assertEquals(null, chosen)
        compose.onNodeWithContentDescription("Up").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Clips").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("NAS / Shared media").assertExists()
        choose("Choose this folder")

        assertEquals(shared, chosen?.first?.ref)
        assertEquals("NAS / Shared media", chosen?.second)
    }

    @Test fun `overwrite delegates to the supplied action without choosing a folder`() {
        var overwrite = false
        show(onOverwrite = { overwrite = true })
        choose("Overwrite original")

        assertTrue(overwrite)
        assertEquals(null, chosen)
    }
}
