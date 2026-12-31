package com.lunaexplorer.core

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SeekableByteChannel

class ApkIconResources internal constructor(
    table: () -> ApkIconTable?,
    private val load: (String) -> ByteArray?,
    private val cancel: () -> Unit,
) {
    private val data by lazy(LazyThreadSafetyMode.NONE, table)
    private val resolved = mutableMapOf<Int, List<String>>()
    private val assets = mutableMapOf<String, ByteArray?>()

    fun variants(reference: String): List<String> {
        if (!reference.startsWith("@0x")) return listOf(reference)
        val results = linkedSetOf<String>()
        val visited = mutableSetOf<Int>()
        fun resolve(value: String, depth: Int) {
            cancel()
            if (depth > 8 || results.size >= 32) return
            if (!value.startsWith("@0x")) {
                results.add(value)
                return
            }
            val id = value.drop(3).toUIntOrNull(16)?.toInt() ?: return
            if (id ushr 24 == 1) {
                results.add(value)
                return
            }
            if (!visited.add(id)) return
            val values = resolved.getOrPut(id) {
                require(resolved.size < 64)
                data?.values(id).orEmpty()
            }
            values.forEach { resolve(it, depth + 1) }
        }
        resolve(reference, 0)
        return results.toList()
    }

    fun asset(path: String): ByteArray? {
        cancel()
        if (!path.startsWith("res/") || path.length > 1024) return null
        if (path !in assets) {
            require(assets.size < 16)
            assets[path] = load(path)
        }
        return assets[path]
    }
}

// A stored resources.arsc can be much larger than the thumbnail budget. Skip unrelated pools and values.
internal class ApkIconTable(
    private val source: SeekableByteChannel,
    private val start: Long,
    length: Long,
    private val cancel: () -> Unit,
) : AndroidBinaryXml.PoolReader {
    private data class Type(val at: Int, val offsets: Int, val end: Int, val density: Int)
    private data class Value(val kind: Int, val data: Int)

    override val size = length.toInt()
    private val types = mutableMapOf<Int, MutableList<Type>>()
    private val window = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
    private var base = -1
    private var reads = 0
    private var chunks = 0
    private val pool: Int

    init {
        require(length in 12L..Int.MAX_VALUE.toLong() && start >= 0 && start <= source.size() - length)
        require(u16(0) == 2 && u32(4) == size)
        pool = u16(2)
        walk(pool, size, 0x0200) { pkg, content, end ->
            if (content - pkg < 284) return@walk
            val packageId = u32(pkg + 8)
            val offset = if (content - pkg >= 288) u32(pkg + 284) else 0
            walk(content, end, 0x0201) { chunk, offsets, limit ->
                if (offsets - chunk >= 36) {
                    val type = u8(chunk + 8) + offset
                    val key = (packageId shl 8) or type
                    types.getOrPut(key) { mutableListOf() }.add(Type(chunk, offsets, limit, u16(chunk + 34)))
                }
            }
        }
    }

    private fun indexAt(at: Int, count: Int): Int {
        require(at >= 0 && count in 0..window.capacity() && at <= size - count)
        if (base < 0 || at < base || at - base > window.limit() - count) {
            require(++reads <= 1024)
            base = at
            window.clear().limit(minOf(window.capacity(), size - base))
            source.position(start + at)
            while (window.hasRemaining()) {
                cancel()
                if (source.read(window) <= 0) throw IOException("Short APK resource table")
            }
        }
        return at - base
    }

    override fun u8(at: Int) = window.get(indexAt(at, 1)).toInt() and 255
    override fun u16(at: Int) = window.getShort(indexAt(at, 2)).toInt() and 0xffff
    override fun u32(at: Int) = window.getInt(indexAt(at, 4))
    override fun utf8(at: Int, length: Int) =
        if (length > 1024) "" else String(window.array(), indexAt(at, length), length, Charsets.UTF_8)
    override fun utf16(at: Int, units: Int) =
        if (units > 1024) "" else String(window.array(), indexAt(at, units * 2), units * 2, Charsets.UTF_16LE)

    private fun walk(start: Int, end: Int, type: Int, visit: (Int, Int, Int) -> Unit) {
        var at = start
        while (at <= end - 8) {
            cancel()
            require(++chunks <= 65_536)
            val kind = u16(at)
            val header = u16(at + 2)
            val length = u32(at + 4)
            require(header >= 8 && length in header..end - at)
            if (kind == type) visit(at, at + header, at + length)
            at += length
        }
    }

    fun values(id: Int): List<String> {
        val variants = mutableMapOf<Value, Int>()
        for (type in types[id ushr 16].orEmpty()) {
            cancel()
            value(id and 0xffff, type)?.let { variants[it] = type.density }
            if (variants.size == 32) break
        }
        return variants.entries.sortedByDescending { it.value }.mapNotNull { (value, _) ->
            when (value.kind) {
                1 -> "@0x" + value.data.toUInt().toString(16)
                3 -> AndroidBinaryXml.resourceString(this, pool, value.data)
                in 0x1c..0x1f -> "#" + value.data.toUInt().toString(16).padStart(8, '0')
                else -> null
            }
        }
    }

    private fun value(index: Int, type: Type): Value? {
        val (chunk, offsets, end) = type
        val count = u32(chunk + 12)
        val flags = u8(chunk + 9)
        val values = chunk + u32(chunk + 16)
        require(values in offsets..end && count in 0..65536)
        val offset = when {
            flags and 1 != 0 -> { // Sparse index, offsets in four-byte units.
                require(count <= (values - offsets) / 4)
                var low = 0
                var high = count
                while (low < high) {
                    val mid = (low + high) ushr 1
                    if (u16(offsets + mid * 4) < index) low = mid + 1 else high = mid
                }
                if (low == count || u16(offsets + low * 4) != index) return null
                u16(offsets + low * 4 + 2) * 4
            }
            index >= count -> return null
            flags and 2 != 0 -> {
                require(count <= (values - offsets) / 2)
                u16(offsets + index * 2).takeUnless { it == 0xffff }?.times(4) ?: return null
            }
            else -> {
                require(count <= (values - offsets) / 4)
                u32(offsets + index * 4).takeIf { it >= 0 } ?: return null
            }
        }
        if (offset > end - values - 8) return null
        val at = values + offset
        val format = u16(at + 2)
        if (format and 1 != 0) return null
        // Compact entries store the type in flags and the value directly in the entry.
        if (format and 8 != 0) return Value(format ushr 8, u32(at + 4))
        val header = u16(at)
        if (header !in 8..end - at - 8) return null
        val value = at + header
        return if (u16(value) >= 8) Value(u8(value + 3), u32(value + 4)) else null
    }
}
