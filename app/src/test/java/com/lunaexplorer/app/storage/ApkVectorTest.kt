package com.lunaexplorer.app.storage

import android.graphics.Color
import com.lunaexplorer.core.AndroidBinaryXml.Attribute
import com.lunaexplorer.core.AndroidBinaryXml.Element
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ApkVectorTest {
    private fun node(name: String, vararg fields: Pair<String, String>, children: List<Element> = emptyList()) =
        Element(name, emptyList(), fields.map { (key, value) ->
            Attribute("http://schemas.android.com/apk/res/android", "android", key, value)
        }, children)

    private fun vector(vararg paths: Element) = node("vector", "viewportWidth" to "20", "viewportHeight" to "20",
        children = paths.toList())

    @Test fun `groups apply their transforms and clip only the paths inside them`() {
        val root = vector(
            node("group", "translateX" to "4", "scaleX" to "2", children = listOf(
                node("clip-path", "pathData" to "M0,0H4V10H0Z"),
                node("path", "pathData" to "M0,0H8V15H0Z", "fillColor" to "@0x7f010001")
            )),
            node("path", "pathData" to "M2,15H18", "strokeColor" to "#ff00ff00", "strokeWidth" to "2")
        )
        val image = requireNotNull(renderApkVector(root, 40, { if (it == "@0x7f010001") Color.RED else Color.parseColor(it) }) {})
        assertEquals(Color.TRANSPARENT, image.getPixel(5, 10))
        assertEquals(Color.RED, image.getPixel(22, 10))
        assertEquals(Color.TRANSPARENT, image.getPixel(28, 10))
        assertEquals(Color.GREEN, image.getPixel(28, 30))
    }

    @Test fun `a referenced gradient fills the vector in viewport coordinates`() {
        val path = node("path", "pathData" to "M0,0H20V20H0Z", "fillColor" to "@0x7f010003")
        val gradient = node("gradient", "startColor" to "#ffff0000", "endColor" to "#ff0000ff", "endX" to "20")
        val image = requireNotNull(renderApkVector(vector(path), 40, { it.takeIf { s -> s.startsWith("#") }?.let(Color::parseColor) },
            checkCancelled = {}, gradient = { if (it == "@0x7f010003") gradient else null }))
        assertTrue(Color.red(image.getPixel(3, 20)) > 200)
        assertTrue(Color.blue(image.getPixel(36, 20)) > 200)
    }

    @Test fun `tint and alpha preserve vector holes`() {
        val path = node("path", "pathData" to "M0,0H20V20H0Z M5,5H15V15H5Z", "fillType" to "1",
            "fillColor" to "#ffffffff")
        val root = node("vector", "viewportWidth" to "20", "viewportHeight" to "20", "tint" to "#ff0000ff",
            "alpha" to "0.5", children = listOf(path))
        val image = requireNotNull(renderApkVector(root, 20, Color::parseColor) {})
        assertEquals(Color.TRANSPARENT, image.getPixel(10, 10))
        assertEquals(Color.argb(128, 0, 0, 255), image.getPixel(2, 2))
    }

    @Test fun `cumulative transforms are checked before drawing`() {
        var group = node("path", "pathData" to "M0,0H20V20H0Z", "fillColor" to "#ff00ff00")
        repeat(5) { group = node("group", "scaleX" to "80", children = listOf(group)) }
        assertNull(renderApkVector(vector(group), 20, Color::parseColor) {})
    }

    @Test fun `malformed and oversized paths fail safely and cancellation propagates`() {
        for (data in listOf("M0,1,2", "M0,0A0,0 0,0 0,0,8", "M0,0A-1,2 0,0 0,0,8", "M1,1L1e500,2", "M0,0" + "L2,2".repeat(100_000))) {
            val root = vector(node("path", "pathData" to data, "fillColor" to "#ff000000"))
            assertNull(renderApkVector(root, 32, Color::parseColor) {})
        }
        assertThrows(CancellationException::class.java) {
            renderApkVector(vector(), 32, Color::parseColor) { throw CancellationException() }
        }
    }
}
