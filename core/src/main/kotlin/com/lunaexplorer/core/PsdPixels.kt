package com.lunaexplorer.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.zip.InflaterInputStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A deterministic rendering limit. Re-reading the same region would repeat the work. */
class PsdRenderLimitException(message: String) : IOException(message)

internal data class PsdRenderArea(val left: Int, val top: Int, val right: Int, val bottom: Int, val sampling: Int) {
    val width: Int get() = sampleCount(right - left, sampling)
    val height: Int get() = sampleCount(bottom - top, sampling)

    // Partition in output pixels so the first sample stays anchored to the original request.
    fun crop(x: Int, y: Int, columns: Int, rows: Int) = PsdRenderArea(
        left + x * sampling, top + y * sampling,
        if (x + columns == width) right else left + (x + columns) * sampling,
        if (y + rows == height) bottom else top + (y + rows) * sampling,
        sampling,
    )
}

internal fun PsdHeader.savedColorChannels(paletteSize: Int): Int = when (mode) {
    0 -> if (depth == 1) 1 else 0
    1 -> if (depth != 1) 1 else 0
    2 -> if (depth == 8 && paletteSize == 768) 1 else 0
    RGB -> if (depth != 1) 3 else 0
    4 -> if (depth == 8 || depth == 16) 4 else 0
    9 -> if (depth == 8 || depth == 16) 3 else 0
    else -> 0
}

internal fun PsdHeader.hasCompositeAlpha(colorChannels: Int, mergedAlpha: Boolean): Boolean =
    mergedAlpha && channels > colorChannels && (mode == 1 || mode == RGB || mode == 4 || mode == 9)

internal fun renderPsdComposite(
    rows: PsdRows,
    header: PsdHeader,
    colors: ByteArray,
    mergedAlpha: Boolean,
    transparentIndex: Int?,
    area: PsdRenderArea,
    checkCancelled: () -> Unit,
    colorProfile: PsdColorProfile? = null,
): PsdImage? {
    val colorChannels = header.savedColorChannels(colors.size)
    if (colorChannels == 0) return null
    if (header.channels < colorChannels) throw IOException("Invalid PSD image channels")
    val alpha = header.hasCompositeAlpha(colorChannels, mergedAlpha)
    val planes = colorChannels + if (alpha) 1 else 0
    if (rows.compression !in 0..3) return null
    if (header.mode == 4 || header.mode == 9 || header.mode != 2 && colorProfile != null || alpha && header.depth > 8) {
        return renderColorComposite(rows, header, area, colorChannels, planes, alpha, colorProfile, checkCancelled)
    }
    val width = area.width
    val height = area.height
    val pixels = IntArray(width * height) { if (alpha) 0 else 0xff000000.toInt() }
    val palette = if (header.mode == 2) IntArray(256) { index ->
        val red = byte(colors, index)
        val green = byte(colors, 256 + index)
        val blue = byte(colors, 512 + index)
        if (index == transparentIndex) 0 else 0xff000000.toInt() or
            (colorProfile?.rgb(red / 255.0, green / 255.0, blue / 255.0, 0.0, false) ?: ((red shl 16) or (green shl 8) or blue))
    } else null
    rows.read(area, planes, checkCancelled) { plane, y, row, firstX ->
        var index = (y - area.top) / area.sampling * width
        for (x in area.left until area.right step area.sampling) {
            val value = readSample(row, 0, x - firstX, header.depth, alpha = plane >= colorChannels)
            val pixel = when {
                plane >= colorChannels -> pixels[index] or (value shl 24)
                header.mode == RGB -> pixels[index] or (value shl (16 - plane * 8))
                palette != null -> palette[value]
                else -> pixels[index] or (value * 0x010101)
            }
            pixels[index++] = pixel
        }
    }
    if (alpha) for (y in 0 until height) {
        checkCancelled()
        val start = y * width
        for (x in 0 until width) pixels[start + x] = removeWhiteMatte(pixels[start + x])
    }
    return PsdImage(width, height, pixels)
}

private fun renderColorComposite(rows: PsdRows, header: PsdHeader, area: PsdRenderArea, colorChannels: Int,
    planes: Int, alpha: Boolean, profile: PsdColorProfile?, checkCancelled: () -> Unit): PsdImage {
    val width = area.width
    val height = area.height
    val values = LongArray(width * height)
    val extraAlpha = if (planes == 5) ShortArray(values.size) else null
    rows.read(area, planes, checkCancelled) { plane, y, row, firstX ->
        var index = (y - area.top) / area.sampling * width
        for (x in area.left until area.right step area.sampling) {
            val value = (readUnitSample(row, x - firstX, header.depth).coerceIn(0.0, 1.0) * 65535.0).roundToInt()
            if (plane == 4) checkNotNull(extraAlpha)[index] = value.toShort()
            else values[index] = values[index] or (value.toLong() shl (plane * 16))
            index++
        }
    }
    val pixels = IntArray(values.size)
    val linear = header.depth == 32
    for (y in 0 until height) {
        checkCancelled()
        for (index in y * width until (y + 1) * width) {
            val samples = values[index]
            val coverage = when {
                extraAlpha != null -> (extraAlpha[index].toInt() and 65535) / 65535.0
                alpha -> channelUnit(samples, colorChannels)
                else -> 1.0
            }
            val opacity = unitByte(coverage)
            if (opacity == 0) continue
            val a = unmatteUnit(channelUnit(samples, 0), coverage)
            val labNeutral = if (header.mode == 9) 128.0 / 255.0 else 1.0
            val b = unmatteUnit(channelUnit(samples, 1), coverage, labNeutral)
            val c = unmatteUnit(channelUnit(samples, 2), coverage, labNeutral)
            val d = unmatteUnit(channelUnit(samples, 3), coverage)
            val rgb = profile?.rgb(a, b, c, d, linear) ?: when (header.mode) {
                4 -> (unitByte(a * d) shl 16) or (unitByte(b * d) shl 8) or unitByte(c * d)
                9 -> labToRgb(a * 100.0, b * 255.0 - 128.0, c * 255.0 - 128.0)
                1 -> (if (linear) srgbByte(a) else unitByte(a)) * 0x010101
                else -> if (linear) (srgbByte(a) shl 16) or (srgbByte(b) shl 8) or srgbByte(c)
                    else (unitByte(a) shl 16) or (unitByte(b) shl 8) or unitByte(c)
            }
            pixels[index] = (opacity shl 24) or rgb
        }
    }
    return PsdImage(width, height, pixels)
}

private fun channelUnit(samples: Long, plane: Int): Double = (samples ushr (plane * 16) and 65535) / 65535.0

private fun unmatteUnit(value: Double, alpha: Double, matte: Double = 1.0): Double =
    if (alpha == 1.0) value else ((value - matte * (1.0 - alpha)) / alpha).coerceIn(0.0, 1.0)

internal fun renderPsdLayers(
    bytes: PsdSource,
    header: PsdHeader,
    records: List<PsdRecord>,
    layers: List<PsdLayer>,
    sample: Int,
    checkCancelled: () -> Unit,
): PsdImage {
    val width = sampleCount(header.width, sample)
    val height = sampleCount(header.height, sample)
    val pixels = IntArray(width * height)
    for (layer in layers.asReversed()) {
        checkCancelled()
        if (!layer.visible || layer.opacity == 0) continue
        val record = records[layer.id]
        val mode = layer.blendMode?.code ?: record.blend
        val x0 = sampleCount(record.left.coerceAtLeast(0), sample)
        val x1 = sampleCount(record.right.coerceAtMost(header.width), sample)
        val y0 = sampleCount(record.top.coerceAtLeast(0), sample)
        val y1 = sampleCount(record.bottom.coerceAtMost(header.height), sample)
        if (x0 >= x1 || y0 >= y1) continue
        val layerWidth = x1 - x0
        val initial = if (record.channels.any { it.id == -1 }) 0 else 0xff000000.toInt()
        val layerPixels = IntArray(layerWidth * (y1 - y0)) { initial }
        for (channel in record.channels) {
            val shift = if (channel.id == -1) 24 else 16 - channel.id * 8
            val area = PsdRenderArea(x0 * sample - record.left, y0 * sample - record.top,
                (x1 - 1) * sample - record.left + 1, (y1 - 1) * sample - record.top + 1, sample)
            PsdRows(bytes, channel.data, header.version, record.width, record.height, 8, 1)
                .read(area, 1, checkCancelled) { _, y, row, firstX ->
                var index = (y - area.top) / sample * layerWidth
                for (x in x0 until x1) {
                    val value = byte(row, x * sample - record.left - firstX)
                    layerPixels[index] = layerPixels[index] or (value shl shift)
                    index++
                }
            }
        }
        var source = 0
        for (y in y0 until y1) {
            checkCancelled()
            var target = y * width + x0
            repeat(layerWidth) {
                pixels[target] = compositeOver(layerPixels[source++], pixels[target], layer.opacity, mode)
                target++
            }
        }
    }
    return PsdImage(width, height, pixels)
}

internal class PsdLayerPreview private constructor(
    private val bytes: PsdSource,
    private val header: PsdHeader,
    private val roots: List<PreviewLayer>,
    val layerIds: Set<Int>,
    private val depth: Int,
    private val drawWork: Long,
) {
    private val pixelsPerSample = depth + 3
    private val preview = SampledLayers()
    val canRenderFullResolution: Boolean
        get() = header.width.toLong() * header.height * pixelsPerSample <= MAX_PREVIEW_BUFFERS &&
            drawWork <= MAX_PREVIEW_DRAW_PIXELS

    fun render(layers: List<PsdLayer>, sample: Int, checkCancelled: () -> Unit): PsdImage {
        val byId = layers.associateBy { it.id }
        fun visibleWork(nodes: List<PreviewLayer>): Long = nodes.sumOf { node ->
            val layer = byId.getValue(node.record.layer.id)
            if (!layer.visible || layer.opacity == 0) 0L else node.work + visibleWork(node.children)
        }
        var sampling = maxOf(sample, ceil(sqrt(visibleWork(roots) / MAX_PREVIEW_DRAW_PIXELS)).toInt())
        while (sampleCount(header.width, sampling).toLong() * sampleCount(header.height, sampling) *
            pixelsPerSample > MAX_PREVIEW_BUFFERS) sampling++
        val area = PsdRenderArea(0, 0, header.width, header.height, sampling)
        return LayerPreviewRenderer(bytes, header, area, layers, checkCancelled, sampled = preview).render(roots)
    }

    fun renderRegion(layers: List<PsdLayer>, area: PsdRenderArea, checkCancelled: () -> Unit,
        reorder: Boolean = false, strips: PsdStripCache? = null): PsdImage? {
        // The PNG writer already requests bounded strips and owns their decoder state.
        if (strips != null) {
            if (area.width.toLong() * area.height * pixelsPerSample > MAX_PREVIEW_BUFFERS) return null
            return LayerPreviewRenderer(bytes, header, area, layers, checkCancelled,
                reorder = reorder, strips = strips).render(roots)
        }

        val limit = regionPixelLimit(layers, area)
        val width = area.width
        val height = area.height
        val columns = minOf(width, limit)
        val rows = limit / columns
        val budget = LayerDecodeBudget()
        PsdStripCache(reuseRows = rows < height).use { cache ->
            fun render(part: PsdRenderArea) = LayerPreviewRenderer(bytes, header, part, layers, checkCancelled,
                workRemaining = MAX_PREVIEW_DRAW_PIXELS.toLong(), reorder = reorder, strips = cache,
                decodeBudget = budget).render(roots)
            if (columns == width && rows >= height) return render(area)

            val output = IntArray(width * height)
            for (x in 0 until width step columns) for (y in 0 until height step rows) {
                checkCancelled()
                val part = area.crop(x, y, minOf(columns, width - x), minOf(rows, height - y))
                val pixels = render(part).argb
                if (columns == width) pixels.copyInto(output, y * width)
                else for (row in 0 until part.height) {
                    pixels.copyInto(output, (y + row) * width + x, row * part.width, (row + 1) * part.width)
                }
            }
            return PsdImage(width, height, output)
        }
    }

    // Bound each strip by the worst overlap of visible layers in this region. A group's own
    // bounds can be empty even when it contains pixels, so always visit visible groups.
    private fun regionPixelLimit(layers: List<PsdLayer>, area: PsdRenderArea): Int {
        val byId = layers.associateBy(PsdLayer::id)
        fun passes(nodes: List<PreviewLayer>): Int = nodes.sumOf { node ->
            val record = node.record
            val layer = byId.getValue(record.layer.id)
            when {
                !layer.visible || layer.opacity == 0 -> 0
                record.layer.folderInitiallyOpen != null -> 1 + passes(node.children)
                node.channels.isEmpty() || record.left >= area.right || record.right <= area.left ||
                    record.top >= area.bottom || record.bottom <= area.top -> 0
                else -> node.rasterPasses
            }
        }
        return minOf(MAX_REGION_STRIP_PIXELS, MAX_PREVIEW_BUFFERS / pixelsPerSample,
            MAX_PREVIEW_DRAW_PIXELS.toLong() / maxOf(1, passes(roots))).toInt()
    }

    companion object {
        fun build(bytes: PsdSource, header: PsdHeader, records: List<PsdRecord>, checkCancelled: () -> Unit): PsdLayerPreview? {
            if (header.mode !in setOf(1, RGB) || header.depth == 1) return null
            val roots = mutableListOf<PreviewLayer>()
            val groups = mutableMapOf<Int?, Pair<MutableList<PreviewLayer>, Int>>(null to (roots to 0))
            var depth = 0
            var drawWork = 0L
            for (record in records.asReversed()) {
                checkCancelled()
                if (record.divider == 3) continue
                val (siblings, parentDepth) = groups[record.layer.parentId] ?: return null
                val group = record.layer.folderInitiallyOpen != null
                val channels = if (group) emptyList() else record.previewChannels(bytes, header)
                val mask = record.previewMask(bytes, header)
                val work = if (group) header.width.toLong() * header.height
                else if (channels.isNotEmpty()) {
                    val width = (minOf(record.right, header.width) - maxOf(record.left, 0)).coerceAtLeast(0)
                    val height = (minOf(record.bottom, header.height) - maxOf(record.top, 0)).coerceAtLeast(0)
                    width.toLong() * height * (channels.size + if (mask == null) 1 else 2)
                } else 0L
                drawWork += work
                val children = mutableListOf<PreviewLayer>()
                siblings.add(PreviewLayer(record, channels, mask, children, work))
                if (group) {
                    val groupDepth = parentDepth + 1
                    if (groupDepth > 15) return null
                    groups[record.layer.id] = children to groupDepth
                    depth = maxOf(depth, groupDepth)
                }
            }
            val ids = mutableSetOf<Int>()
            fun addIds(layers: List<PreviewLayer>): Boolean {
                var found = false
                for (layer in layers) {
                    if (addIds(layer.children) || layer.channels.isNotEmpty()) {
                        ids += layer.record.layer.id
                        found = true
                    }
                }
                return found
            }
            if (!addIds(roots)) return null
            return PsdLayerPreview(bytes, header, roots, ids, depth, drawWork)
        }
    }
}

private class PreviewLayer(
    val record: PsdRecord,
    val channels: List<PsdChannel>,
    val mask: PreviewMask?,
    val children: List<PreviewLayer>,
    val work: Long = 0,
) {
    val rasterPasses = channels.size + if (mask == null) 1 else 2
}

private data class PreviewMask(val channel: PsdChannel, val top: Int, val left: Int, val bottom: Int, val right: Int,
    val background: Int, val inverted: Boolean) {
    val width get() = right - left
    val height get() = bottom - top
}

private fun PsdRecord.previewChannels(bytes: PsdSource, header: PsdHeader): List<PsdChannel> {
    if (flags and 0x18 == 0x18 && tags.none { it.first in RASTER_CACHE_TAGS }) return emptyList()
    if (right.toLong() - left !in 1..300_000 || bottom.toLong() - top !in 1..300_000) return emptyList()
    val count = if (header.mode == RGB) 3 else 1
    val colors = channels.filter { it.id in -1 until count }
    val ids = colors.map { it.id }.toSet()
    if (ids.size != colors.size || (0 until count).any { it !in ids }) return emptyList()
    if (!colors.all { it.canPreview(bytes, width, height, header) }) return emptyList()
    // Read transparency first even when the writer stored it after the color channels.
    return colors.sortedBy { it.id }
}

private fun PsdRecord.previewMask(bytes: PsdSource, header: PsdHeader): PreviewMask? {
    if (mask.length < 18) return null
    val input = PsdInput(bytes, mask.start, mask.end)
    val top = input.i32()
    val left = input.i32()
    val bottom = input.i32()
    val right = input.i32()
    val background = input.u8()
    val flags = input.u8()
    if (flags and 2 != 0) return null
    val real = if (input.remaining >= 18) channels.firstOrNull { it.id == -3 } else null
    val preview = if (real != null) {
        val realFlags = input.u8()
        val realBackground = input.u8()
        PreviewMask(real, input.i32(), input.i32(), input.i32(), input.i32(), realBackground, realFlags and 4 != 0)
    } else {
        val user = channels.firstOrNull { it.id == -2 } ?: return null
        PreviewMask(user, top, left, bottom, right, background, flags and 4 != 0)
    }
    if (preview.right.toLong() - preview.left !in 1..300_000 || preview.bottom.toLong() - preview.top !in 1..300_000) return null
    return preview.takeIf { it.channel.canPreview(bytes, it.width, it.height, header) }
}

private fun PsdChannel.canPreview(bytes: PsdSource, width: Int, height: Int, header: PsdHeader): Boolean {
    if (data.length <= 2) return false
    val raw = width.toLong() * height * (header.depth / 8)
    return when (ushort(bytes, data.start)) {
        0 -> raw <= data.length - 2
        1 -> data.length - 2 >= height * if (header.version == 2) 4 else 2
        2, 3 -> raw <= MAX_INFLATED_BYTES
        else -> false
    }
}

internal fun renderPsdLayerThumbnail(bytes: PsdSource, header: PsdHeader, record: PsdRecord, maxDimension: Int,
    checkCancelled: () -> Unit): PsdImage? {
    if ((header.mode != RGB && header.mode != 1) || header.depth == 1 || record.divider != 0) return null
    val channels = record.previewChannels(bytes, header)
    if (channels.isEmpty()) return null
    val mask = if (record.mask.length == 0) null else {
        if (record.mask.length < 18) return null
        val flags = bytes[record.mask.start + 17].toInt()
        if (flags and 2 != 0) null else {
            if (flags and 0x11 != 0) return null
            if (record.mask.length >= 36 && record.channels.any { it.id == -3 } &&
                bytes[record.mask.start + 18].toInt() and 0x13 != 0) return null
            record.previewMask(bytes, header) ?: return null
        }
    }
    val sampling = sampleCount(maxOf(record.width, record.height), maxDimension)
    val area = PsdRenderArea(record.left, record.top, record.right, record.bottom, sampling)
    fun cost(channel: PsdChannel, width: Int, height: Int, sampledRows: Int): Long {
        val compression = ushort(bytes, channel.data.start)
        val rows = if (compression in 2..3) height else sampledRows
        val table = if (compression == 1) height * 4L else 0L
        return width.toLong() * rows * (header.depth / 8) + table
    }
    val work = channels.sumOf { cost(it, record.width, record.height, area.height) } +
        (mask?.let { cost(it.channel, it.width, it.height, minOf(area.height, sampleCount(it.height, sampling))) } ?: 0L)
    if (work > MAX_LAYER_THUMBNAIL_BYTES) return null
    val layer = record.layer.copy(visible = true, opacity = 255)
    val node = PreviewLayer(record.copy(clipped = false, fillOpacity = 255), channels, mask, emptyList())
    return try {
        LayerPreviewRenderer(ThumbnailSource(bytes), header, area, listOf(layer), checkCancelled).render(listOf(node))
    } catch (_: ThumbnailBudgetExceeded) {
        null
    }
}

private class ThumbnailBudgetExceeded : IOException()

private class ThumbnailSource(private val source: PsdSource) : PsdSource(source.size) {
    private var remaining = MAX_LAYER_THUMBNAIL_BYTES

    override fun get(position: Int): Byte {
        charge(1)
        return source[position]
    }

    override fun read(position: Int, bytes: ByteArray, offset: Int, length: Int) {
        charge(length)
        source.read(position, bytes, offset, length)
    }

    private fun charge(length: Int) {
        remaining -= length
        if (remaining < 0) throw ThumbnailBudgetExceeded()
    }
}

private const val MAX_LAYER_THUMBNAIL_BYTES = 32 * 1024 * 1024

private data class PreviewRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
}

private class LayerPixels(val colors: IntArray, val mask: ByteArray?) {
    companion object {
        val transparent = LayerPixels(IntArray(0), null)
    }
}

// Only whole-canvas overviews use this cache. Zoom tiles and exports always read the source.
private class SampledLayers {
    private val limit = minOf(24L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 8)
    private var used = 0L
    private var sampling = 0
    private val layers = HashMap<Int, LayerPixels>()

    @Synchronized fun get(id: Int, sample: Int): LayerPixels? = if (sample == sampling) layers[id] else null

    @Synchronized fun put(id: Int, sample: Int, pixels: LayerPixels) {
        if (sampling != sample) {
            sampling = sample
            used = 0L
            layers.clear()
        }
        val cost = pixels.colors.size * 4L + (pixels.mask?.size ?: 0)
        // Keep a stable subset when a scan of the stack would evict every previous entry.
        if (used + cost <= limit && id !in layers) {
            layers[id] = pixels
            used += cost
        }
    }
}

// One budget spans the entire request, including any repeated ZIP decompression between strips.
private class LayerDecodeBudget {
    private var remaining = MAX_INFLATED_BYTES

    fun charge(bytes: Long) {
        remaining -= bytes
        if (remaining < 0) throw PsdRenderLimitException("PSD layers are too large to decode")
    }
}

private class LayerPreviewRenderer(
    private val bytes: PsdSource,
    private val header: PsdHeader,
    private val area: PsdRenderArea,
    layers: List<PsdLayer>,
    private val checkCancelled: () -> Unit,
    private var workRemaining: Long = Long.MAX_VALUE,
    reorder: Boolean = false,
    private val sampled: SampledLayers? = null,
    private val strips: PsdStripCache? = null,
    private val decodeBudget: LayerDecodeBudget = LayerDecodeBudget(),
) {
    private val byId = layers.associateBy(PsdLayer::id)
    private val order = if (reorder) layers.withIndex().associate { it.value.id to it.index } else null
    private val sample = area.sampling
    private val width = area.width
    private val height = area.height
    private val canvas = PreviewRect(0, 0, width, height)
    private val groups = strips?.groups ?: ArrayList<IntArray>()
    private var groupDepth = 0

    fun render(roots: List<PreviewLayer>): PsdImage {
        val pixels = IntArray(width * height)
        draw(roots, pixels)
        return PsdImage(width, height, pixels)
    }

    private fun draw(siblings: List<PreviewLayer>, target: IntArray) {
        val nodes = order?.let { positions -> siblings.sortedBy { positions.getValue(it.record.layer.id) } } ?: siblings
        var base: ByteArray? = null
        var rasterBase: Raster? = null
        for (index in nodes.indices.reversed()) {
            checkCancelled()
            val node = nodes[index]
            val record = node.record
            val layer = byId.getValue(record.layer.id)
            val clipBase = rasterBase
            if (!record.clipped) {
                clipBase?.let { drawRaster(it, target) }
                rasterBase = null
            } else if (clipBase != null) {
                if (layer.visible && layer.opacity > 0) readRaster(node, layer)?.let { clipInto(it, clipBase) }
                continue
            }
            val trackBase = !record.clipped && hasVisibleClip(nodes, index - 1)
            val isolate = trackBase && record.layer.folderInitiallyOpen == null && node.channels.isNotEmpty() &&
                hasOnlyRasterClips(nodes, index - 1)
            if (!record.clipped) base = if (trackBase && !isolate) ByteArray(target.size) else null
            if (!layer.visible || layer.opacity == 0 || record.clipped && base == null) continue
            val clip = if (record.clipped) base else null
            val coverage = if (trackBase) base else null
            if (record.layer.folderInitiallyOpen != null) {
                charge(canvas, 1)
                drawGroup(node, layer.opacity, target, clip, coverage)
            } else {
                val raster = readRaster(node, layer, isolate) ?: continue
                if (isolate) rasterBase = raster else drawRaster(raster, target, clip, coverage)
            }
        }
        rasterBase?.let { drawRaster(it, target) }
    }

    private class Raster(val pixels: IntArray, val area: PreviewRect, val blend: Int, val opacity: Int, val mask: ByteArray?)

    private fun readRaster(node: PreviewLayer, layer: PsdLayer, isolate: Boolean = false): Raster? {
        if (node.channels.isEmpty()) return null
        val record = node.record
        val area = rect(record.left, record.top, record.right, record.bottom) ?: return null
        charge(area, node.rasterPasses)
        val data = sampled?.get(layer.id, sample) ?: decodeRaster(node, area, isolate).also {
            sampled?.put(layer.id, sample, it)
        }
        if (data === LayerPixels.transparent) return null
        // Clipped layers paint directly into the base. Cached pixels must stay unmodified.
        val pixels = if (isolate && sampled != null) data.colors.copyOf() else data.colors
        return Raster(pixels, area, layer.blendMode?.code ?: record.blend, alphaProduct(layer.opacity, record.fillOpacity), data.mask)
    }

    private fun decodeRaster(node: PreviewLayer, area: PreviewRect, isolate: Boolean): LayerPixels {
        val record = node.record
        val count = area.width * area.height
        val pixels = strips?.scratch(count, isolate) ?: IntArray(count)
        val alpha = node.channels.first().takeIf { it.id == -1 }
        if (alpha != null) {
            var visible = false
            readPixels(alpha, area, record.left, record.top, record.width, record.height, alpha = true) { i, value ->
                pixels[i] = value shl 24
                if (value != 0) visible = true
            }
            if (!visible) return LayerPixels.transparent
        } else pixels.fill(0xff000000.toInt(), 0, count)
        val mask = maskPixels(node.mask, area)
        if (mask != null && mask.all { it.toInt() == 0 }) return LayerPixels.transparent
        for (channel in node.channels) {
            if (channel.id == -1) continue
            val shift = 16 - channel.id * 8
            val gray = header.mode == 1 && channel.id == 0
            readPixels(channel, area, record.left, record.top, record.width, record.height, alpha = false) { i, value ->
                pixels[i] = pixels[i] or if (gray) value * 0x010101 else value shl shift
            }
        }
        return LayerPixels(pixels, mask)
    }

    private fun drawRaster(raster: Raster, target: IntArray, clip: ByteArray? = null, coverage: ByteArray? = null) =
        drawPixels(raster.pixels, raster.area, target, raster.blend, raster.opacity, raster.mask, clip, coverage, passthrough = false)

    private fun hasOnlyRasterClips(nodes: List<PreviewLayer>, above: Int): Boolean {
        for (index in above downTo 0) {
            val record = nodes[index].record
            if (!record.clipped) break
            if (record.layer.folderInitiallyOpen != null) return false
        }
        return true
    }

    private fun clipInto(source: Raster, target: Raster) {
        val left = maxOf(source.area.left, target.area.left)
        val right = minOf(source.area.right, target.area.right)
        if (right <= left) return
        for (y in maxOf(source.area.top, target.area.top) until minOf(source.area.bottom, target.area.bottom)) {
            checkCancelled()
            var src = (y - source.area.top) * source.area.width + left - source.area.left
            var dst = (y - target.area.top) * target.area.width + left - target.area.left
            repeat(right - left) {
                val background = target.pixels[dst]
                if (background ushr 24 != 0) {
                    val opacity = source.mask?.let { alphaProduct(source.opacity, byte(it, src)) } ?: source.opacity
                    val color = compositeOver(source.pixels[src], background or 0xff000000.toInt(), opacity, source.blend)
                    target.pixels[dst] = (background and 0xff000000.toInt()) or (color and 0x00ffffff)
                }
                src++
                dst++
            }
        }
    }

    private fun charge(area: PreviewRect, passes: Int) {
        workRemaining -= area.width.toLong() * area.height * passes
        if (workRemaining < 0) throw PsdRenderLimitException("PSD layer region is too complex to preview")
    }

    private fun hasVisibleClip(nodes: List<PreviewLayer>, above: Int): Boolean {
        for (index in above downTo 0) {
            val node = nodes[index]
            if (!node.record.clipped) break
            val layer = byId.getValue(node.record.layer.id)
            if (layer.visible && layer.opacity > 0 && (node.channels.isNotEmpty() || node.children.isNotEmpty())) return true
        }
        return false
    }

    private fun drawGroup(node: PreviewLayer, opacity: Int, target: IntArray, clip: ByteArray?, coverage: ByteArray?) {
        if (node.children.isEmpty()) return
        val passthrough = node.record.blend == PASS_THROUGH_MODE && clip == null && coverage == null
        if (passthrough && opacity == 255 && node.mask == null) {
            draw(node.children, target)
            return
        }
        val pixels = when {
            groupDepth == groups.size -> IntArray(target.size).also { groups.add(it) }
            groups[groupDepth].size != target.size -> IntArray(target.size).also { groups[groupDepth] = it }
            else -> groups[groupDepth].also { if (!passthrough) it.fill(0) }
        }
        if (passthrough) target.copyInto(pixels)
        groupDepth++
        draw(node.children, pixels)
        groupDepth--
        drawPixels(pixels, canvas, target, node.record.blend, opacity, maskPixels(node.mask, canvas), clip, coverage, passthrough)
    }

    private fun rect(left: Int, top: Int, right: Int, bottom: Int): PreviewRect? {
        val x0 = sampleCount((left.coerceIn(area.left, area.right) - area.left), sample)
        val y0 = sampleCount((top.coerceIn(area.top, area.bottom) - area.top), sample)
        val x1 = sampleCount((right.coerceIn(area.left, area.right) - area.left), sample)
        val y1 = sampleCount((bottom.coerceIn(area.top, area.bottom) - area.top), sample)
        return if (x0 < x1 && y0 < y1) PreviewRect(x0, y0, x1, y1) else null
    }

    private inline fun readPixels(channel: PsdChannel, area: PreviewRect, left: Int, top: Int, columns: Int, rows: Int,
        alpha: Boolean, crossinline pixel: (Int, Int) -> Unit) {
        val sourceArea = PsdRenderArea(this.area.left + area.left * sample - left,
            this.area.top + area.top * sample - top, this.area.left + (area.right - 1) * sample - left + 1,
            this.area.top + (area.bottom - 1) * sample - top + 1, sample)
        val cached = strips?.hasReader(channel.data) == true
        val reader = strips?.reader(bytes, channel.data, header, columns, rows)
            ?: PsdRows(bytes, channel.data, header.version, columns, rows, header.depth, 1)
        if (reader.compression in 2..3) {
            val decoded = strips?.skippedRows(channel.data, sourceArea.top) ?: 0
            decodeBudget.charge(columns.toLong() * (sourceArea.bottom - decoded) * (header.depth / 8))
        } else if (!cached) decodeBudget.charge(rows.toLong() * 16)
        reader.read(sourceArea, 1, checkCancelled, strips) { _, y, row, firstX ->
            var index = (y - sourceArea.top) / sample * area.width
            for (x in area.left until area.right) {
                val xInRow = this.area.left + x * sample - left - firstX
                pixel(index++, readSample(row, 0, xInRow, header.depth, alpha))
            }
        }
    }

    private fun maskPixels(mask: PreviewMask?, area: PreviewRect): ByteArray? {
        if (mask == null) return null
        fun intensity(value: Int) = if (mask.inverted) 255 - value else value
        val result = ByteArray(area.width * area.height) { intensity(mask.background).toByte() }
        val bounds = rect(mask.left, mask.top, mask.right, mask.bottom) ?: return result
        val overlap = PreviewRect(maxOf(bounds.left, area.left), maxOf(bounds.top, area.top),
            minOf(bounds.right, area.right), minOf(bounds.bottom, area.bottom))
        if (overlap.width <= 0 || overlap.height <= 0) return result
        val origin = (overlap.top - area.top) * area.width + overlap.left - area.left
        readPixels(mask.channel, overlap, mask.left, mask.top, mask.width, mask.height, alpha = true) { i, value ->
            result[origin + i / overlap.width * area.width + i % overlap.width] = intensity(value).toByte()
        }
        return result
    }

    private fun drawPixels(pixels: IntArray, area: PreviewRect, target: IntArray, blend: Int, opacity: Int, mask: ByteArray?,
        clip: ByteArray?, coverage: ByteArray?, passthrough: Boolean) {
        var src = 0
        for (y in area.top until area.bottom) {
            checkCancelled()
            var dst = y * width + area.left
            repeat(area.width) {
                var alpha = if (mask == null) opacity else alphaProduct(opacity, byte(mask, src))
                if (clip != null) alpha = alphaProduct(alpha, byte(clip, dst))
                val color = pixels[src]
                if (coverage != null) coverage[dst] = alphaProduct(color ushr 24, alpha).toByte()
                when {
                    passthrough -> target[dst] = mixPixels(color, target[dst], alpha)
                    color ushr 24 == 0 || alpha == 0 -> Unit
                    color ushr 24 == 255 && alpha == 255 && blend == NORMAL_MODE -> target[dst] = color
                    else -> target[dst] = compositeOver(color, target[dst], alpha, blend)
                }
                src++
                dst++
            }
        }
    }
}

private fun alphaProduct(first: Int, second: Int): Int = (first * second + 127) / 255

private fun mixPixels(source: Int, target: Int, share: Int): Int {
    val foreground = (source ushr 24) * share
    val background = (target ushr 24) * (255 - share)
    val total = foreground + background
    if (total == 0) return 0
    return (((total + 127) / 255) shl 24) or
        (blend(source, target, 16, foreground, background, total) shl 16) or
        (blend(source, target, 8, foreground, background, total) shl 8) or
        blend(source, target, 0, foreground, background, total)
}

private const val PASS_THROUGH_MODE = 0x70617373
private const val MAX_PREVIEW_BUFFERS = 12_000_000L
private const val MAX_REGION_STRIP_PIXELS = 512L * 1024
private const val MAX_PREVIEW_DRAW_PIXELS = 64_000_000.0
private val RASTER_CACHE_TAGS = setOf(0x54795368, 0x74795368, 0x536f4c64, 0x536f4c45, 0x506c4c64, 0x706c4c64)

internal fun writePsdComposite(writer: DataOutputStream, image: PsdImage, checkCancelled: () -> Unit) {
    writer.writeShort(0)
    val row = ByteArray(image.width)
    for (shift in listOf(16, 8, 0, 24)) for (y in 0 until image.height) {
        checkCancelled()
        val start = y * image.width
        for (x in row.indices) {
            val pixel = image.argb[start + x]
            val alpha = pixel ushr 24
            val value = pixel ushr shift and 255
            // The PSD composite stores partially transparent colors against white.
            row[x] = if (shift == 24 || alpha == 0) value.toByte()
                else ((value * alpha + 127) / 255 + 255 - alpha).toByte()
        }
        writer.write(row)
    }
}

internal class PsdRows(
    private val source: PsdSource,
    private val range: PsdRange,
    private val version: Int,
    private val width: Int,
    private val height: Int,
    private val depth: Int,
    private val channels: Int,
) {
    private val rowBytes = (width * depth + 7) / 8
    private val rows = height * channels
    val compression = PsdInput(source, range.start, range.end).u16()
    private val dataStart = range.start + 2
    private var rleOffsets: IntArray? = null

    fun read(area: PsdRenderArea, planes: Int, checkCancelled: () -> Unit, strips: PsdStripCache? = null,
        row: (plane: Int, y: Int, bytes: ByteArray, firstX: Int) -> Unit) {
        require(area.left in 0 until area.right && area.right <= width &&
            area.top in 0 until area.bottom && area.bottom <= height && planes in 1..channels)
        val firstX = if (depth == 1) area.left and -8 else area.left
        val xOffset = firstX * depth / 8
        val lastX = area.left + (area.width - 1) * area.sampling
        val length = ((lastX - firstX + 1) * depth + 7) / 8
        when (compression) {
            0 -> {
                if (rowBytes.toLong() * rows > range.end - dataStart) throw IOException("Truncated PSD pixels")
                val buffer = ByteArray(length)
                for (plane in 0 until planes) for (y in area.top until area.bottom step area.sampling) {
                    checkCancelled()
                    val offset = dataStart + (plane * height + y) * rowBytes + xOffset
                    source.read(offset, buffer, 0, length)
                    row(plane, y, buffer, firstX)
                }
            }
            1 -> {
                val offsets = offsets(planes, checkCancelled)
                val unpacked = ByteArray(length)
                val packed = PsdPackedRows(source, checkCancelled, strips?.packedBuffer ?: ByteArray(0))
                val readAhead = source.packedReadAhead
                for (plane in 0 until planes) {
                    val last = plane * height + area.top + (area.height - 1) * area.sampling
                    val planeEnd = offsets[last + 1]
                    for (y in area.top until area.bottom step area.sampling) {
                        checkCancelled()
                        val index = plane * height + y
                        val start = offsets[index]
                        val limit = when {
                            area.sampling == 1 -> planeEnd
                            readAhead > 0 && index < last && offsets[index + area.sampling + 1] - start <= readAhead ->
                                start + minOf(readAhead, planeEnd - start)
                            else -> offsets[index + 1]
                        }
                        packed.unpack(start, offsets[index + 1], limit, rowBytes, xOffset, unpacked)
                        row(plane, y, unpacked, firstX)
                    }
                }
            }
            2, 3 -> {
                val lastRow = (planes - 1) * height + area.bottom
                if (rowBytes.toLong() * lastRow > MAX_INFLATED_BYTES) throw PsdRenderLimitException("PSD image is too large to decode")
                val unpacked = ByteArray(rowBytes)
                val saved = strips?.resume(range, area.top)
                val input = saved?.input ?: inflatedInput()
                var retained = false
                try {
                    for (index in (saved?.next ?: 0) until lastRow) {
                        checkCancelled()
                        val plane = index / height
                        val y = index % height
                        input.readFully(unpacked)
                        if (y in area.top until area.bottom && (y - area.top) % area.sampling == 0) {
                            if (compression == 3) undoPsdPrediction(unpacked, depth)
                            row(plane, y, unpacked, 0)
                        }
                    }
                    if (lastRow < height && strips != null) retained = strips.retain(range, input, lastRow)
                } finally {
                    if (!retained) input.close()
                }
            }
            else -> throw IOException("Unsupported PSD compression")
        }
    }

    fun writeRaw(output: DataOutputStream, planes: Int, checkCancelled: () -> Unit): Boolean {
        if (compression !in 2..3 || planes !in 1..channels) return false
        val count = height * planes
        if (rowBytes.toLong() * count > Int.MAX_VALUE - 2L) return false
        output.writeShort(0)
        val unpacked = ByteArray(rowBytes)
        inflatedInput().use { inflated ->
            repeat(count) {
                checkCancelled()
                inflated.readFully(unpacked)
                if (compression == 3) undoPsdPrediction(unpacked, depth)
                output.write(unpacked)
            }
        }
        return true
    }

    private fun inflatedInput(): DataInputStream =
        DataInputStream(InflaterInputStream(source.stream(dataStart, range.end - dataStart).buffered(8192)))

    @Synchronized private fun offsets(planes: Int, checkCancelled: () -> Unit): IntArray {
        val count = planes * height
        rleOffsets?.let { if (it.size > count) return it }
        val entrySize = if (version == 2) 4 else 2
        val table = PsdInput(source, dataStart, range.end).range(rows * entrySize)
        val sizes = ByteArray(minOf(PACKED_BUFFER_SIZE, count * entrySize))
        val offsets = IntArray(count + 1)
        var end = table.end
        var index = 0
        while (index < count) {
            checkCancelled()
            val length = minOf(sizes.size, (count - index) * entrySize)
            source.read(table.start + index * entrySize, sizes, 0, length)
            for (at in 0 until length step entrySize) {
                if (index % 256 == 0) checkCancelled()
                val size = if (version == 2) (ushort(sizes, at) shl 16) or ushort(sizes, at + 2) else ushort(sizes, at)
                if (size !in 0..(range.end - end)) throw IOException("Truncated PSD pixels")
                offsets[index++] = end
                end += size
            }
        }
        offsets[count] = end
        rleOffsets = offsets
        return offsets
    }
}

internal const val PACKED_BUFFER_SIZE = 64 * 1024

private class PsdPackedRows(private val source: PsdSource, private val checkCancelled: () -> Unit,
    private var buffer: ByteArray) {
    private var start = 0
    private var end = 0

    private fun fill(position: Int, limit: Int) {
        checkCancelled()
        val length = minOf(PACKED_BUFFER_SIZE, limit - position)
        if (length > buffer.size) buffer = ByteArray(maxOf(length, minOf(PACKED_BUFFER_SIZE, buffer.size * 2)))
        source.read(position, buffer, 0, length)
        start = position
        end = position + length
    }

    // A block may span several rows, but a PackBits packet must end inside its own row.
    fun unpack(first: Int, rowEnd: Int, limit: Int, rowBytes: Int, xOffset: Int, output: ByteArray) {
        var position = first
        var at = 0
        val xEnd = xOffset + output.size
        while (position < rowEnd) {
            if (position >= end) fill(position, limit)
            val header = buffer[position++ - start].toInt()
            if (header == -128) continue
            val count = if (header >= 0) header + 1 else 1 - header
            val encoded = if (header >= 0) count else 1
            if (count > rowBytes - at) throw IOException("Invalid PSD compressed row")
            if (encoded > rowEnd - position) throw IOException("Truncated PSD compressed row")
            if (at < xEnd && at + count > xOffset) {
                val from = maxOf(at, xOffset)
                val to = minOf(at + count, xEnd)
                if (header >= 0) {
                    var input = position + (from - at)
                    var dest = from - xOffset
                    while (dest < to - xOffset) {
                        if (input >= end) fill(input, limit)
                        val chunk = minOf(to - xOffset - dest, end - input)
                        buffer.copyInto(output, dest, input - start, input - start + chunk)
                        input += chunk
                        dest += chunk
                    }
                } else {
                    if (position >= end) fill(position, limit)
                    output.fill(buffer[position - start], from - xOffset, to - xOffset)
                }
            }
            position += encoded
            at += count
        }
        if (at != rowBytes) throw IOException("Truncated PSD compressed row")
    }
}

private fun undoPsdPrediction(row: ByteArray, depth: Int) {
    when (depth) {
        8 -> for (index in 1 until row.size) row[index] = (row[index] + row[index - 1]).toByte()
        16 -> {
            var previous = 0
            for (index in row.indices step 2) {
                previous = (previous + ushort(row, index)) and 65535
                row[index] = (previous ushr 8).toByte()
                row[index + 1] = previous.toByte()
            }
        }
        32 -> {
            for (index in 1 until row.size) row[index] = (row[index] + row[index - 1]).toByte()
            val planes = row.copyOf()
            val count = row.size / 4
            for (x in 0 until count) for (plane in 0..3) row[x * 4 + plane] = planes[x + plane * count]
        }
        else -> throw IOException("Unsupported PSD prediction depth")
    }
}

private fun readSample(row: ByteArray, offset: Int, x: Int, depth: Int, alpha: Boolean): Int =
    when (depth) {
        1 -> if (byte(row, offset + x / 8) and (0x80 ushr (x % 8)) != 0) 0 else 255
        8 -> byte(row, offset + x)
        16 -> (ushort(row, offset + x * 2) + 128) / 257
        else -> if (alpha) unitByte(readFloatSample(row, offset + x * 4)) else srgbByte(readFloatSample(row, offset + x * 4))
    }

private fun readUnitSample(row: ByteArray, x: Int, depth: Int): Double = when (depth) {
    8 -> byte(row, x) / 255.0
    16 -> ushort(row, x * 2) / 65535.0
    else -> readFloatSample(row, x * 4)
}

private fun readFloatSample(row: ByteArray, index: Int): Double {
    val sample = Float.fromBits((ushort(row, index) shl 16) or ushort(row, index + 2))
    return if (sample.isNaN()) 0.0 else sample.toDouble()
}

private fun removeWhiteMatte(pixel: Int): Int {
    val alpha = pixel ushr 24
    if (alpha == 0) return 0
    if (alpha == 255) return pixel
    return (alpha shl 24) or (unmatte(pixel, 16, alpha) shl 16) or
        (unmatte(pixel, 8, alpha) shl 8) or unmatte(pixel, 0, alpha)
}

private fun unmatte(pixel: Int, shift: Int, alpha: Int): Int =
    (((pixel ushr shift and 255) - 255 + alpha) * 255 / alpha).coerceIn(0, 255)

private fun compositeOver(source: Int, target: Int, opacity: Int, mode: Int = NORMAL_MODE): Int {
    val alpha = ((source ushr 24) * opacity + 127) / 255
    if (alpha == 0) return target
    val foreground = alpha * 255
    val targetAlpha = target ushr 24
    val background = targetAlpha * (255 - alpha)
    val total = foreground + background
    val overlap = if (mode == NORMAL_MODE) 0 else alpha * targetAlpha
    if (background == 0 && overlap == 0) return (alpha shl 24) or (source and 0x00ffffff)
    val blended = if (overlap == 0) source else blendColor(source, target, mode)
    return (((total + 127) / 255) shl 24) or
        (blend(source, target, 16, foreground, background, total, overlap, blended) shl 16) or
        (blend(source, target, 8, foreground, background, total, overlap, blended) shl 8) or
        blend(source, target, 0, foreground, background, total, overlap, blended)
}

private fun blend(source: Int, target: Int, shift: Int, foreground: Int, background: Int, total: Int,
    overlap: Int = 0, blended: Int = source): Int {
    val a = source ushr shift and 255
    val b = target ushr shift and 255
    val numerator = a * foreground + b * background + total / 2
    return (numerator + ((blended ushr shift and 255) - a) * overlap) / total
}

private fun blendColor(source: Int, target: Int, mode: Int): Int = when (mode) {
    HUE_MODE -> setLuminosity(source, luminosity(target), saturation(target))
    SATURATION_MODE -> setLuminosity(target, luminosity(target), saturation(source))
    COLOR_MODE -> setLuminosity(source, luminosity(target))
    LUMINOSITY_MODE -> setLuminosity(target, luminosity(source))
    DARKER_COLOR_MODE -> if (luminosity(source) < luminosity(target)) source else target
    LIGHTER_COLOR_MODE -> if (luminosity(source) > luminosity(target)) source else target
    else -> (blendChannel(source ushr 16 and 255, target ushr 16 and 255, mode) shl 16) or
        (blendChannel(source ushr 8 and 255, target ushr 8 and 255, mode) shl 8) or blendChannel(source and 255, target and 255, mode)
}

private fun luminosity(pixel: Int): Double = luma((pixel ushr 16 and 255).toDouble(), (pixel ushr 8 and 255).toDouble(),
    (pixel and 255).toDouble())

private fun luma(r: Double, g: Double, b: Double): Double = 0.30 * r + 0.59 * g + 0.11 * b

private fun saturation(pixel: Int): Int {
    val r = pixel ushr 16 and 255
    val g = pixel ushr 8 and 255
    val b = pixel and 255
    return maxOf(r, g, b) - minOf(r, g, b)
}

private fun setLuminosity(pixel: Int, level: Double, saturation: Int? = null): Int {
    val red = (pixel ushr 16 and 255).toDouble()
    val green = (pixel ushr 8 and 255).toDouble()
    val blue = (pixel and 255).toDouble()
    val spread = maxOf(red, green, blue) - minOf(red, green, blue)
    val scale = when {
        saturation == null -> 1.0
        spread == 0.0 -> 0.0
        else -> saturation / spread
    }
    val sourceLuma = luma(red, green, blue)
    val r = (red - sourceLuma) * scale
    val g = (green - sourceLuma) * scale
    val b = (blue - sourceLuma) * scale
    val min = minOf(r, g, b)
    val max = maxOf(r, g, b)
    val clipping = when {
        level + min < 0.0 -> level / -min
        level + max > 255.0 -> (255.0 - level) / max
        else -> 1.0
    }
    return ((level + r * clipping).roundToInt() shl 16) or ((level + g * clipping).roundToInt() shl 8) or
        (level + b * clipping).roundToInt()
}

private fun blendChannel(source: Int, target: Int, mode: Int): Int = when (mode) {
    MULTIPLY_MODE -> alphaProduct(source, target)
    SCREEN_MODE -> 255 - alphaProduct(255 - source, 255 - target)
    OVERLAY_MODE -> overlay(source, target)
    HARD_LIGHT_MODE -> overlay(target, source)
    DARKEN_MODE -> minOf(source, target)
    LIGHTEN_MODE -> maxOf(source, target)
    DIFFERENCE_MODE -> abs(target - source)
    EXCLUSION_MODE -> source + target - 2 * alphaProduct(source, target)
    LINEAR_DODGE_MODE -> minOf(255, source + target)
    LINEAR_BURN_MODE -> maxOf(0, source + target - 255)
    COLOR_DODGE_MODE -> if (target == 0) 0 else channelRatio(target, 255 - source)
    COLOR_BURN_MODE -> if (target == 255) 255 else 255 - channelRatio(255 - target, source)
    SOFT_LIGHT_MODE -> softLight(source, target)
    VIVID_LIGHT_MODE -> if (source < 128) 255 - channelRatio(255 - target, 2 * source) else channelRatio(target, 2 * (255 - source))
    LINEAR_LIGHT_MODE -> (target + 2 * source - 255).coerceIn(0, 255)
    PIN_LIGHT_MODE -> if (source < 128) minOf(target, 2 * source) else maxOf(target, 2 * source - 255)
    HARD_MIX_MODE -> if (source + target > 255 || source + target == 255 && target > 127) 255 else 0
    SUBTRACT_MODE -> maxOf(0, target - source)
    DIVIDE_MODE -> if (target == 0) 0 else channelRatio(target, source)
    else -> source
}

private fun channelRatio(value: Int, divisor: Int): Int =
    if (divisor == 0) 255 else minOf(255, (value * 255 + divisor / 2) / divisor)

private fun softLight(source: Int, target: Int): Int {
    val t = target / 255.0
    val s = source / 255.0
    val value = if (s <= 0.5) t - (1 - 2 * s) * t * (1 - t) else {
        val highlight = if (t <= 0.25) ((16 * t - 12) * t + 4) * t else sqrt(t)
        t + (2 * s - 1) * (highlight - t)
    }
    return unitByte(value)
}

private fun overlay(source: Int, target: Int): Int =
    if (target < 128) alphaProduct(source, 2 * target) else 255 - alphaProduct(255 - source, 2 * (255 - target))

enum class PsdBlendMode(val label: String, internal val code: Int, private val editableRaster: Boolean = true) {
    NORMAL("Normal", NORMAL_MODE),
    DISSOLVE("Dissolve", 0x64697373, false),
    DARKEN("Darken", DARKEN_MODE),
    MULTIPLY("Multiply", MULTIPLY_MODE),
    COLOR_BURN("Color Burn", COLOR_BURN_MODE),
    LINEAR_BURN("Linear Burn", LINEAR_BURN_MODE),
    DARKER_COLOR("Darker Color", DARKER_COLOR_MODE, false),
    LIGHTEN("Lighten", LIGHTEN_MODE),
    SCREEN("Screen", SCREEN_MODE),
    COLOR_DODGE("Color Dodge", COLOR_DODGE_MODE),
    LINEAR_DODGE("Linear Dodge", LINEAR_DODGE_MODE),
    LIGHTER_COLOR("Lighter Color", LIGHTER_COLOR_MODE, false),
    OVERLAY("Overlay", OVERLAY_MODE),
    SOFT_LIGHT("Soft Light", SOFT_LIGHT_MODE),
    HARD_LIGHT("Hard Light", HARD_LIGHT_MODE),
    VIVID_LIGHT("Vivid Light", VIVID_LIGHT_MODE, false),
    LINEAR_LIGHT("Linear Light", LINEAR_LIGHT_MODE, false),
    PIN_LIGHT("Pin Light", PIN_LIGHT_MODE, false),
    HARD_MIX("Hard Mix", HARD_MIX_MODE, false),
    DIFFERENCE("Difference", DIFFERENCE_MODE),
    EXCLUSION("Exclusion", EXCLUSION_MODE),
    SUBTRACT("Subtract", SUBTRACT_MODE, false),
    DIVIDE("Divide", DIVIDE_MODE, false),
    HUE("Hue", HUE_MODE),
    SATURATION("Saturation", SATURATION_MODE),
    COLOR("Color", COLOR_MODE),
    LUMINOSITY("Luminosity", LUMINOSITY_MODE),
    PASS_THROUGH("Pass Through", PASS_THROUGH_MODE, false);

    internal companion object {
        val rasterModes = entries.filter { it.editableRaster }
        private val byCode = entries.associateBy(PsdBlendMode::code)

        fun fromCode(code: Int): PsdBlendMode? = byCode[code]
    }
}

private const val NORMAL_MODE = 0x6e6f726d
private const val MULTIPLY_MODE = 0x6d756c20
private const val SCREEN_MODE = 0x7363726e
private const val OVERLAY_MODE = 0x6f766572
private const val HARD_LIGHT_MODE = 0x684c6974
private const val DARKEN_MODE = 0x6461726b
private const val LIGHTEN_MODE = 0x6c697465
private const val DIFFERENCE_MODE = 0x64696666
private const val EXCLUSION_MODE = 0x736d7564
private const val LINEAR_DODGE_MODE = 0x6c646467
private const val LINEAR_BURN_MODE = 0x6c62726e
private const val COLOR_DODGE_MODE = 0x64697620
private const val COLOR_BURN_MODE = 0x69646976
private const val SOFT_LIGHT_MODE = 0x734c6974
private const val VIVID_LIGHT_MODE = 0x764c6974
private const val LINEAR_LIGHT_MODE = 0x6c4c6974
private const val PIN_LIGHT_MODE = 0x704c6974
private const val HARD_MIX_MODE = 0x684d6978
private const val SUBTRACT_MODE = 0x66737562
private const val DIVIDE_MODE = 0x66646976
private const val HUE_MODE = 0x68756520
private const val SATURATION_MODE = 0x73617420
private const val COLOR_MODE = 0x636f6c72
private const val LUMINOSITY_MODE = 0x6c756d20
private const val DARKER_COLOR_MODE = 0x646b436c
private const val LIGHTER_COLOR_MODE = 0x6c67436c

private fun byte(bytes: ByteArray, offset: Int): Int = bytes[offset].toInt() and 255

private fun ushort(bytes: PsdSource, offset: Int): Int = ((bytes[offset].toInt() and 255) shl 8) or (bytes[offset + 1].toInt() and 255)
private fun ushort(bytes: ByteArray, offset: Int): Int = (byte(bytes, offset) shl 8) or byte(bytes, offset + 1)
private fun sampleCount(size: Int, sampling: Int): Int = if (size <= 0) 0 else (size - 1) / sampling + 1

private const val MAX_INFLATED_BYTES = 2L * 1024 * 1024 * 1024
