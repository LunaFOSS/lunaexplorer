package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

// A deflated split cannot be sought. Retain a few early resources and replay only for a missed path.
internal class DeflatedApk(
    private val size: Long,
    private val icons: Boolean,
    private val cancel: () -> Unit,
    private val open: () -> InputStream,
) : Closeable {
    private var input: ZipInputStream? = null
    private val buffer = ByteArray(64 * 1024)
    private val saved = mutableMapOf<String, ByteArray>()
    private var available = 4 shl 20
    private val passed = mutableSetOf<Int>()
    private val libraries = linkedSetOf<String>()
    val nativeEntries get() = libraries.asSequence()

    private var outerLeft = 256L shl 20
    private var innerLeft = 256L shl 20
    private var entriesLeft = 65_536

    private fun start(): ZipInputStream {
        input?.close()
        passed.clear()
        val bounded = object : FilterInputStream(open()) {
            var left = size
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                cancel()
                val count = super.read(bytes, offset, length)
                if (count > 0) {
                    outerLeft -= count
                    left -= count
                    if (left < 0 || outerLeft < 0) throw IOException("APK exceeds scan limit")
                }
                return count
            }
        }
        return ZipInputStream(bounded.buffered(buffer.size)).also { input = it }
    }

    fun member(path: String, limit: Int): ByteArray? {
        cancel()
        saved.remove(path)?.let { bytes ->
            available += bytes.size
            return bytes.takeIf { it.size <= limit }
        }
        val zip = input?.takeUnless { path.hashCode() in passed } ?: start()
        while (true) {
            cancel()
            if (--entriesLeft < 0) throw IOException("Too many APK entries")
            val entry = zip.nextEntry ?: return null
            val name = entry.name
            if (name.startsWith("lib/") && name.endsWith(".so") && name.length <= 256 && libraries.size < 256) {
                libraries.add(name)
            }
            val target = name == path
            val save = !target && icons && name.length <= 1024 && name !in saved &&
                (name == "resources.arsc" || name.startsWith("res/"))
            if (save) passed.add(name.hashCode())
            val keep = when {
                target -> limit
                save && saved.size < 1024 -> available
                else -> 0
            }
            var result = if (keep > 0 && entry.size <= keep) ByteArrayOutputStream() else null
            // nextEntry() drains the previous member without checking cancellation or expansion.
            while (true) {
                cancel()
                val count = zip.read(buffer)
                if (count < 0) break
                innerLeft -= count
                if (count == 0 || innerLeft < 0) throw IOException("APK exceeds scan limit")
                if ((result?.size() ?: 0) + count > keep) result = null
                result?.write(buffer, 0, count)
            }
            if (target) return result?.takeIf { it.size() > 0 }?.toByteArray()
            if (result != null && result.size() > 0) {
                available -= result.size()
                saved[name] = result.toByteArray()
            }
        }
    }

    override fun close() { input?.close() }
}
