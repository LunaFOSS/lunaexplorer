package com.lunaexplorer.app.ui

import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.IOException
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

internal enum class ZoomImageFailure { MEMORY, LIMIT, UNAVAILABLE }

internal class ZoomImageDetail(
    val size: IntSize,
    // A failure observer opts in to one delayed retry for I/O errors.
    val onFailure: ((ZoomImageFailure?) -> Unit)? = null,
    val isRenderLimit: (Exception) -> Boolean = { false },
    val read: suspend (area: IntRect, sample: Int) -> ImageBitmap?,
) {
    init { require(size.width > 0 && size.height > 0) }
}

internal data class ZoomImageViewport(val image: Rect, val bounds: IntSize)
internal data class ZoomImageTile(val area: IntRect, val sample: Int)

private fun ZoomImageTile.readArea(source: IntSize): IntRect = IntRect(
    (area.left - sample).coerceAtLeast(0), (area.top - sample).coerceAtLeast(0),
    area.right + minOf(sample, source.width - area.right), area.bottom + minOf(sample, source.height - area.bottom),
)

internal fun zoomImageTiles(viewport: ZoomImageViewport, source: IntSize, overview: IntSize): List<ZoomImageTile> {
    val image = viewport.image
    if (image.isEmpty || viewport.bounds.width == 0 || viewport.bounds.height == 0) return emptyList()
    if (overview.width >= source.width && overview.height >= source.height) return emptyList()
    if (image.width <= overview.width + 1f && image.height <= overview.height + 1f) return emptyList()
    val perX = image.width / source.width
    val perY = image.height / source.height
    val left = floor(-image.left / perX).toInt().coerceIn(0, source.width)
    val right = ceil((viewport.bounds.width - image.left) / perX).toInt().coerceIn(0, source.width)
    val top = floor(-image.top / perY).toInt().coerceIn(0, source.height)
    val bottom = ceil((viewport.bounds.height - image.top) / perY).toInt().coerceIn(0, source.height)
    if (left >= right || top >= bottom) return emptyList()
    var sample = 1
    val sourcePixelsPerScreenPixel = 1f / maxOf(perX, perY)
    while (sample < 32768 && sample * 2 <= sourcePixelsPerScreenPixel) sample *= 2
    val step = 512 * sample
    return buildList {
        for (y in top / step .. (bottom - 1) / step) {
            for (x in left / step .. (right - 1) / step) {
                add(ZoomImageTile(IntRect(x * step, y * step, minOf((x + 1) * step, source.width),
                    minOf((y + 1) * step, source.height)), sample))
            }
        }
    }
}

@Composable
internal fun ZoomImageSurface(picture: Painter, description: String?, detail: ZoomImageDetail?, viewport: ZoomImageViewport,
    imageBackground: Brush? = null, fillCanvas: Boolean = false) {
    val requested = remember(detail, viewport, picture.intrinsicSize) {
        val intrinsic = picture.intrinsicSize
        if (detail == null || intrinsic == Size.Unspecified) emptyList()
        else zoomImageTiles(viewport, detail.size, IntSize(intrinsic.width.roundToInt(), intrinsic.height.roundToInt()))
    }
    val cache = remember(detail) {
        object : LruCache<ZoomImageTile, ImageBitmap>(24 * 1024 * 1024) {
            override fun sizeOf(key: ZoomImageTile, value: ImageBitmap) = value.width * value.height * 4
        }
    }
    var ready by remember(detail) { mutableStateOf(emptyMap<ZoomImageTile, ImageBitmap>()) }
    val failures = remember(detail) { mutableMapOf<ZoomImageTile, ZoomImageFailure>() }
    LaunchedEffect(detail, requested) {
        if (detail == null) return@LaunchedEffect
        fun reportFailures() {
            detail.onFailure?.invoke(when {
                failures.containsValue(ZoomImageFailure.MEMORY) -> ZoomImageFailure.MEMORY
                failures.containsValue(ZoomImageFailure.LIMIT) -> ZoomImageFailure.LIMIT
                failures.isNotEmpty() -> ZoomImageFailure.UNAVAILABLE
                else -> null
            })
        }
        // Panning past a failed tile or fitting the image clears its warning and allows a fresh read on return.
        if (failures.isNotEmpty()) failures.keys.retainAll(requested.toSet())
        reportFailures()
        ready = requested.mapNotNull { tile -> (cache.get(tile) ?: ready[tile])?.let { tile to it } }.toMap()
        if (ready.size + failures.size == requested.size) return@LaunchedEffect
        delay(48)
        // An edge tile can contain just a sliver of the viewport and still take a full
        // layer stack to render. Prioritize the center without changing the effect key on a small pan.
        val center = Offset(viewport.bounds.width / 2f, viewport.bounds.height / 2f)
        val loadOrder = requested.sortedBy {
            (viewport.destination(it.area, detail.size).center - center).getDistanceSquared()
        }
        for (attempt in 0..1) {
            var retry = false
            for (tile in loadOrder) {
                if (tile in ready || tile in failures) continue
                val bitmap = try {
                    detail.read(tile.readArea(detail.size), tile.sample)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    ensureActive()
                    if (detail.isRenderLimit(error)) {
                        failures[tile] = ZoomImageFailure.LIMIT
                        reportFailures()
                        continue
                    }
                    if (detail.onFailure != null && error is IOException && attempt == 0) {
                        retry = true
                        continue
                    }
                    null
                } catch (_: OutOfMemoryError) {
                    ensureActive()
                    cache.evictAll()
                    if (detail.onFailure != null) {
                        failures[tile] = ZoomImageFailure.MEMORY
                        reportFailures()
                    }
                    return@LaunchedEffect
                }
                ensureActive()
                if (bitmap != null) {
                    cache.put(tile, bitmap)
                    ready = ready + (tile to bitmap)
                } else if (detail.onFailure != null) {
                    failures[tile] = ZoomImageFailure.UNAVAILABLE
                    reportFailures()
                }
            }
            if (!retry) break
            delay(180)
        }
    }
    val modifier = Modifier.fillMaxSize().then(
        if (description == null) Modifier else Modifier.semantics {
            role = Role.Image
            contentDescription = description
        },
    )
    Canvas(modifier) {
        val image = if (fillCanvas) Rect(Offset.Zero, size) else viewport.image
        if (image.isEmpty) return@Canvas
        if (imageBackground != null) drawRect(imageBackground, image.topLeft, image.size)
        val placement = if (fillCanvas) viewport.copy(image = image) else viewport
        val tiles = if (detail == null) emptyList() else requested.mapNotNull { tile ->
            ready[tile]?.let { bitmap ->
                val clip = placement.destination(tile.area, detail.size).let { if (fillCanvas) it else it.pixelAligned() }
                val destination = placement.destination(tile.readArea(detail.size), detail.size)
                Triple(clip, destination, bitmap)
            }
        }
        clipRect(0f, 0f, size.width, size.height) {
            val canvas = drawContext.canvas
            canvas.save()
            try {
                // Transparent detail must replace the overview under it.
                for ((rect, _) in tiles) canvas.clipRect(rect.left, rect.top, rect.right, rect.bottom, ClipOp.Difference)
                translate(image.left, image.top) { with(picture) { draw(image.size) } }
            } finally {
                canvas.restore()
            }
            // Read one neighboring sample for filtering, then clip every tile to the same pixel grid.
            for ((rect, destination, bitmap) in tiles) clipRect(rect.left, rect.top, rect.right, rect.bottom) {
                drawTile(bitmap, destination)
            }
        }
    }
}

private fun ZoomImageViewport.destination(source: IntRect, dimensions: IntSize): Rect {
    val sx = image.width / dimensions.width
    val sy = image.height / dimensions.height
    return Rect(image.left + source.left * sx, image.top + source.top * sy,
        image.left + source.right * sx, image.top + source.bottom * sy)
}

private fun Rect.pixelAligned(): Rect = Rect(left.roundToInt().toFloat(), top.roundToInt().toFloat(),
    right.roundToInt().toFloat(), bottom.roundToInt().toFloat())

private fun DrawScope.drawTile(bitmap: ImageBitmap, destination: Rect) {
    val sx = destination.width / bitmap.width
    val sy = destination.height / bitmap.height
    translate(destination.left, destination.top) {
        scale(sx, sy, Offset.Zero) {
            drawImage(bitmap, srcSize = IntSize(bitmap.width, bitmap.height),
                filterQuality = if (sx >= 1f && sy >= 1f) FilterQuality.None else FilterQuality.Low)
        }
    }
}
