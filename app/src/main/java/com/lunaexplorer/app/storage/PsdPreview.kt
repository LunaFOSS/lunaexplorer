package com.lunaexplorer.app.storage

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.FileTypes

internal fun isPsd(entry: Entry): Boolean =
    entry.name.substringAfterLast('.', "").lowercase() in FileTypes.photoshop ||
        entry.mimeType.substringBefore(';').trim().lowercase() in FileTypes.photoshopMimeTypes

internal fun decodePsdThumbnail(jpeg: ByteArray, maxEdge: Int): Bitmap? {
    if (jpeg.size !in 1..512 * 1024) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
    if (bounds.outMimeType != "image/jpeg" || bounds.outWidth !in 1..2048 || bounds.outHeight !in 1..2048 ||
        bounds.outWidth.toLong() * bounds.outHeight > 2_000_000) return null
    val longest = maxOf(bounds.outWidth, bounds.outHeight)
    val limit = maxEdge.coerceAtLeast(1)
    var sample = 1
    while ((longest + sample - 1) / sample > limit) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
}
