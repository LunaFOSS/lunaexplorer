package com.lunaexplorer.core

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel

internal abstract class PsdSource(val size: Int) {
    open val packedReadAhead: Int get() = 0

    abstract operator fun get(position: Int): Byte

    abstract fun read(position: Int, bytes: ByteArray, offset: Int, length: Int)

    fun slice(range: PsdRange): ByteArray = ByteArray(range.length).also { read(range.start, it, 0, it.size) }

    fun stream(start: Int, length: Int): InputStream = object : InputStream() {
        private var position = start
        private val end = start + length

        override fun read(): Int = if (position == end) -1 else get(position++).toInt() and 255

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (position == end) return -1
            val count = minOf(length, end - position)
            this@PsdSource.read(position, bytes, offset, count)
            position += count
            return count
        }
    }

    fun writeRange(output: OutputStream, range: PsdRange, checkCancelled: () -> Unit = {}) {
        if (range.length == 0) return
        val buffer = ByteArray(minOf(range.length, 128 * 1024))
        var position = range.start
        while (position < range.end) {
            checkCancelled()
            val count = minOf(range.end - position, buffer.size)
            read(position, buffer, 0, count)
            output.write(buffer, 0, count)
            position += count
        }
    }
}

internal class PsdMemorySource(private val bytes: ByteArray) : PsdSource(bytes.size) {
    override fun get(position: Int) = bytes[position]

    override fun read(position: Int, bytes: ByteArray, offset: Int, length: Int) {
        this.bytes.copyInto(bytes, offset, position, position + length)
    }
}

internal class PsdChannelSource(private val channel: SeekableByteChannel) : PsdSource(channel.psdSize()) {
    private val cache = ByteArray(8192)
    override val packedReadAhead = if (channel is FileChannel) cache.size else 0
    private var start = 0
    private var end = 0

    @Synchronized override fun get(position: Int): Byte {
        if (position !in start until end) {
            val boundary = position - position % cache.size
            val length = minOf(size - boundary, cache.size)
            end = start
            load(boundary, cache, 0, length)
            start = boundary
            end = boundary + length
        }
        return cache[position - start]
    }

    @Synchronized override fun read(position: Int, bytes: ByteArray, offset: Int, length: Int) {
        if (position >= start && position <= end && length <= end - position) {
            cache.copyInto(bytes, offset, position - start, position - start + length)
        } else {
            load(position, bytes, offset, length)
        }
    }

    private fun load(position: Int, bytes: ByteArray, offset: Int, length: Int) {
        if (position < 0 || position > size || length > size - position) throw IOException("Truncated PSD")
        val buffer = ByteBuffer.wrap(bytes, offset, length)
        var sourceOffset = position.toLong()
        if (channel !is FileChannel) channel.position(sourceOffset)
        while (buffer.hasRemaining()) {
            val count = if (channel is FileChannel) channel.read(buffer, sourceOffset) else channel.read(buffer)
            if (count <= 0) throw IOException("Truncated PSD")
            sourceOffset += count
        }
    }
}

private fun SeekableByteChannel.psdSize(): Int {
    val length = size()
    if (length !in 0..Int.MAX_VALUE.toLong()) throw IOException("PSD file is too large")
    return length.toInt()
}
