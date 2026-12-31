package com.lunaexplorer.app.storage

import com.lunaexplorer.app.debug.DebugLog
import com.lunaexplorer.core.BudgetedReads
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationControl
import com.lunaexplorer.core.ReadBudget
import com.lunaexplorer.core.ReadBudgetExceeded
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.util.concurrent.atomic.AtomicBoolean

private const val SLOW_READ_MS = 1_000L

// The caller can leave while open is blocking, before it has received the handle to close.
internal suspend fun <T : Closeable> openRemoteHandle(open: suspend () -> T): T {
    val caller = currentCoroutineContext()
    caller.ensureActive()
    val opened = withContext(NonCancellable) { open() }
    if (!caller.isActive) {
        withContext(NonCancellable + Dispatchers.IO) { runCatching { opened.close() } }
        caller.ensureActive()
    }
    return opened
}

interface RemoteReader : Closeable {
    /** Returns -1 at EOF. */
    fun read(offset: Long, into: ByteArray, at: Int, length: Int): Int
}

// A version-pinned HTTP body can serve a long run of reads after a seek.
internal class StreamingRemoteReader(
    private val checkCancelled: () -> Unit,
    private val open: (Long) -> InputStream,
) : RemoteReader {
    private var next = 0L
    private var stream: InputStream? = null
    private var closed = false

    override fun read(offset: Long, into: ByteArray, at: Int, length: Int): Int {
        if (length == 0) return 0
        checkCancelled()
        val current = synchronized(this) {
            if (closed) throw ClosedChannelException()
            stream.also { if (offset != next) stream = null }
        }
        val input = if (current != null && offset == next) current else {
            current?.close()
            checkCancelled()
            val opened = open(offset)
            val accepted = synchronized(this) {
                if (!closed) stream = opened
                !closed
            }
            if (!accepted) {
                opened.close()
                throw ClosedChannelException()
            }
            next = offset
            opened
        }
        var count = 0
        while (count < length) {
            checkCancelled()
            val n = input.read(into, at + count, length - count)
            if (n <= 0) throw IOException("Remote stream ended early")
            next += n
            count += n
        }
        return count
    }

    override fun close() {
        synchronized(this) {
            closed = true
            stream.also { stream = null }
        }?.close()
    }
}

internal interface RemoteBlockReader : RemoteReader {
    val budget: ReadBudget?
    fun checkCancelled()
}

open class RemoteFailure(val reason: StorageError, message: String, cause: Throwable? = null) : Exception(message, cause)

// Retry matching failures once on a reopened file; expose remote failures as IOExceptions.
internal class RemoteReading(
    reader: RemoteReader,
    private val label: String,
    override val budget: ReadBudget? = null,
    private val tag: String = "Smb",
    private val retryOn: StorageError = StorageError.DISCONNECTED,
    private val reopen: () -> RemoteReader,
) : RemoteBlockReader {
    private val control = OperationControl.current
    @Volatile private var current: RemoteReader? = reader
    @Volatile private var closed = false

    override fun checkCancelled() {
        if (control?.cancelled == true) throw CancellationException("Read cancelled")
        budget?.checkCancelled()
    }

    private fun readRaw(offset: Long, into: ByteArray, at: Int, length: Int): Int {
        checkCancelled()
        val reader = current ?: throw ClosedChannelException()
        return budget?.read(length) { allowed -> reader.read(offset, into, at, allowed) }
            ?: reader.read(offset, into, at, length)
    }

    override fun read(offset: Long, into: ByteArray, at: Int, length: Int): Int {
        if (closed) throw ClosedChannelException()
        val started = System.nanoTime()
        return try {
            readRaw(offset, into, at, length).also {
                val took = DebugLog.millisSince(started)
                if (took >= SLOW_READ_MS) DebugLog.i(tag) { "Read of $length bytes of $label at $offset took $took ms" }
            }
        } catch (dropped: RemoteFailure) {
            checkCancelled()
            if (closed) throw ClosedChannelException()
            val took = DebugLog.millisSince(started)
            if (dropped.reason != retryOn) {
                DebugLog.w(tag, dropped) { "Read of $label at $offset failed after $took ms: ${dropped.reason}" }
                throw IOException(dropped.message, dropped)
            }
            DebugLog.w(tag, dropped) { "Read of $label at $offset found its connection gone after $took ms; opening the file again" }
            budget?.let {
                it.checkCancelled()
                if (it.remaining == 0L) throw ReadBudgetExceeded(it.max)
            }
            val old = synchronized(this) { current.also { current = null } } ?: throw ClosedChannelException()
            runCatching { old.close() }
            checkCancelled()
            if (closed) throw ClosedChannelException()
            val next = try { reopen() } catch (cancelled: CancellationException) { throw cancelled }
            catch (again: Exception) {
                checkCancelled()
                DebugLog.w(tag, again) { "Could not open $label again" }
                throw IOException(again.message ?: dropped.message, again)
            }
            val accepted = synchronized(this) {
                if (closed || control?.cancelled == true) false else { current = next; true }
            }
            if (!accepted) {
                runCatching { next.close() }
                checkCancelled()
                throw ClosedChannelException()
            }
            try { readRaw(offset, into, at, length) } catch (failed: RemoteFailure) {
                checkCancelled()
                DebugLog.w(tag, failed) { "Read of $label at $offset failed again: ${failed.reason}" }
                throw IOException(failed.message, failed)
            }
        }
    }

    override fun close() {
        val held = synchronized(this) {
            closed = true
            current.also { current = null }
        }
        runCatching { held?.close() }
    }
}

internal class RemoteInputStream(private val reading: RemoteReading, private val size: Long) : InputStream() {
    private var position = 0L
    private val buffer = ByteArray(256 * 1024)
    private var buffered = 0
    private var offset = 0

    private fun fill(): Boolean {
        if (position >= size) return false
        val got = reading.read(position, buffer, 0, buffer.size)
        if (got <= 0) return false
        position += got; buffered = got; offset = 0
        return true
    }

    override fun read(): Int {
        reading.checkCancelled()
        if (offset >= buffered && !fill()) return -1
        return buffer[offset++].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        reading.checkCancelled()
        if (len == 0) return 0
        if (offset >= buffered && !fill()) return -1
        val n = minOf(len, buffered - offset)
        System.arraycopy(buffer, offset, b, off, n)
        offset += n
        return n
    }

    override fun close() = reading.close()
}

// Cache small reads so archive headers do not cost a network request per field.
internal class RemoteChannel(
    private val reading: RemoteBlockReader,
    private val size: Long,
    private val block: Int = 64 * 1024,
    initial: ByteArray? = null,
) : SeekableByteChannel {
    private class Block(val start: Long, val bytes: ByteArray, val length: Int)
    private val blocks = ArrayDeque<Block>()
    private var position = 0L
    private val open = AtomicBoolean(true)

    init {
        if (initial != null && initial.isNotEmpty()) blocks.add(Block(0, initial, initial.size))
    }

    private fun checkOpen() {
        if (!open.get()) throw ClosedChannelException()
    }

    @Synchronized override fun read(dst: ByteBuffer): Int {
        checkOpen()
        require(!dst.isReadOnly)
        reading.checkCancelled()
        if (!dst.hasRemaining()) return 0
        if (position >= size) return -1
        val wanted = minOf(dst.remaining().toLong(), size - position).toInt()
        val alreadyFetched = reading.budget != null && blocks.any {
            position >= it.start && position - it.start < it.length
        }
        val got = if (wanted >= block && !alreadyFetched) direct(dst, wanted) else cached(dst, wanted)
        if (got <= 0) return -1
        position += got
        return got
    }

    private fun direct(dst: ByteBuffer, wanted: Int): Int {
        if (dst.hasArray()) {
            val got = reading.read(position, dst.array(), dst.arrayOffset() + dst.position(), wanted)
            if (got > 0) dst.position(dst.position() + got)
            return got
        }
        val chunk = ByteArray(wanted)
        val got = reading.read(position, chunk, 0, wanted)
        if (got > 0) dst.put(chunk, 0, got)
        return got
    }

    private fun cached(dst: ByteBuffer, wanted: Int): Int {
        val budgeted = reading.budget != null
        // With a budget, blocks start at the requested offset so none of the allowance goes on
        // alignment. Without one, blocks are aligned to the block size.
        val start = if (budgeted) position else position - position % block
        val block = blocks.firstOrNull {
            if (budgeted) position >= it.start && position - it.start < it.length else it.start == start
        }?.also { blocks.remove(it); blocks.addLast(it) } ?: fetch(start)
        val from = (position - block.start).toInt()
        if (from >= block.length) return -1
        val n = minOf(wanted, block.length - from)
        dst.put(block.bytes, from, n)
        return n
    }

    private fun fetch(start: Long): Block {
        val budget = reading.budget
        budget?.checkCancelled()
        val remaining = budget?.remaining ?: Long.MAX_VALUE
        if (remaining == 0L) throw ReadBudgetExceeded(requireNotNull(budget).max)
        val bytes = ByteArray(minOf(block.toLong(), size - start, remaining).toInt())
        var filled = 0
        while (filled < bytes.size) {
            // The budget is shared with other handles and can run out mid-block; keep what was
            // already fetched.
            if (filled > 0 && budget?.remaining == 0L) break
            val got = try {
                reading.read(start + filled, bytes, filled, bytes.size - filled)
            } catch (exhausted: ReadBudgetExceeded) {
                if (filled == 0) throw exhausted
                break
            }
            if (got <= 0) break
            filled += got
        }
        return Block(start, bytes, filled).also {
            blocks.addLast(it)
            while (blocks.size > BLOCKS_KEPT) blocks.removeAt(0)
        }
    }

    override fun write(src: ByteBuffer): Int { checkOpen(); throw NonWritableChannelException() }
    @Synchronized override fun position(): Long { checkOpen(); return position }
    @Synchronized override fun position(newPosition: Long): SeekableByteChannel = apply {
        checkOpen()
        require(newPosition >= 0)
        position = newPosition
    }
    override fun size(): Long { checkOpen(); return size }
    override fun truncate(size: Long): SeekableByteChannel { checkOpen(); throw NonWritableChannelException() }
    override fun isOpen(): Boolean = open.get()

    override fun close() {
        if (!open.getAndSet(false)) return
        // Cancel a blocked read before taking its lock to clear the cache.
        try { reading.close() } finally { synchronized(this) { blocks.clear() } }
    }

    private companion object {
        const val BLOCKS_KEPT = 8
    }
}

// Some servers support byte ranges only for individual files with a validator.
internal suspend fun StorageProvider.openViewerChannel(ref: NodeRef): SeekableByteChannel? {
    if (!ref.isVaultEntry && Feature.NETWORK in features && Feature.RANGE_READ !in features && this is BudgetedReads) {
        return openChannel(ref, ReadBudget(Long.MAX_VALUE))
    }
    return openChannel(ref)
}

internal fun SeekableByteChannel.bufferedForNetworkReads(budget: ReadBudget): SeekableByteChannel {
    if (this is RemoteChannel) return this
    val source = this
    try {
        budget.checkCancelled()
        val position = source.position()
        // The source already charges its own reads, including any read-ahead.
        val reader = object : RemoteBlockReader {
            override val budget = budget
            override fun checkCancelled() = budget.checkCancelled()
            override fun read(offset: Long, into: ByteArray, at: Int, length: Int): Int {
                source.position(offset)
                return source.read(ByteBuffer.wrap(into, at, length))
            }
            override fun close() = source.close()
        }
        return RemoteChannel(reader, source.size()).position(position)
    } catch (error: Throwable) {
        try { close() } catch (closing: Exception) { error.addSuppressed(closing) }
        throw error
    }
}
