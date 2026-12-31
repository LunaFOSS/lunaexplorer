package com.lunaexplorer.app.storage

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import androidx.core.graphics.PathParser
import com.lunaexplorer.core.AndroidBinaryXml.Element
import java.util.concurrent.CancellationException
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun renderApkVector(root: Element, size: Int, color: (String) -> Int?, checkCancelled: () -> Unit): Bitmap? =
    renderApkVector(root, size, color, checkCancelled, gradient = { null })

internal fun renderApkVector(root: Element, size: Int, color: (String) -> Int?, checkCancelled: () -> Unit,
    gradient: (String) -> Element?): Bitmap? {
    checkCancelled()
    if (root.name != "vector" || size !in 1..1024) return null
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    var complete = false
    try {
        val canvas = Canvas(bitmap)
        val width = root.number("viewportWidth", 0f)
        val height = root.number("viewportHeight", 0f)
        if (width < 0.001f || height < 0.001f) return null
        val viewport = Matrix().apply { setScale(size / width, size / height) }
        val painter = VectorPainter(canvas, color, checkCancelled, gradient)
        painter.draw(root, viewport, 0)
        checkCancelled()
        if (!painter.painted) return null
        root.attr("tint")?.let(color)?.let { canvas.drawColor(it, PorterDuff.Mode.SRC_IN) }
        val alpha = (255 * root.number("alpha", 1f).coerceIn(0f, 1f)).roundToInt()
        if (alpha < 255) canvas.drawColor(alpha shl 24, PorterDuff.Mode.DST_IN)
        complete = true
        return bitmap
    } catch (_: IllegalArgumentException) {
        return null
    } finally {
        if (!complete) bitmap.recycle()
    }
}

private fun Element.attr(name: String) = attributes.firstOrNull {
    it.name == name && it.namespace == "http://schemas.android.com/apk/res/android"
}?.value

private fun Element.number(name: String, default: Float): Float =
    attr(name)?.toFloatOrNull()?.also { require(abs(it) <= 1_000_000f) } ?: default

private class VectorPainter(
    private val canvas: Canvas,
    private val color: (String) -> Int?,
    private val checkCancelled: () -> Unit,
    private val gradient: (String) -> Element?,
) {
    private var elements = 512
    private var pathChars = 128 * 1024
    var painted = false
        private set

    fun draw(parent: Element, matrix: Matrix, depth: Int) {
        require(depth <= 16)
        val coefficients = FloatArray(9)
        matrix.getValues(coefficients)
        require(coefficients.all { abs(it) <= 1_000_000f })
        canvas.save()
        canvas.setMatrix(matrix)
        for (child in parent.children) {
            checkCancelled()
            require(--elements >= 0)
            when (child.name) {
                "group" -> {
                    val pivotX = child.number("pivotX", 0f)
                    val pivotY = child.number("pivotY", 0f)
                    val transform = Matrix(matrix).apply {
                        preTranslate(pivotX + child.number("translateX", 0f), pivotY + child.number("translateY", 0f))
                        preRotate(child.number("rotation", 0f))
                        preScale(child.number("scaleX", 1f), child.number("scaleY", 1f))
                        preTranslate(-pivotX, -pivotY)
                    }
                    draw(child, transform, depth + 1)
                }
                "clip-path", "path" -> {
                    val data = child.attr("pathData") ?: continue
                    require(data.length <= pathChars)
                    pathChars -= data.length
                    val path = parse(data) ?: throw IllegalArgumentException()
                    val bounds = RectF()
                    path.computeBounds(bounds, true)
                    matrix.mapRect(bounds)
                    require(abs(bounds.left) <= 1_000_000f && abs(bounds.right) <= 1_000_000f &&
                        abs(bounds.top) <= 1_000_000f && abs(bounds.bottom) <= 1_000_000f)
                    when (child.attr("fillType")) {
                        "1", "0x1", "evenOdd" -> path.fillType = Path.FillType.EVEN_ODD
                    }
                    if (child.name == "clip-path") canvas.clipPath(path) else {
                        paint(path, child, "fill")
                        val stroke = child.number("strokeWidth", 0f)
                        if (stroke > 0f) {
                            require(matrix.mapRadius(stroke) <= 1_000_000f)
                            paint(path, child, "stroke")
                        }
                    }
                }
            }
        }
        canvas.restore()
    }

    private fun paint(path: Path, node: Element, kind: String) {
        val value = node.attr(kind + "Color") ?: return
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val solid = color(value)
        if (solid != null) paint.color = solid else paint.shader = gradient(value)?.let(::shader) ?: return
        paint.alpha = (paint.alpha * node.number(kind + "Alpha", 1f).coerceIn(0f, 1f)).roundToInt()
        if (paint.alpha == 0) return
        if (kind == "stroke") {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = node.number("strokeWidth", 0f).takeIf { it > 0f } ?: return
            paint.strokeCap = when (node.attr("strokeLineCap")) {
                "1", "round" -> Paint.Cap.ROUND
                "2", "square" -> Paint.Cap.SQUARE
                else -> Paint.Cap.BUTT
            }
            paint.strokeJoin = when (node.attr("strokeLineJoin")) {
                "1", "round" -> Paint.Join.ROUND
                "2", "bevel" -> Paint.Join.BEVEL
                else -> Paint.Join.MITER
            }
            paint.strokeMiter = node.number("strokeMiterLimit", 4f).coerceIn(1f, 100f)
        }
        canvas.drawPath(path, paint)
        painted = true
    }

    private fun shader(node: Element): Shader? {
        if (node.name != "gradient" || node.children.size > 64) return null
        val stops = node.children.filter { it.name == "item" }
        val colors: IntArray
        val offsets: FloatArray?
        if (stops.isEmpty()) {
            val start = node.attr("startColor")?.let(color) ?: return null
            val end = node.attr("endColor")?.let(color) ?: return null
            val center = node.attr("centerColor")?.let(color)
            colors = if (center == null) intArrayOf(start, end) else intArrayOf(start, center, end)
            offsets = null
        } else {
            if (stops.size < 2) return null
            colors = IntArray(stops.size)
            offsets = FloatArray(stops.size)
            for ((i, stop) in stops.withIndex()) {
                checkCancelled()
                colors[i] = stop.attr("color")?.let(color) ?: return null
                offsets[i] = stop.number("offset", -1f)
                if (offsets[i] !in 0f..1f || i > 0 && offsets[i] < offsets[i - 1]) return null
            }
        }
        val mode = when (node.attr("tileMode")) {
            "1", "repeat" -> Shader.TileMode.REPEAT
            "2", "mirror" -> Shader.TileMode.MIRROR
            else -> Shader.TileMode.CLAMP
        }
        val x = node.number("centerX", 0f)
        val y = node.number("centerY", 0f)
        return when (node.attr("type")) {
            "1", "radial" -> RadialGradient(x, y, node.number("gradientRadius", 0f), colors, offsets, mode)
            "2", "sweep" -> SweepGradient(x, y, colors, offsets)
            else -> LinearGradient(node.number("startX", 0f), node.number("startY", 0f),
                node.number("endX", 0f), node.number("endY", 0f), colors, offsets, mode)
        }
    }

    private fun parse(data: String): Path? {
        val nodes = try {
            PathParser.createNodesFromPathData(data)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            return null
        }
        if (nodes.isEmpty() || nodes.size > 8192) return null
        for (node in nodes) {
            val values = node.params
            val command = node.type.uppercaseChar()
            val count = when (command) {
                'Z' -> continue
                'H', 'V' -> 1
                'M', 'L', 'T' -> 2
                'Q', 'S' -> 4
                'C' -> 6
                'A' -> 7
                else -> return null
            }
            if (values.isEmpty() || values.size % count != 0) return null
            if (values.any { !it.isFinite() || abs(it) > 1_000_000f }) return null
            // The arc converter divides by both radii and can recurse on degenerate input.
            if (command == 'A') for (i in values.indices step count) {
                if (values[i] < 0.0001f || values[i + 1] < 0.0001f) return null
            }
        }
        checkCancelled()
        return Path().also { PathParser.nodesToPath(nodes, it) }
    }
}
