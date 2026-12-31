package com.lunaexplorer.app.storage

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.OperationScheduling
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class IncomingStorageProviderTest {
    @Test fun interruptedDeliveryAbortsAnUnclaimedOutputInsteadOfPublishingIt() = runBlocking {
        var aborted = false
        var published = false
        val job = launch {
            val caller = coroutineContext[kotlinx.coroutines.Job]!!
            openStorageHandle {
                caller.cancel()
                object : java.io.ByteArrayOutputStream(), com.lunaexplorer.core.AbortableOutput {
                    override fun abort() { aborted = true }
                    override fun close() { published = true }
                }
            }
            error("Cancelled output delivered")
        }
        job.join()
        assertTrue(aborted)
        assertFalse(published)
    }

    @get:Rule val temporary = TemporaryFolder()
    private val context: Application get() = ApplicationProvider.getApplicationContext()
    private val resolver get() = shadowOf(context.contentResolver)
    private val uri: Uri = Uri.parse("content://${FakeShareProvider.AUTHORITY}/attachments/7")
    private val bytes = "hello, world".toByteArray()
    private lateinit var provider: IncomingStorageProvider

    @Before fun share() {
        FakeShareProvider.reset()
        Robolectric.buildContentProvider(FakeShareProvider::class.java).create(FakeShareProvider.AUTHORITY)
        resolver.registerInputStreamSupplier(uri) { ByteArrayInputStream(bytes) }
        provider = IncomingStorageProvider(context)
    }

    private suspend fun failing(block: suspend () -> Any?): StorageException =
        try { block(); throw AssertionError("Expected a storage error") } catch (error: StorageException) { error }

    @Test fun `stat takes the name, size and type the sender reports`() = runTest {
        FakeShareProvider.name = "notes.txt"
        FakeShareProvider.size = 12
        FakeShareProvider.type = "text/plain"

        val entry = provider.stat(provider.referenceTo(uri, "application/octet-stream"))

        assertEquals("notes.txt", entry.name)
        assertEquals(12L, entry.size)
        assertEquals("text/plain", entry.mimeType)
        assertFalse(entry.directory)
        assertEquals(setOf(Capability.READ), entry.capabilities)
    }

    @Test fun `without a reported type the declared one counts, then the name's extension`() = runTest {
        FakeShareProvider.name = "scan.png"
        assertEquals("image/webp", provider.stat(provider.referenceTo(uri, "image/webp")).mimeType)
        assertEquals("A wildcard from the sender says nothing", "image/png",
            provider.stat(provider.referenceTo(uri, "image/*")).mimeType)
        assertEquals("image/png", provider.stat(provider.referenceTo(uri)).mimeType)

        FakeShareProvider.name = null
        val unnamed = provider.stat(provider.referenceTo(uri))
        assertEquals("The URI's last segment stands in for a missing name", "7", unnamed.name)
        assertEquals("application/octet-stream", unnamed.mimeType)
        assertNull(unnamed.size)
    }

    @Test fun `openRead streams the sender's bytes and a seekable descriptor gives a channel`() = runTest {
        FakeShareProvider.file = temporary.newFile("attachment").apply { writeBytes(bytes) }
        val ref = provider.referenceTo(uri)

        assertArrayEquals(bytes, provider.openRead(ref).use { it.readBytes() })
        val channel = provider.openChannel(ref)
        assertNotNull("A file-backed descriptor can seek", channel)
        channel!!.use {
            assertEquals(bytes.size.toLong(), it.size())
            it.position(7)
            val buffer = ByteBuffer.allocate(5)
            while (buffer.hasRemaining() && it.read(buffer) > 0) { }
            assertEquals("world", String(buffer.array()))
        }
        assertEquals("Sharing passes on the sender's own URI", uri, provider.contentUri(ref))
    }

    @Test fun `a sender that only streams gives no channel but still reads`() = runTest {
        val ref = provider.referenceTo(uri)
        assertNull(provider.openChannel(ref))
        assertArrayEquals(bytes, provider.openRead(ref).use { it.readBytes() })
    }

    @Test fun `copy policy is checked before a queued output exists or any bytes are prepared`() = runTest {
        val directory = File(context.noBackupFilesDir, "incoming-saves")
        val before = directory.listFiles().orEmpty().toSet()
        val blocked = IncomingStorageProvider(context) {
            assertEquals(QUEUED_COPY, it)
            assertEquals(before, directory.listFiles().orEmpty().toSet())
            throw StorageException(StorageError.UNSUPPORTED, "Blocked")
        }
        val error = failing {
            blocked.withGeneratedFile("file.txt", "text/plain", { emptySet() },
                { error("Unexpected enqueue") }) { error("Unexpected write") }
        }
        assertEquals(StorageError.UNSUPPORTED, error.reason)
        assertEquals(before, directory.listFiles().orEmpty().toSet())
        assertArrayEquals(bytes, blocked.openRead(blocked.referenceTo(uri)).use { it.readBytes() })
    }

    @Test fun `a queued save can outlive a one-shot grant and a name conflict`() = runTest {
        var reads = 0
        resolver.registerInputStreamSupplier(uri) {
            if (++reads > 1) throw SecurityException("Grant expired")
            ByteArrayInputStream(bytes)
        }
        FakeShareProvider.name = "attachment.tmp"
        FakeShareProvider.size = -1
        val entry = provider.metadata(provider.referenceTo(uri, "application/pdf"), checkReadable = false)
        val pending = mutableSetOf<NodeRef>()
        provider.withQueuedCopies(listOf(entry), { pending }) { inputs ->
            assertNull(inputs.single().sha256)
            pending += inputs.map { it.ref }
        }
        val queued = pending.single()
        val restarted = IncomingStorageProvider(context)

        val local = LocalStorageProvider(listOf(LocalRoot("private", "Private", context.noBackupFilesDir.canonicalFile)))
        val plan = OperationScheduling(ProviderRegistry(listOf(local, restarted)))
        val directory = local.roots().single().ref
        val saves = local.child(directory, "incoming-saves")!!
        assertTrue(plan.reserve(OperationRequest(type = OperationType.COPY, sources = listOf(queued),
            destination = directory, name = "saved.pdf")))
        assertFalse(plan.reserve(OperationRequest(type = OperationType.DELETE, sources = listOf(saves.ref))))
        assertNull(restarted.concurrency(queued)?.inferredName)

        assertEquals(1, reads)
        assertFalse(queued.key.contains(uri.toString()))
        assertEquals("application/pdf", restarted.stat(queued).mimeType)
        repeat(2) { assertArrayEquals(bytes, restarted.openRead(queued).use { it.readBytes() }) }
        restarted.discardFinishedCopies { pending }
        assertArrayEquals(bytes, restarted.openRead(queued).use { it.readBytes() })

        val sibling = File(context.noBackupFilesDir, "incoming-saves/kept.pdf").apply { writeBytes(bytes) }
        pending.clear()
        restarted.discardFinishedCopies { pending }
        assertEquals(StorageError.NOT_FOUND, failing { restarted.stat(queued) }.reason)
        assertArrayEquals(bytes, sibling.readBytes())
    }

    @Test fun `bounded input preparation returns the original selection order`() = kotlinx.coroutines.runBlocking {
        val first = kotlinx.coroutines.CompletableDeferred<Unit>()
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        val results = kotlinx.coroutines.withTimeout(5000) {
            mapInputs(4, 2) { index ->
                if (index == 0) { first.complete(Unit); ready.await() }
                if (index == 1) { first.await(); ready.complete(Unit) }
                index
            }
        }
        assertEquals(listOf(0, 1, 2, 3), results)
    }

    @Test fun `failed input preparation removes its partial copy before enqueue`() = runTest {
        val entry = provider.metadata(provider.referenceTo(uri), checkReadable = false)
        val result = try {
            provider.withQueuedCopies(listOf(entry, entry.copy(name = "changed.txt", size = 1000)), { emptySet() }) {
                throw AssertionError("A partially staged batch reached the queue")
            }
            null
        } catch (failure: IllegalStateException) { failure }
        assertNotNull(result)
        assertTrue(File(context.noBackupFilesDir, "incoming-saves").list().orEmpty().isEmpty())
    }

    @Test fun `cancelling while the sender opens closes a late stream`() = runBlocking {
        val opening = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val closed = CompletableDeferred<Unit>()
        resolver.registerInputStreamSupplier(uri) {
            opening.complete(Unit)
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            object : ByteArrayInputStream(bytes) {
                override fun close() { closed.complete(Unit); super.close() }
            }
        }
        val job = launch { provider.openRead(provider.referenceTo(uri)).use { error("Cancelled open delivered") } }
        try {
            withTimeout(5000) { opening.await() }
            job.cancel()
        } finally { release.countDown() }
        job.join()
        assertTrue(closed.isCompleted)
    }

    @Test fun `cancelling a save closes a blocked sender and removes its partial copy`() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val closed = CountDownLatch(1)
        resolver.registerInputStreamSupplier(uri) {
            object : InputStream() {
                override fun read(): Int {
                    reading.complete(Unit)
                    check(closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    return -1
                }
                override fun close() { closed.countDown() }
            }
        }
        val entry = provider.metadata(provider.referenceTo(uri), checkReadable = false)
        val job = launch {
            provider.withQueuedCopies(listOf(entry), { emptySet() }) { throw AssertionError("Cancelled input reached the queue") }
        }
        withTimeout(5_000) { reading.await(); job.cancelAndJoin() }
        assertEquals(0L, closed.count)
        assertTrue(File(context.noBackupFilesDir, "incoming-saves").list().orEmpty().isEmpty())
    }

    @Test fun `externally supplied Luna private file and provider links are rejected before reading`() = runTest {
        val file = File(context.filesDir, "private.pdf").apply { writeBytes(bytes) }
        val link = File(temporary.root, "linked-file")
        java.nio.file.Files.createSymbolicLink(link.toPath(), file.toPath())
        for (value in listOf(Uri.fromFile(file), Uri.fromFile(link),
            Uri.parse("content://0@${context.packageName}.files/device/private"),
            Uri.parse("content://${context.packageName}.stream/protected"))) {
            val failure = failing { provider.referenceTo(value) }
            assertTrue(failure.reason == StorageError.PERMISSION || failure.reason == StorageError.UNSUPPORTED)
        }
    }

    @Test fun `a refused grant is a permission error before any viewer opens`() = runTest {
        val refused = Uri.parse("content://${FakeShareProvider.AUTHORITY}/attachments/8")
        resolver.registerInputStreamSupplier(refused) { throw SecurityException("no grant") }
        assertEquals(StorageError.PERMISSION, failing { provider.stat(provider.referenceTo(refused)) }.reason)
        assertEquals(StorageError.PERMISSION, failing { provider.openRead(provider.referenceTo(refused)) }.reason)
    }

    @Test fun `it has no roots and refuses every change`() = runTest {
        val ref = provider.referenceTo(uri)
        assertTrue(provider.roots().isEmpty())
        assertFalse(provider.isDescendant(ref, ref))
        val changes = listOf<suspend () -> Any?>(
            { provider.create(ref, "new.txt", directory = false) },
            { provider.rename(ref, "renamed.txt") },
            { provider.delete(ref) },
            { provider.openWrite(ref) },
            { provider.commit(ref, ref, "published.txt") },
        )
        for (change in changes) assertEquals(StorageError.UNSUPPORTED, failing(change).reason)
    }

    @Test fun `a file URI outside Luna's roots is read from the filesystem`() = runTest {
        val file = temporary.newFile("loose.txt").apply { writeBytes(bytes) }
        val ref = provider.referenceTo(Uri.fromFile(file))

        val entry = provider.stat(ref)
        assertEquals("loose.txt", entry.name)
        assertEquals(bytes.size.toLong(), entry.size)
        assertEquals("text/plain", entry.mimeType)
        assertArrayEquals(bytes, provider.openRead(ref).use { it.readBytes() })
        assertNotNull(provider.openChannel(ref)?.also { it.close() })
        assertNull("Only the sender's own URI carries a grant to pass on", provider.contentUri(ref))

        file.delete()
        assertEquals(StorageError.NOT_FOUND, failing { provider.stat(ref) }.reason)
    }
}
