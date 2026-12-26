package com.lunaexplorer.app.ui

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.Gif
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.ReadBudget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun canPreloadVaultImage(heap: Long, free: Long, encoded: Long, active: Long, preview: Long): Boolean =
    encoded in 1..minOf(heap / 32, 8L shl 20) &&
        encoded + active + preview <= heap / 3 &&
        encoded + preview + heap / 4 <= free

internal class VaultImagePreloader(
    private val pictures: List<Entry>,
    private val viewModel: BrowserViewModel,
    private val scope: CoroutineScope,
    private val memory: ActivityManager?,
) : ComponentCallbacks2 {
    private class Pending(val ref: NodeRef) {
        val ready = CompletableDeferred<PhotoSource?>()
        lateinit var job: Job
        var started = false
        var claimed = false
    }

    val foreground = Mutex()
    private val background = Mutex()
    private val mount = pictures.firstOrNull()?.let { viewModel.files.viewerVaultMount(it.ref) }
    private var pending: Pending? = null
    private var preview by mutableStateOf<Pair<NodeRef, Bitmap>?>(null)
    private var current = -1
    private var direction = 1
    private var pausedUntil = 0L
    private var enabled = true

    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) clear()
    }

    fun clear() {
        val old = pending ?: return
        pending = null
        preview = null
        old.ready.complete(null)
        old.job.cancel()
    }

    fun previewFor(ref: NodeRef): Bitmap? = preview?.takeIf { it.first == ref && allowed(ref) }?.second

    fun swipingTo(page: Int) {
        if (page != current && pictures.getOrNull(page)?.ref != pending?.ref) clear()
    }

    private fun allowed(ref: NodeRef) = enabled && SystemClock.elapsedRealtime() >= pausedUntil &&
        mount != null && viewModel.files.viewerVaultMount(ref) === mount

    suspend fun select(page: Int): PhotoSource? {
        if (current < 0) direction = if (page == pictures.lastIndex) -1 else 1
        else if (current != page) direction = page.compareTo(current)
        current = page
        val item = pending ?: return null
        if (!item.started || item.ref != pictures[page].ref || !allowed(item.ref)) {
            clear()
            return null
        }
        val photo = item.ready.await()
        currentCoroutineContext().ensureActive()
        if (pending !== item) return null
        item.claimed = allowed(item.ref)
        clear()
        return photo.takeIf { item.claimed }
    }

    fun afterDisplay(activeBytes: Long, previewPixels: Long) {
        val next = pictures.getOrNull(current + direction) ?: return
        val size = next.size ?: return
        if (!allowed(next.ref) || !isEditablePhoto(next) || !fits(size, activeBytes, 0L)) return
        clear()
        val item = Pending(next.ref)
        pending = item
        item.job = scope.launch {
            // A stalled download may still be returning after cancellation. Only speculation waits for it.
            background.withLock { load(item, next, size, activeBytes, previewPixels) }
        }
    }

    private fun fits(encoded: Long, active: Long, preview: Long): Boolean {
        val runtime = Runtime.getRuntime()
        val heap = runtime.maxMemory()
        return canPreloadVaultImage(heap, heap - runtime.totalMemory() + runtime.freeMemory(), encoded, active, preview)
    }

    private suspend fun load(item: Pending, next: Entry, size: Long, active: Long, previewPixels: Long) {
        item.started = true
        var result: PhotoSource? = null
        var published = false
        try {
            withContext(Dispatchers.Default) {
                val info = ActivityManager.MemoryInfo()
                memory?.getMemoryInfo(info)
                if (info.lowMemory || !fits(size, active, 0L)) return@withContext
                // The encrypted response includes the vault header and per-chunk authentication data.
                val budget = ReadBudget.wholeFile(size + (64L shl 10)) { ensureActive() }
                val bytes = viewModel.files.readBytes(next, size, networkBudget = budget).getOrNull() ?: return@withContext
                try {
                    ensureActive()
                    if (bytes.size.toLong() != size || Gif.isGif(bytes) || isAnimatedWebp(bytes)) return@withContext
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext
                    val preview = minOf(previewPixels, bounds.outWidth.toLong() * bounds.outHeight) * 4L
                    if (!fits(size, active, preview)) return@withContext
                    memory?.getMemoryInfo(info)
                    if (info.lowMemory || info.availMem > 0 && info.availMem - info.threshold < preview) return@withContext
                    ensureActive()
                    result = openPhotoSource(bytes, previewPixels, retainDetail = true)
                } finally {
                    if (result?.holdsEncodedBytes != true) bytes.fill(0)
                }
            }
            val photo = result ?: return
            if (pending !== item || !allowed(item.ref) || !fits(size, active, photo.preview.allocationByteCount.toLong())) return
            published = true
            preview = item.ref to photo.preview
            item.ready.complete(photo)
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
        } catch (_: OutOfMemoryError) {
            currentCoroutineContext().ensureActive()
            pause()
        } finally {
            if (pending === item) {
                pending = null
                preview = null
            }
            item.ready.complete(null)
            if (!item.claimed) result?.let { photo ->
                withContext(NonCancellable + Dispatchers.Default) {
                    photo.close()
                    // Compose can still be drawing the neighbor after a drag reverses.
                    if (!published) photo.preview.recycle()
                }
            }
        }
    }

    private fun pause() {
        pausedUntil = SystemClock.elapsedRealtime() + 30_000
        clear()
    }

    override fun onTrimMemory(level: Int) = pause()
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onLowMemory() = pause()
    override fun onConfigurationChanged(newConfig: Configuration) = Unit
}
