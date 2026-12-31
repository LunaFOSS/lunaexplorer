package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.util.Size
import androidx.compose.ui.geometry.Offset
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(AndroidJUnit4::class)
class PhotoRegionInstrumentedTest {
    @Test fun replacingOriginalKeepsFullResolutionRegionsForLaterEdits() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("original-", ".png", cache)
        val replacement = File.createTempFile("replacement-", ".png", cache)
        val bitmap = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.RED)
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            openPhotoSource(file, maxPixels = 64).use { source ->
                assertTrue(source.reduced)
                source.prepareOverwrite()
                bitmap.eraseColor(Color.BLUE)
                replacement.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                assertTrue(replacement.renameTo(file))
                val output = ByteArrayOutputStream()
                source.encode(PhotoEdits().rotate(), PhotoFormat.PNG, output) {}
                val copy = output.toByteArray().let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                assertEquals(32, copy.width)
                assertEquals(64, copy.height)
                assertEquals(Color.RED, copy.getPixel(0, 0))
                val tile = source.renderRegion(PhotoEdits(), Rect(4, 4, 8, 8), 1) {}
                assertEquals(Color.RED, tile.getPixel(0, 0))
                tile.recycle()
                copy.recycle()
                source.preview.recycle()
            }
        } finally {
            bitmap.recycle()
            file.delete()
            replacement.delete()
        }
    }

    @Test fun opensAndCropsA300MegapixelPhoto() {
        val width = 20_000
        val height = 15_000
        val color = 0xff1166aa.toInt()
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("photo-300mp-", ".png", cache)
        try {
            file.outputStream().buffered().use { output ->
                writePhotoPng(width, height, output, { _, count -> IntArray(width * count) { color } }, {})
            }
            openPhotoSource(file, maxPixels = 1_000_000).use { source ->
                assertTrue(source.preview.width.toLong() * source.preview.height <= 1_000_000)
                assertEquals(Size(width, height), source.exportSize(PhotoEdits(), PhotoFormat.PNG))

                val crop = PhotoCrop(0f, 0f, 256f / width, 128f / height)
                val stroke = PhotoStroke(listOf(Offset(64f / width, 64f / height)), 24f / height, Color.RED)
                val eraser = PhotoStroke(listOf(Offset(71f / width, 64f / height)), 8f / height, Color.WHITE, erase = true)
                val text = PhotoText(1, "Luna", Offset(150f / width, 64f / height), PhotoTextStyle(Color.MAGENTA, 30f / height))
                val buffer = ByteArrayOutputStream()
                source.encode(PhotoEdits(crop = crop, strokes = listOf(stroke, eraser), texts = listOf(text)), PhotoFormat.PNG, buffer) {}
                val exported = buffer.toByteArray().let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                assertEquals(256, exported.width)
                assertEquals(128, exported.height)
                assertEquals(Color.RED, exported.getPixel(64, 64))
                assertEquals(color, exported.getPixel(71, 64))
                assertTrue((35 until 93).any { y -> (95 until 200).any { x -> exported.getPixel(x, y) == Color.MAGENTA } })
                assertEquals(color, exported.getPixel(255, 127))
                val detail = source.renderRegion(PhotoEdits(), Rect(19_928, 240, width, 260), sample = 1) {}
                assertEquals(72, detail.width)
                assertEquals(20, detail.height)
                assertEquals(color, detail.getPixel(71, 19))
                detail.recycle()
                exported.recycle()
                source.preview.recycle()
            }
        } finally {
            file.delete()
        }
    }

    @Test fun streamedExportPreservesCropRotationAlphaAndAdjustments() {
        val input = Bitmap.createBitmap(
            intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.TRANSPARENT), 2, 2, Bitmap.Config.ARGB_8888,
        )
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("photo-region-", ".png", cache)
        try {
            file.outputStream().use { assertTrue(input.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            openPhotoSource(file, maxPixels = 1).use { source ->
                val edits = PhotoEdits(crop = PhotoCrop(0.5f, 0f, 1f, 1f), saturation = 0f).rotate().flipVertical()
                val buffer = ByteArrayOutputStream()
                source.encode(edits, PhotoFormat.PNG, buffer) {}
                val exported = buffer.toByteArray().let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                val expected = renderPhoto(input, edits)
                val detail = source.renderRegion(edits, Rect(0, 0, expected.width, expected.height), sample = 1) {}

                assertEquals(expected.width, exported.width)
                assertEquals(expected.height, exported.height)
                for (y in 0 until exported.height) for (x in 0 until exported.width) {
                    assertEquals(expected.getPixel(x, y), exported.getPixel(x, y))
                    assertEquals(expected.getPixel(x, y), detail.getPixel(x, y))
                }
                detail.recycle()
                exported.recycle()
                expected.recycle()
                source.preview.recycle()
            }
        } finally {
            input.recycle()
            file.delete()
        }
    }
}
