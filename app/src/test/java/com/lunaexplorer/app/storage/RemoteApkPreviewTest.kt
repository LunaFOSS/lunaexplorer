package com.lunaexplorer.app.storage

import android.graphics.Color
import com.lunaexplorer.app.storage.smb.FakeSmbConnector
import com.lunaexplorer.app.storage.smb.SmbAccount
import com.lunaexplorer.app.storage.smb.SmbStorageProvider
import com.lunaexplorer.core.BinaryXmlFixture
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.FileTypes
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.ProviderRegistry
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
// Robolectric API 36 shadows the app's Commons Compress with a version missing ZipFile.builder().
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RemoteApkPreviewTest {
    private val account = SmbAccount(id = "nas", name = "NAS", host = "nas.local", guest = true)
    private val connector = FakeSmbConnector()
    private val provider = SmbStorageProvider({ listOf(account) }, { it }, connector)
    private val context get() = RuntimeEnvironment.getApplication()
    private val ref = NodeRef("smb", "nas:media:trip.apk")
    private val entry = Entry(ref, "trip.apk", false, mimeType = FileTypes.apkMime, capabilities = setOf(Capability.READ))

    @Test fun `remote details and icons skip unrelated package contents and release the remote reader`() = runBlocking {
        val png = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAAK2VYSWZJSSoACAAAAAIADwECAAUAAAAmAAAA" +
                "EgEDAAEAAAAGAAAAAAAAAEx1bmEADdIWogAAAA9JREFUeJxj+M/AwPCfAQAH/wH/AX+JpwAAAABJRU5ErkJggg==")
        val xml = with(BinaryXmlFixture) {
            document(listOf(ANDROID_NAMESPACE, "manifest", "package", "com.example.app", "application", "icon", "res/logo.png"),
                true, intArrayOf(), startElement(1, listOf(attribute(-1, 2, 3, 3, 3))),
                startElement(4, listOf(attribute(0, 5, 6, 3, 6))), endElement(4), endElement(1))
        }
        val apk = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                zip.setLevel(0)
                zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zip.write(xml)
                zip.putNextEntry(ZipEntry("res/logo.png"))
                zip.write(png)
                zip.putNextEntry(ZipEntry("classes.dex"))
                zip.write(ByteArray(2 shl 20))
            }
        }.toByteArray()
        connector.share.put(entry.name, apk)
        try {
            val facts = requireNotNull(ApkPreview.details(entry, provider, context.packageManager))
            assertTrue(facts.sections.flatMap { it.facts }.any { it.second == "com.example.app" })
            assertTrue(connector.share.bytesServed in 1..apk.size.toLong() / 2)
            assertEquals(0, connector.share.readersOpen)
            val loader = ThumbnailLoader(context, ProviderRegistry(listOf(provider)))
            val before = connector.share.bytesServed
            assertNotNull(loader.load(entry.copy(size = apk.size.toLong()), 40, 512 * 1024L))
            assertTrue(connector.share.bytesServed - before in 1..512 * 1024L)
            assertEquals(0, connector.share.readersOpen)
            assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("thumbnail-stage-") })
        } finally { provider.disconnect(account.id) }
    }

    @Test fun `adaptive APK icons resolve compiled vectors and color aliases over SMB within budget`() = runBlocking {
        val apk = adaptiveApk(gradient = false)
        connector.share.put(entry.name, apk)
        try {
            val loader = ThumbnailLoader(context, ProviderRegistry(listOf(provider)))
            val item = entry.copy(size = apk.size.toLong())
            assertNull(loader.load(item, 64, 1024L))
            val before = connector.share.bytesServed
            val image = requireNotNull(loader.load(item, 64, 512 * 1024L))
            assertEquals(Color.BLUE, image.getPixel(32, 32))
            assertEquals(Color.RED, image.getPixel(16, 32))
            assertTrue(connector.share.bytesServed - before in 1..512 * 1024L)
            assertEquals(0, connector.share.readersOpen)
        } finally { provider.disconnect(account.id) }
    }

    @Test fun `a compiled gradient background stays visible around the foreground`() = runBlocking {
        val apk = adaptiveApk(gradient = true)
        connector.share.put(entry.name, apk)
        try {
            val loader = ThumbnailLoader(context, ProviderRegistry(listOf(provider)))
            val image = requireNotNull(loader.load(entry.copy(size = apk.size.toLong()), 64, 512 * 1024L))
            assertEquals(Color.BLUE, image.getPixel(32, 32))
            assertTrue(Color.red(image.getPixel(16, 32)) > Color.red(image.getPixel(48, 32)))
            assertTrue(Color.green(image.getPixel(48, 32)) > Color.green(image.getPixel(16, 32)))
        } finally { provider.disconnect(account.id) }
    }

    @Test fun `a deflated bundle can render an early adaptive icon without fetching a large base APK`() = runBlocking {
        val data = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                zip.setLevel(0)
                zip.putNextEntry(ZipEntry("base.apk"))
                zip.write(adaptiveApk(gradient = false, payload = 6 shl 20))
            }
        }.toByteArray()
        val item = Entry(NodeRef("smb", "nas:media:trip.apkm"), "trip.apkm", false, size = data.size.toLong(),
            mimeType = "application/octet-stream", capabilities = setOf(Capability.READ))
        connector.share.put(item.name, data)
        try {
            val loader = ThumbnailLoader(context, ProviderRegistry(listOf(provider)))
            val image = requireNotNull(loader.load(item, 64, 512 * 1024L))
            assertEquals(Color.BLUE, image.getPixel(32, 32))
            assertTrue(connector.share.bytesServed in 1..512 * 1024L)
            assertEquals(0, connector.share.readersOpen)
        } finally { provider.disconnect(account.id) }
    }

    private fun adaptiveApk(gradient: Boolean, payload: Int = 2 shl 20): ByteArray {
        val manifest = with(BinaryXmlFixture) {
            document(listOf(ANDROID_NAMESPACE, "manifest", "application", "icon"), true, intArrayOf(),
                startElement(1), startElement(2, listOf(attribute(0, 3, -1, 1, 0x7f010000))),
                endElement(2), endElement(1))
        }
        val icon = with(BinaryXmlFixture) {
            document(listOf(ANDROID_NAMESPACE, "adaptive-icon", "background", "foreground", "drawable"), true, intArrayOf(),
                startElement(1), startElement(2, listOf(attribute(0, 4, -1, 1, if (gradient) 0x7f010004 else 0x7f010002))), endElement(2),
                startElement(3, listOf(attribute(0, 4, -1, 1, 0x7f010001))), endElement(3), endElement(1))
        }
        val vector = with(BinaryXmlFixture) {
            document(listOf(ANDROID_NAMESPACE, "vector", "viewportWidth", "viewportHeight", "path", "fillColor",
                "pathData", "M5,5h2v2h-2z"), true, intArrayOf(),
                startElement(1, listOf(attribute(0, 2, -1, 4, 12f.toBits()), attribute(0, 3, -1, 4, 12f.toBits()))),
                startElement(4, listOf(attribute(0, 5, -1, 28, Color.BLUE), attribute(0, 6, 7, 3, 7))),
                endElement(4), endElement(1))
        }
        val shape = with(BinaryXmlFixture) {
            document(listOf(ANDROID_NAMESPACE, "shape", "gradient", "startColor", "endColor"), true, intArrayOf(),
                startElement(1), startElement(2, listOf(attribute(0, 3, -1, 1, 0x7f010002), attribute(0, 4, -1, 28, Color.GREEN))),
                endElement(2), endElement(1))
        }
        return ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                zip.setLevel(0)
                for ((name, bytes) in listOf("AndroidManifest.xml" to manifest, "res/z.xml" to icon, "res/x.xml" to vector,
                    "res/y.xml" to shape, "resources.arsc" to iconTable(), "classes.dex" to ByteArray(payload))) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                }
            }
        }.toByteArray()
    }

    private fun iconTable(): ByteArray {
        val pool = BinaryXmlFixture.document(listOf("res/z.xml", "res/x.xml", "res/y.xml"), true, intArrayOf()).drop(8).toByteArray()
        val entries = listOf(3 to 0, 3 to 1, 1 to 0x7f010003, 28 to Color.RED, 3 to 2)
        val data = ByteBuffer.allocate(12 + pool.size + 288 + 84 + entries.size * 20).order(ByteOrder.LITTLE_ENDIAN)
        data.putShort(2).putShort(12).putInt(data.capacity()).putInt(1).put(pool)
        val pkg = data.position()
        data.putShort(0x200).putShort(288).putInt(data.capacity() - pkg).putInt(0x7f)
        data.position(pkg + 288)
        val type = data.position()
        data.putShort(0x201).putShort(84).putInt(data.capacity() - type).putInt(1)
            .putInt(entries.size).putInt(84 + 4 * entries.size).putInt(64)
        data.position(type + 84)
        repeat(entries.size) { data.putInt(16 * it) }
        for ((kind, value) in entries) {
            data.putInt(8).putInt(0).putInt((kind shl 24) or 8).putInt(value)
        }
        return data.array()
    }

    @Test fun `an encrypted entry never goes through ordinary remote APK inspection`() = runBlocking {
        val vaultEntry = entry.copy(ref = ref.copy(provider = "vault-test"))
        assertNull(ApkPreview.details(vaultEntry, provider, context.packageManager))
        assertEquals(0, connector.share.readersOpened)
    }
}
