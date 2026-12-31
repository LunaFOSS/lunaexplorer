package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.os.Build
import android.util.Size
import androidx.annotation.RequiresApi
import androidx.exifinterface.media.ExifInterface
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.app.storage.TemporaryCopyBatch
import kotlinx.coroutines.sync.Mutex
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

internal enum class ImageConversionFormat(
    val label: String,
    val extension: String,
    val mimeType: String,
    val adjustableQuality: Boolean = false,
) {
    PNG("PNG", "png", "image/png", true),
    JPEG("JPEG", "jpg", "image/jpeg", true),
    WEBP_LOSSLESS("WebP (lossless)", "webp", "image/webp"),
    WEBP_LOSSY("WebP (lossy)", "webp", "image/webp", true),
    BMP("BMP", "bmp", "image/bmp"),
    TIFF("TIFF", "tiff", "image/tiff");

    fun acceptsSize(width: Int, height: Int): Boolean = validImageConversionSize(width, height) && when (this) {
        WEBP_LOSSLESS, WEBP_LOSSY -> width <= 16_383 && height <= 16_383
        JPEG -> width <= 65_500 && height <= 65_500
        else -> true
    }
}

internal data class ImageConversionPlan(
    val format: ImageConversionFormat,
    val width: Int,
    val height: Int,
    val quality: Int? = null,
)

internal fun availableImageConversionFormats(): List<ImageConversionFormat> =
    ImageConversionFormat.entries.filter { it != ImageConversionFormat.WEBP_LOSSLESS || Build.VERSION.SDK_INT >= 30 }

internal fun validImageConversionSize(width: Int, height: Int): Boolean =
    width in 1..100_000 && height in 1..100_000 && width.toLong() * height <= 320_000_000

internal fun canConvertImage(entry: Entry): Boolean = !entry.directory && Capability.READ in entry.capabilities &&
    (entry.name.substringAfterLast('.', "").lowercase() in conversionImageExtensions ||
        entry.mimeType.substringBefore(';').lowercase() in conversionImageTypes)

internal class ImageConversionSource internal constructor(
    private val input: ImageConversionInput,
    val size: Size,
    private val sourceMime: String,
    private val orientation: ConversionImageOrientation,
    private val pngDepth: Int?,
    private val wideColor: Boolean,
    private val extraImages: Boolean,
) {
    internal val access = Mutex()
    internal val previewCopies = TemporaryCopyBatch()
    val originalBytes: Long = input.length
    val defaultReductionFormat: ImageConversionFormat = when (sourceMime) {
        "image/png" -> ImageConversionFormat.PNG
        "image/jpeg" -> ImageConversionFormat.JPEG
        "image/webp" -> ImageConversionFormat.WEBP_LOSSY
        else -> availableImageConversionFormats().firstOrNull { it == ImageConversionFormat.WEBP_LOSSLESS }
            ?: ImageConversionFormat.PNG
    }

    fun notices(plan: ImageConversionPlan): List<String> = buildList {
        if (preservesPng(plan)) return@buildList
        if (!plan.format.acceptsSize(plan.width, plan.height)) return@buildList
        if (plan.format == ImageConversionFormat.JPEG || plan.format == ImageConversionFormat.WEBP_LOSSY) {
            add("Uses lossy compression.")
        }
        if (plan.format == ImageConversionFormat.JPEG || plan.format == ImageConversionFormat.BMP) {
            add("Transparent areas become white.")
        }
        if (plan.format == ImageConversionFormat.PNG && plan.quality != null && plan.quality < 100) {
            add("Reduces color precision.")
        }
        if (extraImages || sourceMime in highRangeContainers) add("HDR or auxiliary images may be omitted.")
        if (pngDepth == 16) add("16-bit color precision may be reduced.")
        if (wideColor && (plan.format in srgbFormats || plan.format == ImageConversionFormat.PNG && plan.quality != null &&
                plan.quality < 100)) {
            add("Wide-gamut color is converted to sRGB.")
        }
        add("Embedded metadata may be omitted.")
    }

    fun encode(plan: ImageConversionPlan, output: OutputStream, checkCancelled: () -> Unit) {
        checkCancelled()
        if (!plan.format.acceptsSize(plan.width, plan.height)) throw IOException("These dimensions are unsupported")
        if (plan.format !in availableImageConversionFormats()) throw IOException("This format is unavailable on this device")
        require(plan.quality == null || (plan.format.adjustableQuality && plan.quality in 1..100))
        if (preservesPng(plan)) {
            reducePngLosslessly(input::stream, output, checkCancelled)
            return
        }
        checkConversionMemory(plan.width, plan.height)
        val resized = Size(plan.width, plan.height) != size
        val colorReduced = (plan.quality ?: 100) < 100 && plan.format == ImageConversionFormat.PNG
        val opaqueOutput = plan.format == ImageConversionFormat.JPEG || plan.format == ImageConversionFormat.BMP
        var bitmap: Bitmap? = null
        try {
            val requested = Size(plan.width, plan.height)
            val original = decodeImage(requested, preserveAlpha = !resized && !opaqueOutput && !colorReduced,
                srgb = colorReduced || plan.format in srgbFormats, checkCancelled)
            bitmap = original
            checkCancelled()
            if (opaqueOutput && original.hasAlpha()) {
                bitmap = flattenImage(original)
                original.recycle()
            }
            if (colorReduced) reduceColors(bitmap, requireNotNull(plan.quality), checkCancelled)
            val current = bitmap
            if (Build.VERSION.SDK_INT >= 34 && plan.format != ImageConversionFormat.JPEG && current.hasGainmap()) {
                current.setGainmap(null)
            }
            checkCancelled()
            when (plan.format) {
                ImageConversionFormat.BMP -> writeConversionBmp(current, output, checkCancelled)
                ImageConversionFormat.TIFF -> writeConversionTiff(current, output, checkCancelled)
                else -> {
                    val (encoder, quality) = bitmapEncoder(plan)
                    if (!current.compress(encoder, quality, output)) throw IOException("The image could not be encoded")
                }
            }
            checkCancelled()
        } catch (error: OutOfMemoryError) {
            checkCancelled()
            throw IOException("The image is too large to convert at these dimensions", error)
        } finally {
            bitmap?.recycle()
        }
    }

    private fun preservesPng(plan: ImageConversionPlan): Boolean =
        sourceMime == "image/png" && plan.format == ImageConversionFormat.PNG && Size(plan.width, plan.height) == size &&
            (plan.quality == null || plan.quality == 100)

    private fun decodeImage(requested: Size, preserveAlpha: Boolean, srgb: Boolean, checkCancelled: () -> Unit): Bitmap {
        val needsGeometry = requested != size || orientation != ConversionImageOrientation()
        if (Build.VERSION.SDK_INT >= 28) {
            val decoded = try {
                decodeConversionImage(input.decoderSource(), size, requested, preserveAlpha && !needsGeometry, srgb, checkCancelled)
            } catch (error: ImageDecoder.DecodeException) {
                if (error.error != ImageDecoder.DecodeException.SOURCE_EXCEPTION) throw error
                null
            }
            if (decoded != null) return decoded
        }
        checkConversionMemory(size.width, size.height)
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPremultiplied = !preserveAlpha || needsGeometry
            inMutable = true
            if (srgb) inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        }
        var bitmap = input.bitmap(options) ?: throw IOException("The image could not be decoded")
        try {
            checkCancelled()
            if (orientation.turns != 0 || orientation.mirrored) {
                val matrix = Matrix()
                if (orientation.mirrored) matrix.postScale(-1f, 1f)
                matrix.postRotate(orientation.turns * 90f)
                val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                if (rotated !== bitmap) {
                    bitmap.recycle()
                    bitmap = rotated
                }
            }
            if (bitmap.width != size.width || bitmap.height != size.height) throw IOException("The image dimensions changed")
            if (requested != size) {
                checkCancelled()
                val scaled = Bitmap.createScaledBitmap(bitmap, requested.width, requested.height, true)
                if (scaled !== bitmap) {
                    bitmap.recycle()
                    bitmap = scaled
                }
            }
            return bitmap
        } catch (failure: Throwable) {
            bitmap.recycle()
            throw failure
        }
    }
}

internal fun openImageConversion(file: File, checkCancelled: () -> Unit = {}): ImageConversionSource =
    openImageConversion(ImageConversionInput(file = file), checkCancelled)

internal fun openImageConversion(bytes: ByteArray, checkCancelled: () -> Unit = {}): ImageConversionSource =
    openImageConversion(ImageConversionInput(bytes = bytes), checkCancelled)

private fun openImageConversion(input: ImageConversionInput, checkCancelled: () -> Unit): ImageConversionSource {
    checkCancelled()
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    input.bitmap(bounds)
    checkCancelled()
    val mime = bounds.outMimeType
    if (mime !in conversionImageTypes || !validImageConversionSize(bounds.outWidth, bounds.outHeight)) {
        throw IOException("The image format or dimensions are unsupported")
    }
    val png = if (mime == "image/png") input.stream().use { inspectConversionPng(it, checkCancelled) } else null
    if (mime == "image/webp") {
        val header = input.stream().use { stream -> ByteArray(21).also { header ->
            val buffer = DataInputStream(stream)
            var offset = 0
            while (offset < header.size) {
                val count = buffer.read(header, offset, header.size - offset)
                if (count < 0) break
                offset += count
            }
        } }
        if (isAnimatedWebp(header)) throw IOException("Animated images are unsupported")
    }
    if (mime == "image/gif" && input.stream().use { gifIsAnimated(it, checkCancelled) }) {
        throw IOException("Animated images are unsupported")
    }
    val extra = if (mime == "image/jpeg") input.stream().use { checkJpegExtraImages(it, checkCancelled) } else false
    val orientation = if (mime in exifImageTypes) {
        try {
            input.stream().use {
                val exif = ExifInterface(it)
                ConversionImageOrientation(exif.rotationDegrees / 90, exif.isFlipped)
            }
        } catch (_: IOException) {
            ConversionImageOrientation()
        }
    } else ConversionImageOrientation()
    checkCancelled()
    val size = if (orientation.turns % 2 != 0) Size(bounds.outHeight, bounds.outWidth) else Size(bounds.outWidth, bounds.outHeight)
    return ImageConversionSource(input, size, requireNotNull(mime), orientation, png?.depth,
        bounds.outColorSpace?.isWideGamut == true, extra)
}

internal class ImageConversionInput(private val file: File? = null, private val bytes: ByteArray? = null) {
    val length: Long get() = file?.length() ?: requireNotNull(bytes).size.toLong()
    fun stream(): InputStream = file?.inputStream()?.buffered() ?: requireNotNull(bytes).inputStream()
    fun bitmap(options: BitmapFactory.Options): Bitmap? = if (file != null) BitmapFactory.decodeFile(file.absolutePath, options)
        else requireNotNull(bytes).let { BitmapFactory.decodeByteArray(it, 0, it.size, options) }

    @RequiresApi(28)
    fun decoderSource(): ImageDecoder.Source = if (file != null) ImageDecoder.createSource(file)
        else ImageDecoder.createSource(ByteBuffer.wrap(requireNotNull(bytes)))
}

internal data class ConversionImageOrientation(val turns: Int = 0, val mirrored: Boolean = false)

@RequiresApi(28)
private fun decodeConversionImage(source: ImageDecoder.Source, original: Size, requested: Size, unpremultiplied: Boolean,
    srgb: Boolean, checkCancelled: () -> Unit): Bitmap {
    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        checkCancelled()
        if (info.isAnimated) throw IOException("Animated images are unsupported")
        if (info.size != original) throw IOException("The image dimensions changed")
        if (requested != original) decoder.setTargetSize(requested.width, requested.height)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.isMutableRequired = true
        if (unpremultiplied) decoder.isUnpremultipliedRequired = true
        if (srgb) decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
    }
    if (bitmap.width != requested.width || bitmap.height != requested.height) {
        bitmap.recycle()
        throw IOException("These dimensions are unsupported")
    }
    return bitmap
}

private fun checkConversionMemory(width: Int, height: Int) {
    val pixels = (Runtime.getRuntime().maxMemory() / 16).coerceIn(1, 32_000_000)
    if (width.toLong() * height > pixels) throw IOException("The image is too large to convert at these dimensions")
}

private fun flattenImage(source: Bitmap): Bitmap {
    val bitmap = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888, false,
        source.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB))
    try {
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            drawBitmap(source, 0f, 0f, null)
        }
        return bitmap
    } catch (error: Throwable) {
        bitmap.recycle()
        throw error
    }
}

private fun reduceColors(bitmap: Bitmap, quality: Int, checkCancelled: () -> Unit) {
    val levels = 2 + (quality - 1) * 254 / 99
    val colors = IntArray(256) { channel ->
        val index = (channel * (levels - 1) + 127) / 255
        (index * 255 + (levels - 1) / 2) / (levels - 1)
    }
    val row = IntArray(bitmap.width)
    for (y in 0 until bitmap.height) {
        checkCancelled()
        bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
        for (x in row.indices) {
            val pixel = row[x]
            row[x] = (pixel and 0xff000000.toInt()) or (colors[pixel ushr 16 and 255] shl 16) or
                (colors[pixel ushr 8 and 255] shl 8) or colors[pixel and 255]
        }
        bitmap.setPixels(row, 0, row.size, 0, y, row.size, 1)
    }
}

@Suppress("DEPRECATION")
private fun bitmapEncoder(plan: ImageConversionPlan): Pair<Bitmap.CompressFormat, Int> {
    val quality = plan.quality ?: 85
    return when (plan.format) {
        ImageConversionFormat.PNG -> Bitmap.CompressFormat.PNG to 100
        ImageConversionFormat.JPEG -> Bitmap.CompressFormat.JPEG to quality
        ImageConversionFormat.WEBP_LOSSLESS -> if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSLESS to 100
            else throw IOException("This format is unavailable on this device")
        ImageConversionFormat.WEBP_LOSSY -> if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY to quality
            else Bitmap.CompressFormat.WEBP to quality.coerceAtMost(99)
        else -> throw IOException("This format does not use a bitmap encoder")
    }
}

private fun gifIsAnimated(source: InputStream, checkCancelled: () -> Unit): Boolean {
    val input = DataInputStream(source)
    fun skipBlocks() {
        while (true) {
            val length = input.readUnsignedByte()
            if (length == 0) return
            input.skipConversionBytes(length.toLong(), checkCancelled)
        }
    }
    fun table(packed: Int) {
        if (packed and 0x80 != 0) input.skipConversionBytes(3L shl ((packed and 7) + 1), checkCancelled)
    }
    input.skipConversionBytes(10, checkCancelled)
    val packed = input.readUnsignedByte()
    input.skipConversionBytes(2, checkCancelled)
    table(packed)
    var frame = false
    while (true) {
        checkCancelled()
        when (input.readUnsignedByte()) {
            0x2c -> {
                if (frame) return true
                frame = true
                input.skipConversionBytes(8, checkCancelled)
                table(input.readUnsignedByte())
                input.readUnsignedByte()
                skipBlocks()
            }
            0x21 -> { input.readUnsignedByte(); skipBlocks() }
            0x3b -> return false
            else -> throw IOException("Invalid GIF data")
        }
    }
}

private fun checkJpegExtraImages(source: InputStream, checkCancelled: () -> Unit): Boolean {
    val input = DataInputStream(source)
    if (input.readUnsignedShort() != 0xffd8) throw IOException("Invalid JPEG data")
    var mpf = false
    var hdr = false
    var motion = false
    while (true) {
        checkCancelled()
        val markerStart = input.readUnsignedByte()
        if (markerStart != 0xff) throw IOException("Invalid JPEG data")
        var marker: Int
        do { marker = input.readUnsignedByte() } while (marker == 0xff)
        if (marker == 0xda || marker == 0xd9) break
        if (marker == 0x01 || marker in 0xd0..0xd7) continue
        val size = input.readUnsignedShort() - 2
        if (size < 0) throw IOException("Invalid JPEG data")
        if (marker == 0xe1 || marker == 0xe2) {
            val text = ByteArray(size).also(input::readFully).toString(Charsets.ISO_8859_1)
            if (marker == 0xe2) {
                if (text.startsWith("MPF\u0000")) mpf = true
                if (text.startsWith("urn:iso:std:iso:ts:21496:-1\u0000")) hdr = true
            } else if (text.startsWith("http://ns.adobe.com/xap/1.0/\u0000")) {
                if ("http://ns.adobe.com/hdr-gain-map/1.0/" in text) hdr = true
                if ("MotionPhoto" in text || "MicroVideo" in text) motion = true
            }
        } else input.skipConversionBytes(size.toLong(), checkCancelled)
    }
    if (mpf && !hdr && !motion) throw IOException("Multi-image JPEG conversion is unsupported")
    return hdr || motion
}

private val conversionImageExtensions = setOf("jpg", "jpeg", "jpe", "jfif", "png", "apng", "webp", "bmp", "gif", "heic", "heif", "avif")
private val highRangeContainers = setOf("image/heic", "image/heif", "image/avif")
private val exifImageTypes = highRangeContainers + setOf("image/jpeg", "image/png", "image/webp")
private val conversionImageTypes = exifImageTypes + setOf("image/gif", "image/bmp", "image/x-ms-bmp")
private val srgbFormats = setOf(ImageConversionFormat.BMP, ImageConversionFormat.TIFF)
