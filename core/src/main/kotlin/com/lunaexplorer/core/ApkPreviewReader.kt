package com.lunaexplorer.core

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel

data class ApkPreviewFacts(val packageName: String, val versionCode: Long?, val sections: List<ApkSection>)

object ApkPreviewReader {
    private const val MANIFEST = "AndroidManifest.xml"
    private const val ANDROID = "http://schemas.android.com/apk/res/android"
    private const val MIB = 1024 * 1024

    fun inspect(source: SeekableByteChannel, bundle: Boolean, cancel: () -> Unit): ApkPreviewFacts =
        read(source, bundle, cancel) { apk, manifest ->
            val packageName = requireNotNull(manifest.attributes.firstOrNull {
                it.name == "package" && it.namespace == null
            }?.value?.takeIf { it.length in 1..512 })
            val major = manifest.android("versionCodeMajor")?.toUIntOrNull() ?: 0U
            val code = manifest.android("versionCode")?.toUIntOrNull()?.let { (major.toLong() shl 32) or it.toLong() }
            val version = manifest.android("versionName")?.takeUnless { it.startsWith("@") }
            val sdk = manifest.children.firstOrNull { it.name == "uses-sdk" }
            val app = manifest.children.firstOrNull { it.name == "application" }
            val sections = mutableListOf(ApkSection("Package", buildList {
                app?.android("label")?.takeUnless { it.startsWith("@") }?.let { add("Name" to it) }
                add("Package" to packageName)
                version?.let { add("Version" to it) }
                code?.let { add("Version code" to it.toString()) }
                sdk?.android("minSdkVersion")?.let { add("Minimum SDK" to it) }
                sdk?.android("targetSdkVersion")?.let { add("Target SDK" to it) }
                sdk?.android("maxSdkVersion")?.let { add("Maximum SDK" to it) }
                manifest.android("compileSdkVersion")?.let { add("Compiled against SDK" to it) }
                add("Signing certificate" to "Not checked")
            }))
            val architectures = apk.names.filter { it.startsWith("lib/") && it.endsWith(".so") }
                .map { it.removePrefix("lib/").substringBefore('/') }.filter { it.length in 1..64 }.distinct().take(32).sorted().toList()
            if (architectures.isNotEmpty()) {
                sections += ApkSection("Native code", listOf("Architectures" to architectures.joinToString(", ")))
            }
            val permissions = manifest.children.filter { it.name == "uses-permission" || it.name == "uses-permission-sdk-23" }
                .mapNotNull { it.android("name") }.distinct().sorted()
            if (permissions.isNotEmpty()) {
                sections += ApkSection("Permissions requested (${permissions.size})",
                    permissions.take(128).map { it.substringAfterLast('.') to it } + remainder(permissions.size))
            }
            val features = manifest.children.filter { it.name == "uses-feature" }.mapNotNull { feature ->
                feature.android("name")?.let { it to if (feature.android("required") == "false") "optional" else "required" }
            }
            if (features.isNotEmpty()) sections += ApkSection("Features", features.take(128) + remainder(features.size))
            ApkPreviewFacts(packageName, code, sections)
        }

    private fun remainder(count: Int) = if (count > 128) listOf("More" to (count - 128).toString()) else emptyList()

    fun <T : Any> icon(source: SeekableByteChannel, bundle: Boolean, cancel: () -> Unit,
        render: (ApkIconResources, String) -> T?): T? =
        read(source, bundle, cancel, icons = true) { apk, manifest ->
            val app = manifest.children.firstOrNull { it.name == "application" } ?: return@read null
            var remaining = 4 * MIB
            val resources = ApkIconResources(
                table = apk.table,
                load = { path ->
                    val limit = minOf(remaining, if (path.endsWith(".xml")) 512 * 1024 else 2 * MIB)
                    if (limit > 0) apk.member(path, limit)?.also { remaining -= it.size } else null
                },
                cancel = cancel,
            )
            listOfNotNull(app.android("icon"), app.android("roundIcon")).distinct()
                .firstNotNullOfOrNull { render(resources, it) }
        }

    private fun AndroidBinaryXml.Element.android(name: String): String? =
        attributes.firstOrNull { it.name == name && it.namespace == ANDROID }?.value?.takeIf { it.length in 1..1024 }

    private class Contents(
        val names: Sequence<String>,
        val member: (String, Int) -> ByteArray?,
        val table: () -> ApkIconTable?,
    )

    private fun <T> read(source: SeekableByteChannel, bundle: Boolean, cancel: () -> Unit, icons: Boolean = false,
        action: (Contents, AndroidBinaryXml.Element) -> T): T {
        fun parse(apk: Contents): T {
            val bytes = apk.member(MANIFEST, 2 * MIB) ?: throw IOException("Missing APK manifest")
            val manifest = AndroidBinaryXml.decode(bytes)
            cancel()
            require(manifest.name == "manifest")
            return action(apk, manifest)
        }
        fun table(bytes: ByteArray) = ApkIconTable(SeekableInMemoryByteChannel(bytes), 0, bytes.size.toLong(), cancel)
        fun indexed(apk: ZipFile, range: ApkRange) = parse(Contents(
            names = apk.entries.asSequence().map { it.name },
            member = { path, limit ->
                apk.getEntry(path)?.takeIf { it.size in 1..limit.toLong() }?.let { apk.bytes(it, limit, cancel) }
            },
            table = {
                apk.getEntry("resources.arsc")?.let { item ->
                    if (item.method == ZipEntry.STORED && item.size == item.compressedSize) {
                        apk.getRawInputStream(item).close()
                        ApkIconTable(range, item.dataOffset, item.size, cancel)
                    } else table(apk.bytes(item, 4 * MIB, cancel))
                }
            },
        ))
        cancel()
        val range = ApkRange(source, 0, source.size(), cancel)
        return open(range).use { zip ->
            if (!bundle) return@use indexed(zip, range)
            val apks = zip.entries.asSequence().filter { !it.isDirectory && it.name.endsWith(".apk", true) }.toList()
            val base = apks.firstOrNull { it.name.substringAfterLast('/').equals("base.apk", true) }
                ?: apks.firstOrNull { it.name.substringAfterLast('/').equals("base-master.apk", true) }
                ?: apks.filterNot { it.name.substringAfterLast('/').contains("config.", true) }.maxByOrNull { it.size }
                ?: throw IOException("Missing base APK")
            if (base.method == ZipEntry.DEFLATED && base.size > 4L * MIB) {
                return@use DeflatedApk(base.size, icons, cancel) { zip.getInputStream(base) }.use { split ->
                    parse(Contents(split.nativeEntries, split::member) {
                        split.member("resources.arsc", 8 * MIB)?.let(::table)
                    })
                }
            }
            val nested = if (base.method == ZipEntry.STORED && base.size == base.compressedSize) {
                // Resolving the data offset reads only the local header, even for very large bundles.
                zip.getRawInputStream(base).close()
                ApkRange(source, base.dataOffset, base.size, cancel)
            } else {
                val bytes = zip.bytes(base, 4 * MIB, cancel)
                ApkRange(SeekableInMemoryByteChannel(bytes), 0, bytes.size.toLong(), cancel)
            }
            open(nested).use { indexed(it, nested) }
        }
    }

    private fun open(range: ApkRange): ZipFile =
        ZipFile.builder().setSeekableByteChannel(range).setIgnoreLocalFileHeader(true).get().also { range.indexed = true }

    private fun ZipFile.bytes(entry: ZipArchiveEntry, limit: Int, cancel: () -> Unit): ByteArray {
        require(entry.size in 1..limit.toLong() && entry.compressedSize in 1..limit + 65536L)
        require(entry.method == ZipEntry.STORED || entry.method == ZipEntry.DEFLATED)
        val result = ByteArray(entry.size.toInt())
        getInputStream(entry).use { input ->
            var done = 0
            while (done < result.size) {
                cancel()
                val n = input.read(result, done, minOf(result.size - done, 64 * 1024))
                if (n <= 0) throw IOException("Short APK member")
                done += n
            }
            require(input.read() == -1)
        }
        require(CRC32().apply { update(result) }.value == entry.crc)
        return result
    }

    // Commons Compress probes backwards one byte at a time to locate a ZIP comment.
    private class ApkRange(private val source: SeekableByteChannel, private val start: Long, private val length: Long,
        private val cancel: () -> Unit) : SeekableByteChannel by source {
        private var offset = 0L
        private var indexAllowance = 4L * MIB
        var indexed = false
        private val tail = ByteArray(minOf(65535L + 22, length).toInt())
        private val tailStart = length - tail.size
        init {
            require(start >= 0 && length >= 22 && start <= source.size() - length)
            source.position(start + tailStart)
            val dst = ByteBuffer.wrap(tail)
            while (dst.hasRemaining()) {
                cancel()
                if (source.read(dst) <= 0) throw IOException("Short APK directory")
            }
        }

        override fun size(): Long = length
        override fun position(): Long = offset
        override fun position(newPosition: Long): SeekableByteChannel = apply {
            require(newPosition in 0..length)
            offset = newPosition
        }
        override fun read(dst: ByteBuffer): Int {
            cancel()
            val size = minOf(dst.remaining().toLong(), length - offset).toInt()
            if (size == 0) return if (dst.hasRemaining()) -1 else 0
            if (!indexed && size > indexAllowance) throw IOException("APK directory too large")
            val n = if (offset >= tailStart) {
                dst.put(tail, (offset - tailStart).toInt(), size)
                size
            } else {
                source.position(start + offset)
                val old = dst.limit()
                try {
                    dst.limit(dst.position() + size)
                    source.read(dst)
                } finally { dst.limit(old) }
            }
            if (n <= 0) throw IOException("Short APK read")
            if (!indexed) indexAllowance -= n
            offset += n
            return n
        }
        override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()
        override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()
        override fun close() {}
    }
}
