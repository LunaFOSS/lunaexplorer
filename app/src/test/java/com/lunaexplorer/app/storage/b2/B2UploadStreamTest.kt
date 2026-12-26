package com.lunaexplorer.app.storage.b2

import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.OperationControl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class B2UploadStreamTest {
    @get:Rule val temporary = TemporaryFolder()
    private val backend = FakeB2Backend()
    private val bucket = backend.bucket("media")

    @Test fun `parallel encrypted parts can complete out of order and retain independent retry data`() {
        val directory = temporary.newFolder()
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        val permits = AtomicInteger(1)
        val one = "first secret".encodeToByteArray()
        val two = "other secret".encodeToByteArray()
        val reversed = object : B2Bucket by bucket {
            override fun uploadPart(largeFileId: String, number: Int, source: B2UploadSource): String {
                if (number == 1) {
                    first.countDown()
                    check(second.await(5, TimeUnit.SECONDS))
                    assertArrayEquals(one, source.open().use { it.readBytes() })
                } else {
                    check(first.await(5, TimeUnit.SECONDS))
                    val staged = directory.listFiles()!!
                    assertEquals(2, staged.size)
                    assertTrue(staged.none { it.readText(Charsets.ISO_8859_1).contains("secret") })
                }
                return bucket.uploadPart(largeFileId, number, source).also { if (number == 2) second.countDown() }
            }
        }
        B2UploadStream(directory, one.size.toLong(), "file", "application/octet-stream", true,
            bucket = { reversed }, onPublished = {}, extraPart = {
                if (permits.compareAndSet(1, 0)) AutoCloseable { permits.incrementAndGet() } else null
            }).use { it.write(one + two) }
        assertEquals("first secretother secret", backend.text("media", "file"))
        assertEquals(listOf(2, 1), backend.uploadedParts.map { it.first })
        assertEquals(1, permits.get())
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun `aborting a staged upload cannot publish an incomplete object`() {
        for (count in listOf(3, 5)) {
            val directory = temporary.newFolder()
            val stream = B2UploadStream(directory, 4, "file", "application/octet-stream", false,
                bucket = { bucket }, onPublished = { fail("Aborted upload was published") })
            stream.write(ByteArray(count))
            stream.abort()
            stream.close()
            assertNull(backend.text("media", "file"))
            assertTrue(directory.listFiles()!!.isEmpty())
        }
        assertEquals(1, backend.cancelledLargeFiles.size)
    }

    @Test fun `either failed part interrupts its stalled peer without cancelling other uploads`() {
        for (failedPart in 1..2) {
            val operation = OperationControl()
            val bothStarted = CountDownLatch(2)
            val interrupted = CountDownLatch(1)
            val directory = temporary.newFolder()
            val failing = object : B2Bucket by bucket {
                override fun uploadPart(largeFileId: String, number: Int, source: B2UploadSource): String {
                    source.control?.onCancel { interrupted.countDown() }.use {
                        bothStarted.countDown()
                        check(bothStarted.await(5, TimeUnit.SECONDS))
                        if (number == failedPart) throw B2Failure(StorageError.PERMISSION, "Part rejected")
                        check(interrupted.await(3, TimeUnit.SECONDS))
                        throw CancellationException("Stopped sibling")
                    }
                }
            }
            val error = runCatching {
                runBlocking(operation) {
                    B2UploadStream(directory, 4, "file", "application/octet-stream", true,
                        bucket = { failing }, onPublished = { fail("Failed upload was published") },
                        extraPart = { AutoCloseable { } }).use { it.write(ByteArray(7)) }
                }
            }.exceptionOrNull()
            assertEquals(StorageError.PERMISSION, (error as StorageException).reason)
            assertEquals(0L, interrupted.count)
            assertFalse(operation.cancelled)
            assertTrue(directory.listFiles()!!.isEmpty())
        }
        assertEquals(2, backend.cancelledLargeFiles.size)
    }

    @Test fun `failed background part releases its permit and cancels the large upload`() {
        val directory = temporary.newFolder()
        val permits = AtomicInteger(0)
        backend.failPartsFrom = 1
        val stream = B2UploadStream(directory, 4, "file", "application/octet-stream", true,
            bucket = { bucket }, onPublished = { fail("Failed upload was published") }, extraPart = {
                permits.incrementAndGet()
                AutoCloseable { permits.decrementAndGet() }
            })
        val failure = runCatching { stream.use { it.write(ByteArray(7)) } }.exceptionOrNull()
        assertEquals(StorageError.IO, (failure as StorageException).reason)
        assertEquals(1, backend.cancelledLargeFiles.size)
        assertEquals(0, permits.get())
        assertNull(backend.text("media", "file"))
        assertTrue(directory.listFiles()!!.isEmpty())
    }
}
