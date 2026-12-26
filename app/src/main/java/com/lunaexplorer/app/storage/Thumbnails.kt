package com.lunaexplorer.app.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Point
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.util.LruCache
import androidx.core.graphics.createBitmap
import androidx.exifinterface.media.ExifInterface
import com.lunaexplorer.app.debug.DebugLog
import com.lunaexplorer.app.ui.renderWorkerPdfThumbnail
import com.lunaexplorer.core.ArchiveProvider
import com.lunaexplorer.core.BudgetedReads
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.PathAddressable
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.PsdDocument
import com.lunaexplorer.core.ReadBudget
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.isVaultEntry
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
class ThumbnailLoader(context: Context, private val registry: ProviderRegistry, private val isVaultUnlocked: ((String) -> Boolean)? = null) {
    private val context = context.applicationContext
    private val resolver = this.context.contentResolver
    private val decoding = Dispatchers.IO.limitedParallelism(4)
    // A covered vault or network listing can block every ordinary decoder while the import picker is open.
    private val localPictures = Dispatchers.IO.limitedParallelism(4)
    private val loadingPictures = ConcurrentHashMap<ThumbnailKey, CompletableDeferred<Unit>>()
    private val failed: MutableSet<ThumbnailFailure> = Collections.newSetFromMap(ConcurrentHashMap())
    private val cache = ThumbnailCache((Runtime.getRuntime().maxMemory() / 8).coerceIn(4L shl 20, 64L shl 20).toInt())
    private val vaultCache = VaultThumbnailCache(isVaultUnlocked)

    // Preview cost is enforced while reading and cannot be inferred from file size.
    fun supports(entry: Entry, networkLimit: Long = Long.MAX_VALUE, vaultLimit: Long = 0): Boolean {
        if (entry.ref.isVaultEntry) {
            return !entry.directory && Capability.READ in entry.capabilities && (entry.size ?: -1L) in 1..vaultLimit &&
                (networkLimit != 0L || !remote(entry.ref)) &&
                (previewableImage(entry) || entry.mimeType.startsWith("video/") || entry.mimeType.startsWith("audio/") ||
                    entry.mimeType == "application/pdf" && Build.VERSION.SDK_INT >= 30)
        }
        if (entry.directory) {
            if (Capability.LIST !in entry.capabilities) return false
            return !(networkLimit == 0L && remote(entry.ref))
        }
        if (Capability.READ !in entry.capabilities) return false
        if (entry.size == 0L) return false
        if (networkLimit == 0L && remote(entry.ref)) return false
        return previewableImage(entry) || entry.mimeType.startsWith("video/") ||
            entry.mimeType.startsWith("audio/") || entry.mimeType == "application/pdf" ||
            entry.mimeType == "application/vnd.android.package-archive" ||
            entry.name.substringAfterLast('.', "").lowercase() in BUNDLE_EXTENSIONS
    }

    private fun previewableImage(entry: Entry): Boolean = entry.mimeType.startsWith("image/") || isPsd(entry) || isSvg(entry)

    private fun remote(ref: NodeRef): Boolean = networkOf(ref) != null

    /** The id of the network provider [ref] is read from, following an archive member to where its archive is kept. Null when no network is involved. */
    fun networkOf(ref: NodeRef): String? {
        val provider = runCatching { registry.provider(ref) }.getOrNull() ?: return null
        if (Feature.NETWORK in provider.features) return provider.id
        val source = runCatching { (provider as? ArchiveProvider)?.sourceOf(ref) }.getOrNull() ?: return null
        return networkOf(source)
    }

    fun cached(entry: Entry, sizePx: Int, networkBudget: Long = Long.MAX_VALUE, vaultLimit: Long = 0): Bitmap? {
        val key = ThumbnailKey(entry, networkBudget, vaultLimit)
        return if (entry.ref.isVaultEntry) vaultCache.get(key, sizePx) else cache.get(key, sizePx)
    }

    internal fun setVaultThumbnailBudget(bytes: Int) = vaultCache.setBudget(bytes)
    internal fun setVaultThumbnailsForeground(foreground: Boolean) = vaultCache.setForeground(foreground)
    internal fun clearVaultThumbnails(vaultIds: Set<String>? = null) = vaultCache.clear(vaultIds)

    /** For when what can be read has changed: a preview refused before may be possible now. */
    fun forgetFailures() = failed.clear()

    private fun localPicture(entry: Entry): Boolean {
        if (entry.directory || entry.ref.isVaultEntry || !entry.mimeType.startsWith("image/") || isPsd(entry) || isSvg(entry)) return false
        val provider = try { registry.provider(entry.ref) } catch (_: StorageException) { return false }
        return provider is PathAddressable && Feature.NETWORK !in provider.features
    }

    internal suspend fun preloadLocalPicture(entry: Entry, sizePx: Int) {
        if ((entry.size ?: -1L) in 1..(16L shl 20) && localPicture(entry)) load(entry, sizePx, networkBudget = 0)
    }

    suspend fun load(entry: Entry, sizePx: Int, networkBudget: Long = Long.MAX_VALUE, vaultLimit: Long = 0): Bitmap? {
        if (!supports(entry, networkBudget, vaultLimit)) return null
        val isVault = entry.ref.isVaultEntry
        val vaultId = entry.ref.provider
        if (isVault && isVaultUnlocked?.invoke(vaultId) == false) return null
        val key = ThumbnailKey(entry, networkBudget, vaultLimit)
        (if (isVault) vaultCache.get(key, sizePx) else cache.get(key, sizePx))?.let { return it }
        if (entry.directory) return folderPreview(entry, key, sizePx, networkBudget)
        // Keyed by budget so a refused preview is retried when the allowance grows.
        val local = localPicture(entry)
        val failureKey = ThumbnailFailure(key, sizePx, if (local) 0 else networkBudget)
        if (!isVault && failureKey in failed) return null
        val caller = currentCoroutineContext().job
        val picture = if (local) CompletableDeferred<Unit>() else null
        if (picture != null) {
            while (true) {
                val loading = loadingPictures.putIfAbsent(key, picture) ?: break
                loading.await()
                cache.get(key, sizePx)?.let { return it }
                if (failureKey in failed) return null
            }
        }
        val pending = if (isVault) vaultCache.begin(key) else null
        return try {
            val decoded = withContext(if (local) localPictures else decoding) {
                if (isVault && isVaultUnlocked?.invoke(vaultId) == false) return@withContext null
                if (!isVault) cache.get(key, sizePx)?.let { return@withContext it }
                // decode() blocks this thread; cancellation reaches it through the signal.
                val signal = CancellationSignal()
                val maxBytes = if (isVault) minOf(networkBudget, vaultLimit) else networkBudget
                val budget = if (remote(entry.ref)) ReadBudget(maxBytes) {
                    // Native media callbacks expect IOException for a cancelled read.
                    if (!caller.isActive) throw InterruptedIOException("The thumbnail is no longer wanted")
                } else null
                val bitmap = suspendCancellableCoroutine<Bitmap?> { continuation ->
                    continuation.invokeOnCancellation { signal.cancel() }
                    try {
                        caller.ensureActive()
                        continuation.resume(if (isVault) vaultPreview(entry, sizePx, signal, vaultLimit, budget)
                            else decode(entry, sizePx, signal, budget))
                    } catch (cancelled: CancellationException) {
                        continuation.cancel(cancelled)
                    } catch (_: Throwable) {
                        continuation.resume(null)
                    }
                }
                // A null caused by cancellation must not be cached as a failure.
                caller.ensureActive()
                if (isVault) return@withContext bitmap
                if (bitmap == null) return@withContext null.also { rememberFailure(failureKey) }
                cache.put(key, sizePx, bitmap)
                bitmap
            }
            if (pending == null || decoded == null) decoded else vaultCache.deliver(key, sizePx, pending, decoded)
        } finally {
            if (picture != null) {
                loadingPictures.remove(key, picture)
                picture.complete(Unit)
            }
            if (pending != null) vaultCache.finish(pending)
        }
    }

    // Only inspect the first listing batch to bound the cost of a folder preview.
    private suspend fun folderPreview(entry: Entry, key: ThumbnailKey, sizePx: Int, networkBudget: Long): Bitmap? {
        val failureKey = ThumbnailFailure(key, sizePx, networkBudget)
        if (failureKey in failed) return null
        val caller = currentCoroutineContext().job
        val provider = runCatching { registry.provider(entry.ref) }.getOrNull()
            ?: return null.also { rememberFailure(failureKey) }
        // A zoom step or a scroll cancels this load; only a real error may be remembered as a failure.
        val children = try { provider.list(entry.ref).firstOrNull().orEmpty() } catch (_: Exception) {
            caller.ensureActive()
            return null.also { rememberFailure(failureKey) }
        }
        caller.ensureActive()

        // Slightly larger than the biggest card (STACK_SPAN), so tiles are never upscaled.
        val cell = (sizePx * 0.85f).toInt().coerceAtLeast(1)
        val previews = ArrayList<Bitmap>(TILE_COUNT)
        for (child in children) {
            if (previews.size == TILE_COUNT) break
            if (!supports(child, networkBudget) || child.directory) continue
            val tile = try { load(child, cell, networkBudget) } catch (_: Exception) { null }
            caller.ensureActive()
            previews += tile ?: continue
        }
        if (previews.isEmpty()) return null.also { rememberFailure(failureKey) }
        val collage = withContext(decoding) { stack(previews, sizePx) }
        cache.put(key, sizePx, collage)
        return collage
    }

    // Cached previews need transparent backgrounds to work in either theme.
    private fun stack(previews: List<Bitmap>, sizePx: Int): Bitmap {
        val output = createBitmap(sizePx, sizePx)
        val canvas = Canvas(output)
        val side = sizePx.toFloat()
        val count = previews.size
        val stepX = STACK_STEP_X * side
        val stepY = STACK_STEP_Y * side
        val span = STACK_SPAN * side
        val cardWidth = span - (count - 1) * stepX
        val cardHeight = span - (count - 1) * stepY
        val left = (side - span) / 2f
        val top = (side - span) / 2f
        val radius = (0.055f * side).coerceAtLeast(1.5f)
        // No backing panel: previews with transparent corners (app icons) show it as a border.
        val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (0.008f * side).coerceAtLeast(1f)
            color = 0x40000000
        }
        for (slot in 0 until count) {
            // Drawn back to front, so previews[0] ends up on top.
            val preview = previews[count - 1 - slot]
            val x = left + slot * stepX
            val y = top + slot * stepY
            val rect = RectF(x, y, x + cardWidth, y + cardHeight)
            canvas.drawRoundRect(rect, radius, radius, cardPaint(preview, rect))
            canvas.drawRoundRect(rect, radius, radius, edge)
        }
        return output
    }

    // Use a shader because bitmap-backed canvases do not antialias clipPath.
    private fun cardPaint(preview: Bitmap, rect: RectF): Paint {
        val scale = maxOf(rect.width() / preview.width, rect.height() / preview.height)
        return Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(preview, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                setLocalMatrix(Matrix().apply {
                    setScale(scale, scale)
                    postTranslate(
                        rect.left + (rect.width() - preview.width * scale) / 2f,
                        rect.top + (rect.height() - preview.height * scale) / 2f,
                    )
                })
            }
        }
    }

    private fun rememberFailure(key: ThumbnailFailure) {
        if (failed.size > 1024) failed.clear()
        failed.add(key)
    }

    private fun vaultPreview(entry: Entry, sizePx: Int, signal: CancellationSignal, limit: Long, budget: ReadBudget?): Bitmap? {
        val provider = registry.provider(entry.ref)
        if (Feature.NETWORK in provider.features && (budget == null || provider !is BudgetedReads)) return null
        val current = if (budget == null) runBlocking { provider.stat(entry.ref) } else entry
        if (current.mimeType != entry.mimeType || !supports(current, vaultLimit = limit)) return null
        if (entry.version != null && current.version != null && entry.version != current.version) return null
        if (entry.mimeType == "application/pdf") {
            val descriptor = runBlocking {
                ViewerFiles.vaultPdf(provider, current, minOf(limit, ReadingDocument.MAX_FILE_BYTES), budget, signal::throwIfCanceled)
            }
            return firstPdfPage(descriptor, sizePx, signal)
        }
        val made = if (previewableImage(entry)) {
            previewChannel(provider, entry.ref, budget)?.use { channel ->
                if (channel.size() !in 1..limit) return null
                when {
                    isPsd(entry) -> psdThumbnail(entry, sizePx, budget, signal, channel)
                    isSvg(entry) -> svgThumbnail(entry, sizePx, budget, signal, channel)
                    else -> image(entry.ref, null, null, sizePx, budget, signal, channel)
                }
            }
        } else {
            mediaSource(entry, provider, signal, budget)?.use { source ->
                if (source.size !in 1..limit) return null
                if (entry.mimeType.startsWith("video/")) videoFrame(null, null, sizePx, source)
                else albumArt(null, null, sizePx, source)
            }
        }
        return made?.let { scale(it, sizePx) }
    }

    private fun decode(entry: Entry, sizePx: Int, signal: CancellationSignal, budget: ReadBudget?): Bitmap? {
        if (isPsd(entry)) return psdThumbnail(entry, sizePx, budget, signal)
        if (isSvg(entry)) return svgThumbnail(entry, sizePx, budget, signal)
        val provider = registry.provider(entry.ref)
        val path = (provider as? PathAddressable)?.pathOf(entry.ref)
        val uri = (provider as? ContentAddressable)?.contentUri(entry.ref)
        if (uri != null) providerThumbnail(uri, sizePx, signal)?.let { return scale(it, sizePx) }
        // Also a file that has a place on this device which only its provider can open.
        val onlyThroughProvider = path == null && uri == null && Feature.RANGE_READ in provider.features &&
            (Feature.NETWORK in provider.features || (provider as? PathAddressable)?.shownPathOf(entry.ref) != null)
        if (onlyThroughProvider) {
            val started = System.nanoTime()
            val made = overNetwork(entry, provider, sizePx, signal, budget)
            DebugLog.d("Thumbnails") {
                "${entry.ref.provider}:${entry.ref.key}: " +
                    "${when { made != null -> "made"; signal.isCanceled -> "given up"; else -> "none" }} in ${DebugLog.millisSince(started)} ms"
            }
            return made?.let { scale(it, sizePx) }
        }
        val bitmap = when {
            entry.mimeType == "application/vnd.android.package-archive" -> path?.let(::apkIcon)
            entry.name.substringAfterLast('.', "").lowercase() in BUNDLE_EXTENSIONS ->
                path?.let(::bundleIcon)
            entry.mimeType == "application/pdf" -> firstPdfPage(entry.ref, path, sizePx, signal)
            entry.mimeType.startsWith("video/") -> videoFrame(path, uri, sizePx)
            entry.mimeType.startsWith("audio/") -> albumArt(path, uri, sizePx)
            else -> image(entry.ref, path, uri, sizePx, budget, signal)
        } ?: return null
        return scale(bitmap, sizePx)
    }

    private fun overNetwork(entry: Entry, provider: StorageProvider, sizePx: Int, signal: CancellationSignal, budget: ReadBudget?): Bitmap? {
        val extension = entry.name.substringAfterLast('.', "").lowercase()
        return when {
            entry.mimeType == "application/vnd.android.package-archive" -> staged(entry, provider, signal, budget) { apkIcon(it.absolutePath) }
            extension in BUNDLE_EXTENSIONS -> staged(entry, provider, signal, budget) { bundleIcon(it.absolutePath, keep = false) }
            entry.mimeType == "application/pdf" -> staged(entry, provider, signal, budget) {
                firstPdfPage(entry.ref, it.absolutePath, sizePx, signal)
            }
            entry.mimeType.startsWith("image/") -> image(entry.ref, null, null, sizePx, budget, signal)
            entry.mimeType.startsWith("video/") || entry.mimeType.startsWith("audio/") ->
                mediaSource(entry, provider, signal, budget)?.use { source ->
                    if (entry.mimeType.startsWith("video/")) videoFrame(null, null, sizePx, source)
                    else albumArt(null, null, sizePx, source)
                }
            else -> null
        }
    }

    private fun mediaSource(entry: Entry, provider: StorageProvider, signal: CancellationSignal, budget: ReadBudget?): ChannelMediaDataSource? {
        val channel = previewChannel(provider, entry.ref, budget) ?: return null
        return ChannelMediaDataSource(channel, signal)
    }

    private fun previewChannel(provider: StorageProvider, ref: NodeRef, budget: ReadBudget?) = runBlocking {
        if (budget == null) provider.openChannel(ref) else (provider as? BudgetedReads)?.openChannel(ref, budget)
    }

    private fun staged(entry: Entry, provider: StorageProvider, signal: CancellationSignal, budget: ReadBudget?, read: (File) -> Bitmap?): Bitmap? {
        if (budget != null && entry.size?.let { it > budget.remaining } == true) return null
        // With no budget, as for a file on this device that only its provider can open, the copy still has a price.
        if (budget == null && entry.size?.let { it > UNBUDGETED_STAGE_LIMIT } == true) return null
        val file = File(stagingDir, "thumbnail-stage-${System.nanoTime()}.apk")
        return try {
            runBlocking { readSource(provider, entry.ref, budget) }.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var copied = 0L
                    while (true) {
                        if (signal.isCanceled) return null
                        val wanted = if (budget == null) minOf(buffer.size.toLong(), UNBUDGETED_STAGE_LIMIT - copied + 1).toInt()
                            else buffer.size
                        val got = input.read(buffer, 0, wanted)
                        if (got < 0) break
                        if (got == 0) return null
                        copied += got
                        if (budget == null && copied > UNBUDGETED_STAGE_LIMIT) return null
                        output.write(buffer, 0, got)
                    }
                }
            }
            if (signal.isCanceled) null else read(file)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } finally {
            file.delete()
        }
    }

    /** First use deletes staging files left behind when the process was killed. */
    private val stagingDir: File by lazy {
        context.cacheDir.listFiles { file -> file.name.startsWith("thumbnail-stage-") || file.name.startsWith("bundle-stage-") }
            ?.forEach { it.delete() }
        context.cacheDir
    }

    private fun providerThumbnail(uri: Uri, sizePx: Int, signal: CancellationSignal): Bitmap? = runCatching {
        DocumentsContract.getDocumentThumbnail(resolver, uri, Point(sizePx, sizePx), signal)
    }.getOrNull()

    private fun psdThumbnail(entry: Entry, sizePx: Int, budget: ReadBudget?, signal: CancellationSignal,
        channel: SeekableByteChannel? = null): Bitmap? {
        val jpeg = openStream(entry.ref, null, null, budget, signal, channel)?.buffered()?.use {
            PsdDocument.thumbnailJpeg(it, signal::throwIfCanceled)
        } ?: return null
        signal.throwIfCanceled()
        return decodePsdThumbnail(jpeg, sizePx)
    }

    private fun svgThumbnail(entry: Entry, sizePx: Int, budget: ReadBudget?, signal: CancellationSignal,
        channel: SeekableByteChannel? = null): Bitmap? {
        val limit = minOf(MAX_SVG_BYTES.toLong(), budget?.remaining ?: Long.MAX_VALUE)
        if (entry.size?.let { it > limit } == true) return null
        return openStream(entry.ref, null, null, budget, signal, channel)?.use {
            SvgPreview.decode(it, sizePx, signal::throwIfCanceled)
        }
    }

    private fun image(ref: NodeRef, path: String?, uri: Uri?, sizePx: Int, budget: ReadBudget?, signal: CancellationSignal,
        channel: SeekableByteChannel? = null): Bitmap? {
        if (Build.VERSION.SDK_INT >= 28) {
            // ImageDecoder applies EXIF orientation; BitmapFactory does not.
            val source = when {
                path != null -> ImageDecoder.createSource(File(path))
                uri != null -> ImageDecoder.createSource(resolver, uri)
                else -> null
            }
            if (source != null) return runCatching {
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.setTargetSampleSize(sampleSize(info.size.width, info.size.height, sizePx))
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.isMutableRequired = false
                }
            }.getOrNull()
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val input = openStream(ref, path, uri, budget, signal, channel) ?: return null
        var exif: ExifInterface? = null
        val options = BitmapFactory.Options()
        val pixels = input.buffered(EXIF_REWIND_LIMIT).use { stream ->
            stream.mark(EXIF_REWIND_LIMIT)
            BitmapFactory.decodeStream(stream, null, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            options.inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, sizePx)
            if (path == null && uri == null) {
                exif = try {
                    stream.reset()
                    ExifInterface(stream)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) { null }
            }
            signal.throwIfCanceled()
            // Reuse the downloaded prefix unless unusually large metadata exhausted the rewind buffer.
            try { stream.reset() } catch (_: IOException) { return@use null }
            BitmapFactory.decodeStream(stream, null, options) ?: return null
        }
        val bitmap = pixels ?: openStream(ref, path, uri, budget, signal, channel)?.use {
            BitmapFactory.decodeStream(it, null, options)
        } ?: return null
        return orient(bitmap, if (path == null && uri == null) exif else orientation(path, uri))
    }

    private fun openStream(ref: NodeRef, path: String?, uri: Uri?, budget: ReadBudget?, signal: CancellationSignal,
        channel: SeekableByteChannel?): InputStream? = try {
        val input = when {
            channel != null -> Channels.newInputStream(channel.position(0))
            path != null -> File(path).inputStream()
            uri != null -> resolver.openInputStream(uri)
            else -> runBlocking { readSource(registry.provider(ref), ref, budget) }
        }
        input?.let {
            object : FilterInputStream(it) {
                // The vault preview owns the channel across the bounds, EXIF and bitmap passes.
                override fun close() { if (channel == null) super.close() }
                private fun checkCancelled() {
                    if (signal.isCanceled) throw InterruptedIOException("The thumbnail is no longer wanted")
                }
                override fun read(): Int {
                    checkCancelled()
                    return `in`.read().also { checkCancelled() }
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    checkCancelled()
                    return `in`.read(buffer, offset, length).also { checkCancelled() }
                }
                override fun skip(count: Long): Long {
                    checkCancelled()
                    return `in`.skip(count).also { checkCancelled() }
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) { null }

    private suspend fun readSource(provider: StorageProvider, ref: NodeRef, budget: ReadBudget?): InputStream =
        if (budget == null) provider.openRead(ref)
        else (provider as? BudgetedReads)?.openRead(ref, budget)
            ?: throw IOException("This storage cannot limit preview downloads")

    private fun orientation(path: String?, uri: Uri?): ExifInterface? = runCatching {
        when {
            path != null -> ExifInterface(path)
            uri != null -> resolver.openInputStream(uri)?.use { ExifInterface(it) }
            else -> null
        }
    }.getOrNull()

    private fun orient(bitmap: Bitmap, exif: ExifInterface?): Bitmap {
        if (exif == null) return bitmap
        val degrees = exif.rotationDegrees
        val flipped = exif.isFlipped
        if (degrees == 0 && !flipped) return bitmap
        val matrix = Matrix().apply {
            if (flipped) setScale(-1f, 1f)
            postRotate(degrees.toFloat())
        }
        return runCatching { Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true) }.getOrDefault(bitmap)
    }

    private fun videoFrame(path: String?, uri: Uri?, sizePx: Int, source: MediaDataSource? = null): Bitmap? =
        withRetriever(path, uri, source) { retriever ->
            if (Build.VERSION.SDK_INT >= 27) {
                retriever.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, sizePx, sizePx)
                    ?.let { return@withRetriever it }
            }
            // API 26 cannot scale while decoding, and a 4K ARGB frame is about 33 MB.
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            if (width <= 0 || height <= 0 || width.toLong() * height > MAX_UNSCALED_PIXELS) null else retriever.frameAtTime
        }

    private fun albumArt(path: String?, uri: Uri?, sizePx: Int, source: MediaDataSource? = null): Bitmap? =
        withRetriever(path, uri, source) { retriever ->
            val bytes = retriever.embeddedPicture ?: return@withRetriever null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, sizePx)
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        }

    private fun withRetriever(
        path: String?,
        uri: Uri?,
        source: MediaDataSource?,
        read: (MediaMetadataRetriever) -> Bitmap?,
    ): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            when {
                path != null -> retriever.setDataSource(path)
                uri != null -> retriever.setDataSource(context, uri)
                source != null -> retriever.setDataSource(source)
                else -> return null
            }
            read(retriever)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun firstPdfPage(ref: NodeRef, path: String?, sizePx: Int, signal: CancellationSignal): Bitmap? {
        val descriptor = runCatching {
            when {
                path != null -> ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
                else -> (registry.provider(ref) as? ContentAddressable)?.contentUri(ref)?.let { resolver.openFileDescriptor(it, "r") }
            }
        }.getOrNull() ?: return null
        return firstPdfPage(descriptor, sizePx, signal)
    }

    /** Closes [descriptor]. */
    private fun firstPdfPage(descriptor: ParcelFileDescriptor, sizePx: Int, signal: CancellationSignal): Bitmap? =
        try {
            runBlocking { renderWorkerPdfThumbnail(context, descriptor, sizePx, signal::throwIfCanceled) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }

    private fun apkIcon(path: String): Bitmap? = runCatching {
        val packages = context.packageManager
        val info = packages.getPackageArchiveInfo(path, 0) ?: return null
        val application = info.applicationInfo ?: return null
        application.sourceDir = path
        application.publicSourceDir = path
        drawableToBitmap(application.loadIcon(packages))
    }.getOrNull()

    // PackageManager needs the base APK on disk; keep it only for unbudgeted previews.
    private fun bundleIcon(path: String, keep: Boolean = true): Bitmap? = runCatching {
        ZipFile(File(path)).use { zip ->
            val base = zip.entries().toList()
                .filter { !it.isDirectory && it.name.endsWith(".apk", ignoreCase = true) }
                .let { apks ->
                    apks.firstOrNull { it.name.substringAfterLast('/').equals("base.apk", true) }
                        ?: apks.filterNot { it.name.contains("config.", ignoreCase = true) }
                            .maxByOrNull { it.size }
                        ?: apks.maxByOrNull { it.size }
                } ?: return null

            val staged = if (keep) File(context.cacheDir, "bundle-icon-${path.hashCode()}-${base.size}.apk")
                else File(stagingDir, "bundle-stage-${System.nanoTime()}.apk")
            if (!keep || !staged.isFile || staged.length() != base.size) {
                zip.getInputStream(base).use { source ->
                    staged.outputStream().use { sink -> source.copyTo(sink, 128 * 1024) }
                }
            }
            try { apkIcon(staged.absolutePath) } finally { if (!keep) staged.delete() }
        }
    }.getOrNull()

    private fun drawableToBitmap(drawable: Drawable): Bitmap {
        (drawable as? BitmapDrawable)?.bitmap?.let { return it }
        val width = drawable.intrinsicWidth.coerceAtLeast(1)
        val height = drawable.intrinsicHeight.coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, width, height)
        drawable.draw(Canvas(bitmap))
        return bitmap
    }

    private fun sampleSize(width: Int, height: Int, target: Int): Int {
        if (width <= 0 || height <= 0 || target <= 0) return 1
        var sample = 1
        while (maxOf(width, height) / (sample * 2) >= target) sample *= 2
        return sample
    }

    private fun scale(bitmap: Bitmap, sizePx: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= sizePx || longest == 0) return bitmap
        val ratio = sizePx.toFloat() / longest
        return runCatching {
            Bitmap.createScaledBitmap(bitmap, (bitmap.width * ratio).toInt().coerceAtLeast(1),
                (bitmap.height * ratio).toInt().coerceAtLeast(1), true)
        }.getOrDefault(bitmap)
    }

    private companion object {
        /** The most copied into the cache for one preview when no read budget applies. */
        const val UNBUDGETED_STAGE_LIMIT = 64L * 1024 * 1024
        const val EXIF_REWIND_LIMIT = 64 * 1024
        val BUNDLE_EXTENSIONS = setOf("xapk", "apks", "apkm")

        /** Roughly 8 MB as ARGB_8888, times the four decode slots. */
        const val MAX_UNSCALED_PIXELS = 2_000_000L
    }
}

private data class ThumbnailKey(
    val ref: NodeRef,
    val modified: Long?,
    val version: String?,
    val size: Long?,
    val mimeType: String,
    val networkBudget: Long,
    val vaultLimit: Long,
) {
    constructor(entry: Entry, networkBudget: Long, vaultLimit: Long) :
        this(entry.ref, entry.modified, entry.version, entry.size, entry.mimeType,
            if (entry.ref.isVaultEntry) networkBudget else 0, if (entry.ref.isVaultEntry) vaultLimit else 0)
}

private data class ThumbnailFailure(val key: ThumbnailKey, val sizePx: Int, val networkBudget: Long)

private data class Thumbnail(val sizePx: Int, val bitmap: Bitmap)

private class ThumbnailCache(bytes: Int) : LruCache<ThumbnailKey, Thumbnail>(bytes) {
    override fun sizeOf(key: ThumbnailKey, value: Thumbnail) =
        value.bitmap.allocationByteCount.coerceAtLeast(if (key.ref.isVaultEntry) 1 else 1024)

    fun get(key: ThumbnailKey, sizePx: Int) = get(key)?.takeIf { it.sizePx >= sizePx }?.bitmap

    // A grid thumbnail also fills a smaller row. Don't replace it if the row finishes decoding later.
    @Synchronized fun put(key: ThumbnailKey, sizePx: Int, bitmap: Bitmap) {
        if (bitmap.allocationByteCount <= maxSize() && get(key, sizePx) == null) put(key, Thumbnail(sizePx, bitmap))
    }
}

private class VaultThumbnailCache(private val isUnlocked: ((String) -> Boolean)?) {
    private var foreground = false
    private var budget = 0
    private val bitmaps = ThumbnailCache(1)
    class Load(val provider: String, var retain: Boolean)
    private val pending = mutableSetOf<Load>()

    @Synchronized fun setBudget(bytes: Int) {
        val limit = bytes.coerceIn(0, 64 * 1024 * 1024)
        if (budget == limit) return
        budget = limit
        pending.forEach { it.retain = false }
        if (limit == 0) bitmaps.evictAll() else bitmaps.resize(limit)
    }

    @Synchronized fun setForeground(value: Boolean) {
        foreground = value
        if (!value) {
            pending.forEach { it.retain = false }
            bitmaps.evictAll()
        }
    }

    @Synchronized fun clear(vaultIds: Set<String>?) {
        if (vaultIds == null) {
            pending.clear()
            bitmaps.evictAll()
        } else {
            pending.removeAll { it.provider in vaultIds }
            bitmaps.snapshot().keys.filter { it.ref.provider in vaultIds }.forEach(bitmaps::remove)
        }
    }

    @Synchronized fun get(key: ThumbnailKey, sizePx: Int): Bitmap? = if (canRetain(key)) bitmaps.get(key, sizePx) else null

    // Even a decode that may never enter the cache must not reach the UI after
    // its mount was locked and a vault with the same ID reopened.
    @Synchronized fun begin(key: ThumbnailKey): Load =
        Load(key.ref.provider, canRetain(key)).also { pending.add(it) }

    @Synchronized fun deliver(key: ThumbnailKey, sizePx: Int, load: Load, bitmap: Bitmap): Bitmap? {
        if (!pending.remove(load) || isUnlocked?.invoke(load.provider) == false) return null
        if (load.retain && canRetain(key)) bitmaps.put(key, sizePx, bitmap)
        return bitmap
    }

    @Synchronized fun finish(load: Load) {
        pending.remove(load)
    }

    private fun canRetain(key: ThumbnailKey): Boolean =
        foreground && budget > 0 && (key.version != null || key.modified != null) && isUnlocked?.invoke(key.ref.provider) == true
}

private const val TILE_COUNT = 4

// Fractions of the tile side: the stack's overall width, and the offset between successive cards.
private const val STACK_SPAN = 0.82f
private const val STACK_STEP_X = 0.075f
private const val STACK_STEP_Y = 0.055f
