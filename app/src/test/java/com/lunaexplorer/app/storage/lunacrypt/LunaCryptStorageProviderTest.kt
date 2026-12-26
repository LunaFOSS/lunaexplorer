package com.lunaexplorer.app.storage.lunacrypt

import com.lunaexplorer.app.storage.LocalRoot
import com.lunaexplorer.app.storage.LocalStorageProvider
import com.lunaexplorer.app.storage.PathProbe
import com.lunaexplorer.app.storage.checkVaultDeletion
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationEngine
import com.lunaexplorer.core.OperationControl
import com.lunaexplorer.core.OperationEvent
import com.lunaexplorer.core.ExpectedOperationSource
import com.lunaexplorer.core.JournalPhase
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.StorageProviderContract
import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LunaCryptStorageProviderTest : StorageProviderContract() {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var mounted: LunaCryptStorageProvider
    override val provider: StorageProvider get() = mounted
    private lateinit var backing: File
    private lateinit var scratch: File
    private lateinit var root: NodeRef

    @Before fun prepare() = runBlocking {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        backing = temp.root.resolve("container.luna")
        scratch = temp.newFolder("vault-stage")
        mounted = open(4L * 1024 * 1024)
        root = provider.roots().single().ref
    }

    @After fun finish() = runBlocking {
        if (::mounted.isInitialized) mounted.lockAll()
    }

    override suspend fun freshRoot(): NodeRef = provider.create(root, "work", directory = true).ref

    @Test fun `a lock during metadata lookup or writer open cannot deliver a late result`() = runBlocking {
        val file = provider.create(root, "private", false)
        var calls = 0
        mounted.accessAllowed = { ++calls < 2 }
        try { expect(StorageError.DISCONNECTED) { provider.stat(file.ref) } }
        finally { mounted.accessAllowed = { true } }
        calls = 0
        mounted.accessAllowed = { ++calls < 3 }
        try { expect(StorageError.DISCONNECTED) { provider.openWrite(file.ref) } }
        finally { mounted.accessAllowed = { true } }
        assertTrue(scratch.listFiles().orEmpty().isEmpty())
        mounted.deleteChecked(file)
    }

    private fun deletion(vararg refs: NodeRef) = OperationRequest(type = OperationType.DELETE,
        sources = refs.toList(), vaultConfirmed = true)

    @Test fun `a confirmed selection including nested Unicode paths commits one catalog generation`() = runBlocking {
        val engine = OperationEngine(ProviderRegistry(listOf(provider)))
        val folder = provider.create(root, "日本語 🌓", true).ref
        val deeper = provider.create(folder, "inner", true).ref
        val nested = write(deeper, "photo", byteArrayOf(9))
        val separate = write(root, "separate", byteArrayOf(2))
        val retained = write(root, "separate copy", byteArrayOf(3))
        val generation = mounted.deletionGeneration()
        val events = mutableListOf<OperationEvent>()
        val request = deletion(separate, nested, folder)
        val result = OperationControl(ProviderRegistry(listOf(provider))).runCancellable {
            engine.run(request) { events += it }
        }
        assertTrue(result.outcomes.toString(), result.successful)
        assertEquals(request.sources, result.outcomes.map { it.source })
        assertEquals(generation + 1, mounted.deletionGeneration())
        assertEquals(4, events.filterIsInstance<OperationEvent.SourceChanged>().last().counts?.completed)
        assertTrue(events.filterIsInstance<OperationEvent.Journal>().any { it.phase == JournalPhase.DELETING_SOURCE })
        for (ref in listOf(folder, nested, separate)) expect(StorageError.NOT_FOUND) { provider.stat(ref) }
        assertArrayEquals(byteArrayOf(3), provider.openRead(retained).use { it.readBytes() })
        mounted.lockAll()
        mounted = open()
        val reopened = mounted.roots().single().ref
        assertEquals(null, mounted.child(reopened, "日本語 🌓"))
        assertEquals(null, mounted.child(reopened, "separate"))
        assertTrue(mounted.child(reopened, "separate copy") != null)
    }

    @Test fun `a new child arriving after preflight preserves every selected root`() = runBlocking {
        val folder = provider.create(root, "folder", true).ref
        val file = write(root, "another", byteArrayOf(5))
        val engine = OperationEngine(ProviderRegistry(listOf(provider)))
        var added = false
        val result = engine.run(deletion(file, folder)) { event ->
            if (!added && event is OperationEvent.Journal && event.phase == JournalPhase.DELETING_SOURCE) {
                added = true
                write(folder, "arrived", byteArrayOf(7))
            }
        }
        assertTrue(added)
        assertTrue(result.outcomes.all { it.error == StorageError.CONFLICT })
        assertArrayEquals(byteArrayOf(5), provider.openRead(file).use { it.readBytes() })
        assertTrue(provider.child(folder, "arrived") != null)
    }

    @Test fun `an active writer or stale selection cannot partially delete a batch`() = runBlocking {
        val first = write(root, "first", byteArrayOf(1))
        val folder = provider.create(root, "folder", true)
        val child = provider.create(folder.ref, "child", false)
        val engine = OperationEngine(ProviderRegistry(listOf(provider)))
        val request = deletion(first, folder.ref)
        val before = mounted.deletionGeneration()
        provider.openWrite(child.ref).use {
            assertTrue(engine.run(request).outcomes.all { it.error == StorageError.CONFLICT })
            assertEquals(before, mounted.deletionGeneration())
            it.write(8)
        }
        val stale = request.copy(sources = listOf(first, child.ref), expectedSources = listOf(ExpectedOperationSource(child)))
        assertTrue(engine.run(stale).outcomes.all { it.error == StorageError.CONFLICT })
        assertArrayEquals(byteArrayOf(1), provider.openRead(first).use { it.readBytes() })
        assertTrue(provider.stat(folder.ref).directory)
        assertArrayEquals(byteArrayOf(8), provider.openRead(child.ref).use { it.readBytes() })
    }

    @Test fun `cancelling after the intent or refusing confirmation leaves the whole selection intact`() = runBlocking {
        val refs = listOf(write(root, "one", byteArrayOf(1)), write(root, "two", byteArrayOf(2)))
        val registry = ProviderRegistry(listOf(provider))
        val engine = OperationEngine(registry)
        val request = deletion(*refs.toTypedArray())
        val generation = mounted.deletionGeneration()
        expect(StorageError.PERMISSION) { engine.run(request.copy(vaultConfirmed = false)) }
        val control = OperationControl(registry)
        val failure = runCatching {
            withContext(control) {
                engine.run(request) { if (it is OperationEvent.Journal) control.cancel() }
            }
        }.exceptionOrNull()
        assertTrue(failure is kotlinx.coroutines.CancellationException)
        assertEquals(generation, mounted.deletionGeneration())
        refs.forEach { assertEquals(1L, provider.stat(it).size) }
    }

    @Test fun `a read revoked after decryption erases only the affected buffer range`() = runBlocking {
        val file = write(root, "file", byteArrayOf(1, 2, 3))
        val reader = provider.openChannel(file)!!
        val buffer = ByteBuffer.wrap(ByteArray(7) { 9 }).apply { position(2) }
        var checks = 0
        mounted.accessAllowed = { ++checks == 1 }
        try {
            assertTrue(runCatching { reader.read(buffer) }.isFailure)
            assertEquals(2, buffer.position())
            assertArrayEquals(byteArrayOf(9, 9, 0, 0, 0, 9, 9), buffer.array())
        } finally { mounted.accessAllowed = { true }; reader.close() }
    }

    @Test fun `a stopped transfer cannot publish its encrypted buffer while a sibling finishes`() = runBlocking {
        val first = provider.create(root, "first", false).ref
        val second = provider.create(root, "second", false).ref
        val operation = OperationControl()
        withContext(operation) {
            val stopped = provider.openWrite(first)
            stopped.write(1)
            operation.cancel()
            assertTrue(runCatching { stopped.close() }.exceptionOrNull() is java.util.concurrent.CancellationException)
        }
        provider.openWrite(second).use { it.write(2) }
        assertEquals(0L, provider.stat(first).size)
        assertEquals(2, provider.openRead(second).use { it.read() })
        assertTrue(scratch.listFiles().orEmpty().isEmpty())
    }

    @Test fun `aborting one of two encrypted writers never publishes it or interrupts its sibling`() = runBlocking {
        assertTrue(provider.concurrency(root)?.write == true)
        val first = provider.create(root, "first", false).ref
        val next = provider.create(root, "next", false).ref
        val stopped = provider.openWrite(first)
        stopped.write(ByteArray(145_678) { 3 })
        val body = ByteArray(140_001) { it.toByte() }
        provider.openWrite(next).use { second ->
            second.write(body)
            (stopped as com.lunaexplorer.core.AbortableOutput).abort()
            stopped.close()
        }
        assertEquals(0L, provider.stat(first).size)
        assertArrayEquals(body, provider.openRead(next).use { it.readBytes() })
        assertTrue(scratch.listFiles().orEmpty().isEmpty())
    }

    @Test fun `checked deletion preserves active writes, replacements and nonempty folders`() = runBlocking {
        checkVaultDeletion(mounted, root)
    }

    @Test fun `a verified copy into the vault can be renamed with only its case changed`() = runBlocking {
        val folder = temp.newFolder("source")
        val source = LocalStorageProvider(listOf(LocalRoot("source", "Files", folder)), probe = PathProbe.OF_FILESYSTEM)
        val name = "Readme.txt"
        val content = ByteArray(198_533) { (it * 37).toByte() }
        folder.resolve(name).writeBytes(content)
        val original = requireNotNull(source.child(source.root("source"), name))
        val engine = OperationEngine(ProviderRegistry(listOf(source, provider)))
        val copied = engine.run(OperationRequest(type = OperationType.COPY, sources = listOf(original.ref),
            destination = root, vaultConfirmed = true)) {}
        assertTrue(copied.outcomes.toString(), copied.successful)
        val delivered = requireNotNull(provider.child(root, name))
        assertArrayEquals(content, provider.openRead(delivered.ref).use { it.readBytes() })

        val renamed = engine.run(OperationRequest(type = OperationType.RENAME, sources = listOf(delivered.ref),
            destination = root, name = "README.txt")) {}
        assertTrue(renamed.outcomes.toString(), renamed.successful)
        val result = requireNotNull(provider.child(root, "README.txt"))
        assertEquals("README.txt", result.name)
        assertArrayEquals(content, provider.openRead(result.ref).use { it.readBytes() })
        expect(StorageError.NOT_FOUND) { provider.stat(delivered.ref) }
    }

    @Test fun `staged replacement publishes verified data and keeps a stable destination address`() = runBlocking {
        val original = write(root, "notes.txt", "earlier".encodeToByteArray())
        val seen = provider.stat(original)
        val content = ByteArray(175_331) { (it * 13).toByte() }
        val staged = write(root, ".luna-stage.partial", content)
        assertArrayEquals(content, provider.openRead(staged).use { it.readBytes() })

        val published = provider.commit(staged, root, "notes.txt", seen)
        assertEquals(original, published.ref)
        assertTrue(seen.version != published.version)
        expect(StorageError.NOT_FOUND) { provider.stat(staged) }
        expect(StorageError.CONFLICT) { provider.openWrite(published.ref) }

        mounted.lockAll()
        mounted = open(readOnly = true)
        val opened = provider.roots().single()
        assertTrue(opened.readOnly)
        assertFalse(Capability.CREATE in provider.stat(opened.ref).capabilities)
        expect(StorageError.UNSUPPORTED) { provider.create(opened.ref, "new.txt", false) }
        val reopened = requireNotNull(provider.child(opened.ref, "notes.txt"))
        assertArrayEquals(content, provider.openRead(reopened.ref).use { it.readBytes() })
    }

    @Test fun `readers resume across unrelated catalog updates but never read replacement contents`() = runBlocking {
        val original = write(root, "media.bin", byteArrayOf(1, 2, 3, 4))
        val seen = provider.stat(original)
        requireNotNull(provider.openChannel(original)).use { reader ->
            assertEquals(2, reader.read(ByteBuffer.allocate(2)))
            provider.create(root, "unrelated", true)
            val later = ByteBuffer.allocate(2)
            assertEquals(2, reader.read(later))
            assertArrayEquals(byteArrayOf(3, 4), later.array())

            val staged = write(root, "revision.bin", byteArrayOf(5, 6, 7, 8))
            provider.commit(staged, root, "media.bin", seen)
            reader.position(0)
            expect(StorageError.CONFLICT) { reader.read(ByteBuffer.allocate(4)) }
        }
    }

    @Test fun `locking revokes reads and discards a write without leaving scratch files`() = runBlocking {
        val file = write(root, "present.bin", byteArrayOf(42))
        val pending = provider.create(root, "pending.bin", directory = false)
        requireNotNull(provider.openChannel(file)).use { reader ->
            val sink = provider.openWrite(pending.ref)
            sink.write(ByteArray(140_000) { 10 })
            assertTrue(scratch.listFiles().orEmpty().isEmpty())
            assertEquals(0L, provider.stat(pending.ref).size)
            mounted.lockAll()
            assertFalse(reader.isOpen)
            sink.close()
        }
        mounted = open()
        root = provider.roots().single().ref
        assertEquals(0L, provider.child(root, "pending.bin")?.size)
        assertTrue(scratch.listFiles().orEmpty().isEmpty())
    }

    @Test fun `cancellation while writing keeps the placeholder empty`() = runBlocking {
        val pending = provider.create(root, "cancelled.bin", directory = false)
        val ready = CompletableDeferred<Unit>()
        val write = launch {
            provider.openWrite(pending.ref).use { sink ->
                sink.write(ByteArray(140_000) { 51 })
                ready.complete(Unit)
                awaitCancellation()
            }
        }
        ready.await()
        write.cancelAndJoin()
        assertEquals(0L, provider.stat(pending.ref).size)
        assertTrue(scratch.listFiles().orEmpty().isEmpty())
    }

    private suspend fun open(size: Long? = null, readOnly: Boolean = false): LunaCryptStorageProvider =
        LunaCryptStorageProvider.open(backing, "vault passphrase".encodeToByteArray(), size?.let { LunaCryptCreation(it) },
            readOnly, scratch)

    private suspend fun write(parent: NodeRef, name: String, bytes: ByteArray): NodeRef {
        val target = provider.create(parent, name, directory = false).ref
        provider.openWrite(target).use { it.write(bytes) }
        return target
    }
}
