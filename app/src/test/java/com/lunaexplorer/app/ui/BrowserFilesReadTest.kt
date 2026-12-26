package com.lunaexplorer.app.ui

import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
@Config(application = LunaApplication::class)
class BrowserFilesReadTest {
    @get:Rule val harness = BrowserViewModelHarness()
    private val memory = MemoryStorageProvider("reader")
    private val ref = memory.file(memory.root, "notes.txt", "notes")
    private val entry = Entry(ref, "notes.txt", directory = false)

    @Test fun `a known length image fills its final array directly across short reads`() = runBlocking {
        val size = (8 shl 20) + 19
        var firstBuffer: ByteArray? = null
        var at = 0
        harness.graph.providers.register(object : StorageProvider by memory {
            override suspend fun openRead(ref: NodeRef) = object : InputStream() {
                override fun read(): Int = error("Use bulk reads")
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    if (at == size) return -1
                    if (at == 0) firstBuffer = bytes
                    val count = minOf(length, 32 * 1024, size - at)
                    bytes.fill((at / 32768).toByte(), offset, offset + count)
                    at += count
                    return count
                }
            }
        })
        val result = harness.viewModel.files.readBytes(entry.copy(size = size.toLong()), size.toLong()).getOrThrow()
        assertSame(firstBuffer, result)
        assertEquals(size, result.size)
        assertEquals(1, result[32768].toInt())
        assertEquals(0, result.last().toInt())
    }

    @Test fun `unknown and inaccurate sizes return the whole stream without padding`() = runBlocking {
        val content = ByteArray(384 * 1024 + 7) { (it * 17).toByte() }
        harness.graph.providers.register(object : StorageProvider by memory {
            override suspend fun openRead(ref: NodeRef) = ByteArrayInputStream(content)
        })
        for (size in listOf(null, 0L, 131072L, content.size + 19L)) {
            assertArrayEquals(content, harness.viewModel.files.readBytes(entry.copy(size = size), 512L * 1024).getOrThrow())
        }
    }

    @Test fun `an allocation failure closes the stream and leaves the next image readable`() = runBlocking {
        var closed = false
        harness.graph.providers.register(object : StorageProvider by memory {
            override suspend fun openRead(ref: NodeRef): InputStream {
                if (closed) return ByteArrayInputStream(byteArrayOf(7))
                return object : InputStream() {
                    override fun read(): Int = throw OutOfMemoryError("Image buffer")
                    override fun close() { closed = true }
                }
            }
        })
        val files = harness.viewModel.files
        val result = files.readBytes(entry, 100)
        assertTrue(closed)
        assertTrue(result.exceptionOrNull() is StorageException)
        assertArrayEquals(byteArrayOf(7), files.readBytes(entry, 100).getOrThrow())
    }

    @Test fun `a cancelled provider read escapes instead of becoming a failed result`() {
        val cancelled = CancellationException("Read cancelled")
        harness.graph.providers.register(object : StorageProvider by memory {
            override suspend fun openRead(ref: NodeRef): InputStream = throw cancelled
        })
        assertThrows(CancellationException::class.java) {
            runBlocking { harness.viewModel.files.readBytes(entry, 100) }
        }
    }

    @Test fun `a vault remounted during close cannot receive the previous image`() = runBlocking {
        val store = MemoryStorageProvider("vault-reader")
        val image = store.file(store.root, "photo.jpg", "photo")
        val registry = harness.graph.providers
        var buffer: ByteArray? = null
        registry.register(object : StorageProvider by store {
            override suspend fun openRead(ref: NodeRef) = object : ByteArrayInputStream("photo".encodeToByteArray()) {
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    val count = super.read(bytes, offset, length)
                    if (count > 0) buffer = bytes
                    return count
                }
                override fun close() { registry.register(MemoryStorageProvider(store.id)) }
            }
        })
        val result = harness.viewModel.files.readBytes(store.stat(image), 100)
        assertTrue(result.isFailure)
        assertArrayEquals(ByteArray(5), buffer)
    }

    @Test fun `a vault read cancelled during close wipes the undelivered image`() {
        val store = MemoryStorageProvider("vault-reader")
        val image = store.file(store.root, "photo.jpg", "photo")
        var buffer: ByteArray? = null
        harness.graph.providers.register(object : StorageProvider by store {
            override suspend fun openRead(ref: NodeRef): InputStream {
                val job = currentCoroutineContext()[Job]!!
                return object : ByteArrayInputStream("photo".encodeToByteArray()) {
                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                        val count = super.read(bytes, offset, length)
                        if (count > 0) buffer = bytes
                        return count
                    }
                    override fun close() { job.cancel() }
                }
            }
        })
        assertThrows(CancellationException::class.java) {
            runBlocking { harness.viewModel.files.readBytes(store.stat(image), 100) }
        }
        assertArrayEquals(ByteArray(5), buffer)
    }

    @Test fun `cancellation between reads closes the stream without reading the rest`() {
        var reads = 0
        var closed = false
        harness.graph.providers.register(object : StorageProvider by memory {
            override suspend fun openRead(ref: NodeRef): InputStream {
                val job = currentCoroutineContext()[Job]!!
                return object : InputStream() {
                    override fun read(): Int = error("Use bulk reads")
                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                        reads++
                        if (reads > 1) return -1
                        bytes[offset] = 1
                        job.cancel()
                        return 1
                    }
                    override fun close() { closed = true }
                }
            }
        })

        assertThrows(CancellationException::class.java) {
            runBlocking { harness.viewModel.files.readBytes(entry, 100) }
        }
        assertTrue(closed)
        assertEquals(1, reads)
    }

    @Test fun `the byte limit is enforced even when listing metadata is absent or stale`() {
        for (size in listOf(null, 1L)) {
            var closed = false
            harness.graph.providers.register(object : StorageProvider by memory {
                override suspend fun openRead(ref: NodeRef): InputStream =
                    object : ByteArrayInputStream(ByteArray(5)) {
                        override fun close() { closed = true; super.close() }
                    }
            })
            val result = runBlocking { harness.viewModel.files.readBytes(entry.copy(size = size), 4) }
            assertEquals(StorageError.UNSUPPORTED, (result.exceptionOrNull() as StorageException).reason)
            assertTrue(closed)
        }
    }
}
