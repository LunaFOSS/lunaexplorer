package com.lunaexplorer.app.storage

import com.lunaexplorer.core.ReadBudget
import com.lunaexplorer.core.ReadBudgetExceeded
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import kotlinx.coroutines.CancellationException
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class BufferedNetworkReadsTest {
    @Test fun `small nearby seeks share a download and the original budget is charged once`() {
        val bytes = ByteArray(256 * 1024) { (it % 251).toByte() }
        val source = SeekableInMemoryByteChannel(bytes)
        source.position(42L)
        var cancelled = false
        val budget = ReadBudget(100) { if (cancelled) throw CancellationException() }
        var reads = 0
        val remote = object : SeekableByteChannel by source {
            override fun read(dst: ByteBuffer): Int = budget.read(dst.remaining()) { allowed ->
                reads++
                val limit = dst.limit()
                dst.limit(dst.position() + minOf(allowed, 64))
                try { source.read(dst) } finally { dst.limit(limit) }
            }
        }
        val buffered = remote.bufferedForNetworkReads(budget)
        buffered.use {
            val target = ByteBuffer.allocate(10)
            assertEquals(42L, it.position())
            assertEquals(10, it.read(target))
            assertEquals(bytes[42], target[0])
            target.clear()
            it.position(135L)
            assertEquals(7, it.read(target))
            assertEquals(bytes[135], target[0])
            assertEquals(2, reads)
            assertEquals(100L, budget.bytesRead)
            assertThrows(ReadBudgetExceeded::class.java) { it.read(target) }
            it.position(42L)
            cancelled = true
            assertThrows(CancellationException::class.java) { it.read(target) }
        }
        assertFalse(source.isOpen)
        assertThrows(ClosedChannelException::class.java) { buffered.position() }
    }

    @Test fun `read only channel supports empty buffers and seeks beyond EOF but rejects negative offsets`() {
        val source = SeekableInMemoryByteChannel(byteArrayOf(1, 2, 3))
        source.bufferedForNetworkReads(ReadBudget(10)).use {
            assertThrows(IllegalArgumentException::class.java) { it.position(-1) }
            it.position(10L)
            assertEquals(-1, it.read(ByteBuffer.allocate(1)))
            assertEquals(0, it.read(ByteBuffer.allocate(0)))
            assertThrows(NonWritableChannelException::class.java) { it.write(ByteBuffer.allocate(1)) }
        }
    }
}
