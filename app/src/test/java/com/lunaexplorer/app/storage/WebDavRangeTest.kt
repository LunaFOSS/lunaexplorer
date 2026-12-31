package com.lunaexplorer.app.storage

import android.app.Application
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.storage.webdav.WebDavAccount
import com.lunaexplorer.app.storage.webdav.WebDavStorageProvider
import com.lunaexplorer.app.storage.webdav.scope
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationControl
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.ReadBudget
import com.lunaexplorer.core.ReadBudgetExceeded
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WebDavRangeTest {
    private val account = WebDavAccount(name = "Folder", url = "https://dav.example/photos/")
    private val item = NodeRef("webdav", "${account.id}:${account.scope()}:test #1.bin")
    private var size = (5L shl 30) + 123L
    private var etag: String? = "\"first\""
    private val requests = mutableListOf<Request>()
    private var status = 206
    private var beforeReply: (Call) -> Unit = {}
    private var range: String? = null
    private var short = false
    private val connection = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests += request
        beforeReply(chain.call())
        val bounds = request.header("Range")?.removePrefix("bytes=")?.split('-')
        val start = bounds?.first()?.toLong() ?: 0L
        val last = minOf(bounds?.last()?.toLong() ?: 1023, size - 1)
        val body = ByteArray((last - start).toInt() + if (short) 0 else 1) { byte(start + it) }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("DAV")
            .body(body.toResponseBody()).apply {
                if (status == 206) header("Content-Range", range ?: "bytes $start-$last/$size")
                etag?.let { header("ETag", it) }
            }.build()
    }.build()
    private var current = account
    private val dav = WebDavStorageProvider({ listOf(current) }, { null }, connection)
    private fun byte(at: Long) = (at % 251).toByte()

    @Test fun `a hex view can jump past four GiB with a pinned resource and without a full download`() = runBlocking {
        requireNotNull(dav.openViewerChannel(item)).use { channel ->
            assertEquals(size, channel.size())
            val start = size - 13
            channel.position(start)
            val buffer = ByteBuffer.allocateDirect(13)
            assertEquals(13, channel.read(buffer))
            repeat(13) { assertEquals(byte(start + it), buffer[it]) }
            assertEquals(-1, channel.read(ByteBuffer.allocate(1)))
            assertEquals(2, requests.size)
            assertEquals("bytes=$start-${size - 1}", requests.last().header("Range"))
            assertEquals(etag, requests.last().header("If-Match"))
            assertEquals("/photos/test%20%231.bin", requests.last().url.encodedPath)
            assertTrue(requests.all { it.header("Accept-Encoding") == "identity" })
        }
    }

    @Test fun `whole file edits stream adjacent blocks and revalidate after a seek`() = runBlocking {
        size = 4L shl 20
        val budget = ReadBudget.wholeFile(size * 2)
        requireNotNull(dav.openChannel(item, budget)).use { channel ->
            val buffer = ByteBuffer.allocate(128 * 1024)
            while (channel.position() < size) {
                buffer.clear()
                val start = channel.position()
                val n = channel.read(buffer)
                assertTrue(n > 0)
                assertEquals(byte(start), buffer[0])
                assertEquals(byte(start + n - 1), buffer[n - 1])
            }
            assertTrue(requests.size <= 3)
            assertEquals(size, budget.bytesRead)
            assertEquals(etag, requests.last().header("If-Match"))
            channel.position(size / 2)
            etag = "\"new\""
            buffer.clear()
            val error = assertThrows(StorageException::class.java) { channel.read(buffer) }
            assertEquals(StorageError.CONFLICT, error.reason)
        }
    }

    @Test fun `a bounded read counts the probe once and reuses the downloaded bytes`() = runBlocking {
        val budget = ReadBudget(51)
        requireNotNull(dav.openChannel(item, budget)).use { channel ->
            assertEquals(51, channel.read(ByteBuffer.allocate(120)))
            assertEquals(51L, budget.bytesRead)
            channel.position(3)
            assertEquals(1, channel.read(ByteBuffer.allocate(1)))
            channel.position(size - 1)
            assertThrows(ReadBudgetExceeded::class.java) { channel.read(ByteBuffer.allocate(1)) }
            assertEquals("bytes=0-50", requests.single().header("Range"))
        }
    }

    @Test fun `a server ignoring ranges or missing a strong validator leaves the stream fallback available`() = runBlocking {
        status = 200
        assertNull(dav.openViewerChannel(item))
        val budget = ReadBudget(8)
        dav.openRead(item, budget).use {
            assertEquals(8, it.read(ByteArray(10)))
            assertThrows(ReadBudgetExceeded::class.java) { it.read() }
        }
        status = 206
        range = "bytes 0-65535/*"
        assertNull(dav.openViewerChannel(item))
        range = null
        for (tag in listOf(null, "W/\"weak\"")) {
            etag = tag
            assertNull(dav.openViewerChannel(item))
        }
    }

    @Test fun `a short resource reuses its one response with no second fetch`() = runBlocking {
        size = 35
        etag = null
        requireNotNull(dav.openViewerChannel(item)).use { channel ->
            assertEquals(35L, channel.size())
            channel.position(34)
            assertEquals(1, channel.read(ByteBuffer.allocate(1)))
            assertEquals(1, requests.size)
        }
    }

    @Test fun `later requests reject changed versions ignored ranges and wrong bytes`() = runBlocking {
        requireNotNull(dav.openViewerChannel(item)).use { channel ->
            fun readFailure(): StorageError {
                channel.position(size - 12)
                return assertThrows(StorageException::class.java) { channel.read(ByteBuffer.allocate(12)) }.reason
            }
            etag = "\"second\""
            assertEquals(StorageError.CONFLICT, readFailure())
            status = 412
            assertEquals(StorageError.CONFLICT, readFailure())
            etag = "\"first\""
            status = 200
            assertEquals(StorageError.IO, readFailure())
            status = 206
            range = "bytes 0-11/$size"
            assertEquals(StorageError.IO, readFailure())
            range = null
            short = true
            assertEquals(StorageError.IO, readFailure())
            short = false
            size++
            assertEquals(StorageError.CONFLICT, readFailure())
        }
    }

    @Test fun `account edits cannot move the next read to a different endpoint`() = runBlocking {
        requireNotNull(dav.openViewerChannel(item)).use { channel ->
            current = account.copy(url = "https://other.example/photos/")
            channel.position(size - 3)
            val error = assertThrows(StorageException::class.java) { channel.read(ByteBuffer.allocate(3)) }
            assertEquals(StorageError.NOT_FOUND, error.reason)
            assertEquals(1, requests.size)
        }
    }

    @Test fun `closing a channel aborts an outstanding range request`() = runBlocking {
        val channel = requireNotNull(dav.openViewerChannel(item))
        val started = waitForCancel()
        channel.position(size - 20)
        val pending = async(Dispatchers.IO) {
            assertThrows(ClosedChannelException::class.java) { channel.read(ByteBuffer.allocate(20)) }
        }
        try { assertTrue(started.await(5, TimeUnit.SECONDS)) } finally { channel.close() }
        pending.await()
        Unit
    }

    private fun waitForCancel(): CountDownLatch {
        val started = CountDownLatch(1)
        beforeReply = { call ->
            started.countDown()
            repeat(1000) {
                if (call.isCanceled()) throw IOException("Cancelled")
                Thread.sleep(5)
            }
            error("Call still open")
        }
        return started
    }

    @Test fun `operation cancellation interrupts a pending request and cached reads`() = runBlocking {
        val control = OperationControl()
        val channel = kotlinx.coroutines.withContext(control) { requireNotNull(dav.openViewerChannel(item)) }
        channel.use {
            val started = waitForCancel()
            channel.position(size - 20)
            val pending = async(Dispatchers.IO) {
                assertThrows(CancellationException::class.java) { channel.read(ByteBuffer.allocate(20)) }
            }
            try { assertTrue(started.await(5, TimeUnit.SECONDS)) } finally { control.cancel() }
            pending.await()
            channel.position(0)
            assertThrows(CancellationException::class.java) { channel.read(ByteBuffer.allocate(1)) }
        }
        assertThrows(ClosedChannelException::class.java) { channel.read(ByteBuffer.allocate(1)) }
        Unit
    }

    @Test fun `manual WebDAV range support does not start automatic thumbnail requests`() = runBlocking {
        val loader = ThumbnailLoader(RuntimeEnvironment.getApplication(), ProviderRegistry(listOf(dav)))
        val entry = Entry(item, "photo.jpg", false, 100, mimeType = "image/jpeg", capabilities = setOf(Capability.READ))
        val allowance = Preferences().thumbnailsOn(requireNotNull(loader.networkOf(item)))
        assertFalse(loader.supports(entry, allowance.bytes))
        assertNull(loader.load(entry, 100, allowance.bytes))
        assertTrue(requests.isEmpty())
    }
}
