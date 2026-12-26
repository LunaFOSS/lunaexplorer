package com.lunaexplorer.app.storage

import android.app.Application
import android.net.Uri
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class VaultIncomingInputsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()
    private val incoming by lazy { IncomingStorageProvider(app) }
    private var unlocked = true
    private val provider by lazy { VaultIncomingInputs(temporary.root, incoming) { unlocked } }

    private fun source(name: String, content: ByteArray): Entry {
        val uri = Uri.parse("content://other.app.share/$name")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(content) }
        return Entry(incoming.referenceTo(uri), name, false, size = content.size.toLong())
    }

    @Test fun `vault imports keep opaque inputs for conflict retries and revoke already opened readers on lock`() = runBlocking {
        val bytes = ByteArray(300_017) { it.toByte() }
        val items = listOf(source("secret.bin", bytes), source("empty", byteArrayOf()))
        val pending = mutableSetOf<NodeRef>()
        val staging = File(app.noBackupFilesDir, "incoming-saves")
        val before = staging.listFiles().orEmpty().toSet()
        provider.withQueuedCopies(items, "vault-test", { pending.toSet() }, verify = true) { inputs ->
            assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString(), inputs.first().sha256)
            val refs = inputs.map { it.ref }
            assertEquals(items.size, refs.size)
            assertTrue(refs.all { it.isVaultEntry && !it.key.contains("secret") && !it.key.contains("content:") })
            assertEquals(before, staging.listFiles().orEmpty().toSet())
            assertTrue(temporary.root.listFiles().orEmpty().isEmpty())
            pending += refs
        }
        val ref = pending.first()
        assertEquals("secret.bin", provider.stat(ref).name)
        assertEquals(0L, provider.stat(pending.last()).size)
        provider.openRead(ref).use { reader ->
            val partial = ByteArray(70_001)
            java.io.DataInputStream(reader).readFully(partial)
            assertArrayEquals(bytes.copyOf(partial.size), partial)
        }
        repeat(2) {
            assertArrayEquals(bytes, provider.openRead(ref).use { it.readBytes() })
            assertEquals(-1, provider.openRead(pending.last()).use { it.read() })
        }
        provider.openRead(ref).use { reader ->
            assertEquals(0, reader.read())
            unlocked = false
            assertThrows(StorageException::class.java) { reader.read() }
            provider.revoke("vault-test")
            unlocked = true
            assertThrows(StorageException::class.java) { reader.read() }
            Unit
        }
    }

    @Test fun `parallel vault imports overlap without reordering or sharing encrypted cursors`() = runBlocking {
        val bothReading = CountDownLatch(2)
        val active = AtomicInteger()
        val items = (0..4).map { index ->
            val uri = Uri.parse("content://other.app.share/part$index")
            shadowOf(app.contentResolver).registerInputStreamSupplier(uri) {
                object : ByteArrayInputStream(byteArrayOf(index.toByte())) {
                    init { check(active.incrementAndGet() <= 2) }
                    override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                        bothReading.countDown()
                        check(bothReading.await(5, TimeUnit.SECONDS))
                        return super.read(buffer, off, len)
                    }
                    override fun close() { active.decrementAndGet(); super.close() }
                }
            }
            Entry(incoming.referenceTo(uri), "part$index", false, size = 1)
        }
        provider.withQueuedCopies(items, "vault-test", { emptySet() }, parallelism = 2) { sources ->
            assertEquals(0, active.get())
            assertEquals(items.size, sources.size)
            for ((index, source) in sources.withIndex()) {
                assertEquals(items[index].name, provider.stat(source.ref).name)
                provider.openRead(source.ref).use { reader ->
                    assertEquals(index, reader.read())
                    try {
                        provider.openRead(source.ref)
                        throw AssertionError("The same cursor opened twice")
                    } catch (_: IllegalStateException) { }
                }
            }
        }
        assertTrue(temporary.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun `vault lock closes all blocked senders before a drop can be queued`() = runBlocking {
        val reading = CountDownLatch(2)
        val closed = CountDownLatch(2)
        val items = (0..1).map { index ->
            val uri = Uri.parse("content://other.app.share/part$index")
            shadowOf(app.contentResolver).registerInputStreamSupplier(uri) {
                object : ByteArrayInputStream(byteArrayOf(1)) {
                    override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                        reading.countDown()
                        check(closed.await(10, TimeUnit.SECONDS))
                        return -1
                    }
                    override fun close() { closed.countDown(); super.close() }
                }
            }
            Entry(incoming.referenceTo(uri), "part$index", false)
        }
        var queued = false
        val result = async(Dispatchers.IO) {
            runCatching { provider.withQueuedCopies(items, "vault-test", { emptySet() }, parallelism = 2) { queued = true } }
        }
        assertTrue(reading.await(5, TimeUnit.SECONDS))
        provider.revoke("vault-test")
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        assertTrue(result.await().isFailure)
        assertFalse(queued)
        assertTrue(temporary.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun `an expired vault stops an incoming copy before asynchronous cleanup runs`() = runBlocking {
        val uri = Uri.parse("content://other.app.share/item")
        val reads = AtomicInteger()
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) {
            object : ByteArrayInputStream(byteArrayOf(1, 2)) {
                override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                    reads.incrementAndGet()
                    unlocked = false
                    return super.read(buffer, off, minOf(1, len))
                }
            }
        }
        val entry = Entry(incoming.referenceTo(uri), "item", false)
        val result = runCatching {
            provider.withQueuedCopies(listOf(entry), "vault-test", { emptySet() }) { throw AssertionError() }
        }
        assertTrue(result.isFailure)
        assertEquals(1, reads.get())
        assertTrue(temporary.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun `an incomplete vault batch is never queued and has no plaintext fallback`() {
        val items = listOf(source("good", byteArrayOf(1)), source("short", byteArrayOf(2)).copy(size = 3))
        var queued = false
        assertThrows(IllegalStateException::class.java) {
            runBlocking { provider.withQueuedCopies(items, "vault-test", { emptySet() }, parallelism = 2) { queued = true } }
        }
        assertFalse(queued)
        assertTrue(temporary.root.listFiles().orEmpty().isEmpty())
    }
}
