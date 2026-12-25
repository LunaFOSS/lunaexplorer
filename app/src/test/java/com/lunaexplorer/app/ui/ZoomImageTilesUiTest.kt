package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lunaexplorer.core.PsdRenderLimitException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.IOException
import androidx.compose.ui.graphics.Color as ComposeColor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ZoomImageTilesUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun loadsTheMiddleOfALargeViewportBeforeItsEdges() {
        val reads = mutableListOf<Int>()
        val detail = ZoomImageDetail(IntSize(1536, 32)) { area, _ ->
            reads += area.left
            edgeBitmap(area.left, area.width, area.height).asImageBitmap()
        }
        val overview = BitmapPainter(Bitmap.createBitmap(32, 1, Bitmap.Config.ARGB_8888).asImageBitmap())
        compose.setContent {
            val view = ZoomImageViewport(Rect(-448f, 0f, 1088f, 32f), IntSize(640, 32))
            Box(Modifier.size(640.dp, 32.dp)) { ZoomImageSurface(overview, "Tiled", detail, view) }
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.runOnIdle {
            assertEquals(3, reads.size)
            assertEquals(511, reads.first())
        }
    }

    @Test fun retriesOnlyTheFailedTileAndRetainsSuccessfulDetail() {
        val attempts = IntArray(2)
        val failures = mutableListOf<ZoomImageFailure>()
        val detail = ZoomImageDetail(IntSize(1024, 32), onFailure = { if (it != null) failures.add(it) }) { area, _ ->
            val index = if (area.left == 0) 0 else 1
            attempts[index]++
            if (index == 1 && attempts[index] == 1) throw IOException("Transient read failure")
            edgeBitmap(area.left, area.width, area.height).asImageBitmap()
        }
        showTiles(detail) { -448f }

        compose.mainClock.advanceTimeBy(1_000)
        val result = compose.onNodeWithContentDescription("Tiled").captureToImage().asAndroidBitmap()
        assertEquals(Color.BLACK, result.getPixel(result.width / 4, result.height / 2))
        assertEquals(Color.WHITE, result.getPixel(result.width * 3 / 4, result.height / 2))
        assertEquals(listOf(1, 2), attempts.toList())
        assertTrue(failures.isEmpty())
    }

    @Test fun reportsOnlyVisibleFailuresAndDoesNotRetryIndefinitely() {
        var attempts = 0
        var failure: ZoomImageFailure? = null
        val left = mutableStateOf(-448f)
        val detail = ZoomImageDetail(IntSize(1024, 32), onFailure = { failure = it }) { area, _ ->
            if (area.left == 0) {
                attempts++
                if (attempts <= 2) throw IOException("Read failure")
            }
            edgeBitmap(area.left, area.width, area.height).asImageBitmap()
        }
        showTiles(detail) { left.value }
        compose.mainClock.advanceTimeBy(2_000)
        compose.runOnIdle {
            assertEquals(2, attempts)
            assertEquals(ZoomImageFailure.UNAVAILABLE, failure)
            left.value = -700f
        }
        compose.runOnIdle {
            assertNull(failure)
            left.value = 0f
        }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(1_000)
        compose.runOnIdle {
            assertEquals(3, attempts)
            assertNull(failure)
        }
    }

    @Test fun renderLimitIsNotRetriedAndOtherTilesStillRender() {
        val attempts = IntArray(2)
        var failure: ZoomImageFailure? = null
        val detail = ZoomImageDetail(IntSize(1024, 32), onFailure = { failure = it },
            isRenderLimit = { it is PsdRenderLimitException }) { area, _ ->
            val index = if (area.left == 0) 0 else 1
            attempts[index]++
            if (index == 0) throw PsdRenderLimitException("Render limit")
            edgeBitmap(area.left, area.width, area.height).asImageBitmap()
        }
        showTiles(detail) { -448f }
        compose.mainClock.advanceTimeBy(1_000)
        val result = compose.onNodeWithContentDescription("Tiled").captureToImage().asAndroidBitmap()
        assertEquals(Color.RED, result.getPixel(result.width / 4, result.height / 2))
        assertEquals(Color.WHITE, result.getPixel(result.width * 3 / 4, result.height / 2))
        assertEquals(ZoomImageFailure.LIMIT, failure)
        assertEquals(listOf(1, 1), attempts.toList())
    }

    @Test fun memoryFailureKeepsVisibleTilesWithoutRetryingUnderPressure() {
        val attempts = IntArray(2)
        var failure: ZoomImageFailure? = null
        val left = mutableStateOf(-448f)
        val detail = ZoomImageDetail(IntSize(1024, 32), onFailure = { failure = it }) { area, _ ->
            val index = if (area.left == 0) 0 else 1
            attempts[index]++
            if (index == 1) throw OutOfMemoryError("No bitmap space")
            edgeBitmap(area.left, area.width, area.height).asImageBitmap()
        }
        showTiles(detail) { left.value }
        compose.mainClock.advanceTimeBy(1_000)
        compose.runOnIdle {
            assertEquals(ZoomImageFailure.MEMORY, failure)
            left.value = 0f
        }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(1_000)
        compose.runOnIdle {
            assertNull(failure)
            assertEquals(listOf(1, 1), attempts.toList())
        }
    }

    @Test fun staleReadFailureAfterPanningCannotReplaceTheNewStatus() {
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var loadedNextTile = false
        val failures = mutableListOf<ZoomImageFailure>()
        val left = mutableStateOf(0f)
        val detail = ZoomImageDetail(IntSize(1024, 32), onFailure = { if (it != null) failures.add(it) }) { area, _ ->
            if (area.left == 0) {
                started.complete(Unit)
                withContext(NonCancellable) { resume.await() }
                throw OutOfMemoryError("Stale read")
            }
            loadedNextTile = true
            edgeBitmap(area.left, area.width, area.height).asImageBitmap()
        }
        showTiles(detail) { left.value }
        try {
            compose.mainClock.advanceTimeBy(1_000)
            compose.runOnIdle {
                assertTrue(started.isCompleted)
                left.value = -700f
            }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(1_000)
            compose.runOnIdle { assertTrue(loadedNextTile) }
        } finally {
            resume.complete(Unit)
        }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { assertTrue(failures.isEmpty()) }
    }

    private fun showTiles(detail: ZoomImageDetail, left: () -> Float) {
        val overview = BitmapPainter(Bitmap.createBitmap(32, 1, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(Color.RED) }.asImageBitmap())
        compose.setContent {
            val x = left()
            val viewport = ZoomImageViewport(Rect(x, 0f, x + 1024, 32f), IntSize(128, 32))
            Box(Modifier.size(128.dp, 32.dp)) { ZoomImageSurface(overview, "Tiled", detail, viewport) }
        }
    }

    @Test fun zoomReplacesOverviewPixelsEvenWhereTheDetailIsTransparent() {
        compose.setContent {
            val preview = remember {
                BitmapPainter(Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
                    .apply { eraseColor(Color.RED) }.asImageBitmap())
            }
            val detail = remember {
                ZoomImageDetail(IntSize(1024, 1024)) { area, sample ->
                    assertEquals(1, sample)
                    Bitmap.createBitmap(area.width, area.height, Bitmap.Config.ARGB_8888)
                        .apply { eraseColor(if (area.left == 0) Color.GREEN else Color.TRANSPARENT) }.asImageBitmap()
                }
            }
            Box(Modifier.size(128.dp).background(ComposeColor.Blue)) {
                ZoomableImage(preview, "Document", "document", detail = detail)
            }
        }
        val node = compose.onNodeWithContentDescription("Document")
        fun colors(): Pair<Int, Int> = node.captureToImage().asAndroidBitmap().let {
            it.getPixel(it.width / 4, it.height / 2) to it.getPixel(it.width * 3 / 4, it.height / 2)
        }
        assertEquals(Color.RED to Color.RED, colors())
        node.performTouchInput { doubleClick() }
        compose.waitUntil(5_000) { colors() == (Color.GREEN to Color.BLUE) }
    }

    @Test fun fitsAndShowsActualPixelsFromTheZoomControls() {
        compose.setContent {
            val overview = remember {
                BitmapPainter(Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
                    .apply { eraseColor(Color.RED) }.asImageBitmap())
            }
            val detail = remember {
                ZoomImageDetail(IntSize(1024, 1024)) { area, sample ->
                    assertEquals(1, sample)
                    Bitmap.createBitmap(area.width, area.height, Bitmap.Config.ARGB_8888)
                        .apply { eraseColor(Color.GREEN) }.asImageBitmap()
                }
            }
            Box(Modifier.size(128.dp)) {
                ZoomableImage(overview, "Document", "document", detail = detail, showZoomControls = true)
            }
        }
        val node = compose.onNodeWithContentDescription("Document")
        fun canvasColor(): Int = node.captureToImage().asAndroidBitmap().let { it.getPixel(it.width / 2, it.height / 4) }
        assertEquals(Color.RED, canvasColor())
        compose.onNodeWithText("1:1").performClick()
        compose.waitUntil(5_000) { canvasColor() == Color.GREEN }
        compose.onNodeWithText("Fit").performClick()
        assertEquals(Color.RED, canvasColor())
    }

    @Test fun fractionalDetailZoomFiltersAcrossTileBoundaries() {
        val source = IntSize(1024, 32)
        val viewport = ZoomImageViewport(Rect(-320.75f, 0f, 447.25f, 24f), IntSize(128, 24))
        compose.setContent {
            val overview = remember {
                BitmapPainter(Bitmap.createBitmap(32, 1, Bitmap.Config.ARGB_8888)
                    .apply { eraseColor(Color.BLUE) }.asImageBitmap())
            }
            val original = remember { BitmapPainter(edgeBitmap(0, source.width, source.height).asImageBitmap()) }
            val detail = remember {
                ZoomImageDetail(source) { area, sample ->
                    assertEquals(1, sample)
                    edgeBitmap(area.left, area.width, area.height).asImageBitmap()
                }
            }
            Column {
                Box(Modifier.size(128.dp, 24.dp)) { ZoomImageSurface(original, "Original", null, viewport) }
                Box(Modifier.size(128.dp, 24.dp)) { ZoomImageSurface(overview, "Tiled", detail, viewport) }
            }
        }
        val tiled = compose.onNodeWithContentDescription("Tiled")
        compose.waitUntil(5_000) {
            val image = tiled.captureToImage().asAndroidBitmap()
            image.getPixel(62, 10) == Color.BLACK && image.getPixel(64, 10) == Color.WHITE
        }
        val expected = compose.onNodeWithContentDescription("Original").captureToImage().asAndroidBitmap().getPixel(63, 10)
        assertTrue(Color.red(expected) in 1..254)
        assertEquals(expected, tiled.captureToImage().asAndroidBitmap().getPixel(63, 10))
    }

    private fun edgeBitmap(left: Int, width: Int, height: Int): Bitmap = Bitmap.createBitmap(
        IntArray(width * height) { index -> if (left + index % width < 512) Color.BLACK else Color.WHITE },
        width, height, Bitmap.Config.ARGB_8888,
    )
}
