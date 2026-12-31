package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import com.lunaexplorer.core.Entry
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal data class PhotoCrop(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    companion object { val Full = PhotoCrop(0f, 0f, 1f, 1f) }
}

internal data class PhotoEdits(
    val turns: Int = 0,
    val mirrored: Boolean = false,
    val crop: PhotoCrop = PhotoCrop.Full,
    val brightness: Float = 0f,
    val contrast: Float = 1f,
    val saturation: Float = 1f,
    val strokes: List<PhotoStroke> = emptyList(),
    val texts: List<PhotoText> = emptyList(),
) {
    fun rotate(clockwise: Boolean = true): PhotoEdits {
        val step = if (clockwise != mirrored) 1 else 3
        val rotated = if (clockwise) PhotoCrop(1f - crop.bottom, crop.left, 1f - crop.top, crop.right)
            else PhotoCrop(crop.top, 1f - crop.right, crop.bottom, 1f - crop.left)
        return copy(turns = (turns + step) % 4, crop = rotated)
    }

    fun flipHorizontal() = copy(mirrored = !mirrored,
        crop = PhotoCrop(1f - crop.right, crop.top, 1f - crop.left, crop.bottom))

    fun flipVertical() = copy(turns = (turns + 2) % 4, mirrored = !mirrored,
        crop = PhotoCrop(crop.left, 1f - crop.bottom, crop.right, 1f - crop.top))
}

internal enum class PhotoFormat(val extension: String, val mimeType: String, val encoder: Bitmap.CompressFormat, val quality: Int) {
    PNG("png", "image/png", Bitmap.CompressFormat.PNG, 100),
    JPEG("jpg", "image/jpeg", Bitmap.CompressFormat.JPEG, 95),
}

internal const val MAX_PHOTO_BYTES = 96L * 1024 * 1024
private const val MAX_PHOTO_PIXELS = 320_000_000L
private const val MAX_PHOTO_EDGE = 100_000
internal const val MAX_PHOTO_TILE_PIXELS = 4_194_304L

private val photoExtensions = setOf("jpg", "jpeg", "png", "webp", "bmp", "heic", "heif", "avif")
private val photoMimeTypes = setOf("image/jpeg", "image/png", "image/webp", "image/bmp", "image/heic", "image/heif", "image/avif")

internal fun isEditablePhoto(entry: Entry): Boolean =
    entry.name.substringAfterLast('.', "").lowercase() in photoExtensions ||
        entry.mimeType.substringBefore(';').lowercase() in photoMimeTypes

internal fun isJpegOrPng(entry: Entry): Boolean =
    entry.name.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png") ||
        isJpegOrPng(entry.mimeType.substringBefore(';').lowercase())

private fun isJpegOrPng(mimeType: String?): Boolean = mimeType == "image/jpeg" || mimeType == "image/png"

internal class PhotoSource internal constructor(
    val preview: Bitmap,
    val size: Size,
    private val writeFullPng: ((PhotoEdits, OutputStream, () -> Unit) -> Unit)? = null,
    private val originalRegion: ((PhotoEdits, Rect, Int, () -> Unit) -> Bitmap?)? = null,
    private val releaseRegions: (() -> Unit)? = null,
    val holdsEncodedBytes: Boolean = false,
    private val retainOriginal: (() -> Unit)? = null,
) : Closeable {
    val reduced: Boolean get() = preview.width != size.width || preview.height != size.height

    fun streamsFullResolution(format: PhotoFormat): Boolean = format == PhotoFormat.PNG && writeFullPng != null

    fun displaySize(edits: PhotoEdits): Size {
        val bounds = edits.crop.bounds(editSize(size, edits.turns))
        return Size(bounds.width(), bounds.height())
    }

    fun renderRegion(edits: PhotoEdits, region: Rect, sample: Int, checkCancelled: () -> Unit): Bitmap {
        checkCancelled()
        val oriented = editSize(size, edits.turns)
        val bounds = edits.crop.bounds(oriented)
        require(region.left >= 0 && region.top >= 0 && !region.isEmpty &&
            region.right <= bounds.width() && region.bottom <= bounds.height())
        val pixels = regionPixels(region, sample)
        require(pixels.width.toLong() * pixels.height <= MAX_PHOTO_TILE_PIXELS)
        val result = originalRegion?.invoke(edits, region, sample, checkCancelled) ?: run {
            val transform = photoTransform(size, PhotoOrientation(), edits, oriented, bounds).apply {
                preScale(size.width.toFloat() / preview.width, size.height.toFloat() / preview.height)
            }
            drawPhotoWindow(preview, transform, region, pixels, edits.paint())
        }
        try {
            drawRegionMarkup(result, size, edits, region, checkCancelled)
            checkCancelled()
            return result
        } catch (failure: Throwable) {
            result.recycle()
            throw failure
        }
    }

    override fun close() { releaseRegions?.invoke() }

    fun prepareOverwrite() { retainOriginal?.invoke() }

    fun exportSize(edits: PhotoEdits, format: PhotoFormat): Size {
        val source = if (streamsFullResolution(format)) size else Size(preview.width, preview.height)
        val bounds = edits.crop.bounds(editSize(source, edits.turns))
        return Size(bounds.width(), bounds.height())
    }

    fun encode(edits: PhotoEdits, format: PhotoFormat, output: OutputStream, checkCancelled: () -> Unit) {
        checkCancelled()
        val fullPng = writeFullPng
        if (format == PhotoFormat.PNG && fullPng != null) {
            fullPng(edits, output, checkCancelled)
        } else {
            val bitmap = renderPhoto(preview, edits, opaque = format == PhotoFormat.JPEG, markupSize = size,
                checkCancelled = checkCancelled)
            try {
                if (!bitmap.compress(format.encoder, format.quality, output)) throw IOException("This image could not be encoded")
            } finally {
                bitmap.recycle()
            }
        }
        checkCancelled()
    }
}

internal fun openPhotoSource(file: File, maxPixels: Long = photoWorkingPixels()): PhotoSource =
    openPhotoSource(maxPixels, file = file)

internal fun openPhotoSource(bytes: ByteArray, maxPixels: Long = photoWorkingPixels(), retainDetail: Boolean = false): PhotoSource =
    openPhotoSource(maxPixels, bytes = bytes, retainDetail = retainDetail)

private fun photoWorkingPixels(): Long {
    // Export holds the source and output bitmaps as well as the compressed bytes.
    return (Runtime.getRuntime().maxMemory() / 16).coerceIn(1, 24_000_000L)
}

private data class PhotoOrientation(val turns: Int = 0, val flipped: Boolean = false) {
    fun applyTo(transform: Matrix) {
        if (flipped) transform.postScale(-1f, 1f)
        transform.postRotate(turns * 90f)
    }
}

private fun openPhotoSource(maxPixels: Long, file: File? = null, bytes: ByteArray? = null,
    retainDetail: Boolean = false): PhotoSource {
    require(maxPixels > 0)
    fun input(): InputStream = file?.inputStream() ?: requireNotNull(bytes).inputStream()
    fun decode(options: BitmapFactory.Options): Bitmap? = if (file != null) BitmapFactory.decodeFile(file.absolutePath, options)
        else requireNotNull(bytes).let { BitmapFactory.decodeByteArray(it, 0, it.size, options) }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    decode(bounds)
    val rawSize = Size(bounds.outWidth, bounds.outHeight)
    checkPhotoSize(rawSize)
    val orientation = try {
        input().use { stream ->
            val exif = ExifInterface(stream)
            PhotoOrientation(exif.rotationDegrees / 90, exif.isFlipped)
        }
    } catch (_: IOException) {
        PhotoOrientation()
    }
    val size = editSize(rawSize, orientation.turns)
    if (bounds.outMimeType == "image/webp" && input().use(::isAnimatedWebp)) throw IOException("This image is animated")
    val modernPreview = if (Build.VERSION.SDK_INT >= 28) {
        val source = if (file != null) ImageDecoder.createSource(file)
            else ImageDecoder.createSource(ByteBuffer.wrap(requireNotNull(bytes)))
        try {
            decodePhotoBitmap(source, maxPixels)
        } catch (failure: ImageDecoder.DecodeException) {
            if (file == null || failure.error != ImageDecoder.DecodeException.SOURCE_EXCEPTION) throw failure
            null
        }
    } else null
    val preview = modernPreview ?: run {
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
            inSampleSize = photoSampleSize(rawSize, maxPixels)
        }
        val bitmap = decode(options) ?: throw IOException("This image could not be decoded")
        orientPhoto(bitmap, orientation)
    }
    val reduced = preview.width != size.width || preview.height != size.height
    val jpegOrNonInterlacedPng = reduced && (bounds.outMimeType == "image/jpeg" ||
        bounds.outMimeType == "image/png" && input().use(::isNonInterlacedPng))
    val canReadRegions = jpegOrNonInterlacedPng || reduced && bounds.outMimeType in otherRegionFormats
    val retained = bytes?.takeIf { retainDetail && canReadRegions }
    val detail = if (canReadRegions && (file != null || retained != null)) {
        PhotoRegionDetail(file, retained, rawSize, orientation)
    } else null
    val fullPng = detail?.takeIf { file != null && jpegOrNonInterlacedPng }
    return PhotoSource(preview, size, fullPng?.let { it::writePng }, detail?.let { it::read },
        detail?.let { it::close }, retained != null, detail?.takeIf { file != null }?.let { it::retainOriginal })
}

private val otherRegionFormats = setOf("image/webp", "image/heic", "image/heif", "image/avif")

private fun isNonInterlacedPng(input: InputStream): Boolean {
    // Skia buffers full-width rows for interlaced PNG regions.
    val stream = DataInputStream(input)
    return stream.skipBytes(28) == 28 && stream.read() == 0
}

@androidx.annotation.RequiresApi(28)
private fun decodePhotoBitmap(source: ImageDecoder.Source, maxPixels: Long): Bitmap =
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        checkPhotoSize(info.size)
        if (info.isAnimated) throw IOException("This image is animated")
        val target = photoTargetSize(info.size, maxPixels)
        if (target != info.size) decoder.setTargetSize(target.width, target.height)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
    }

private fun isAnimatedWebp(input: InputStream): Boolean {
    val header = ByteArray(21)
    val stream = DataInputStream(input)
    try { stream.readFully(header) } catch (_: EOFException) { return false }
    return isAnimatedWebp(header)
}

internal fun isAnimatedWebp(bytes: ByteArray): Boolean = bytes.size >= 21 && bytes.decodeToString(0, 4) == "RIFF" &&
    bytes.decodeToString(8, 16) == "WEBPVP8X" && bytes[20].toInt() and 2 != 0

private fun orientPhoto(bitmap: Bitmap, orientation: PhotoOrientation): Bitmap {
    if (orientation.turns == 0 && !orientation.flipped) return bitmap
    val matrix = Matrix().also(orientation::applyTo)
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        .also { if (it !== bitmap) bitmap.recycle() }
}

private fun checkPhotoSize(size: Size) {
    if (size.width <= 0 || size.height <= 0) throw IOException("This image could not be decoded")
    if (maxOf(size.width, size.height) > MAX_PHOTO_EDGE || size.width.toLong() * size.height > MAX_PHOTO_PIXELS) {
        throw IOException("This image is too large to edit")
    }
}

private fun photoTargetSize(size: Size, maxPixels: Long): Size {
    val (width, height) = size.width to size.height
    val pixels = width.toLong() * height
    if (pixels <= maxPixels) return size
    val scale = sqrt(maxPixels.toDouble() / pixels)
    val targetWidth = (width * scale + 1e-9).toInt().coerceIn(1, maxPixels.coerceAtMost(width.toLong()).toInt())
    val targetHeight = (height * scale + 1e-9).toInt().coerceIn(1, (maxPixels / targetWidth).coerceAtMost(height.toLong()).toInt())
    return Size(targetWidth, targetHeight)
}

private fun photoSampleSize(size: Size, maxPixels: Long): Int {
    var sample = 1
    while (((size.width - 1L) / sample + 1) * ((size.height - 1L) / sample + 1) > maxPixels) sample *= 2
    return sample
}

private fun editSize(size: Size, turns: Int): Size = if (turns % 2 == 0) size else Size(size.height, size.width)

private fun PhotoCrop.bounds(size: Size): Rect {
    val x = (left * size.width).roundToInt().coerceIn(0, size.width - 1)
    val y = (top * size.height).roundToInt().coerceIn(0, size.height - 1)
    return Rect(x, y, (right * size.width).roundToInt().coerceIn(x + 1, size.width),
        (bottom * size.height).roundToInt().coerceIn(y + 1, size.height))
}

private fun photoTransform(rawSize: Size, orientation: PhotoOrientation, edits: PhotoEdits, editedSize: Size, bounds: Rect) = Matrix().apply {
    postTranslate(-rawSize.width / 2f, -rawSize.height / 2f)
    orientation.applyTo(this)
    postRotate(edits.turns * 90f)
    if (edits.mirrored) postScale(-1f, 1f)
    postTranslate(editedSize.width / 2f - bounds.left, editedSize.height / 2f - bounds.top)
}

internal fun photoDrawingTransform(size: Size, edits: PhotoEdits): Matrix {
    val oriented = editSize(size, edits.turns)
    return photoTransform(size, PhotoOrientation(), edits, oriented, edits.crop.bounds(oriented))
}

private class PhotoRegionDetail(private val file: File?, private val bytes: ByteArray?, private val rawSize: Size,
    private val orientation: PhotoOrientation) : Closeable {
    private var opened: OpenPhotoRegions? = null
    private var retained = false
    private var unavailable = false
    private var closed = false

    // After publication the path names the edited image, but undo and export still use the old pixels.
    @Synchronized
    fun retainOriginal() {
        check(!closed)
        if (opened == null) opened = openPhotoRegions(rawSize, file, bytes)
        retained = true
    }

    @Synchronized
    fun writePng(edits: PhotoEdits, output: OutputStream, checkCancelled: () -> Unit) {
        check(!closed)
        if (retained) writeRegionPhoto(checkNotNull(opened), rawSize, orientation, edits, output, checkCancelled)
        else openPhotoRegions(rawSize, file).use { writeRegionPhoto(it, rawSize, orientation, edits, output, checkCancelled) }
    }

    @Synchronized
    fun read(edits: PhotoEdits, region: Rect, sample: Int, checkCancelled: () -> Unit): Bitmap? {
        checkCancelled()
        if (unavailable) return null
        return try {
            val current = opened ?: openPhotoRegions(rawSize, file, bytes).also { opened = it }
            val size = editSize(rawSize, orientation.turns + edits.turns)
            val matrix = photoTransform(rawSize, orientation, edits, size, edits.crop.bounds(size))
            current.render(matrix, region, sample, edits.paint())
        } catch (_: IOException) {
            checkCancelled()
            if (!retained) {
                opened?.close()
                opened = null
            }
            unavailable = true
            null
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        unavailable = true
        try { opened?.close() } finally {
            opened = null
            bytes?.fill(0)
        }
    }
}

private class OpenPhotoRegions(private val decoder: BitmapRegionDecoder, private val descriptor: ParcelFileDescriptor?) : Closeable {
    fun render(transform: Matrix, region: Rect, sample: Int, paint: Paint): Bitmap {
        val inverse = Matrix()
        check(transform.invert(inverse))
        val raw = RectF(region)
        inverse.mapRect(raw)
        val bounds = Rect(raw.left.roundToInt(), raw.top.roundToInt(), raw.right.roundToInt(), raw.bottom.roundToInt())
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
            inSampleSize = sample
        }
        val tile = decoder.decodeRegion(bounds, options) ?: throw IOException("This image region could not be decoded")
        try {
            val position = Matrix(transform).apply {
                preTranslate(bounds.left.toFloat(), bounds.top.toFloat())
                preScale(bounds.width().toFloat() / tile.width, bounds.height().toFloat() / tile.height)
            }
            return drawPhotoWindow(tile, position, region, regionPixels(region, sample), paint)
        } finally {
            tile.recycle()
        }
    }

    override fun close() {
        try { decoder.recycle() } finally { descriptor?.close() }
    }
}

@Suppress("DEPRECATION")
private fun openPhotoRegions(rawSize: Size, file: File?, bytes: ByteArray? = null): OpenPhotoRegions {
    val descriptor = file?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
    try {
        val decoder = if (descriptor != null) {
            if (Build.VERSION.SDK_INT >= 31) BitmapRegionDecoder.newInstance(descriptor)
            else BitmapRegionDecoder.newInstance(descriptor.fileDescriptor, false)
        } else {
            val data = requireNotNull(bytes)
            if (Build.VERSION.SDK_INT >= 31) BitmapRegionDecoder.newInstance(data, 0, data.size)
            else BitmapRegionDecoder.newInstance(data, 0, data.size, false)
        } ?: throw IOException("This image could not be decoded")
        if (decoder.width != rawSize.width || decoder.height != rawSize.height) {
            decoder.recycle()
            throw IOException("The image size changed")
        }
        return OpenPhotoRegions(decoder, descriptor)
    } catch (failure: Throwable) {
        descriptor?.close()
        throw failure
    }
}

private fun regionPixels(region: Rect, sample: Int): Size {
    require(sample > 0 && Integer.bitCount(sample) == 1)
    return Size((region.width() - 1) / sample + 1, (region.height() - 1) / sample + 1)
}

private fun drawPhotoWindow(bitmap: Bitmap, transform: Matrix, region: Rect, pixels: Size, paint: Paint): Bitmap {
    val result = Bitmap.createBitmap(pixels.width, pixels.height, Bitmap.Config.ARGB_8888)
    try {
        val position = Matrix(transform).apply {
            postTranslate(-region.left.toFloat(), -region.top.toFloat())
            postScale(pixels.width.toFloat() / region.width(), pixels.height.toFloat() / region.height())
        }
        Canvas(result).drawBitmap(bitmap, position, paint)
        return result
    } catch (failure: Throwable) {
        result.recycle()
        throw failure
    }
}

private fun writeRegionPhoto(decoder: OpenPhotoRegions, rawSize: Size, orientation: PhotoOrientation, edits: PhotoEdits,
    output: OutputStream, checkCancelled: () -> Unit) {
    val editedSize = editSize(rawSize, orientation.turns + edits.turns)
    val orientedSource = editSize(rawSize, orientation.turns)
    val bounds = edits.crop.bounds(editedSize)
    val transform = photoTransform(rawSize, orientation, edits, editedSize, bounds)
    val paint = edits.paint()
    writePhotoPng(bounds.width(), bounds.height(), output, readRows = { firstRow, count ->
        val region = Rect(0, firstRow, bounds.width(), firstRow + count)
        val band = decoder.render(transform, region, sample = 1, paint = paint)
        try {
            drawRegionMarkup(band, orientedSource, edits, region, checkCancelled)
            IntArray(band.width * band.height).also { band.getPixels(it, 0, band.width, 0, 0, band.width, band.height) }
        } finally {
            band.recycle()
        }
    }, checkCancelled = checkCancelled)
}

private fun drawRegionMarkup(bitmap: Bitmap, sourceSize: Size, edits: PhotoEdits, region: Rect, checkCancelled: () -> Unit) {
    if (edits.strokes.isEmpty() && edits.texts.isEmpty()) return
    val position = photoDrawingTransform(sourceSize, edits).apply {
        postTranslate(-region.left.toFloat(), -region.top.toFloat())
        postScale(bitmap.width.toFloat() / region.width(), bitmap.height.toFloat() / region.height())
    }
    drawPhotoMarkup(Canvas(bitmap), sourceSize, position, edits, checkCancelled)
}

private fun drawPhotoMarkup(canvas: Canvas, size: Size, position: Matrix, edits: PhotoEdits, checkCancelled: () -> Unit) {
    drawPhotoStrokes(canvas, size, position, edits.strokes, checkCancelled)
    drawPhotoText(canvas, size, position, edits.texts, checkCancelled)
}

internal fun renderPhoto(source: Bitmap, edits: PhotoEdits, maxSide: Int = Int.MAX_VALUE, opaque: Boolean = false,
    markupSize: Size = Size(source.width, source.height), checkCancelled: () -> Unit = {}): Bitmap {
    val sourceSize = Size(source.width, source.height)
    val editedSize = editSize(sourceSize, edits.turns)
    val bounds = edits.crop.bounds(editedSize)
    val croppedWidth = bounds.width()
    val croppedHeight = bounds.height()
    val scale = minOf(1f, maxSide.toFloat() / maxOf(croppedWidth, croppedHeight))
    val result = Bitmap.createBitmap((croppedWidth * scale).roundToInt().coerceAtLeast(1),
        (croppedHeight * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    val transform = photoTransform(sourceSize, PhotoOrientation(), edits, editedSize, bounds).apply {
        postScale(result.width.toFloat() / croppedWidth, result.height.toFloat() / croppedHeight)
    }
    val paint = edits.paint()
    try {
        Canvas(result).apply {
            if (opaque) drawColor(Color.WHITE)
            drawBitmap(source, transform, paint)
            if (edits.strokes.isNotEmpty() || edits.texts.isNotEmpty()) {
                val markupPosition = Matrix(transform).apply {
                    preScale(sourceSize.width.toFloat() / markupSize.width, sourceSize.height.toFloat() / markupSize.height)
                }
                drawPhotoMarkup(this, markupSize, markupPosition, edits, checkCancelled)
            }
        }
        return result
    } catch (failure: Throwable) {
        result.recycle()
        throw failure
    }
}

private fun PhotoEdits.paint() = Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = this@paint.colorFilter() }

private fun PhotoEdits.colorFilter(): ColorMatrixColorFilter? {
    if (brightness == 0f && contrast == 1f && saturation == 1f) return null
    val offset = 128f * (1f - contrast) + brightness * 255f
    val matrix = ColorMatrix().apply {
        setSaturation(saturation)
        postConcat(ColorMatrix(floatArrayOf(
            contrast, 0f, 0f, 0f, offset,
            0f, contrast, 0f, 0f, offset,
            0f, 0f, contrast, 0f, offset,
            0f, 0f, 0f, 1f, 0f,
        )))
    }
    return ColorMatrixColorFilter(matrix)
}
