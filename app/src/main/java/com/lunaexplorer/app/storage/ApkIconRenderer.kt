package com.lunaexplorer.app.storage

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import com.lunaexplorer.core.AndroidBinaryXml
import com.lunaexplorer.core.AndroidBinaryXml.Element
import com.lunaexplorer.core.ApkIconResources
import com.lunaexplorer.core.StorageException

// Only follow resources inside this APK. Never inflate a class named by an untrusted drawable.
internal class ApkIconRenderer(
    private val resources: ApkIconResources,
    private val size: Int,
    private val checkCancelled: () -> Unit,
) {
    private val xml = mutableMapOf<String, Element?>()
    private var remaining = 32
    private var pixels = 4 * 1024 * 1024

    fun render(reference: String): Bitmap? {
        val icon = drawable(reference, 0) ?: return null
        checkCancelled()
        if (icon is BitmapDrawable) return icon.bitmap
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also {
            icon.setBounds(0, 0, size, size)
            icon.draw(Canvas(it))
        }
    }

    private fun drawable(reference: String, depth: Int): Drawable? {
        if (depth > 8) return null
        return resources.variants(reference).firstNotNullOfOrNull { path ->
            checkCancelled()
            if (--remaining < 0) return null
            val literal = literalColor(path)
            if (literal != null) ColorDrawable(literal)
            else if (path.endsWith(".xml")) document(path)?.let { drawable(it, depth) }
            else resources.asset(path)?.let(::bitmap)
        }
    }

    private fun drawable(element: Element, depth: Int): Drawable? {
        if (depth > 8 || --remaining < 0) return null
        fun layer(item: Element): Drawable? {
            val ref = item.attr("drawable") ?: item.attr("src")
            if (ref != null) return drawable(ref, depth + 1)
            return item.children.firstOrNull()?.let { drawable(it, depth + 1) }
        }
        return when (element.name) {
            "adaptive-icon" -> {
                if (depth != 0) return null
                val foreground = element.children.firstOrNull { it.name == "foreground" }?.let(::layer) ?: return null
                val background = element.children.firstOrNull { it.name == "background" }?.let(::layer) ?: return null
                AdaptiveIconDrawable(background, foreground)
            }
            "vector" -> {
                val target = if (depth == 0) size else size * 3 / 2
                if (!reserve(target, target)) return null
                renderApkVector(element, target, ::color, checkCancelled, gradient = { ref ->
                    resources.variants(ref).firstNotNullOfOrNull { document(it)?.takeIf { node -> node.name == "gradient" } }
                })?.let { BitmapDrawable(Resources.getSystem(), it) }
            }
            "layer-list" -> {
                if (element.children.size !in 1..8) return null
                LayerDrawable(element.children.map { layer(it) ?: return null }.toTypedArray())
            }
            "bitmap", "inset" -> layer(element)
            "selector" -> element.defaultItem()?.let(::layer)
            "shape" -> shape(element)
            else -> null
        }
    }

    private fun shape(element: Element): Drawable? {
        val solid = element.children.firstOrNull { it.name == "solid" }?.attr("color")?.let(::color)
        val shape = if (solid != null) GradientDrawable().apply { setColor(solid) } else {
            val gradient = element.children.firstOrNull { it.name == "gradient" } ?: return null
            val start = gradient.attr("startColor")?.let(::color) ?: return null
            val end = gradient.attr("endColor")?.let(::color) ?: return null
            val center = gradient.attr("centerColor")?.let(::color)
            val colors = if (center == null) intArrayOf(start, end) else intArrayOf(start, center, end)
            val angle = gradient.attr("angle")?.toFloatOrNull()?.toInt() ?: 0
            val orientation = when (Math.floorMod(angle, 360)) {
                45 -> GradientDrawable.Orientation.BL_TR
                90 -> GradientDrawable.Orientation.BOTTOM_TOP
                135 -> GradientDrawable.Orientation.BR_TL
                180 -> GradientDrawable.Orientation.RIGHT_LEFT
                225 -> GradientDrawable.Orientation.TR_BL
                270 -> GradientDrawable.Orientation.TOP_BOTTOM
                315 -> GradientDrawable.Orientation.TL_BR
                else -> GradientDrawable.Orientation.LEFT_RIGHT
            }
            GradientDrawable(orientation, colors)
        }
        if (element.attr("shape") in setOf("1", "oval")) shape.shape = GradientDrawable.OVAL
        return shape
    }

    private fun Element.attr(name: String) = attributes.firstOrNull {
        it.name == name && it.namespace == "http://schemas.android.com/apk/res/android"
    }?.value

    private fun Element.defaultItem() = children.firstOrNull {
        it.name == "item" && it.attributes.none { a -> a.name.startsWith("state_") }
    } ?: children.firstOrNull { it.name == "item" }

    private fun literalColor(value: String): Int? = when {
        value.startsWith("#") && value.length == 9 -> value.substring(1).toUIntOrNull(16)?.toInt()
        value.startsWith("@0x") -> when (value.drop(3).toIntOrNull(16)) {
            android.R.color.white -> Color.WHITE
            android.R.color.black -> Color.BLACK
            android.R.color.transparent -> Color.TRANSPARENT
            else -> null
        }
        else -> null
    }

    private fun color(value: String): Int? = literalColor(value) ?: resources.variants(value).firstNotNullOfOrNull {
        literalColor(it) ?: document(it)?.takeIf { node -> node.name == "selector" }?.defaultItem()?.attr("color")
            ?.let { selected -> resources.variants(selected).firstNotNullOfOrNull(::literalColor) }
    }

    private fun document(path: String): Element? {
        if (!path.endsWith(".xml")) return null
        if (path !in xml) {
            val bytes = resources.asset(path) ?: return null
            xml[path] = try { AndroidBinaryXml.decode(bytes) } catch (_: StorageException) { null }
        }
        return xml[path]
    }

    private fun reserve(width: Int, height: Int): Boolean {
        if (width !in 1..4096 || height !in 1..4096 || width * height > pixels) return false
        pixels -= width * height
        return true
    }

    private fun bitmap(bytes: ByteArray): BitmapDrawable? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        checkCancelled()
        if (options.outWidth !in 1..4096 || options.outHeight !in 1..4096) return null
        val edge = maxOf(options.outWidth, options.outHeight)
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (edge / options.inSampleSize > 2 * size) options.inSampleSize *= 2
        fun sampled(n: Int) = (n + options.inSampleSize - 1) / options.inSampleSize
        if (!reserve(sampled(options.outWidth), sampled(options.outHeight))) return null
        val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        return BitmapDrawable(Resources.getSystem(), image)
    }
}
