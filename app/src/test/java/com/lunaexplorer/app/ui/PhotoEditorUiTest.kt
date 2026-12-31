package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoEditorUiTest : RobolectricBrowserUiTest() {
    @Test fun opensThePhotoEditorAndGuardsUnsavedEdits() {
        val dialog = hasAnyAncestor(isDialog())
        openPhoto(Bitmap.createBitmap(8, 4, Bitmap.Config.ARGB_8888))
        val rotate = hasContentDescription("Rotate right")
        awaitCondition("Photo transforms are available", 15_000) { compose.onAllNodes(rotate).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(rotate).performClick()
        compose.onNodeWithContentDescription("Save a copy").assertIsEnabled()
        compose.onNode(hasContentDescription("Close") and dialog).performClick()
        compose.onNodeWithText("Discard edits?").assertIsDisplayed()
        compose.onNodeWithText("Keep editing").performClick()
        compose.onNodeWithContentDescription("Undo").performClick()
        compose.onNodeWithContentDescription("Save a copy").assertIsNotEnabled()
    }

    @Test fun canSaveAnotherCopyAfterOverwritingTheOriginal() {
        openPhoto(Bitmap.createBitmap(8, 4, Bitmap.Config.ARGB_8888))
        awaitText("Draw")
        fun rotateAndSave() {
            compose.onNodeWithContentDescription("Rotate right").performClick()
            compose.onNodeWithContentDescription("Save a copy").performClick()
            compose.onNodeWithText("PNG").performClick()
        }
        rotateAndSave()
        awaitText("Overwrite original")
        compose.onNodeWithText("Overwrite original").performClick()
        awaitText("Overwrite original?")
        compose.onNodeWithText("Overwrite").performClick()
        awaitText("Saved")
        compose.onNodeWithText("Done").performClick()
        rotateAndSave()
        awaitText("Go to same folder")
        compose.onNodeWithText("Go to same folder").performClick()
        awaitText(fixture.directory.absolutePath)
        compose.onNodeWithText("Choose this folder").performClick()
        compose.onNode(hasText("Save") and hasAnyAncestor(isDialog())).performClick()
        awaitText("Saved")
        assertEquals(4, BitmapFactory.decodeFile(fixture.directory.resolve("picture.png").absolutePath).width)
        assertEquals(8, BitmapFactory.decodeFile(fixture.directory.resolve("picture-edited.png").absolutePath).width)
    }

    @Test fun doubleTapZoomsAndCropHandlesStillDrag() {
        val width = 90
        val height = 45
        val pixels = IntArray(width * height) { index ->
            when (index % width / 30) {
                0 -> Color.RED
                1 -> Color.GREEN
                else -> Color.BLUE
            }
        }
        openPhoto(Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888))
        val image = compose.onNodeWithContentDescription("Photo preview")
        awaitCondition("Photo preview is visible", 15_000) {
            compose.onAllNodesWithContentDescription("Photo preview").fetchSemanticsNodes().isNotEmpty()
        }
        fun sample(): Int = image.captureToImage().asAndroidBitmap().let { it.getPixel(it.width / 4, it.height / 2) }
        assertEquals(Color.RED, sample())
        image.performTouchInput { doubleClick() }
        assertEquals(Color.GREEN, sample())
        image.performTouchInput { doubleClick() }
        assertEquals(Color.RED, sample())

        compose.onNodeWithContentDescription("Crop").performClick()
        image.performTouchInput { swipe(centerLeft + Offset(2f, 0f), centerLeft + Offset(this.width * 0.3f, 0f)) }
        compose.onNodeWithText("Apply").performClick()
        awaitCondition("Cropped photo is visible", 15_000) { sample() == Color.GREEN }
    }

    @Test fun drawsAndPartiallyErasesWithUndoAndRedo() {
        openPhoto(Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) })
        awaitText("Draw")
        compose.onNodeWithText("Draw").performClick()
        compose.onNodeWithContentDescription("Red").performClick()
        val image = compose.onNodeWithContentDescription("Photo preview")
        awaitCondition("Photo preview is visible", 15_000) {
            compose.onAllNodesWithContentDescription("Photo preview").fetchSemanticsNodes().isNotEmpty()
        }
        fun sample(horizontal: Float = .5f): Int = image.captureToImage().asAndroidBitmap().let {
            it.getPixel((it.width * horizontal).toInt(), it.height / 2)
        }
        image.performTouchInput {
            val start = Offset(width * .1f, 0f)
            val end = start * 2f
            pinch(center - start, center - end, center + start, center + end)
        }
        compose.onNodeWithContentDescription("Save a copy").assertIsNotEnabled()
        compose.onNodeWithText("Fit").assertIsEnabled().performClick()
        image.performTouchInput {
            swipe(center - Offset(width * .2f, 0f), center + Offset(width * .2f, 0f))
        }
        assertEquals(Color.RED, sample())
        compose.onNodeWithContentDescription("Save a copy").assertIsEnabled()
        compose.onNodeWithText("Eraser").performClick()
        image.performTouchInput {
            swipe(center - Offset(0f, height * .1f), center + Offset(0f, height * .1f))
        }
        assertEquals(Color.BLACK, sample())
        assertEquals(Color.RED, sample(.62f))
        compose.onNodeWithContentDescription("Undo").performClick()
        assertEquals(Color.RED, sample())
        compose.onNodeWithContentDescription("Undo").performClick()
        assertEquals(Color.BLACK, sample())
        compose.onNodeWithContentDescription("Redo").performClick()
        assertEquals(Color.RED, sample())
        compose.onNodeWithContentDescription("Redo").performClick()
        assertEquals(Color.BLACK, sample())
        assertEquals(Color.RED, sample(.62f))
        compose.onNodeWithText("Clear drawing").performClick()
        compose.onNodeWithContentDescription("Save a copy").assertIsNotEnabled()
        assertEquals(Color.BLACK, sample())
    }

    @Test fun addsCustomColorTextAndMovesItWithUndo() {
        openPhoto(Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) })
        awaitText("Text")
        compose.onNodeWithText("Text").performClick()
        compose.onNodeWithText("Add text").performClick()
        compose.onNode(hasText("Text") and hasSetTextAction()).performTextInput("LUNA")
        compose.onNode(hasText("Color hex") and hasSetTextAction()).performTextReplacement("#00FF00")
        compose.onNodeWithText("Bold").performClick()
        compose.onNode(hasText("Add") and hasAnyAncestor(isDialog())).performClick()

        val image = compose.onNodeWithContentDescription("Photo preview")
        fun inkCenter(): Float? {
            val bitmap = image.captureToImage().asAndroidBitmap()
            var first = bitmap.width
            var last = -1
            for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                if (Color.green(pixel) > 135 && Color.red(pixel) < 40 && Color.blue(pixel) < 40) {
                    first = minOf(first, x)
                    last = maxOf(last, x)
                }
            }
            return if (last < first) null else (first + last) / (2f * bitmap.width)
        }
        awaitCondition("Custom green text is visible", 15_000) { inkCenter() != null }
        val initial = requireNotNull(inkCenter())
        image.performTouchInput { swipe(center, center + Offset(width * .2f, 0f)) }
        awaitCondition("Text follows the drag", 15_000) { (inkCenter() ?: 0f) > initial + .1f }
        compose.onNodeWithContentDescription("Undo").performClick()
        awaitCondition("Undo restores the text position", 15_000) { inkCenter() == initial }
        compose.onNodeWithText("Remove text").performClick()
        awaitCondition("Text is removed", 15_000) { inkCenter() == null }
    }

    private fun openPhoto(bitmap: Bitmap) {
        val file = fixture.directory.resolve("picture.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        awaitListing()
        compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java].refresh() }
        awaitText(file.name)
        compose.onNode(hasText(file.name) and hasClickAction()).performClick()

        val dialog = hasAnyAncestor(isDialog())
        awaitText("Image viewer")
        compose.onNode(hasText("Image viewer") and hasClickAction() and dialog).performScrollTo().performClick()
        val edit = hasContentDescription("Edit photo") and dialog
        awaitCondition("Photo editing is available", 15_000) { compose.onAllNodes(edit).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(edit).performClick()
    }
}
