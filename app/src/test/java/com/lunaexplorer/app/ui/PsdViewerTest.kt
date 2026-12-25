package com.lunaexplorer.app.ui

import android.graphics.BitmapFactory
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.height
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.core.PsdBlendMode
import com.lunaexplorer.core.PsdDocument
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PsdViewerTest : RobolectricBrowserUiTest() {
    @Test fun largePngReportsProgressAndKeepsTheWholeCanvas() {
        val document = PsdDocument.read(psd(listOf(Layer("Paint"), Layer("Background")),
            savedComposite = false, width = 2560, height = 1200))
        val changes = document.layers.map { it.copy(visible = it.name == "Paint") }
        val progress = mutableListOf<Int>()
        val output = ByteArrayOutputStream()
        writePsdPng(document, changes, true, output, {}) { progress.add(it) }
        assertEquals(0, progress.first())
        assertTrue(progress.any { it in 1..99 })
        assertTrue(progress.zipWithNext().all { (a, b) -> a < b })
        assertEquals(100, progress.last())
        val png = BitmapFactory.decodeByteArray(output.toByteArray(), 0, output.size())
        assertEquals(2560, png.width)
        assertEquals(1200, png.height)
        assertEquals(0xffff0000.toInt(), png.getPixel(0, 0))
        assertEquals(0, png.getPixel(2559, 1199))
    }

    @Test fun opensA300MegapixelPsb() {
        val width = 20_000
        val height = 15_000
        val source = fixture.directory.resolve("large.psb")
        RandomAccessFile(source, "rw").use { file ->
            file.writeBytes("8BPS")
            file.writeShort(2)
            file.write(ByteArray(6))
            file.writeShort(3)
            file.writeInt(height)
            file.writeInt(width)
            file.writeShort(8)
            file.writeShort(3)
            repeat(2) { file.writeInt(0) }
            file.writeLong(0)
            file.writeShort(0)
            file.setLength(file.filePointer + 3L * width * height)
        }

        openPsdViewer(source)
        val picture = hasContentDescription(source.name) and hasAnyAncestor(isDialog())
        awaitCondition("The large PSD is visible", 30_000) { compose.onAllNodes(picture).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(picture).assertIsDisplayed()
        compose.onNodeWithText("1:1").performClick()
        compose.onNodeWithText("100%").assertIsDisplayed()
        compose.onNodeWithText("Fit").performClick()
        compose.onNodeWithText("Fit").assertIsNotEnabled()
    }

    @Test fun editsALayerAndSavesALayeredCopy() {
        val original = singleLayerPsd()
        openPsd(original)
        val source = fixture.directory.resolve("art.psd")
        val inDialog = hasAnyAncestor(isDialog())
        compose.onNode(hasText("Paint") and hasClickAction() and inDialog).performClick()
        compose.onNodeWithTag("psdLayerName").performTextReplacement("Sketch")
        compose.onNodeWithContentDescription("Hide Sketch").performClick()
        compose.onNode(hasContentDescription("Close") and inDialog).performClick()
        compose.onNodeWithText("Discard changes?").assertIsDisplayed()
        compose.onNode(hasText("Cancel") and inDialog).performClick()

        val edited = savePsdCopy()
        val reopened = PsdDocument.read(edited.readBytes())
        assertEquals("Sketch", reopened.layers.single().name)
        assertEquals(false, reopened.layers.single().visible)
        assertEquals(listOf(0, 0), reopened.render()!!.argb.map { it ushr 24 })
        assertArrayEquals(original, source.readBytes())
        compose.onNode(hasContentDescription("Close") and inDialog).performClick()
        compose.onNodeWithText("Discard changes?").assertDoesNotExist()
    }

    @Test fun overwritesALayeredPsdAfterConfirmation() {
        val original = singleLayerPsd()
        openPsd(original)
        val source = fixture.directory.resolve("art.psd")
        val inDialog = hasAnyAncestor(isDialog())
        compose.onNodeWithContentDescription("Hide Paint").performClick()
        compose.onNodeWithContentDescription("Save a copy").performClick()
        awaitText("Overwrite original")
        compose.onNode(hasText("Overwrite original") and hasClickAction() and inDialog).performClick()
        compose.onNodeWithText("Overwrite original?").assertIsDisplayed()
        assertArrayEquals(original, source.readBytes())
        compose.onNode(hasText("Overwrite") and hasClickAction() and inDialog).performClick()

        awaitCondition("The edited PSD replaced its original", 30_000) {
            fixture.graph.database.queue.value.any { it.title == "Save art.psd" && it.status == "SUCCEEDED" }
        }
        assertFalse(PsdDocument.read(source.readBytes()).layers.single().visible)
    }

    @Test fun editsNamesAndPreviewsVisibilityIndependently() {
        val name = "Éclair"
        val original = singleLayerPsd(name, extraResource = true)
        openPsd(original)
        compose.onNodeWithText(name).assertIsDisplayed()
        compose.onNodeWithContentDescription("Save a copy").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Hide $name").performClick()
        compose.onNodeWithContentDescription("Show $name").assertIsDisplayed()
        compose.onNodeWithContentDescription("Save a copy").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Reset visibility").performClick()
        compose.onNodeWithContentDescription("Hide $name").assertIsDisplayed()
        compose.onNodeWithContentDescription("Hide $name").performClick()
        val inDialog = hasAnyAncestor(isDialog())
        compose.onNode(hasContentDescription("Close") and inDialog).performClick()
        assertFalse(compose.onAllNodesWithText("Discard changes?").fetchSemanticsNodes().isNotEmpty())
        openPsd(original)
        compose.onNode(hasText(name) and hasClickAction() and inDialog).performClick()
        compose.onNodeWithTag("psdLayerName").performTextReplacement("Outline")
        compose.onNodeWithContentDescription("Hide Outline").performClick()
        val edited = PsdDocument.read(savePsdCopy().readBytes())
        assertEquals("Outline", edited.layers.single().name)
        assertEquals(true, edited.layers.single().visible)
        assertArrayEquals(original, fixture.directory.resolve("art.psd").readBytes())
    }

    @Test fun previewsOpacityInARenameOnlyPsdWithoutSavingThePreview() {
        val original = singleLayerPsd(extraResource = true)
        openPsd(original)
        compose.onNode(hasText("Paint") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Preview only").assertExists()
        compose.onNodeWithContentDescription("Opacity").performSemanticsAction(SemanticsActions.SetProgress) { it(128f) }
        compose.onNodeWithText("Opacity 50%").assertExists()
        compose.onNodeWithContentDescription("Save a copy").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Reset opacity").performClick()
        compose.onNodeWithText("Opacity 100%").assertExists()
        compose.onNodeWithContentDescription("Opacity").performSemanticsAction(SemanticsActions.SetProgress) { it(128f) }
        awaitCondition("Opacity preview is ready to export", 10_000) {
            compose.onAllNodes(hasContentDescription("Export PNG") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        val png = savePsdOutput("Export PNG", "art.png")
        val bitmap = requireNotNull(BitmapFactory.decodeFile(png.absolutePath))
        assertEquals(128, bitmap.getPixel(0, 0) ushr 24)

        compose.onNodeWithTag("psdLayerName").performTextReplacement("Sketch")
        val copy = PsdDocument.read(savePsdCopy().readBytes())
        assertEquals("Sketch", copy.layers.single().name)
        assertEquals(255, copy.layers.single().opacity)
        assertEquals(255, copy.render()!!.argb[0] ushr 24)
        assertArrayEquals(original, fixture.directory.resolve("art.psd").readBytes())
    }

    @Test fun savesOpacityInAnEditablePsd() {
        openPsd(singleLayerPsd())
        compose.onNode(hasText("Paint") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithContentDescription("Opacity").performSemanticsAction(SemanticsActions.SetProgress) { it(128f) }

        val copy = PsdDocument.read(savePsdCopy().readBytes())
        assertEquals(128, copy.layers.single().opacity)
        assertEquals(128, copy.render()!!.argb[0] ushr 24)
    }

    @Test fun switchesBetweenTransparencyGridAndPlainCanvas() {
        openPsd(singleLayerPsd())
        compose.onNodeWithContentDescription("Hide transparency grid").performClick()
        compose.onNodeWithContentDescription("Show transparency grid").performClick()
        compose.onNodeWithContentDescription("Hide transparency grid").assertExists()
    }

    @Test fun fullScreenKeepsTheEditedPreviewAndBackRestoresTheLayerInspector() {
        openPsd(singleLayerPsd())
        val dialog = ShadowDialog.getLatestDialog() as OnBackPressedDispatcherOwner
        val image = compose.onNode(hasContentDescription("art.psd") and hasAnyAncestor(isDialog()))
        fun awaitPreview() = awaitCondition("Layer preview rendered", 10_000) {
            compose.onAllNodes(hasContentDescription("Export PNG") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        fun sample() = image.captureToImage().asAndroidBitmap().let { it.getPixel(it.width / 4, it.height / 2) }
        awaitPreview()
        compose.onNodeWithContentDescription("Hide transparency grid").performClick()
        val original = sample()
        compose.onNode(hasText("Paint") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithContentDescription("Hide Paint").performClick()
        awaitPreview()
        val hidden = sample()
        assertNotEquals(original, hidden)
        val height = image.getUnclippedBoundsInRoot().height

        compose.onNodeWithContentDescription("Full screen").performClick()
        compose.onNodeWithContentDescription("Exit full screen").assertIsDisplayed()
        compose.onNodeWithTag("psdLayers").assertDoesNotExist()
        compose.onNodeWithContentDescription("Undo").assertDoesNotExist()
        assertTrue(image.getUnclippedBoundsInRoot().height > height)
        assertEquals(hidden, sample())
        image.performTouchInput { click() }
        awaitCondition("Preview controls hidden", 5_000) {
            compose.onAllNodesWithContentDescription("Exit full screen").fetchSemanticsNodes().isEmpty()
        }
        image.performTouchInput { click() }
        awaitText("1:1")
        compose.onNodeWithText("1:1").performClick()
        compose.onNodeWithText("100%").assertIsDisplayed()
        compose.runOnUiThread { dialog.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("Discard changes?").assertDoesNotExist()
        compose.onNodeWithTag("psdLayerName").assertExists()
        compose.onNodeWithContentDescription("Show Paint").assertExists()
        compose.onNodeWithContentDescription("Show transparency grid").assertExists()
        compose.onNodeWithText("100%").assertIsDisplayed()
        compose.onNodeWithText("Fit").performClick()

        compose.onNodeWithContentDescription("Compare with original").performClick()
        awaitPreview()
        compose.onNodeWithContentDescription("Full screen").performClick()
        assertNotEquals(hidden, sample())
        compose.onNodeWithContentDescription("Exit full screen").performClick()
        compose.onNodeWithContentDescription("Show current preview").performClick()
        compose.onNodeWithContentDescription("Undo").performClick()
        compose.onNodeWithContentDescription("Hide Paint").assertExists()
    }

    @Test fun identifiesAReconstructedLayerPreviewWithoutVisibilityOverrides() {
        openPsd(psd(listOf(Layer("Paint", blend = "diss")), savedComposite = false))
        awaitText("Layer preview")
        compose.onNodeWithText("Layer preview").assertIsDisplayed()
        compose.onNodeWithContentDescription("Hide Paint").assertIsDisplayed()
        compose.onNodeWithContentDescription("Reset visibility").assertDoesNotExist()
    }

    @Test fun undoesAndRedoesLayerEditsInOrder() {
        openPsd(psd(listOf(Layer("Paint"), Layer("Background"))))
        val paint = hasText("Paint") and hasClickAction() and hasAnyAncestor(isDialog())
        compose.onNode(paint).performClick()
        val name = compose.onNodeWithTag("psdLayerName")
        name.performTextReplacement("S")
        name.performTextInput("ketch")
        compose.onNodeWithContentDescription("Hide Sketch").performClick()
        compose.onNodeWithContentDescription("Opacity").performSemanticsAction(SemanticsActions.SetProgress) { it(128f) }
        compose.onNodeWithContentDescription("Move layer down").performClick()
        compose.onNodeWithContentDescription("Move layer down").assertIsNotEnabled()

        val undo = compose.onNodeWithContentDescription("Undo")
        undo.performClick()
        compose.onNodeWithContentDescription("Move layer up").assertIsNotEnabled()
        compose.onNodeWithText("Opacity 50%").assertExists()
        undo.performClick()
        compose.onNodeWithText("Opacity 100%").assertExists()
        undo.performClick()
        compose.onNodeWithContentDescription("Hide Sketch").assertExists()
        undo.performClick()
        compose.onNodeWithContentDescription("Hide Paint").assertExists()
        undo.assertIsNotEnabled()
        compose.onNodeWithContentDescription("Save a copy").assertIsNotEnabled()

        val redo = compose.onNodeWithContentDescription("Redo")
        redo.performClick()
        compose.onNodeWithContentDescription("Hide Sketch").assertExists()
        redo.performClick()
        compose.onNodeWithContentDescription("Show Sketch").assertExists()
        redo.performClick()
        compose.onNodeWithText("Opacity 50%").assertExists()
        redo.performClick()
        compose.onNodeWithContentDescription("Move layer down").assertIsNotEnabled()
        undo.performClick()
        compose.onNodeWithContentDescription("Show Sketch").performClick()
        redo.assertIsNotEnabled()
    }

    @Test fun opensNestedFoldersIndependentlyOfTheirLayerVisibility() {
        openPsd(psd(listOf(
            Layer("Artwork", 1),
            Layer("Details", 2),
            Layer("Paint"),
            Layer("</Layer group>", 3),
            Layer("</Layer group>", 3),
            Layer("Background"),
        )))
        compose.onNodeWithText("Artwork").assertIsDisplayed()
        compose.onNodeWithText("Details").assertIsDisplayed()
        compose.onNodeWithText("Background").assertIsDisplayed()
        compose.onNodeWithText("Paint").assertDoesNotExist()
        compose.onNodeWithText("</Layer group>").assertDoesNotExist()

        compose.onNodeWithContentDescription("Expand Details").performClick()
        compose.onNodeWithText("Paint").assertIsDisplayed()
        compose.onNodeWithContentDescription("Hide Artwork").performClick()
        compose.onNodeWithContentDescription("Show Artwork").assertIsDisplayed()
        compose.onNodeWithContentDescription("Hide Paint").assertIsDisplayed()

        compose.onNodeWithContentDescription("Collapse Artwork").performClick()
        compose.onNodeWithText("Details").assertDoesNotExist()
        compose.onNodeWithText("Paint").assertDoesNotExist()
        compose.onNodeWithText("Background").assertIsDisplayed()
        compose.onNodeWithContentDescription("Expand Artwork").performClick()
        compose.onNodeWithText("Paint").assertIsDisplayed()
        compose.onNodeWithContentDescription("Show Artwork").assertIsDisplayed()
    }

    @Test fun searchesInsideCollapsedFoldersAndRestoresTheLayerTree() {
        openPsd(psd(listOf(
            Layer("Artwork", 2),
            Layer("Details", 2),
            Layer("Paint"),
            Layer("</Layer group>", 3),
            Layer("</Layer group>", 3),
            Layer("Background"),
        )))
        compose.onNodeWithText("Paint").assertDoesNotExist()
        compose.onNodeWithContentDescription("Search layers").performClick()
        compose.onNodeWithTag("psdLayerSearch").performTextInput("paInt")
        compose.onNodeWithText("Artwork").assertIsDisplayed()
        compose.onNodeWithText("Details").assertIsDisplayed()
        compose.onNodeWithText("Paint").assertIsDisplayed()
        compose.onNodeWithText("Background").assertDoesNotExist()
        compose.onNodeWithTag("psdLayerSearch").performTextReplacement("Missing")
        compose.onNodeWithText("No matching layers").assertIsDisplayed()

        compose.onNodeWithContentDescription("Close layer search").performClick()
        compose.onNodeWithText("Paint").assertDoesNotExist()
        compose.onNodeWithText("Background").assertIsDisplayed()
        compose.onNodeWithContentDescription("Layer folders").performClick()
        compose.onNodeWithText("Expand all").performClick()
        compose.onNodeWithText("Paint").assertIsDisplayed()
        compose.onNodeWithContentDescription("Layer folders").performClick()
        compose.onNodeWithText("Collapse all").performClick()
        compose.onNodeWithText("Paint").assertDoesNotExist()
    }

    @Test fun savesTheBlendModeSelectedInTheLayerInspector() {
        openPsd(psd(listOf(Layer("Paint"), Layer("Background"))))
        val paint = hasText("Paint") and hasClickAction() and hasAnyAncestor(isDialog())
        compose.onNode(paint).performClick()
        compose.onNodeWithContentDescription("Blend mode").performScrollTo().performClick()
        compose.onNodeWithText("Multiply").performClick()
        val copy = PsdDocument.read(savePsdCopy().readBytes())
        assertEquals(PsdBlendMode.MULTIPLY, copy.layers.first().blendMode)
    }

    private fun openPsd(bytes: ByteArray) {
        val source = fixture.directory.resolve("art.psd").apply { writeBytes(bytes) }
        openPsdViewer(source)
        awaitText("Layers")
        compose.onNode(hasText("Layers") and hasAnyAncestor(isDialog())).performClick()
    }

    @Test fun comparesWithTheOriginalAndExportsTheEditedCanvas() {
        val original = singleLayerPsd()
        openPsd(original)
        compose.onNodeWithContentDescription("Hide Paint").performClick()
        compose.onNodeWithContentDescription("Compare with original").performClick()
        awaitText("Original")
        compose.onNodeWithContentDescription("Show current preview").performClick()
        awaitCondition("PNG export is available", 10_000) {
            compose.onAllNodes(hasContentDescription("Export PNG") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        val file = savePsdOutput("Export PNG", "art.png")
        val bitmap = requireNotNull(BitmapFactory.decodeFile(file.absolutePath))
        assertEquals(2, bitmap.width)
        assertEquals(1, bitmap.height)
        assertEquals(0, bitmap.getPixel(0, 0) ushr 24)
        assertEquals(0, bitmap.getPixel(1, 0) ushr 24)
        assertArrayEquals(original, fixture.directory.resolve("art.psd").readBytes())
        compose.onNodeWithContentDescription("Save a copy").assertIsEnabled()
    }

    @Test fun soloPreviewDoesNotChangeTheDraft() {
        openPsd(psd(listOf(Layer("Paint"), Layer("Background"))))
        compose.onNode(hasText("Background") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithContentDescription("Solo Background").performScrollTo().performClick()
        awaitText("Solo · Background")
        compose.onNodeWithContentDescription("Save a copy").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Clear solo preview").performClick()
        compose.onNodeWithText("Solo · Background").assertDoesNotExist()
        compose.onNodeWithTag("psdLayers").performScrollToNode(hasText("Paint"))
        compose.onNodeWithContentDescription("Hide Paint").assertExists()
        compose.onNodeWithContentDescription("Save a copy").assertIsNotEnabled()
    }

    private fun savePsdCopy(): File = savePsdOutput("Save a copy", "art-edited.psd")

    private fun savePsdOutput(action: String, filename: String): File {
        val inDialog = hasAnyAncestor(isDialog())
        compose.onNodeWithContentDescription(action).performClick()
        for (name in listOf("Test fixture", fixture.token, "alpha")) {
            val folder = hasText(name) and hasClickAction() and inDialog
            awaitCondition("Folder picker shows $name", 15_000) { compose.onAllNodes(folder).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasScrollToIndexAction() and inDialog and !hasTestTag("psdLayers")).performScrollToNode(hasText(name))
            compose.onNode(folder).performClick()
        }
        val destination = fixture.directory.resolve("alpha")
        awaitText(destination.absolutePath)
        compose.onNode(hasText("Choose this folder") and inDialog and isEnabled()).performClick()
        compose.onNode(hasText("Save") and inDialog).performClick()
        awaitCondition("Edited image was published", 30_000) {
            compose.onAllNodesWithText("Saved").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasText("Done") and inDialog).performClick()
        return destination.resolve(filename)
    }

    private fun openPsdViewer(source: File) {
        awaitListing()
        compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java].refresh() }
        awaitText(source.name)
        compose.onNode(hasText(source.name) and hasClickAction()).performClick()
        val inDialog = hasAnyAncestor(isDialog())
        awaitText("PSD viewer")
        compose.onNode(hasText("PSD viewer") and hasClickAction() and inDialog).performScrollTo().performClick()
    }

    private data class Layer(val name: String, val divider: Int = 0, val blend: String = "norm")

    private fun singleLayerPsd(name: String = "Paint", extraResource: Boolean = false) =
        psd(listOf(Layer(name)), extraResource)

    private fun psd(layers: List<Layer>, extraResource: Boolean = false, savedComposite: Boolean = true,
        width: Int = 2, height: Int = 1): ByteArray {
        val records = layers.asReversed()
        val layer = data {
            writeShort(records.size)
            for (record in records) {
                val raster = record.divider == 0
                writeInt(0)
                writeInt(0)
                writeInt(if (raster) 1 else 0)
                writeInt(if (raster) 2 else 0)
                writeShort(if (raster) 3 else 0)
                if (raster) repeat(3) { channel ->
                    writeShort(channel)
                    writeInt(4)
                }
                writeBytes("8BIM${record.blend}")
                writeByte(255)
                write(byteArrayOf(0, 0, 0))
                val layerName = record.name.encodeToByteArray()
                val padding = (4 - (layerName.size + 1) % 4) % 4
                val tags = if (raster) byteArrayOf() else data {
                    writeBytes("8BIMlsct")
                    writeInt(4)
                    writeInt(record.divider)
                }
                writeInt(9 + layerName.size + padding + tags.size)
                writeInt(0)
                writeInt(0)
                writeByte(layerName.size)
                write(layerName)
                write(ByteArray(padding))
                write(tags)
            }
            for (record in records) {
                if (record.divider == 0) {
                    for (channel in listOf(byteArrayOf(-1, 0), byteArrayOf(0, -1), byteArrayOf(0, 0))) {
                        writeShort(0)
                        write(channel)
                    }
                }
            }
        }
        return data {
            writeBytes("8BPS")
            writeShort(1)
            write(ByteArray(6))
            writeShort(3)
            writeInt(height)
            writeInt(width)
            writeShort(8)
            writeShort(3)
            writeInt(0)
            val resources = if (extraResource) data {
                writeBytes("8BIM")
                writeShort(4000)
                writeShort(0)
                writeInt(0)
            } else byteArrayOf()
            writeInt(resources.size)
            write(resources)
            writeInt(layer.size + 8)
            writeInt(layer.size)
            write(layer)
            writeInt(0)
            if (savedComposite) {
                writeShort(0)
                write(byteArrayOf(-1, 0, 0, -1, 0, 0))
            }
        }
    }

    private fun data(write: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().run {
        DataOutputStream(this).use { it.write() }
        toByteArray()
    }
}
