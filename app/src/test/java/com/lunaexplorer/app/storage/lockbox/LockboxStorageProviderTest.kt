package com.lunaexplorer.app.storage.lockbox

import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.storage.checkVaultDeletion
import com.lunaexplorer.app.storage.LocalRoot
import com.lunaexplorer.app.storage.LocalStorageProvider
import com.lunaexplorer.app.storage.PathProbe
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.core.*
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LockboxStorageProviderTest : StorageProviderContract() {
    @get:Rule val temp = TemporaryFolder()
    private val bookmark = Destination.RemoteVault("test", VaultKind.LOCKBOX_WEBDAV, "https://example.org/dav/box/")
    private var store = TestStore()
    private lateinit var vault: LockboxStorageProvider
    private lateinit var root: NodeRef
    override val provider: StorageProvider get() = vault
    override suspend fun freshRoot(): NodeRef = root

    private class TestStore(writable: Boolean = true, objects: MutableMap<String, ByteArray> = mutableMapOf()) :
        MemoryLockboxStore(writable, objects) {
        var beforeRead: ((String) -> Unit)? = null
        var onCancel: (() -> Unit)? = null
        var saves = 0
        var loseReply = false
        override fun read(name: String, limit: Int): ByteArray {
            beforeRead?.invoke(name)
            return super.read(name, limit)
        }
        override fun cancel() { onCancel?.invoke() }
        override fun publish(expected: ByteArray?, bytes: ByteArray): ByteArray {
            saves++
            val result = super.publish(expected, bytes)
            if (loseReply) throw LockboxException(LockboxException.COMMIT_UNCERTAIN)
            return result
        }
    }

    private fun mount(create: Boolean, target: TestStore = store): LockboxStorageProvider {
        val password = "test password 123".encodeToByteArray()
        return LockboxStorageProvider.open(target, password, create, "Test", bookmark, temp.root).also {
            assertTrue(password.all { byte -> byte == 0.toByte() })
        }
    }

    @Before fun prepare() = runBlocking {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        vault = mount(true)
        root = vault.roots().single().ref
    }

    @After fun finish() = runBlocking {
        if (::vault.isInitialized) vault.lockAll()
    }

    private suspend fun reopen(writable: Boolean = true) {
        vault.lockAll()
        assertTrue(store.closed)
        store = TestStore(writable, store.objects)
        vault = mount(false)
        root = vault.roots().single().ref
    }

    @Test fun `tree extraction binds the approved snapshot and writes a new folder only`() = runBlocking {
        val album = seedFolder(root, "photos")
        val nested = seedFolder(album, "nested")
        seedFolder(album, "empty")
        seedFile(nested, "photo.jpg", "bytes")
        val folder = temp.newFolder("destination")
        val local = LocalStorageProvider(listOf(LocalRoot("target", "Files", folder)), probe = PathProbe.OF_FILESYSTEM)
        val target = local.roots().single().ref
        val engine = OperationEngine(ProviderRegistry(listOf(vault, local)))
        suspend fun job() = OperationRequest(
            type = OperationType.EXPORT_TREE, sources = listOf(album), destination = target, name = "new",
            expectedSources = listOf(ExpectedOperationSource(vault.stat(album))),
            vaultExport = VaultTreeExport(ExpectedOperationSource(local.stat(target)), vault.catalogVersion.value),
            vaultConfirmed = true, verify = true,
        )
        val output = folder.resolve("new")
        val stale = job()
        seedFile(root, "outside", "skip")
        assertTrue(runCatching { engine.run(stale) }.isFailure)
        assertTrue(runCatching { engine.run(job().copy(vaultConfirmed = false)) }.isFailure)
        assertFalse(output.exists())
        engine.run(job())
        assertEquals("bytes", output.resolve("nested/photo.jpg").readText())
        assertTrue(output.resolve("empty").isDirectory)
        assertEquals(setOf("empty", "nested", "nested/photo.jpg"),
            output.walkTopDown().drop(1).map { it.relativeTo(output).path }.toSet())
        output.resolve("nested/photo.jpg").writeText("retained")
        assertTrue(runCatching { engine.run(job()) }.isFailure)
        assertEquals("retained", output.resolve("nested/photo.jpg").readText())
    }

    @Test fun `batch edits reject stale files collisions and marker conversion before writing`() = runBlocking {
        val left = seedFolder(root, "left")
        val right = seedFolder(root, "right")
        val a = seedFile(left, "one", "abc")
        val b = seedFile(right, "one", "def")
        val snapshot = listOf(a, b).map { ExpectedOperationSource(vault.stat(it)) }
        val before = store.saves
        val flatten = VaultCatalogEdit("moved", true, CatalogTagMode.ADD, listOf("new"), false)
        val request = OperationRequest(type = OperationType.CATALOG_EDIT, sources = listOf(a, b),
            expectedSources = snapshot, vaultConfirmed = true, catalogEdit = flatten)
        val engine = OperationEngine(ProviderRegistry(listOf(vault)))
        assertTrue(runCatching { engine.run(request) }.isFailure)
        assertEquals(StorageError.CONFLICT, flatten.failure?.reason)
        assertEquals(before, store.saves)
        assertTrue(vault.tags(a).isEmpty())
        vault.setTags(b, listOf("changed"))
        val delete = VaultCatalogEdit(null, false, null, emptyList(), true)
        assertTrue(runCatching { vault.editCatalog(snapshot, delete) }.isFailure)
        assertEquals("abc", vault.openRead(a).bufferedReader().use { it.readText() })
        val token = java.util.UUID.randomUUID().toString()
        val marker = seedFile(left, ".luna-directory-$token", "")
        vault.setTags(marker, listOf("luna-directory:$token", "ordinary"))
        val remove = VaultCatalogEdit(null, false, CatalogTagMode.REMOVE, listOf("ordinary"), false)
        val entry = ExpectedOperationSource(vault.stat(marker))
        assertTrue(runCatching { vault.editCatalog(listOf(entry), remove) }.isFailure)
        val selected = listOf(a, b).map { ExpectedOperationSource(vault.stat(it)) }
        val written = store.saves
        vault.editCatalog(selected, VaultCatalogEdit("target", false, CatalogTagMode.ADD, listOf("new"), false))
        assertEquals(written + 1, store.saves)
        reopen()
        assertEquals(setOf("target/left/one", "target/right/one"), vault.searchTags("new").map { it.first }.toSet())
        assertEquals(1, vault.searchTags("changed new").size)
        assertEquals(1, vault.searchTags("ordinary").size)
    }

    @Test fun `encrypted directory markers retain empty folders without appearing in lists or tag search`() = runBlocking {
        val top = seedFolder(root, "秘密 🌔")
        seedFolder(top, "empty")
        val file = seedFile(top, "photo.png", "private")
        assertFalse(file.toString().contains("photo"))
        assertTrue(file.isVaultEntry)
        vault.setTags(file, listOf("冬", "pet:cat"))
        vault.rename(top, "renamed")
        reopen()
        val folder = requireNotNull(vault.child(root, "renamed"))
        val entries = vault.list(folder.ref).toList().flatten()
        assertEquals(setOf("photo.png", "empty"), entries.map { it.name }.toSet())
        assertTrue(vault.list(entries.single { it.directory }.ref).toList().flatten().isEmpty())
        val result = vault.searchTags("冬 pet:cat -draft").single()
        assertEquals("renamed/photo.png", result.first)
        assertEquals("private", vault.openRead(result.second.ref).use { it.readBytes().decodeToString() })
        assertEquals(listOf("pet:cat", "冬"), vault.tags(result.second.ref))
        assertTrue(vault.searchTags("size:0").isEmpty())
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun `marker lookalike is never hidden or mistaken for an empty folder`() = runBlocking {
        val folder = seedFolder(root, "folder")
        val token = java.util.UUID.randomUUID()
        val name = ".luna-directory-$token"
        val file = seedFile(folder, name, "")
        expect(StorageError.CONFLICT) { vault.setTags(file, listOf("luna-directory:$token")) }
        vault.setTags(file, listOf("luna-directory:$token", "original"))
        reopen()
        val parent = requireNotNull(vault.child(root, "folder"))
        expect(StorageError.CONFLICT) { vault.delete(parent.ref) }
        assertEquals(name, vault.list(parent.ref).toList().flatten().single().name)
    }

    @Test fun `checked replacement preserves destination tags and stale readers cannot switch files`() = runBlocking {
        val file = seedFile(root, "report", "old")
        vault.setTags(file, listOf("work"))
        val before = vault.stat(file)
        val input = vault.openRead(file)
        val stage = seedFile(root, "temporary", "new")
        val changed = vault.commit(stage, root, "report", before)
        assertThrows(ClosedChannelException::class.java) { input.read() }
        assertEquals(listOf("work"), vault.tags(changed.ref))
        reopen(writable = false)
        val published = requireNotNull(vault.child(root, "report"))
        assertEquals(listOf("work"), vault.tags(published.ref))
        assertEquals("new", vault.openRead(published.ref).use { it.readBytes().decodeToString() })
        assertTrue(vault.roots().single().readOnly)
        assertFalse(Capability.CREATE in vault.stat(root).capabilities)
        expect(StorageError.UNSUPPORTED) { vault.setTags(published.ref, emptyList()) }
        expect(StorageError.UNSUPPORTED) { vault.deleteChecked(published) }
        expect(StorageError.UNSUPPORTED) { vault.create(root, "new", true) }
    }

    @Test fun `a copy inside one vault retains tags and a replacing rename preserves both tag sets`() = runBlocking {
        val source = seedFile(root, "source", "text")
        val target = seedFile(root, "target", "obsolete")
        vault.setTags(source, listOf("shared", "source-tag"))
        vault.setTags(target, listOf("shared", "target-tag"))
        val engine = OperationEngine(ProviderRegistry(listOf(vault)))
        val copy = OperationRequest(type = OperationType.COPY, sources = listOf(source), destination = root,
            name = "copy", vaultConfirmed = true, verify = true)
        val result = engine.run(copy)
        assertTrue(result.outcomes.toString(), result.successful)
        val renamed = engine.run(copy.copy(id = "rename", type = OperationType.RENAME, name = "target",
            conflictPolicy = ConflictPolicy.REPLACE))
        assertTrue(renamed.outcomes.toString(), renamed.successful)
        reopen()
        assertNull(vault.child(root, "source"))
        assertEquals(listOf("shared", "source-tag"), vault.tags(requireNotNull(vault.child(root, "copy")).ref))
        val replaced = requireNotNull(vault.child(root, "target"))
        assertEquals(listOf("shared", "source-tag", "target-tag"), vault.tags(replaced.ref))
        assertEquals("text", vault.openRead(replaced.ref).use { it.readBytes().decodeToString() })
    }

    @Test fun `a transfer to a different vault does not disclose private tags`() = runBlocking {
        val source = seedFile(root, "source", "text")
        vault.setTags(source, listOf("private-tag"))
        val other = mount(create = true, target = TestStore())
        try {
            val destination = other.roots().single().ref
            val engine = OperationEngine(ProviderRegistry(listOf(vault, other)))
            val result = engine.run(OperationRequest(type = OperationType.COPY, sources = listOf(source),
                destination = destination, vaultConfirmed = true, verify = true))
            assertTrue(result.outcomes.toString(), result.successful)
            val file = requireNotNull(other.child(destination, "source"))
            assertTrue(other.tags(file.ref).isEmpty())
            assertTrue(other.searchTags("private-tag").isEmpty())
        } finally { other.lockAll() }
    }

    @Test fun `random reads charge complete encrypted chunks and reuse only authenticated bytes`() = runBlocking {
        val chunk = 1024 * 1024
        val ref = seedFile(root, "picture", "a".repeat(chunk) + "bc")
        val budget = ReadBudget(chunk + 40L)
        var reads = 0
        store.beforeRead = { if (it != "head.llb") reads++ }
        vault.openChannel(ref, budget).use { reader ->
            val buffer = ByteBuffer.allocateDirect(1)
            assertEquals(1, reader.position(25).read(buffer))
            assertEquals(1, reader.position(0).read(buffer.apply { clear() }))
            assertEquals(0L, budget.remaining)
            assertThrows(ReadBudgetExceeded::class.java) { reader.position(chunk.toLong()).read(buffer.apply { clear() }) }
            assertEquals(1, reads)
        }
        vault.openChannel(ref, ReadBudget(42)).use { reader ->
            val last = ByteBuffer.allocate(2)
            assertEquals(2, reader.position(chunk.toLong()).read(last))
            assertEquals("bc", last.array().decodeToString())
        }
    }

    @Test fun `locking cuts off a pending read and discards an unfinished writer`() = runBlocking {
        val file = seedFile(root, "private", "secret")
        val read = vault.openRead(file)
        val output = vault.openWrite(vault.create(root, "pending", false).ref)
        output.write(ByteArray(100_000) { 49 })
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val destination = ByteArray(10)
        store.beforeRead = {
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        store.onCancel = { release.countDown() }
        val done = async(Dispatchers.IO) { runCatching { read.read(destination) } }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        vault.lockAll()
        assertTrue(done.await().isFailure)
        assertTrue(destination.all { it == 0.toByte() })
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
        output.close()
        expect(StorageError.DISCONNECTED) { vault.stat(file) }
        reopen()
        assertEquals(0L, vault.child(root, "pending")!!.size)
        expect(StorageError.NOT_FOUND) { vault.stat(file) }
    }

    @Test fun `one cancelled read stops its connection and allows a new operation to read`() = runBlocking {
        val file = seedFile(root, "private", "secret")
        val operation = OperationControl()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        store.beforeRead = {
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        store.onCancel = { release.countDown() }
        val done = async(operation + Dispatchers.IO) { runCatching { vault.openRead(file).use { it.read() } } }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        operation.cancel()
        assertTrue(done.await().exceptionOrNull() is CancellationException)
        store.beforeRead = null
        assertEquals("secret", vault.openRead(file).use { it.readBytes().decodeToString() })
    }

    @Test fun `selection deletion checks the generation and removes descendants in one publish`() = runBlocking {
        val folder = seedFolder(root, "photos")
        val file = seedFile(root, "another", "contents")
        val first = vault.deletionGeneration()
        seedFile(folder, "late", "new content")
        val items = listOf(vault.stat(folder), vault.stat(file))
        expect(StorageError.CONFLICT) { vault.deleteTreesChecked(items, first) }
        val saves = store.saves
        val request = OperationRequest(type = OperationType.DELETE, sources = listOf(file, folder), vaultConfirmed = true)
        val result = OperationEngine(ProviderRegistry(listOf(provider))).run(request)
        assertTrue(result.outcomes.toString(), result.successful)
        assertEquals(saves + 1, store.saves)
        reopen()
        assertTrue(vault.list(root).toList().flatten().isEmpty())
    }

    @Test fun `checked deletion rejects open writers replacements and nonempty directories`() = runBlocking {
        checkVaultDeletion(vault, root)
    }

    @Test fun `verified folder import keeps empty subfolders and does not stage plaintext`() = runBlocking {
        val folder = temp.newFolder("incoming")
        val source = LocalStorageProvider(listOf(LocalRoot("input", "Files", folder)), probe = PathProbe.OF_FILESYSTEM)
        folder.resolve("picked/empty").mkdirs()
        folder.resolve("picked/note").writeText("private")
        val original = requireNotNull(source.child(source.root("input"), "picked"))
        val engine = OperationEngine(ProviderRegistry(listOf(source, vault)))
        val request = OperationRequest(type = OperationType.MOVE, sources = listOf(original.ref), destination = root,
            vaultConfirmed = true, verify = true)
        val result = engine.run(request)
        assertTrue(result.outcomes.toString(), result.successful)
        assertFalse(folder.resolve("picked").exists())
        reopen()
        val parent = requireNotNull(vault.child(root, "picked"))
        assertTrue(vault.child(parent.ref, "empty")!!.directory)
        val entry = requireNotNull(vault.child(parent.ref, "note"))
        assertEquals("private", vault.openRead(entry.ref).use { it.readBytes().decodeToString() })
        assertTrue(store.objects.values.none { it.decodeToString().contains("private") })
    }

    @Test fun `a remote change after publishing a move retains the original`() = runBlocking {
        val folder = temp.newFolder("incoming")
        val source = LocalStorageProvider(listOf(LocalRoot("input", "Files", folder)), probe = PathProbe.OF_FILESYSTEM)
        val local = folder.resolve("note").apply { writeText("private") }
        val original = requireNotNull(source.child(source.root("input"), "note"))
        val engine = OperationEngine(ProviderRegistry(listOf(source, vault)))
        val request = OperationRequest(type = OperationType.MOVE, sources = listOf(original.ref), destination = root,
            vaultConfirmed = true)
        var changed = false
        val result = engine.run(request) { event ->
            if (!changed && event is OperationEvent.Journal && event.phase == JournalPhase.DELETING_SOURCE) {
                changed = true
                // Write through another client, outside Luna's in-memory StorageRun reservations.
                NativeLockbox(TestStore(objects = store.objects)).use { other ->
                    other.open("test password 123".encodeToByteArray(), false)
                    other.add("concurrent", 0L, byteArrayOf().inputStream())
                }
            }
        }
        assertTrue(changed)
        assertFalse(result.successful)
        assertEquals("private", local.readText())
    }

    @Test fun `an uncertain publication never triggers a second mutation and locks out stale reads`() = runBlocking {
        val file = seedFile(root, "secret", "private")
        val before = store.saves
        store.loseReply = true
        expect(StorageError.IO) { vault.rename(file, "changed") }
        expect(StorageError.DISCONNECTED) { vault.openRead(file) }
        assertEquals(before + 1, store.saves)
        reopen()
        assertTrue(vault.child(root, "changed") != null)
    }

    @Test fun `settings and opaque operation scope follow one vault between WebDAV and SMB`() = runBlocking {
        val fingerprint = vault.vaultSettingsId
        assertTrue(Regex("lockbox:[0-9a-f]{64}").matches(fingerprint))
        val folder = seedFolder(root, "photos")
        val old = seedFile(folder, "photo.png", "private")
        vault.lockAll()
        val share = Destination.RemoteVault("other account", VaultKind.LOCKBOX_SMB, "smb://nas.local/share/album/")
        store = TestStore(false, store.objects)
        vault = LockboxStorageProvider.open(store, "test password 123".encodeToByteArray(), false, "Other", share, temp.root)
        root = vault.roots().single().ref
        assertEquals(fingerprint, vault.vaultSettingsId)
        assertEquals(fingerprint, vault.concurrency(root).endpoint)
        assertEquals("nas.local", vault.concurrency(root).server)
        assertNotEquals(old.provider, root.provider)
        expect(StorageError.NOT_FOUND) { vault.stat(old) }
        val entry = requireNotNull(vault.child(requireNotNull(vault.child(root, "photos")).ref, "photo.png"))
        assertEquals("private", vault.openRead(entry.ref).use { it.readBytes().decodeToString() })
    }

    @Test fun `implicit directories from other clients retain data through moves and scoped deletion`() = runBlocking {
        vault.lockAll()
        NativeLockbox(TestStore(objects = store.objects)).use { other ->
            other.open("test password 123".encodeToByteArray(), false)
            other.add("art/sub/cat", 3, "cat".byteInputStream(), listOf("pet"))
            other.add("artists/dog", 3, "dog".byteInputStream(), listOf("pet"))
            other.add("artists/empty", 0, byteArrayOf().inputStream(), listOf("luna-directory:ordinary"))
        }
        reopen()
        val art = requireNotNull(vault.child(root, "art"))
        val sub = requireNotNull(vault.child(art.ref, "sub"))
        val published = vault.relocate(sub.ref, root, "cats")
        assertEquals(2, vault.searchTags("pet").size)
        vault.deleteTreesChecked(listOf(published), vault.deletionGeneration())
        reopen()
        assertEquals("artists/dog", vault.searchTags("pet").single().first)
        assertEquals("artists/empty", vault.searchTags("size:0").single().first)
    }

    @Test fun `stale tag edits cannot replace a newer edit or turn a file into a marker`() = runBlocking {
        val name = ".luna-directory-${java.util.UUID.randomUUID()}"
        val token = name.removePrefix(".luna-directory-")
        val file = seedFile(root, name, "")
        vault.setTags(file, listOf("new"), expected = emptyList())
        val before = store.saves
        expect(StorageError.CONFLICT) { vault.setTags(file, listOf("lost"), expected = emptyList()) }
        expect(StorageError.CONFLICT) { vault.setTags(file, List(2) { "luna-directory:$token" }) }
        assertEquals(before, store.saves)
        assertEquals(listOf("new"), vault.tags(file))
    }

    @Test fun `a suspended listing never delivers another batch of names after lock`() = runBlocking {
        withContext(StorageRun()) { repeat(130) { vault.create(root, "item-$it", false) } }
        var received = 0
        expect(StorageError.DISCONNECTED) {
            vault.list(root).collect {
                received++
                vault.lockAll()
            }
        }
        assertEquals(1, received)
    }

    @Test fun `untagged gallery results retain their media types without reading file content`() = runBlocking {
        seedFile(root, "sample.MKV", "123")
        seedFile(root, "sample.webp", "123")
        reopen(writable = false)
        store.beforeRead = { fail("Looking up the media type read the file") }
        val results = vault.browse("", maxTags = 0).files.associate { it.first to it.second.mimeType }
        assertTrue(results.getValue("sample.MKV").startsWith("video/"))
        assertTrue(results.getValue("sample.webp").startsWith("image/"))
    }

    @Test fun `catalog and related tags use only authenticated rows in this mount`() = runBlocking {
        val folder = seedFolder(root, "private-folder")
        seedFolder(folder, "empty")
        val one = seedFile(folder, "猫.png", "123")
        val two = seedFile(folder, "fox.png", "abcd")
        seedFile(root, "note", "")
        vault.setTags(one, listOf("animal", "pet:cat", "夜"))
        vault.setTags(two, listOf("animal", "draft"))
        reopen(writable = false)
        store.beforeRead = { fail("An in-memory query attempted a storage read") }
        val summary = vault.catalog()
        assertEquals("Test", summary.title)
        assertEquals(VaultKind.LOCKBOX_WEBDAV, summary.kind)
        assertEquals(1, summary.cipher)
        assertFalse(summary.writable)
        assertEquals(3, summary.fileCount)
        assertEquals(2, summary.folderCount)
        assertEquals(7L, summary.bytes)
        assertEquals(2, summary.taggedFileCount)
        assertEquals(mapOf("animal" to 2, "draft" to 1, "pet:cat" to 1, "夜" to 1), summary.tagCounts)

        val all = vault.browse("  ")
        assertEquals(summary.tagCounts, all.tagCounts)
        assertEquals(listOf("note", "private-folder/fox.png", "private-folder/猫.png"), all.files.map { it.first })
        assertFalse(all.toString().contains("private-folder"))
        assertFalse(summary.toString().contains("animal"))
        val related = vault.browse("(pet:cat | ext:png) -draft")
        assertEquals("private-folder/猫.png", related.files.single().first)
        assertEquals(mapOf("animal" to 1, "pet:cat" to 1, "夜" to 1), related.tagCounts)
        val range = vault.browse("animal", 2, 2)
        assertEquals("fox.png", range.files.single().second.name)
        assertEquals(mapOf("animal" to 1, "draft" to 1), range.tagCounts)
        assertEquals("猫.png", vault.browse("", 3).files.single().second.name)
        val untagged = vault.browse("", maxTags = 0)
        assertEquals("note", untagged.files.single().second.name)
        assertTrue(untagged.tagCounts.isEmpty())
        assertTrue(vault.browse("size:0", minTags = 1).tagCounts.isEmpty())
        assertTrue(vault.browse("size:0", minTags = 1).files.isEmpty())
        expect(StorageError.INVALID_NAME) { vault.browse("", minTags = -1) }
        expect(StorageError.INVALID_NAME) { vault.browse("", minTags = 3, maxTags = 2) }
        expect(StorageError.INVALID_NAME) { vault.browse("(") }
        vault.lockAll()
        expect(StorageError.DISCONNECTED) { vault.catalog() }
        expect(StorageError.DISCONNECTED) { vault.browse("") }
    }

    @Test fun `tag aggregation subtracts only the matching directory marker`() = runBlocking {
        seedFolder(root, "empty")
        val markerTag = NativeLockbox(TestStore(false, store.objects)).use { reader ->
            reader.open("test password 123".encodeToByteArray(), false)
            reader.tags(reader.files().single().path).single()
        }
        val ref = seedFile(root, "legitimate", "")
        vault.setTags(ref, listOf(markerTag))
        val summary = vault.catalog()
        assertEquals(1, summary.fileCount)
        assertEquals(1, summary.folderCount)
        assertEquals(1, summary.taggedFileCount)
        assertEquals(mapOf(markerTag to 1), summary.tagCounts)
        val filtered = vault.browse("tag:$markerTag")
        assertEquals(ref, filtered.files.single().second.ref)
        assertEquals(summary.tagCounts, filtered.tagCounts)
        assertEquals(summary.tagCounts, vault.browse("").tagCounts)
    }

    @Test fun `catalog version follows edits and unpublished reservations never appear`() = runBlocking {
        val version = vault.catalogVersion
        var previous = version.value
        fun changed() {
            assertTrue(version.value > previous)
            previous = version.value
        }
        val item = withContext(StorageRun()) { vault.create(root, "reserved", false) }
        changed()
        assertTrue(vault.browse("").files.isEmpty())
        assertEquals(0, vault.catalog().fileCount)
        vault.openWrite(item.ref).use { it.write(42) }
        changed()
        vault.setTags(item.ref, listOf("new"))
        changed()
        expect(StorageError.CONFLICT) { vault.setTags(item.ref, emptyList(), expected = emptyList()) }
        assertEquals(previous, version.value)
        val moved = vault.rename(item.ref, "moved")
        changed()
        assertEquals("moved", vault.browse("new").files.single().first)
        vault.delete(moved.ref)
        changed()
        assertTrue(vault.catalog().tagCounts.isEmpty())
    }
}
