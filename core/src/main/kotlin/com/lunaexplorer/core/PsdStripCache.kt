package com.lunaexplorer.core

import java.io.Closeable
import java.io.DataInputStream

// Scratch space for one zoom region or export. Keep row tables and ZIP streams only for
// sequential strips, never between independent renders or edits.
internal class PsdStripCache(private val reuseRows: Boolean = true) : Closeable {
    private val readers = HashMap<PsdRange, PsdRows>()
    private var offsetsLeft = 24 * 1024 * 1024
    private val streams = HashMap<PsdRange, Cursor>()
    val packedBuffer by lazy { ByteArray(PACKED_BUFFER_SIZE) }
    val groups = ArrayList<IntArray>()
    private var raster = IntArray(0)
    private var base = IntArray(0)

    class Cursor(val input: DataInputStream, val next: Int)

    fun hasReader(range: PsdRange) = range in readers

    fun reader(source: PsdSource, range: PsdRange, header: PsdHeader, width: Int, height: Int): PsdRows {
        readers[range]?.let { return it }
        val rows = PsdRows(source, range, header.version, width, height, header.depth, 1)
        val cost = if (rows.compression == 1) (height + 1) * 4 else 0
        if (reuseRows && cost <= offsetsLeft) {
            offsetsLeft -= cost
            readers[range] = rows
        }
        return rows
    }

    fun resume(range: PsdRange, first: Int): Cursor? {
        val cursor = streams.remove(range) ?: return null
        if (cursor.next <= first) return cursor
        cursor.input.close()
        return null
    }

    fun skippedRows(range: PsdRange, first: Int): Int = streams[range]?.next?.takeIf { it <= first } ?: 0

    fun retain(range: PsdRange, input: DataInputStream, next: Int): Boolean {
        // Each open inflater also retains a native window.
        if (!reuseRows || streams.size >= 256) return false
        streams[range] = Cursor(input, next)
        return true
    }

    // The clipping base stays alive while its overlying raster is read.
    fun scratch(count: Int, isolate: Boolean): IntArray {
        if (isolate) {
            if (base.size < count) base = IntArray(count)
            return base
        }
        if (raster.size < count) raster = IntArray(count)
        return raster
    }

    override fun close() {
        for (cursor in streams.values) cursor.input.close()
        streams.clear()
        groups.clear()
        readers.clear()
    }
}
