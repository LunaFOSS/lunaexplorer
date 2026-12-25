package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PsdVisibilityPreviewTest {
    @Test fun `a layer thumbnail uses masked pixels outside the document without its stack visibility or opacity`() {
        val document = PsdDocument.read(psd(
            Layer("Backdrop", RED),
            Layer("Detached", BLUE, visible = false, opacity = 0, userMask = byteArrayOf(-128, 0), clipped = true, left = -6),
            Layer("Adjustment", null),
        ))
        val detached = document.layers.single { it.name == "Detached" }
        val unchanged = document.render()!!.argb
        val image = document.renderLayerThumbnail(detached.id)!!
        assertEquals(2, image.width)
        assertEquals(1, image.height)
        assertArrayEquals(intArrayOf(0x800000ff.toInt(), 0), image.argb)
        assertArrayEquals(intArrayOf(0x800000ff.toInt()), document.renderLayerThumbnail(detached.id, 1)!!.argb)
        assertNull(document.renderLayerThumbnail(document.layers.first().id))
        assertArrayEquals(unchanged, document.render()!!.argb)
    }

    @Test fun `a read-only raster layer can be hidden without changing the saved image or permitting writes`() {
        val document = PsdDocument.read(psd(Layer("Blue", BLUE, blend = "mron"), Layer("Effect", null)))
        val blue = document.layers.single { it.name == "Blue" }
        val hidden = document.layers.map { if (it.id == blue.id) it.copy(visible = false) else it }

        assertFalse(document.editable)
        assertTrue(document.canPreviewLayerVisibility)
        assertEquals(setOf(blue.id), document.visibilityPreviewIds)
        assertArrayEquals(intArrayOf(SAVED, SAVED), document.render()!!.argb)
        assertArrayEquals(intArrayOf(0, 0), document.render(hidden)!!.argb)
        assertArrayEquals(intArrayOf(SAVED, SAVED), document.render()!!.argb)
        assertThrows(IllegalStateException::class.java) { document.write(hidden, ByteArrayOutputStream()) }
    }

    @Test fun `toggling a read-only group changes its children and respects their saved masks`() {
        val document = PsdDocument.read(psd(
            Layer("Bottom", RED),
            Layer("</Layer group>", null, divider = 3),
            Layer("Cached text", BLUE, userMask = byteArrayOf(-1, 0), tag = "TySh", renderedPixels = true),
            Layer("Group", null, divider = 1, groupBlend = "pass", visible = false),
        ))
        val group = document.layers.single { it.name == "Group" }
        val shown = document.layers.map { if (it.id == group.id) it.copy(visible = true) else it }

        assertFalse(document.editable)
        assertEquals(document.layers.map(PsdLayer::id).toSet(), document.visibilityPreviewIds)
        assertArrayEquals(intArrayOf(BLUE, RED), document.render(shown)!!.argb)
        assertArrayEquals(intArrayOf(RED), document.renderRegion(1, 0, 1, 1, shown)!!.argb)
        assertArrayEquals(intArrayOf(SAVED, SAVED), document.render()!!.argb)
    }

    @Test fun `a rename only document previews layer and folder opacity without writing it`() {
        val document = PsdDocument.read(psd(
            Layer("Adjustment", null, tag = "levl"),
            Layer("</Layer group>", null, divider = 3),
            Layer("Hidden for preview", GREEN),
            Layer("Cached text", BLUE, userMask = byteArrayOf(-1, 0), tag = "TySh", renderedPixels = true),
            Layer("Group", null, divider = 1, groupBlend = "pass"),
        ))
        assertFalse(document.editable)
        assertTrue(document.canRenameLayers)
        assertEquals(document.layers.filterNot { it.name == "Adjustment" }.map(PsdLayer::id).toSet(), document.opacityPreviewIds)
        val edited = document.layers.map { layer ->
            when (layer.name) {
                "Hidden for preview" -> layer.copy(visible = false)
                "Cached text", "Group" -> layer.copy(opacity = 128)
                else -> layer
            }
        }
        val expected = 0x400000ff
        assertArrayEquals(intArrayOf(expected, 0), document.render(edited)!!.argb)
        assertArrayEquals(intArrayOf(expected), document.renderRegion(0, 0, 1, 1, edited)!!.argb)
        assertArrayEquals(intArrayOf(SAVED, SAVED), document.render()!!.argb)

        val copy = ByteArrayOutputStream()
        assertThrows(IllegalStateException::class.java) { document.write(edited, copy) }
        assertEquals(0, copy.size())
        val renamed = document.layers.map { if (it.name == "Group") it.copy(name = "Folder") else it }
        document.write(renamed, copy)
        val saved = PsdDocument.read(copy.toByteArray())
        assertEquals(renamed, saved.layers)
        assertArrayEquals(intArrayOf(SAVED, SAVED), saved.render()!!.argb)

        val unsupported = edited.map { if (it.name == "Adjustment") it.copy(opacity = 128) else it }
        assertThrows(IllegalStateException::class.java) { document.render(unsupported) }
    }

    @Test fun `temporary visibility respects multiply blending while retaining the saved default`() {
        val document = PsdDocument.read(psd(
            Layer("Bottom", RED), Layer("Multiply", BLUE, blend = "mul "), Layer("Top", GREEN),
        ))
        val hidden = document.layers.map { if (it.name == "Top") it.copy(visible = false) else it }
        assertArrayEquals(intArrayOf(0xff000000.toInt(), 0xff000000.toInt()), document.render(hidden)!!.argb)
        assertArrayEquals(intArrayOf(SAVED, SAVED), document.render()!!.argb)
    }

    @Test fun `a clipped layer stays confined to its base after a visibility change`() {
        val document = PsdDocument.read(psd(
            Layer("Background", RED), Layer("Base", GREEN, userMask = byteArrayOf(-1, 0)),
            Layer("Clipped", BLUE, clipped = true), Layer("Top", SAVED),
        ))
        val hidden = document.layers.map { if (it.name == "Top") it.copy(visible = false) else it }
        assertArrayEquals(intArrayOf(BLUE, RED), document.render(hidden)!!.argb)
    }

    @Test fun `a clipped stack keeps the soft transparency of its base`() {
        val document = PsdDocument.read(psd(
            Layer("Base", GREEN, userMask = byteArrayOf(-128, 0)),
            Layer("Clip one", RED, clipped = true), Layer("Clip two", BLUE, clipped = true),
            Layer("Top", SAVED),
        ))
        val hidden = document.layers.map { if (it.name == "Top") it.copy(visible = false) else it }
        val expected = 0x800000ff.toInt()
        assertArrayEquals(intArrayOf(expected, 0), document.render(hidden)!!.argb)
        assertArrayEquals(intArrayOf(expected), document.renderRegion(0, 0, 1, 1, hidden)!!.argb)
        val base = hidden.map { if (it.name.startsWith("Clip")) it.copy(visible = false) else it }
        assertArrayEquals(intArrayOf(0x8000ff00.toInt(), 0), document.render(base)!!.argb)
        document.withRenderedRows(hidden, {}) { rows -> assertArrayEquals(intArrayOf(expected, 0), rows(0, 1)) }
    }

    @Test fun `temporary visibility respects soft light and component blending`() {
        val document = PsdDocument.read(psd(
            Layer("Bottom", 0xff8e426f.toInt()), Layer("Soft light", 0xffc66739.toInt(), blend = "sLit"),
            Layer("Color", 0xffad4991.toInt(), blend = "colr", visible = false),
            Layer("Top", SAVED),
        ))
        val hidden = document.layers.map { if (it.name == "Top") it.copy(visible = false) else it }
        val color = hidden.map { if (it.name == "Color") it.copy(visible = true) else it }
        assertArrayEquals(IntArray(2) { 0xffa9394c.toInt() }, document.render(hidden)!!.argb)
        assertArrayEquals(IntArray(2) { 0xff9b377f.toInt() }, document.render(color)!!.argb)
    }

    @Test fun `hiding a clipped layer preserves its closed folder's pass-through blending`() {
        val document = PsdDocument.read(psd(
            Layer("Background", RED),
            Layer("</Layer group>", null, divider = 3),
            Layer("Multiply", BLUE, blend = "mul "),
            Layer("Folder", null, divider = 2, groupBlend = "pass"),
            Layer("Clipped", GREEN, clipped = true),
        ))
        val hidden = document.layers.map { if (it.name == "Clipped") it.copy(visible = false) else it }
        val black = 0xff000000.toInt()
        assertArrayEquals(intArrayOf(black, black), document.render(hidden)!!.argb)
    }

    @Test fun `a sixteen-bit PSD uses layers in the additional layer block for temporary visibility`() {
        val document = PsdDocument.read(psd(Layer("Bottom", RED), Layer("Top", BLUE), depth = 16))
        val hidden = document.layers.map { if (it.name == "Top") it.copy(visible = false) else it }
        assertFalse(document.editable)
        assertEquals(listOf("Top", "Bottom"), document.layers.map(PsdLayer::name))
        assertArrayEquals(intArrayOf(RED, RED), document.render(hidden)!!.argb)
        assertArrayEquals(intArrayOf(SAVED, SAVED), document.render()!!.argb)
    }

    private data class Layer(
        val name: String,
        val color: Int?,
        val blend: String = "norm",
        val visible: Boolean = true,
        val divider: Int = 0,
        val groupBlend: String = "norm",
        val userMask: ByteArray? = null,
        val tag: String? = null,
        val renderedPixels: Boolean = false,
        val clipped: Boolean = false,
        val opacity: Int = 255,
        val left: Int = 0,
    )

    private fun psd(vararg layers: Layer, depth: Int = 8): ByteArray {
        val info = data {
            writeShort(layers.size)
            for (layer in layers) {
                writeInt(0); writeInt(layer.left); writeInt(if (layer.color == null) 0 else 1)
                writeInt(layer.left + if (layer.color == null) 0 else 2)
                writeShort(if (layer.color == null) 0 else if (layer.userMask == null) 3 else 4)
                if (layer.color != null) {
                    repeat(3) { writeShort(it); writeInt(2 + 2 * (depth / 8)) }
                    if (layer.userMask != null) { writeShort(-2); writeInt(2 + layer.userMask.size) }
                }
                writeBytes("8BIM"); writeBytes(layer.blend)
                val flags = 8 or (if (layer.visible) 0 else 2) or (if (layer.renderedPixels) 16 else 0)
                writeByte(layer.opacity); writeByte(if (layer.clipped) 1 else 0); writeByte(flags); writeByte(0)
                section(data {
                    section(if (layer.userMask == null) byteArrayOf() else data {
                        writeInt(0); writeInt(layer.left); writeInt(1); writeInt(layer.left + 2)
                        writeByte(0); writeByte(0); writeShort(0)
                    })
                    writeInt(0)
                    writeByte(layer.name.length); writeBytes(layer.name)
                    repeat((4 - (layer.name.length + 1) % 4) % 4) { writeByte(0) }
                    if (layer.divider != 0) block("lsct", data {
                        writeInt(layer.divider)
                        if (layer.divider != 3) { writeBytes("8BIM"); writeBytes(layer.groupBlend) }
                    })
                    if (layer.tag != null) block(layer.tag, byteArrayOf())
                })
            }
            for (layer in layers) {
                val color = layer.color ?: continue
                for (shift in listOf(16, 8, 0)) {
                    writeShort(0); repeat(2 * (depth / 8)) { writeByte(color ushr shift) }
                }
                if (layer.userMask != null) { writeShort(0); write(layer.userMask) }
            }
        }
        return data {
            writeBytes("8BPS"); writeShort(1); write(ByteArray(6))
            writeShort(3); writeInt(1); writeInt(2); writeShort(depth); writeShort(3)
            writeInt(0); writeInt(0)
            section(data {
                if (depth == 8) {
                    section(info)
                    writeInt(0)
                } else {
                    writeInt(0); writeInt(0)
                    block("Lr16", info)
                }
            })
            writeShort(0)
            for (shift in listOf(16, 8, 0)) repeat(2 * (depth / 8)) { writeByte(SAVED ushr shift) }
        }
    }

    private fun data(block: DataOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().also { DataOutputStream(it).use(block) }.toByteArray()

    private fun DataOutputStream.section(bytes: ByteArray) {
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataOutputStream.block(key: String, bytes: ByteArray) {
        writeBytes("8BIM"); writeBytes(key); section(bytes)
    }

    private companion object {
        val RED = 0xffff0000.toInt()
        val GREEN = 0xff00ff00.toInt()
        val BLUE = 0xff0000ff.toInt()
        val SAVED = 0xffff8000.toInt()
    }
}
