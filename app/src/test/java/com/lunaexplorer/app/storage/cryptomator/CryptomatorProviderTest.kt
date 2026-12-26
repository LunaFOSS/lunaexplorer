package com.lunaexplorer.app.storage.cryptomator

import com.lunaexplorer.app.storage.FileVaultPasswords
import com.lunaexplorer.app.storage.MemoryVaultKeys
import com.lunaexplorer.core.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CryptomatorProviderTest : StorageProviderContract() {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var mounted: CryptomatorStorageProvider
    private lateinit var backing: File
    override val provider: StorageProvider get() = mounted
    override suspend fun freshRoot() = mounted.roots().single().ref

    @Before fun prepare() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        backing = temp.newFolder()
        mounted = CryptomatorStorageProvider.open(LocalCryptomatorStore(backing), password(), true, "Vault", backing)
    }

    private fun password() = "test passphrase".encodeToByteArray()

    @Test fun `revocation while reading clears only the returned plaintext in a caller buffer`() = runBlocking {
        val item = mounted.create(freshRoot(), "file", false)
        mounted.openWrite(item.ref).use { it.write(byteArrayOf(4, 5)) }
        mounted.openRead(item.ref).use { input ->
            val bytes = ByteArray(5) { 1 }
            mounted.accessAllowed = { bytes[1] == 1.toByte() }
            assertThrows(StorageException::class.java) { input.read(bytes, 1, 3) }
            assertArrayEquals(byteArrayOf(1, 0, 0, 1, 1), bytes)
        }
    }

    @Test fun `locking from cancelled work still revokes open readers and writers`() = runBlocking {
        val item = mounted.create(freshRoot(), "file", false)
        mounted.openWrite(item.ref).use { it.write(1) }
        val reader = mounted.openRead(item.ref)
        val writer = mounted.openWrite(mounted.create(freshRoot(), "new", false).ref)
        try {
            async {
                cancel()
                mounted.lockAll()
            }.join()
            assertFalse(mounted.acceptsOperations)
            assertThrows(IOException::class.java) { reader.read() }
            assertThrows(IOException::class.java) { writer.write(2) }
            Unit
        } finally {
            reader.close()
            (writer as AbortableOutput).abort()
        }
    }

    @Test fun `a cancelled reader close cannot strand other ciphertext writers during lock`() = runBlocking {
        mounted.lockAll()
        val disk = LocalCryptomatorStore(backing)
        val store = object : CryptomatorStore by disk {
            var cancelClose = false
            override fun read(path: String, offset: Long, length: Long?, expectedVersion: String?): java.io.InputStream {
                val input = disk.read(path, offset, length, expectedVersion)
                if (!cancelClose) return input
                return object : java.io.FilterInputStream(input) {
                    override fun close() { super.close(); throw java.util.concurrent.CancellationException() }
                }
            }
        }
        mounted = CryptomatorStorageProvider.open(store, password(), false, "Vault", backing)
        val parent = freshRoot()
        val item = mounted.create(parent, "existing", false)
        mounted.openWrite(item.ref).use { it.write(1) }
        val writers = List(2) { i -> mounted.openWrite(mounted.create(parent, "new$i", false).ref) }
        store.cancelClose = true
        mounted.openRead(item.ref)
        assertTrue(backing.walk().any { it.name.endsWith(".partial") })
        val failure = runCatching { mounted.lockAll() }.exceptionOrNull()
        assertTrue(failure is java.util.concurrent.CancellationException)
        assertFalse(backing.walk().any { it.name.endsWith(".partial") })
        writers.forEach { output -> assertThrows(IOException::class.java) { output.write(2) } }
    }

    @Test fun `cancelled and failed writers discard buffered bytes and release their reservations`() = runBlocking {
        val folder = mounted.create(freshRoot(), "folder", true)
        val source = mounted.create(folder.ref, "partial", false)
        val control = OperationControl()
        withContext(control) {
            val output = mounted.openWrite(source.ref)
            output.write(1)
            control.cancel()
            assertThrows(java.util.concurrent.CancellationException::class.java) { output.close() }
            output.close()
        }
        val failed = mounted.create(folder.ref, "failed", false)
        try {
            mounted.openWrite(failed.ref).useForWrite { output ->
                output.write(ByteArray(65536) { 7 })
                throw IOException("source failed")
            }
        } catch (_: IOException) { }
        assertEquals(0L, mounted.stat(source.ref).size)
        assertEquals(0L, mounted.stat(failed.ref).size)
        assertEquals("renamed", mounted.rename(folder.ref, "renamed").name)
    }

    @Test fun `independent encrypted uploads overlap but the parent stays reserved until both finish`() = runBlocking {
        mounted.lockAll()
        val disk = LocalCryptomatorStore(backing)
        val closing = CountDownLatch(2)
        val release = CountDownLatch(1)
        val store = object : CryptomatorStore by disk {
            override fun writeCreated(path: String, expectedVersion: String?, initialCiphertext: ByteArray): VaultOutputStream {
                val output = disk.writeCreated(path, expectedVersion, initialCiphertext)
                return object : VaultOutputStream() {
                    override fun write(b: Int) = output.write(b)
                    override fun abort() = output.abort()
                    override fun close() {
                        closing.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        output.close()
                    }
                }
            }
        }
        mounted = CryptomatorStorageProvider.open(store, password(), false, "Vault", backing)
        val parent = mounted.create(freshRoot(), "folder", true)
        val files = List(2) { mounted.create(parent.ref, "file$it", false) }
        val jobs = files.mapIndexed { index, entry ->
            async(Dispatchers.IO) { mounted.openWrite(entry.ref).use { it.write(index) } }
        }
        try {
            assertTrue(closing.await(5, TimeUnit.SECONDS))
            expect(StorageError.CONFLICT) { mounted.rename(parent.ref, "renamed") }
            expect(StorageError.CONFLICT) { mounted.delete(files.first().ref) }
        } finally { release.countDown() }
        jobs.forEach { it.await() }
        files.forEachIndexed { index, file -> assertEquals(index, mounted.openRead(file.ref).use { it.read() }) }
        assertEquals("renamed", mounted.rename(parent.ref, "renamed").name)
    }

    @Test fun `cancelling a parallel folder transfer clears staging without locking the vault`() = runBlocking {
        val source = mounted.create(freshRoot(), "source", true)
        repeat(3) { index ->
            val file = mounted.create(source.ref, "file$index", false)
            mounted.openWrite(file.ref).use { it.write(index) }
        }
        mounted.lockAll()
        val disk = LocalCryptomatorStore(backing)
        val uploading = CountDownLatch(2)
        val store = object : CryptomatorStore by disk {
            override fun writeCreated(path: String, expectedVersion: String?, initialCiphertext: ByteArray): VaultOutputStream {
                val output = disk.writeCreated(path, expectedVersion, initialCiphertext)
                return object : VaultOutputStream() {
                    override fun write(b: Int) = output.write(b)
                    override fun abort() = output.abort()
                    override fun close() {
                        val stop = CountDownLatch(1)
                        requireNotNull(OperationControl.current).onCancel(stop::countDown).use {
                            uploading.countDown()
                            check(stop.await(10, TimeUnit.SECONDS))
                            throw IOException("Upload stopped")
                        }
                    }
                }
            }
        }
        mounted = CryptomatorStorageProvider.open(store, password(), false, "Vault", backing)
        val registry = ProviderRegistry(listOf(mounted))
        val control = OperationControl(registry)
        val root = freshRoot()
        val folder = requireNotNull(mounted.child(root, "source"))
        val destination = mounted.create(root, "destination", true)
        val transfer = async(Dispatchers.IO + control) {
            OperationEngine(registry).run(OperationRequest(type = OperationType.COPY, sources = listOf(folder.ref),
                destination = destination.ref, vaultConfirmed = true))
        }
        try { assertTrue(uploading.await(5, TimeUnit.SECONDS)) } finally { control.cancel() }
        assertTrue(runCatching { transfer.await() }.exceptionOrNull() is java.util.concurrent.CancellationException)
        assertTrue(mounted.list(destination.ref).toList().flatten().isEmpty())
        repeat(3) { index ->
            val file = requireNotNull(mounted.child(folder.ref, "file$index"))
            assertEquals(index, mounted.openRead(file.ref).use { it.read() })
        }
    }

    @Test fun `checked leaf deletes overlap while another operation cannot replace their folder`() = runBlocking {
        mounted.lockAll()
        val disk = LocalCryptomatorStore(backing)
        val deleting = CountDownLatch(2)
        val release = CountDownLatch(1)
        val store = object : CryptomatorStore by disk {
            override fun delete(path: String, directory: Boolean, expectedVersion: String?) {
                deleting.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                disk.delete(path, directory, expectedVersion)
            }
        }
        mounted = CryptomatorStorageProvider.open(store, password(), false, "Vault", backing)
        val parent = mounted.create(freshRoot(), "folder", true)
        val files = List(2) { mounted.create(parent.ref, "file$it", false) }
        mounted.withDeletionScope {
            val targets = files.map { mounted.statForDeletion(it.ref) }
            kotlinx.coroutines.coroutineScope {
                val jobs = targets.map { entry -> async(Dispatchers.IO) { mounted.deleteChecked(entry) } }
                try {
                    assertTrue(deleting.await(5, TimeUnit.SECONDS))
                    expect(StorageError.CONFLICT) { mounted.rename(parent.ref, "renamed") }
                    expect(StorageError.CONFLICT) { mounted.delete(files.first().ref) }
                } finally { release.countDown() }
                jobs.forEach { it.await() }
            }
        }
        assertTrue(mounted.list(parent.ref).toList().flatten().isEmpty())
        mounted.delete(parent.ref)
    }

    @Test fun `folder deletion reports scan batches before any removal`() = runBlocking {
        val folder = mounted.create(freshRoot(), "folder", true)
        repeat(40) { mounted.create(folder.ref, "item$it", false) }
        val scanned = mutableListOf<Int>()
        val deleted = mutableListOf<OperationCounts>()
        val result = OperationEngine(ProviderRegistry(listOf(mounted))).run(
            OperationRequest(type = OperationType.DELETE, sources = listOf(folder.ref), vaultConfirmed = true)
        ) { event ->
            if (event is OperationEvent.Progress && event.phase == ProgressPhase.SCANNING) {
                assertTrue(deleted.isEmpty())
                scanned += requireNotNull(event.counts).completed
            }
            if (event is OperationEvent.SourceChanged) deleted += requireNotNull(event.counts)
        }
        assertTrue(result.outcomes.toString(), result.successful)
        assertTrue(scanned.toString(), scanned.any { it in 2..40 })
        assertEquals((1..41).map { OperationCounts(it, 41) }, deleted)
    }

    @Test fun `a replaced directory marker cannot redirect an approved delete to another tree`() = runBlocking {
        val folder = mounted.create(freshRoot(), "selected", true)
        val marker = backing.walk().single { it.name == "dir.c9r" }
        val original = marker.readBytes()
        val other = mounted.create(freshRoot(), "other", true)
        val replacement = backing.walk().single { it.name == "dir.c9r" && it != marker }.readBytes()
        mounted.create(other.ref, "untouched", false)
        val result = OperationEngine(ProviderRegistry(listOf(mounted))).run(
            OperationRequest(type = OperationType.DELETE, sources = listOf(folder.ref), vaultConfirmed = true)
        ) { event ->
            if (event is OperationEvent.Journal && event.source == folder.ref) {
                marker.writeBytes(replacement)
                // A concurrent browser refresh must not replace the operation's original identity.
                mounted.stat(folder.ref)
            }
        }
        assertEquals(StorageError.CONFLICT, result.outcomes.last().error)
        assertNotNull(mounted.child(other.ref, "untouched"))
        marker.writeBytes(original)
        assertTrue(mounted.stat(folder.ref).directory)
    }

    @Test fun `a weakly versioned file is kept if its containing folder changes during deletion`() = runBlocking {
        mounted.lockAll()
        val disk = LocalCryptomatorStore(backing)
        val store = object : CryptomatorStore by disk {
            override fun stat(path: String) = disk.stat(path)?.copy(version = null, modified = null)
        }
        mounted = CryptomatorStorageProvider.open(store, password(), false, "Vault", backing)
        val folder = mounted.create(freshRoot(), "selected", true)
        val marker = backing.walk().single { it.name == "dir.c9r" }
        val file = mounted.create(folder.ref, "photo", false)
        val other = mounted.create(freshRoot(), "other", true)
        val replacement = backing.walk().single { it.name == "dir.c9r" && it != marker }.readBytes()
        mounted.create(other.ref, "photo", false)
        val result = OperationEngine(ProviderRegistry(listOf(mounted))).run(
            OperationRequest(type = OperationType.DELETE, sources = listOf(file.ref), vaultConfirmed = true)
        ) { event ->
            if (event is OperationEvent.Journal && event.source == file.ref) marker.writeBytes(replacement)
        }
        assertEquals(StorageError.CONFLICT, result.outcomes.last().error)
        assertNotNull(mounted.child(other.ref, "photo"))
    }

    @Test fun `a nested unexpected backing entry blocks the entire selected tree before deletion`() = runBlocking {
        val folder = mounted.create(freshRoot(), "folder", true)
        val sibling = mounted.create(folder.ref, "sibling", false)
        val child = mounted.create(folder.ref, "child", true)
        val nested = mounted.create(child.ref, "nested", false)
        val extras = backing.walk().filter { it.name == "dir.c9r" }.map { File(it.parentFile, "unknown") }.toList()
        val wrapper = extras.single { it.parentFile!!.parentFile!!.listFiles()!!.any { f -> f.isFile && f.name != "dirid.c9r" } }
        wrapper.writeText("unknown")
        val result = OperationEngine(ProviderRegistry(listOf(mounted))).run(
            OperationRequest(type = OperationType.DELETE, sources = listOf(folder.ref), vaultConfirmed = true)
        ) { assertFalse(it is OperationEvent.Journal) }
        assertEquals(StorageFailureDetail.Delete.UNEXPECTED_WRAPPER, result.outcomes.last().detail)
        assertEquals(sibling.ref, mounted.stat(sibling.ref).ref)
        assertEquals(nested.ref, mounted.stat(nested.ref).ref)
        assertTrue(wrapper.exists())
    }

    @Test fun `opening a newly created file retains its original ciphertext when its weak version becomes strong`() = runBlocking {
        mounted.lockAll()
        val disk = LocalCryptomatorStore(backing)
        val store = object : CryptomatorStore by disk {
            var weak = true
            override fun stat(path: String) = disk.stat(path)?.let { if (weak) it.copy(version = null) else it }
            override fun writeCreated(path: String, expectedVersion: String?, initialCiphertext: ByteArray): VaultOutputStream {
                assertNull(expectedVersion)
                assertArrayEquals(disk.read(path).use { it.readBytes() }, initialCiphertext)
                return disk.write(path, true, requireNotNull(disk.stat(path)).version)
            }
        }
        mounted = CryptomatorStorageProvider.open(store, password(), false, "Vault", null)
        val file = mounted.create(freshRoot(), "upload", false)
        store.weak = false
        mounted.openWrite(file.ref).use { it.write(42) }
        assertEquals(42, mounted.openRead(file.ref).use { it.read() })
    }

    @Test fun `incomplete ciphertext entries stay visible without blocking their siblings or allowing mutations`() = runBlocking {
        val root = freshRoot()
        val folder = mounted.create(root, ".luna-directory.partial", true)
        val marker = backing.walk().single { it.name == "dir.c9r" }
        val stable = mounted.create(root, "intact", false)
        mounted.openWrite(stable.ref).use { it.write(47) }
        val before = backing.walk().toSet()
        val file = mounted.create(root, ".luna-file.partial", false)
        val ciphertext = (backing.walk().toSet() - before).single()
        ciphertext.writeBytes(byteArrayOf())
        assertTrue(marker.delete())
        mounted.lockAll()

        for (remote in listOf(false, true)) {
            mounted = CryptomatorStorageProvider.open(LocalCryptomatorStore(backing), password(), false, "Vault", backing.takeUnless { remote })
            val parent = freshRoot()
            val listed = mounted.list(parent).toList().flatten().associateBy { it.name }
            assertEquals(setOf(stable.name, folder.name, file.name), listed.keys)
            assertEquals(47, mounted.openRead(listed.getValue(stable.name).ref).use { it.read() })
            for (incomplete in listOf(folder, file)) {
                val row = listed.getValue(incomplete.name)
                assertTrue(row.capabilities.isEmpty())
                expect(StorageError.IO) { mounted.delete(row.ref) }
                expect(StorageError.IO) { mounted.child(parent, row.name) }
            }
            expect(StorageError.IO) { mounted.list(listed.getValue(folder.name).ref).toList() }
            expect(StorageError.IO) { mounted.list(parent, complete = true).toList() }
            assertTrue(marker.parentFile!!.isDirectory)
            assertTrue(ciphertext.exists())
            mounted.lockAll()
        }
    }

    @Test fun `changing a remembered name updates the mounted root without changing its reference`() = runBlocking {
        val root = freshRoot()
        mounted.rememberedTitle = " Personal vault "
        assertEquals(root, freshRoot())
        assertEquals(" Personal vault ", mounted.roots().single().title)
        assertEquals(" Personal vault ", mounted.stat(root).name)
        mounted.rememberedTitle = null
        assertEquals("Vault", mounted.stat(root).name)
    }

    @Test fun `the first page of remote folders arrives before the remaining wrappers are read`() = runBlocking {
        val root = freshRoot()
        repeat(24) { mounted.create(root, "folder-$it", true) }
        mounted.lockAll()
        val disk = LocalCryptomatorStore(backing)
        val wrappers = java.util.concurrent.atomic.AtomicInteger()
        val firstPage = CountDownLatch(1)
        val store = object : CryptomatorStore by disk {
            override fun list(path: String): List<CipherEntry> {
                if (path.endsWith(".c9r") && wrappers.incrementAndGet() > 16) {
                    check(firstPage.await(5, TimeUnit.SECONDS))
                }
                return disk.list(path)
            }
        }
        mounted = CryptomatorStorageProvider.open(store, password(), false, "Vault", null)
        val first = mounted.list(freshRoot()).onEach { firstPage.countDown() }.first()
        assertTrue(first.size in 1 until 24)
    }

    @Test fun `one slow preview does not block another file's authenticated read`() = runBlocking {
        val root = freshRoot()
        for (name in listOf("a", "b")) {
            val file = mounted.create(root, name, false)
            mounted.openWrite(file.ref).use { it.write(42) }
        }
        mounted.lockAll()
        val disk = LocalCryptomatorStore(backing)
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        val store = object : CryptomatorStore by disk {
            override fun read(path: String, offset: Long, length: Long?, expectedVersion: String?): java.io.InputStream {
                if (length != null) {
                    started.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                }
                return disk.read(path, offset, length, expectedVersion)
            }
        }
        mounted = CryptomatorStorageProvider.open(store, password(), false, "Vault", null)
        val readers = mounted.list(freshRoot()).toList().flatten().map { entry ->
            requireNotNull(mounted.openChannel(entry.ref, ReadBudget(1024)))
        }
        val jobs = readers.map { channel -> async(Dispatchers.IO) {
            channel.use {
                val first = java.nio.ByteBuffer.allocate(1)
                assertEquals(1, it.read(first))
                assertEquals(42, first.get(0).toInt())
            }
        } }
        try { assertTrue(started.await(5, TimeUnit.SECONDS)) } finally { release.countDown() }
        jobs.forEach { it.await() }
    }

    @Test fun `a whole image reserves the ciphertext once and refuses an insufficient allowance before downloading`() = runBlocking {
        val payload = ByteArray(512 * 1024) { (it / 16381).toByte() }
        val file = mounted.create(freshRoot(), "picture.jpg", false)
        mounted.openWrite(file.ref).use { it.write(payload) }
        mounted.lockAll()
        val disk = LocalCryptomatorStore(backing)
        val reads = mutableListOf<Long>()
        val store = object : CryptomatorStore by disk {
            override fun readWhole(path: String, size: Long, expectedVersion: String?) =
                disk.readWhole(path, size, expectedVersion).also { reads += size }
        }
        mounted = CryptomatorStorageProvider.open(store, password(), false, "Vault", null)
        val selected = mounted.list(freshRoot()).toList().flatten().single()
        mounted.openRead(selected.ref, ReadBudget.wholeFile(payload.size.toLong())).use { input ->
            assertThrows(ReadBudgetExceeded::class.java) { input.read() }
        }
        assertTrue(reads.isEmpty())
        val budget = ReadBudget.wholeFile(600_000)
        assertArrayEquals(payload, mounted.openRead(selected.ref, budget).use { it.readBytes() })
        assertTrue(reads.single() > payload.size)
        assertEquals(reads.single(), budget.bytesRead)
    }

    @Test fun `preview reads group sequential ciphertext and seek within a chunk without another request`() = runBlocking {
        val root = freshRoot()
        val payload = ByteArray(512 * 1024) { (it / 16381).toByte() }
        val file = mounted.create(root, "clip", false)
        mounted.openWrite(file.ref).use { it.write(payload) }
        mounted.lockAll()
        val disk = LocalCryptomatorStore(backing)
        val reads = mutableListOf<Pair<Long, Long?>>()
        val store = object : CryptomatorStore by disk {
            override fun read(path: String, offset: Long, length: Long?, expectedVersion: String?) =
                disk.read(path, offset, length, expectedVersion).also { reads += offset to length }
        }
        mounted = CryptomatorStorageProvider.open(store, password(), false, "Vault", null)
        val selected = mounted.list(freshRoot()).toList().flatten().single()
        reads.clear()
        val budget = ReadBudget(600_000)
        requireNotNull(mounted.openChannel(selected.ref, budget)).use { channel ->
            val one = java.nio.ByteBuffer.allocate(1)
            assertEquals(1, channel.read(one))
            channel.position(2711)
            one.clear()
            assertEquals(1, channel.read(one))
            assertEquals(1, reads.size)
            channel.position(0)
            val all = java.nio.ByteBuffer.allocate(payload.size)
            while (all.hasRemaining()) assertTrue(channel.read(all) > 0)
            assertArrayEquals(payload, all.array())
            assertTrue("Ciphertext reads: $reads", reads.size <= 6)
            assertEquals(reads.sumOf { requireNotNull(it.second) }, budget.bytesRead)
        }
    }

    @Test fun `browsing remote folders defers their IDs until traversal and still detects cycles`() = runBlocking {
        val root = freshRoot()
        val parent = mounted.create(root, "parent", true)
        mounted.create(parent.ref, "inside", true)
        val sibling = mounted.create(root, "sibling", true)
        mounted.create(sibling.ref, "inside", true)
        mounted.lockAll()
        val disk = LocalCryptomatorStore(backing)
        val ids = mutableListOf<String>()
        val store = object : CryptomatorStore by disk {
            override fun read(path: String, offset: Long, length: Long?, expectedVersion: String?) =
                disk.read(path, offset, length, expectedVersion).also { if (path.endsWith("/dir.c9r")) ids += path }
        }
        mounted = CryptomatorStorageProvider.open(store, password(), false, "Vault", null)
        val folders = mounted.list(freshRoot()).toList().flatten()
        assertEquals(setOf("parent", "sibling"), folders.map { it.name }.toSet())
        assertTrue(folders.all { it.directory })
        assertEquals(emptyList<String>(), ids)
        val inside = mounted.list(folders.first().ref).toList().flatten().single()
        assertEquals("inside", inside.name)
        assertEquals(1, ids.size)
        mounted.list(inside.ref, complete = true).toList()
        val changed = backing.resolve(ids.last())
        changed.writeText(backing.resolve(ids.first()).readText())
        expect(StorageError.IO) { mounted.list(inside.ref).toList() }
    }

    @After fun finish() {
        if (::mounted.isInitialized) runBlocking { mounted.lockAll() }
    }

    @Test fun `a handle opened for sharing cannot read the replacement at the same name`() = runBlocking {
        val parent = freshRoot()
        val selected = mounted.create(parent, "shared.txt", false)
        mounted.openWrite(selected.ref).use { it.write("old".encodeToByteArray()) }
        val firstRead = requireNotNull(mounted.openChannel(selected.ref))
        val seek = requireNotNull(mounted.openChannel(selected.ref))
        try {
            seek.read(java.nio.ByteBuffer.allocate(1))
            val replacement = mounted.create(parent, ".stage", false)
            mounted.openWrite(replacement.ref).use { it.write("new".encodeToByteArray()) }
            mounted.commit(replacement.ref, parent, selected.name, mounted.stat(selected.ref))
            for (channel in listOf(firstRead, seek)) {
                channel.position(0)
                val bytes = java.nio.ByteBuffer.allocate(3)
                try {
                    channel.read(bytes)
                    assertEquals("old", bytes.array().decodeToString())
                } catch (_: IOException) {
                    assertEquals(0, bytes.position())
                }
            }
        } finally { firstRead.close(); seek.close() }
    }

    @Test fun `locking revokes buffered reads and aborts an unpublished writer`() = runBlocking {
        val root = freshRoot()
        val first = mounted.create(root, "private name", false)
        val secret = "sensitive data inside".encodeToByteArray()
        mounted.openWrite(first.ref).use { it.write(secret) }
        val reader = mounted.openRead(first.ref)
        assertEquals(secret[0].toInt(), reader.read())
        val second = mounted.create(root, "unfinished", false)
        val writer = mounted.openWrite(second.ref)
        writer.write(secret)
        mounted.lockAll()
        assertThrows(IOException::class.java) { reader.read() }
        assertThrows(IOException::class.java) { writer.write(1) }
        reader.close()
        writer.close()
        assertTrue(first.ref.isVaultEntry)
        assertFalse(first.ref.key.contains(first.name))
        assertFalse(backing.walk().any { it.name.contains(first.name) ||
            (it.isFile && it.readBytes().decodeToString().contains(secret.decodeToString())) })
        mounted = CryptomatorStorageProvider.open(LocalCryptomatorStore(backing), password(), false, "Vault", backing)
        val reopened = freshRoot()
        assertArrayEquals(secret, mounted.openRead(mounted.child(reopened, first.name)!!.ref).use { it.readBytes() })
        assertEquals(0L, mounted.child(reopened, second.name)!!.size)
    }

    @Test fun `password export and unlock are bound to both Cryptomator configuration files`() = runBlocking {
        val keys = MemoryVaultKeys()
        val records = FileVaultPasswords(temp.newFolder(), keys)
        records.save(backing, mounted.passwordConfig(), password())
        val portable = records.exportCredentials().single()
        assertEquals("cryptomator", portable.format)
        val imported = FileVaultPasswords(temp.newFolder(), MemoryVaultKeys())
        imported.importCredentials(listOf(portable))
        assertArrayEquals(password(), imported.read(backing).password)
        for (name in listOf(KEY_FILE, VAULT_FILE)) {
            val file = backing.resolve(name)
            val original = file.readBytes()
            file.appendText(" ")
            assertThrows(IOException::class.java) { imported.read(backing) }
            file.writeBytes(original)
        }
    }

    @Test fun `a ciphertext directory symlink cannot redirect vault access outside its backing folder`() {
        val outside = temp.newFolder()
        val directory = backing.resolve("d").toPath()
        Files.move(directory, backing.resolve("original").toPath())
        Files.createSymbolicLink(directory, outside.toPath())
        assertThrows(IOException::class.java) { runBlocking { mounted.create(freshRoot(), "file", false) } }
        assertTrue(outside.list()!!.isEmpty())
    }

    @Test fun `a remote directory ID move and destructive replacement complete inside shielded mutations`() = runBlocking {
        mounted.lockAll()
        val disk = LocalCryptomatorStore(backing)
        val store = object : CryptomatorStore by disk {
            override val movableDirectories = false
            var shielded = false
            var moved = false
            var replaced = false
            override fun <T> finishMutation(committed: Boolean, action: () -> T): T {
                val previous = shielded
                shielded = true
                try { return action() } finally { shielded = previous }
            }
            override fun move(from: String, to: String, directory: Boolean) {
                if (from.endsWith("/dir.c9r")) moved = shielded
                disk.move(from, to, directory)
            }
            override fun write(path: String, replace: Boolean, expectedVersion: String?): VaultOutputStream {
                val output = disk.write(path, replace, expectedVersion)
                return object : VaultOutputStream() {
                    override fun write(b: Int) = output.write(b)
                    override fun abort() = output.abort()
                    override fun close() {
                        if (replace) replaced = shielded
                        output.close()
                    }
                }
            }
        }
        mounted = CryptomatorStorageProvider.open(store, password(), false, "Vault", backing)
        val parent = freshRoot()
        val folder = mounted.create(parent, "album", true)
        mounted.rename(folder.ref, "renamed")
        assertTrue(store.moved)
        val original = mounted.create(parent, "original", false)
        val stage = mounted.create(parent, "stage", false)
        mounted.openWrite(stage.ref).use { it.write(1) }
        mounted.commit(stage.ref, parent, original.name, mounted.stat(original.ref))
        assertTrue(store.replaced)
    }

    @Test fun `cancelling during an atomic replacement keeps the original and does not start further deletion`() = runBlocking {
        mounted.lockAll()
        val disk = LocalCryptomatorStore(backing)
        val control = OperationControl()
        val store = object : CryptomatorStore by disk {
            var interrupt = false
            override fun read(path: String, offset: Long, length: Long?, expectedVersion: String?) =
                disk.read(path, offset, length, expectedVersion).also { if (interrupt) control.cancel() }
        }
        mounted = CryptomatorStorageProvider.open(store, password(), false, "Vault", backing)
        val parent = freshRoot()
        val target = mounted.create(parent, "existing", false)
        mounted.openWrite(target.ref).use { it.write(1) }
        val staged = mounted.create(parent, ".luna-stage.partial", false)
        mounted.openWrite(staged.ref).use { it.write(ByteArray(256 * 1024) { 2 }) }
        val previous = mounted.stat(target.ref)
        val entry = mounted.statForDeletion(staged.ref)
        store.interrupt = true
        withContext(control) {
            val replacement = runCatching { mounted.commit(staged.ref, parent, target.name, previous) }
            assertTrue(replacement.exceptionOrNull() is java.util.concurrent.CancellationException)
            val removal = runCatching { mounted.deleteChecked(entry) }
            assertTrue(removal.exceptionOrNull() is java.util.concurrent.CancellationException)
        }
        store.interrupt = false
        assertEquals(1, mounted.openRead(target.ref).use { it.read() })
        assertEquals(2, mounted.openRead(staged.ref).use { it.read() })
    }

    @Test fun `a rejected recoverable replacement restores the previous file and keeps its stage`() = runBlocking {
        mounted.lockAll()
        val disk = LocalCryptomatorStore(backing)
        val store = object : CryptomatorStore by disk {
            override val atomicReplace = false
            var rejectedPath: String? = null
            override fun move(from: String, to: String, directory: Boolean) {
                if (rejectedPath == to) {
                    rejectedPath = null
                    throw StorageException(StorageError.NO_SPACE, "Publication refused")
                }
                disk.move(from, to, directory)
            }
        }
        mounted = CryptomatorStorageProvider.open(store, password(), false, "Vault", backing)
        val parent = freshRoot()
        val target = mounted.create(parent, "existing", false)
        mounted.openWrite(target.ref).use { it.write(1) }
        val destination = backing.walk().single { it.extension == "c9r" && it.name != "dirid.c9r" }
        store.rejectedPath = destination.relativeTo(backing).invariantSeparatorsPath
        val staged = mounted.create(parent, ".luna-stage.partial", false)
        mounted.openWrite(staged.ref).use { it.write(2) }
        expect(StorageError.NO_SPACE) { mounted.commit(staged.ref, parent, target.name, mounted.stat(target.ref)) }
        assertEquals(1, mounted.openRead(target.ref).use { it.read() })
        assertEquals(2, mounted.openRead(staged.ref).use { it.read() })
        assertEquals(2, mounted.list(parent).toList().flatten().size)
    }

    @Test fun `replacing a staged file works across shortened and regular names`() = runBlocking {
        val root = freshRoot()
        val target = mounted.create(root, "long".repeat(55), false)
        mounted.openWrite(target.ref).use { it.write(1) }
        val staged = mounted.create(root, ".luna-stage.partial", false)
        mounted.openWrite(staged.ref).use { it.write(byteArrayOf(2, 3)) }
        val seen = mounted.stat(target.ref)
        val published = mounted.commit(staged.ref, root, seen.name, seen)
        assertArrayEquals(byteArrayOf(2, 3), mounted.openRead(published.ref).use { it.readBytes() })
        assertNull(mounted.child(root, staged.name))
    }
}
