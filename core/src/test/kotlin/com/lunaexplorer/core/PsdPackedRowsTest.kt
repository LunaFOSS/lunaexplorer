package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PsdPackedRowsTest {
    @Test fun `large PackBits strips read contiguous rows in batches and share one size table`() {
        val height = 1800
        val width = 6528
        val packed = List(height) { y ->
            ByteArray(width / 64) { if (it % 2 == 0) -127 else y.toByte() }
        }
        val source = CountingSource(encode(packed))
        val rows = PsdRows(source, PsdRange(0, source.size), 1, width, height, 8, 1)
        var count = 0
        PsdStripCache().use { strips ->
            for (top in 0 until height step 900) {
                rows.read(PsdRenderArea(0, top, width, top + 900, 1), 1, {}, strips) { _, y, pixels, _ ->
                    assertEquals(count++, y)
                    assertTrue(pixels.all { it == y.toByte() })
                }
            }
        }
        assertEquals(height, count)
        assertEquals(source.size, source.bytes)
        assertTrue("Made ${source.calls} reads", source.calls < 32)
    }

    @Test fun `local previews combine nearby sampled rows within the selected portion of each plane`() {
        val packed = List(6500) { y -> byteArrayOf(-127, y.toByte()) }
        val source = CountingSource(encode(packed), packedReadAhead = 8192)
        val rows = PsdRows(source, PsdRange(0, source.size), 1, 128, packed.size, 8, 1)
        val selected = mutableListOf<Int>()
        rows.read(PsdRenderArea(0, 500, 128, 6200, 7), 1, {}) { _, y, pixels, _ ->
            assertTrue(pixels.all { it == y.toByte() })
            selected += y
        }
        assertEquals((500 until 6200 step 7).toList(), selected)
        assertTrue(source.bytes <= 2 + 2 * packed.size + 2 * (selected.last() + 1 - selected.first()))
        assertTrue("Made ${source.calls} reads", source.calls < 16)
    }

    @Test fun `sampling skips compressed rows between the requested rows and planes`() {
        val packed = List(12) { byteArrayOf(-3, it.toByte()) }
        val source = CountingSource(encode(packed))
        val rows = PsdRows(source, PsdRange(0, source.size), 1, 4, 4, 8, 3)
        val values = mutableListOf<Int>()
        rows.read(PsdRenderArea(0, 1, 4, 4, 2), 2, {}) { _, _, bytes, _ -> values += bytes[0].toInt() }
        assertEquals(listOf(1, 3, 5, 7), values)
        assertEquals(2 + 8 * 2 + 4 * 2, source.bytes)
    }

    @Test fun `PackBits tiles unpack only the covered bytes including unaligned bitmap edges`() {
        val padding = ByteArray(48) { if (it % 2 == 0) -127 else 0 }
        val literal = ByteArray(128) { it.toByte() }
        val packed = padding + byteArrayOf(127) + literal + byteArrayOf(-127, 7, 127) + literal + padding
        val source = PsdMemorySource(encode(listOf(packed), wide = true))
        val expected = literal.copyOfRange(72, 128) + ByteArray(128) { 7 } + literal.copyOfRange(0, 40)
        for (depth in listOf(1, 8, 16, 32)) {
            val rows = PsdRows(source, PsdRange(0, source.size), 2, 6528 * 8 / depth, 1, depth, 1)
            val first = 3144 * 8 / depth
            val left = if (depth == 1) first + 5 else first
            val right = if (depth == 1) 3368 * 8 - 3 else 3368 * 8 / depth
            rows.read(PsdRenderArea(left, 0, right, 1, 1), 1, {}) { _, _, pixels, firstX ->
                assertEquals(first, firstX)
                assertArrayEquals(expected, pixels)
            }
            rows.read(PsdRenderArea(3208 * 8 / depth, 0, 3216 * 8 / depth, 1, 1), 1, {}) { _, _, pixels, _ ->
                assertArrayEquals(ByteArray(8) { 7 }, pixels)
            }
        }
    }

    @Test fun `long PSB rows handle literal and repeat packets across input blocks and allow cancellation`() {
        val literal = ByteArray(128) { it.toByte() }
        val row = ByteArray(65_500) { -128 } + byteArrayOf(127) + literal + ByteArray(65_442) { -128 } + byteArrayOf(-127, 8)
        val data = encode(listOf(row), wide = true)
        val source = CountingSource(data)
        val rows = PsdRows(source, PsdRange(0, source.size), 2, 256, 1, 8, 1)
        val area = PsdRenderArea(0, 0, 256, 1, 1)
        assertThrows(CancellationException::class.java) {
            rows.read(area, 1, { if (source.bytes > 1000) throw CancellationException() }) { _, _, _, _ -> error("Decoded after cancellation") }
        }
        assertTrue(source.bytes < source.size)
        rows.read(area, 1, {}) { _, _, pixels, _ ->
            assertArrayEquals(literal + ByteArray(128) { 8 }, pixels)
        }
        rows.read(PsdRenderArea(11, 0, 218, 1, 3), 1, {}) { _, _, pixels, firstX ->
            assertEquals(11, firstX)
            assertArrayEquals(literal.copyOfRange(11, 128) + ByteArray(88) { 8 }, pixels)
        }
    }

    @Test fun `wide size tables reach late rows and reject lengths outside the channel`() {
        val height = 18_000
        val data = encode(List(height) { byteArrayOf(0, it.toByte()) }, wide = true)
        fun readLast() {
            val rows = PsdRows(PsdMemorySource(data), PsdRange(0, data.size), 2, 1, height, 8, 1)
            rows.read(PsdRenderArea(0, height - 1, 1, height, 1), 1, {}) { _, _, pixels, _ ->
                assertEquals((height - 1).toByte(), pixels.single())
            }
        }
        readLast()
        val lastSize = 2 + 4 * (height - 1)
        for (highByte in byteArrayOf(-1, 1)) {
            data[lastSize] = highByte
            assertThrows(IOException::class.java) { readLast() }
        }
    }

    @Test fun `malformed PackBits packets cannot consume the next row or overrun the output`() {
        for (bad in listOf(byteArrayOf(1, 3), byteArrayOf(-1), byteArrayOf(-2, 9), byteArrayOf(0, 5))) {
            val source = PsdMemorySource(encode(listOf(bad, byteArrayOf(-1, 8))))
            val rows = PsdRows(source, PsdRange(0, source.size), 1, 2, 2, 8, 1)
            assertThrows(IOException::class.java) {
                rows.read(PsdRenderArea(0, 0, 2, 2, 1), 1, {}) { _, _, _, _ -> error("Decoded invalid row") }
            }
        }
    }

    @Test fun `cropped rows still validate packets after the last requested pixel`() {
        for (suffix in listOf(byteArrayOf(1, 3), byteArrayOf(-1), byteArrayOf(-2, 9), byteArrayOf(0, 5))) {
            val source = PsdMemorySource(encode(listOf(byteArrayOf(-1, 4) + suffix, byteArrayOf(-3, 8))))
            val rows = PsdRows(source, PsdRange(0, source.size), 1, 4, 2, 8, 1)
            assertThrows(IOException::class.java) {
                rows.read(PsdRenderArea(1, 0, 2, 2, 1), 1, {}) { _, _, _, _ -> error("Decoded invalid row") }
            }
        }
    }

    private fun encode(rows: List<ByteArray>, wide: Boolean = false): ByteArray = ByteArrayOutputStream().run {
        DataOutputStream(this).use { out ->
            out.writeShort(1)
            rows.forEach { if (wide) out.writeInt(it.size) else out.writeShort(it.size) }
            rows.forEach { out.write(it) }
        }
        toByteArray()
    }

    private class CountingSource(private val data: ByteArray, override val packedReadAhead: Int = 0) : PsdSource(data.size) {
        var calls = 0
        var bytes = 0
        override fun get(position: Int): Byte {
            calls++
            bytes++
            return data[position]
        }
        override fun read(position: Int, bytes: ByteArray, offset: Int, length: Int) {
            calls++
            this.bytes += length
            data.copyInto(bytes, offset, position, position + length)
        }
    }
}
