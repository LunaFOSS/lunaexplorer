package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkPreviewReaderTest {
    @get:Rule val folder = TemporaryFolder()
    private val iconName = "res/obfuscated.png"
    private val icon = byteArrayOf(2, 1, 3, 4)

    private fun manifest() = with(BinaryXmlFixture) {
        val names = listOf(ANDROID_NAMESPACE, "manifest", "package", "com.example.trip", "versionCode",
            "application", "icon", "uses-sdk", "targetSdkVersion", "uses-permission", "name", "android.permission.CAMERA")
        document(names, true, intArrayOf(),
            startElement(1, listOf(attribute(-1, 2, 3, 3, 3), attribute(0, 4, -1, 0x10, 17))),
            startElement(7, listOf(attribute(0, 8, -1, 0x10, 35))), endElement(7),
            startElement(9, listOf(attribute(0, 10, 11, 3, 11))), endElement(9),
            startElement(5, listOf(attribute(0, 6, -1, 1, 0x7f010000))), endElement(5),
            endElement(1))
    }

    private fun resources(): ByteArray {
        val pool = BinaryXmlFixture.document(listOf(iconName), true, intArrayOf()).drop(8).toByteArray()
        val table = ByteBuffer.allocate(12 + pool.size + 288 + 84 + 4 + 16).order(ByteOrder.LITTLE_ENDIAN)
        table.putShort(2).putShort(12).putInt(table.capacity()).putInt(1).put(pool)
        val pkg = table.position()
        table.putShort(0x200).putShort(288).putInt(table.capacity() - pkg).putInt(0x7f)
        table.position(pkg + 288)
        val type = table.position()
        table.putShort(0x201).putShort(84).putInt(104).putInt(1).putInt(1).putInt(88)
        table.putInt(64)
        table.position(type + 84)
        table.putInt(0).putInt(8).putInt(0).putInt(0x03000008).putInt(0)
        return table.array()
    }

    private fun archive(vararg items: Pair<String, ByteArray>) = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { zip ->
            items.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name).apply {
                    method = ZipEntry.STORED
                    size = bytes.size.toLong()
                    crc = CRC32().apply { update(bytes) }.value
                })
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }.toByteArray()

    @Test fun `manifest and icons skip the payload of an APK and of a stored base split`() {
        val apk = archive("AndroidManifest.xml" to manifest(), iconName to icon, "resources.arsc" to resources(),
            "classes.dex" to ByteArray(2 shl 20), "lib/arm64-v8a/libtrip.so" to byteArrayOf(1))
        for (bundle in listOf(false, true)) {
            val input = if (bundle) archive("splits/base.apk" to apk, "config.en.apk" to byteArrayOf()) else apk
            val file = folder.newFile().apply { writeBytes(input) }
            FileChannel.open(file.toPath()).use { fileChannel ->
                var served = 0
                val source = object : SeekableByteChannel by fileChannel {
                    override fun read(dst: ByteBuffer): Int = fileChannel.read(dst).also { served += it.coerceAtLeast(0) }
                }
                val report = ApkPreviewReader.inspect(source, bundle) {}
                assertEquals("com.example.trip", report.packageName)
                assertEquals(17L, report.versionCode)
                val facts = report.sections.flatMap { it.facts }.map { it.second }
                assertTrue(facts.containsAll(listOf("35", "arm64-v8a", "android.permission.CAMERA")))
                val bytes = ApkPreviewReader.icon(source, bundle, {}) { resources, ref ->
                    resources.variants(ref).firstNotNullOfOrNull(resources::asset)
                }
                assertTrue(icon.contentEquals(bytes))
                assertTrue(served in 1..512 * 1024)
                assertTrue(source.isOpen)
            }
        }
    }

    @Test fun `deflated bundles can contain a large base with the icon and resources before the manifest`() {
        val apk = archive("classes.dex" to ByteArray(18 shl 20), iconName to icon, "resources.arsc" to resources(),
            "lib/arm64-v8a/example.so" to byteArrayOf(1), "AndroidManifest.xml" to manifest())
        val file = folder.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("splits/base-master.apk"))
            zip.write(apk)
        }
        FileChannel.open(file.toPath()).use { channel ->
            val report = ApkPreviewReader.inspect(channel, true) {}
            assertEquals("com.example.trip", report.packageName)
            assertTrue(report.sections.flatMap { it.facts }.any { it.second == "arm64-v8a" })
            val bytes = ApkPreviewReader.icon(channel, true, {}) { resources, ref ->
                resources.variants(ref).firstNotNullOfOrNull(resources::asset)
            }
            assertTrue(icon.contentEquals(bytes))
            var checks = 0
            assertThrows(CancellationException::class.java) {
                ApkPreviewReader.inspect(channel, true) {
                    if (++checks > 96) throw CancellationException("Closed during inflation")
                }
            }
            assertTrue(channel.isOpen)
        }
    }

    @Test fun `a huge stored string pool does not consume the icon budget`() {
        val original = resources()
        val table = ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN)
        val padding = 9 shl 20
        val split = 12 + table.getInt(16)
        table.putInt(4, original.size + padding)
        table.putInt(16, split - 12 + padding)
        val bytes = original.copyOf(split + padding) + original.copyOfRange(split, original.size)
        val apk = archive("AndroidManifest.xml" to manifest(), iconName to icon, "resources.arsc" to bytes)
        val file = folder.newFile().apply { writeBytes(apk) }
        FileChannel.open(file.toPath()).use { channel ->
            var served = 0
            val source = object : SeekableByteChannel by channel {
                override fun read(dst: ByteBuffer) = channel.read(dst).also { served += it.coerceAtLeast(0) }
            }
            val result = ApkPreviewReader.icon(source, false, {}) { resources, ref ->
                resources.variants(ref).firstNotNullOfOrNull(resources::asset)
            }
            assertTrue(icon.contentEquals(result))
            assertTrue(served in 1..512 * 1024)
        }
    }

    @Test fun `cancellation stops the preview before the first read`() {
        val file = folder.newFile().apply { writeBytes(archive("AndroidManifest.xml" to manifest())) }
        FileChannel.open(file.toPath()).use { source ->
            assertThrows(CancellationException::class.java) {
                ApkPreviewReader.inspect(source, false) { throw CancellationException("Closed") }
            }
            assertEquals(0L, source.position())
        }
    }
}
