package com.lunaexplorer.app.storage.webdav

import com.lunaexplorer.app.storage.RemoteBlockReader
import com.lunaexplorer.app.storage.RemoteChannel
import com.lunaexplorer.app.storage.StreamingRemoteReader
import com.lunaexplorer.app.storage.cryptomator.strongETag
import com.lunaexplorer.core.OperationControl
import com.lunaexplorer.core.ReadBudget
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.ClosedChannelException
import java.nio.channels.SeekableByteChannel
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Response

private const val BLOCK_SIZE = 64 * 1024
private val RANGE = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)

internal class WebDavRangeReader(
    override val budget: ReadBudget,
    private val callFor: (range: String, version: String?) -> Call,
) : RemoteBlockReader {
    private val operation = OperationControl.current
    private var size: Long? = null
    private var version: String? = null
    private var active: Call? = null
    private val streaming = if (budget.wholeFile) StreamingRemoteReader(::checkCancelled, ::openTail) else null
    @Volatile private var closed = false

    suspend fun open(): SeekableByteChannel? = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { close() }
            try {
                val first = ByteArray(BLOCK_SIZE)
                val count = read(0, first, 0, first.size)
                val channel = if (count < 0) null else RemoteChannel(this@WebDavRangeReader, checkNotNull(size), BLOCK_SIZE,
                    if (count == first.size) first else first.copyOf(count))
                continuation.resume(channel) { _, abandoned, _ -> abandoned?.close() }
            } catch (error: Exception) {
                continuation.resumeWithException(error)
            }
        }
    }

    override fun checkCancelled() {
        if (operation?.cancelled == true) throw CancellationException("Operation cancelled")
        if (closed) throw ClosedChannelException()
        budget.checkCancelled()
    }

    override fun read(offset: Long, into: ByteArray, at: Int, length: Int): Int = budget.read(length) { allowed ->
        checkCancelled()
        if (streaming != null && version != null) {
            try {
                return@read streaming.read(offset, into, at, allowed)
            } catch (error: IOException) {
                checkCancelled()
                if (error is StorageException) throw error
                throw error.webDavError()
            }
        }
        val end = Math.addExact(offset, allowed - 1L)
        val call = callFor("bytes=$offset-$end", version)
        synchronized(this) {
            if (closed) throw ClosedChannelException()
            active = call
        }
        try {
            operation?.onCancelIo(call::cancel).use {
                checkCancelled()
                call.execute().use { response ->
                    try {
                        consume(response, offset, end, into, at).also { count ->
                            // An ignored Range can be a multi-gigabyte response. Never drain it on close.
                            if (count <= 0 || response.body?.contentLength() == -1L) call.cancel()
                        }
                    } catch (error: Exception) {
                        call.cancel()
                        throw error
                    }
                }
            }
        } catch (error: IOException) {
            checkCancelled()
            throw error.webDavError()
        } finally {
            synchronized(this) { active = null }
        }
    }

    private fun openTail(offset: Long): InputStream {
        val end = checkNotNull(size) - 1
        val call = callFor("bytes=$offset-$end", checkNotNull(version))
        synchronized(this) {
            if (closed) throw ClosedChannelException()
            active = call
        }
        val registration = operation?.onCancelIo(call::cancel)
        var response: Response? = null
        fun release() {
            call.cancel()
            try { response?.close() } finally {
                registration?.close()
                synchronized(this) { active = null }
            }
        }
        try {
            checkCancelled()
            val reply = call.execute()
            response = reply
            if (validate(reply, offset, end) != end - offset + 1) invalid()
            return object : FilterInputStream(checkNotNull(reply.body).byteStream()) {
                override fun close() = release()
            }
        } catch (failure: Throwable) {
            release()
            throw failure
        }
    }

    private fun validate(response: Response, offset: Long, end: Long): Long {
        checkCancelled()
        if (size == null) {
            if (response.code == 200) return -1
            if (response.code == 416) {
                if (response.header("Content-Range") != "bytes */0") return -1
                size = 0
                return 0
            }
        }
        when (response.code) {
            206 -> Unit
            412, 416 -> changed()
            else -> failHttp("GET", response.code)
        }
        val match = RANGE.matchEntire(response.headers("Content-Range").singleOrNull().orEmpty()) ?: invalid()
        val first = match.groupValues[1].toLongOrNull() ?: invalid()
        val last = match.groupValues[2].toLongOrNull() ?: invalid()
        if (match.groupValues[3] == "*") {
            if (size != null) changed()
            return -1
        }
        val total = match.groupValues[3].toLongOrNull() ?: invalid()
        val tag = response.headers("ETag").singleOrNull()?.takeIf(::strongETag)
        if (size != null && (tag != version || size != total)) changed()
        if (first != offset || first > last || last != minOf(end, total - 1)) invalid()
        val count = last - first + 1
        val body = response.body ?: invalid()
        if (body.contentLength() >= 0 && body.contentLength() != count) invalid()
        if (response.headers("Content-Encoding").any { !it.equals("identity", ignoreCase = true) }) invalid()
        // Never splice reads from unversioned files. One complete response needs no validator.
        if (tag == null && count != total) return -1
        version = tag
        size = total
        return count
    }

    private fun consume(response: Response, offset: Long, end: Long, into: ByteArray, at: Int): Int {
        val count = validate(response, offset, end).toInt()
        if (count <= 0) return count
        val input = checkNotNull(response.body).byteStream()
        var received = 0
        while (received < count) {
            checkCancelled()
            val got = input.read(into, at + received, count - received)
            if (got <= 0) invalid()
            received += got
        }
        checkCancelled()
        return received
    }

    override fun close() {
        val call = synchronized(this) {
            closed = true
            active
        }
        call?.cancel()
        streaming?.close()
    }

    private fun invalid(): Nothing = throw StorageException(StorageError.IO, "Invalid WebDAV byte range")
    private fun changed(): Nothing = throw StorageException(StorageError.CONFLICT, "The WebDAV file changed")
}
