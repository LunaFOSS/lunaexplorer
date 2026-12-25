package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.zip.DeflaterOutputStream
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PsdLayerRenderingTest {
    @Test fun `dense overlapping ZIP layers preserve the sampling grid across preview strips`() {
        val width = 1037
        val height = 1039
        val pixels = ByteArray(width * height) { ((it / width * 3 + it % width) % 151).toByte() }
        val document = PsdDocument.read(layered(width, height, 65, pixels, canvas = 6684))
        val layers = document.layers.mapIndexed { index, layer ->
            layer.copy(visible = true, opacity = if (index == 64) 255 else 180)
        }
        val tile = document.renderRegion(3, 5, 1027, 1027, layers, sampling = 2)!!
        assertEquals(514, tile.width)
        assertEquals(514, tile.height)
        assertArrayEquals(IntArray(514 * 514) {
            val gray = pixels[(5 + it / 514 * 2) * width + 3 + it % 514 * 2].toInt() and 255
            0xff000000.toInt() or (gray * 0x010101)
        }, tile.argb)
    }

    @Test fun `a large tile can exceed the working buffer budget without losing pixels`() {
        withDocument(canvas = 6684) { document, _ ->
            val layers = document.layers.map { it.copy(visible = true, opacity = 180) }
            val small = document.renderRegion(0, 0, 512, 384, layers)!!
            val large = document.renderRegion(0, 0, 2048, 2048, layers)!!
            val expected = IntArray(2048 * 2048)
            repeat(384) { y -> small.argb.copyInto(expected, y * 2048, y * 512, (y + 1) * 512) }
            assertArrayEquals(expected, large.argb)
        }
    }

    @Test fun `fully transparent regions skip color reads and preserve visible pixels in other regions`() {
        val alpha = ByteArray(512 * 384).apply { this[lastIndex] = -128 }
        withDocument(canvas = 6684, alpha = alpha) { document, channel ->
            val before = channel.loaded
            val blank = document.renderRegion(0, 0, 512, 383)!!
            assertTrue(blank.argb.all { it == 0 })
            assertTrue("Read ${channel.loaded - before} bytes for empty pixels", channel.loaded - before < 32768)
            val visible = document.renderRegion(510, 383, 2, 1)!!
            val gray = Random(100).nextBytes(512 * 384).last().toInt() and 255
            assertArrayEquals(intArrayOf(0, 0x80000000.toInt() or (gray * 0x010101)), visible.argb)
        }
    }

    @Test fun `cancellation during a split render leaves the next zoom request independent`() {
        withDocument(canvas = 6684) { document, channel ->
            val layers = document.layers.map { it.copy(visible = true, opacity = 180) }
            val start = channel.loaded
            assertThrows(CancellationException::class.java) {
                document.renderRegion(0, 0, 2048, 2048, layers) {
                    if (channel.loaded - start > 256 * 1024) throw CancellationException()
                }
            }
            assertTrue(channel.isOpen)
            val next = document.renderRegion(400, 300, 112, 84, layers)!!
            val whole = document.renderRegion(0, 0, 2048, 2048, layers)!!
            assertArrayEquals(next.argb, IntArray(112 * 84) { whole.argb[(300 + it / 112) * 2048 + 400 + it % 112] })
        }
    }

    @Test fun `large hidden ZIP layers do not disable the visible layer preview`() {
        val encoded = layered(2048, 2048, 36, ByteArray(2048 * 2048) { 127 })
        val document = PsdDocument.read(encoded)
        assertTrue(document.canPreviewLayerVisibility)
        val edited = document.layers.map { if (it.visible) it.copy(opacity = 128) else it }
        val image = document.render(edited, 64)!!
        assertEquals(64, image.width)
        assertArrayEquals(IntArray(64 * 64) { 0x807f7f7f.toInt() }, image.argb)
    }

    @Test fun `a second opacity change reuses sampled channels but keeps its own alpha`() {
        withDocument(canvas = 6684) { document, channel ->
            fun render(alpha: Int) = document.render(document.layers.map { it.copy(opacity = alpha) }, 128)!!
            val first = render(100)
            val before = channel.loaded
            val second = render(200)
            assertEquals(before, channel.loaded)
            assertEquals(100, first.argb.first() ushr 24)
            assertArrayEquals(first.argb.map { if (it == 0) 0 else (it and 0x00ffffff) or (200 shl 24) }.toIntArray(), second.argb)
        }
    }

    @Test fun `exporting strips reads each compressed channel once and reproduces every pixel`() {
        withDocument { document, channel ->
            val edited = document.layers.map { it.copy(visible = true, opacity = 180) }
            val expected = document.renderRegion(0, 0, document.width, document.height, edited)!!
            val before = channel.loaded
            val result = IntArray(expected.argb.size)
            document.withRenderedRows(edited, {}) { read ->
                for (row in 0 until document.height step 11) {
                    read(row, minOf(11, document.height - row)).copyInto(result, row * document.width)
                }
            }
            assertArrayEquals(expected.argb, result)
            assertTrue(channel.loaded - before <= channel.size() + 65536)
        }
    }

    @Test fun `cancelling an export discards its decoder state and leaves the document open`() {
        withDocument { document, channel ->
            val edited = document.layers.map { it.copy(visible = true, opacity = 140) }
            var cancel = false
            assertThrows(CancellationException::class.java) {
                document.withRenderedRows(edited, { if (cancel) throw CancellationException() }) { read ->
                    read(0, 3)
                    cancel = true
                    read(3, 5)
                }
            }
            assertTrue(channel.isOpen)
            val expected = document.renderRegion(0, 3, document.width, 5, edited)!!
            document.withRenderedRows(edited, {}) { read -> assertArrayEquals(expected.argb, read(3, 5)) }
        }
    }

    private fun withDocument(canvas: Int? = null, alpha: ByteArray? = null, test: (PsdDocument, MeteredChannel) -> Unit) {
        val path = Files.createTempFile("luna-layers-", ".psd")
        try {
            Files.write(path, layered(512, 384, 2, Random(100).nextBytes(512 * 384), canvas, alpha))
            Files.newByteChannel(path).use { file ->
                val channel = MeteredChannel(file)
                test(PsdDocument.read(channel), channel)
            }
        } finally { Files.deleteIfExists(path) }
    }

    private class MeteredChannel(private val source: SeekableByteChannel) : SeekableByteChannel by source {
        var loaded = 0L
        override fun read(dst: ByteBuffer) = source.read(dst).also { loaded += it }
    }

    private fun layered(width: Int, height: Int, count: Int, pixels: ByteArray, canvas: Int? = null,
        alpha: ByteArray? = null): ByteArray {
        fun data(block: DataOutputStream.() -> Unit) = ByteArrayOutputStream().apply {
            DataOutputStream(this).use(block)
        }.toByteArray()
        fun compress(plane: ByteArray) = data {
            writeShort(2)
            DeflaterOutputStream(this).use { it.write(plane) }
        }
        val channel = compress(pixels)
        val transparency = alpha?.let(::compress)
        val info = data {
            writeShort(count)
            repeat(count) { id ->
                writeInt(0); writeInt(0); writeInt(height); writeInt(width)
                writeShort(if (transparency == null) 3 else 4)
                repeat(3) { writeShort(it); writeInt(channel.size) }
                if (transparency != null) { writeShort(-1); writeInt(transparency.size) }
                writeBytes("8BIMnorm")
                writeByte(255); writeByte(0); writeByte(if (id == 0) 8 else 10); writeByte(0)
                writeInt(12); writeInt(0); writeInt(0); writeInt(0)
            }
            repeat(count) {
                repeat(3) { write(channel) }
                if (transparency != null) write(transparency)
            }
            if (size() % 2 == 1) writeByte(0)
        }
        return data {
            writeBytes("8BPS"); writeShort(1); write(ByteArray(6))
            writeShort(3); writeInt(canvas ?: height); writeInt(canvas ?: width); writeShort(8); writeShort(3)
            writeInt(0); writeInt(0)
            writeInt(info.size + 8); writeInt(info.size); write(info); writeInt(0)
        }
    }
}
