package com.lunaexplorer.app.storage.lunacrypt

import com.lunaexplorer.app.storage.LocalRoot
import com.lunaexplorer.app.storage.LocalStorageProvider
import com.lunaexplorer.app.storage.PathProbe
import com.lunaexplorer.app.storage.checkVaultDeletion
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationEngine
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
