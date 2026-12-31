@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lunaexplorer.app.ui

import android.app.Activity
import android.app.ActivityManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.os.Build
import android.graphics.drawable.Animatable
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BurstMode
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.exifinterface.media.ExifInterface
import com.lunaexplorer.app.storage.MAX_SVG_BYTES
import com.lunaexplorer.app.storage.SvgPreview
import com.lunaexplorer.app.storage.isSvg
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.Gif
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import com.lunaexplorer.app.storage.ViewerInput
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** At or below this scale the image counts as fitted and horizontal drags go to the pager. */
internal const val FITTED = 1.01f

private data class ImageTextPicture(val bitmap: Bitmap, val detail: PhotoSource? = null)
private data class ImageTextPage(val entry: Entry, val picture: ImageTextPicture)

@Composable
internal fun ImageGallery(entry: Entry, viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    val siblings = remember(entry.ref) {
        viewModel.siblingsOf(entry) {
            isGalleryImage(it) &&
                (it.ref.provider == entry.ref.provider ||
                !it.ref.isVaultEntry && !entry.ref.isVaultEntry)
        }
    }
    val start = remember(siblings, entry.ref) {
        siblings.indexOfFirst { it.ref == entry.ref }.coerceAtLeast(0)
    }
    ImageGallery(siblings, start, viewModel, onDismiss)
}

// A filtered gallery supplies its entire page set, including the preloader's only candidates.
@Composable
internal fun ImageGallery(siblings: List<Entry>, start: Int, viewModel: BrowserViewModel, onDismiss: () -> Unit,
    onSettled: ((Entry) -> Unit)? = null, onTagSearch: ((String) -> Unit)? = null,
    onDetails: ((Entry) -> Unit)? = null) {
    val entry = siblings[start]
    val pager = rememberPagerState(initialPage = start) { siblings.size }
    // Reset on page changes so a previous image's zoom cannot disable paging.
    var pageScale by remember { mutableFloatStateOf(1f) }
    LaunchedEffect(pager) {
        snapshotFlow { pager.settledPage }.collect { page ->
            pageScale = 1f
            onSettled?.invoke(siblings[page])
        }
    }
    // Tag edits change the operation source version without changing the image bytes.
    val retagged = remember(entry.ref) { mutableStateMapOf<NodeRef, Entry>() }
    val pageEntry = siblings.getOrNull(pager.currentPage) ?: entry
    val current = retagged[pageEntry.ref] ?: pageEntry
    val settled = pager.currentPage == pager.settledPage && !pager.isScrollInProgress
    var tagSearch by remember(current.ref) { mutableStateOf<String?>(null) }
    // The bytes of each loaded GIF with more than one frame, so its frames open without a second read.
    val animated = remember { mutableStateMapOf<NodeRef, ByteArray>() }
    val editable = remember { mutableStateMapOf<NodeRef, Boolean>() }
    val textPictures = remember { mutableStateMapOf<NodeRef, ImageTextPicture>() }
    var editing by remember { mutableStateOf<Entry?>(null) }
    var frames by remember { mutableStateOf<Entry?>(null) }
    var readingText by remember(entry.ref) { mutableStateOf<ImageTextPage?>(null) }
    val framesOf = frames?.takeIf { it.ref in animated }
    val textPage = readingText
    var barShown by remember { mutableStateOf(true) }
    SystemBars(shown = barShown || framesOf != null || editing != null || textPage != null)

    val photo = editing
    if (photo != null) {
        PhotoEditor(photo, viewModel) { editing = null }
        return
    }

    val vault = if (entry.ref.isVaultEntry) {
        val app = LocalContext.current.applicationContext
        val scope = rememberCoroutineScope()
        val loader = remember(entry.ref, scope) {
            VaultImagePreloader(siblings, viewModel, scope, app.getSystemService(ActivityManager::class.java))
        }
        val unlocked by viewModel.unlockedFileVaults.collectAsState()
        val visible = LocalVaultThumbnailsVisible.current && entry.ref.provider in unlocked &&
            framesOf == null && textPage == null && tagSearch == null
        SideEffect { loader.setEnabled(visible) }
        DisposableEffect(loader) {
            app.registerComponentCallbacks(loader)
            onDispose { app.unregisterComponentCallbacks(loader); loader.clear() }
        }
        LaunchedEffect(loader, pager) { snapshotFlow { pager.targetPage }.collect(loader::swipingTo) }
        loader
    } else null

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(
            state = pager,
            modifier = Modifier.fillMaxSize().then(if (pageScale <= FITTED) Modifier.fastScroll(pager) else Modifier)
                .then(if (framesOf != null || textPage != null) Modifier.clearAndSetSemantics {} else Modifier),
            userScrollEnabled = pageScale <= FITTED && textPage == null,
            beyondViewportPageCount = if (vault == null) 1 else 0,
        ) { page ->
            if (vault != null && page != pager.settledPage) {
                LoadingImage(siblings[page], vault)
                return@HorizontalPager
            }
            ImagePage(
                entry = siblings[page],
                viewModel = viewModel,
                vault = vault,
                page = page,
                isCurrent = page == pager.currentPage && framesOf == null,
                onScaleChanged = { if (page == pager.currentPage) pageScale = it },
                onFrames = { bytes -> if (bytes != null) animated[siblings[page].ref] = bytes else animated -= siblings[page].ref },
                onEditable = { enabled ->
                    if (enabled) editable[siblings[page].ref] = true else editable -= siblings[page].ref
                },
                onTextPicture = { picture ->
                    if (picture != null) textPictures[siblings[page].ref] = picture
                    else textPictures -= siblings[page].ref
                },
                onTap = { barShown = !barShown },
            )
        }
        if (textPage != null) {
            ImageTextViewer(textPage.entry, textPage.picture.bitmap, textPage.picture.detail, viewModel) { readingText = null }
        } else if (framesOf != null) {
            GifFrames(framesOf.name, animated.getValue(framesOf.ref), onBack = { frames = null })
        } else {
            if (current.ref.isVaultEntry && viewModel.isLockbox(current.ref.provider)) {
                AnimatedVisibility(barShown, Modifier.align(Alignment.BottomCenter), enter = fadeIn(), exit = fadeOut()) {
                    LockboxImageTags(current.ref, viewModel, protectedGallery = onDetails != null,
                        settled = settled,
                        onTagSearch = if (onDetails == null) ({ query -> tagSearch = query }) else onTagSearch,
                        onTagsCommitted = { updated -> retagged[updated.ref] = updated })
                }
                tagSearch?.let { query ->
                    LockboxSearchDialog(current.ref.provider, viewModel, initialQuery = query, onReveal = onDismiss) {
                        tagSearch = null
                    }
                }
            }
            AnimatedVisibility(barShown, enter = fadeIn(), exit = fadeOut()) {
                // The bar lies over the picture in either theme, so it is white on a scrim.
                CompositionLocalProvider(LocalContentColor provides Color.White) {
                    Box(Modifier.fillMaxWidth().background(SCRIM)) {
                        ViewerBar(
                            title = current.name,
                            onDismiss = onDismiss,
                            entry = current,
                            viewModel = viewModel,
                            fileActionsEnabled = settled,
                            subtitle = if (onDetails != null || siblings.size > 1) "${pager.currentPage + 1} of ${siblings.size}" else null,
                            subtitleColor = Color.White.copy(alpha = 0.7f),
                            menuItems = { dismiss ->
                                textPictures[current.ref]?.let { picture ->
                                    DropdownMenuItem(text = { Text("Copy text") },
                                        leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) }, onClick = {
                                            dismiss()
                                            readingText = ImageTextPage(current, picture)
                                        })
                                }
                            },
                        ) {
                            if (onDetails != null) IconButton(enabled = settled, onClick = { onDetails(current) }) {
                                Icon(Icons.Outlined.Info, "File details")
                            }
                            if (current.ref in animated) ToolIcon(Icons.Outlined.BurstMode, "Frames", settled) { frames = current }
                            if (current.ref in editable) ToolIcon(Icons.Outlined.Edit, "Edit photo", settled) { editing = current }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SystemBars(shown: Boolean) {
    val view = LocalView.current
    val window = remember(view) { (view.parent as? DialogWindowProvider)?.window ?: (view.context as? Activity)?.window }
    val bars = remember(window, view) { window?.let { WindowCompat.getInsetsController(it, view) } }
    SideEffect {
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (shown) bars?.show(WindowInsetsCompat.Type.systemBars()) else bars?.hide(WindowInsetsCompat.Type.systemBars())
    }
    DisposableEffect(bars) { onDispose { bars?.show(WindowInsetsCompat.Type.systemBars()) } }
}

@Composable
private fun ImagePage(
    entry: Entry,
    viewModel: BrowserViewModel,
    vault: VaultImagePreloader?,
    page: Int,
    isCurrent: Boolean,
    onScaleChanged: (Float) -> Unit,
    onFrames: (ByteArray?) -> Unit,
    onEditable: (Boolean) -> Unit,
    onTextPicture: (ImageTextPicture?) -> Unit,
    onTap: () -> Unit,
) {
    val svg = isSvg(entry)
    val photo = !svg && isEditablePhoto(entry)
    val stagedPhoto = photo && !entry.ref.isVaultEntry && (entry.size?.let { it > MAX_PHOTO_BYTES } ?: isJpegOrPng(entry))
    val photoPreviewPixels = (Runtime.getRuntime().maxMemory() / 32).coerceIn(1, 12_000_000L)
    var image by remember(entry.ref) { mutableStateOf<Painter?>(null) }
    var animation by remember(entry.ref) { mutableStateOf<Drawable?>(null) }
    var failure by remember(entry.ref) { mutableStateOf<String?>(null) }

    DisposableEffect(animation, isCurrent) {
        val moving = animation as? Animatable
        if (moving != null) { if (isCurrent) moving.start() else moving.stop() }
        onDispose { moving?.stop() }
    }
    DisposableEffect(image) {
        val painter = image as? DrawablePainter
        onDispose { painter?.dispose() }
    }
    DisposableEffect(entry.ref) { onDispose { onFrames(null); onEditable(false); onTextPicture(null) } }

    LaunchedEffect(entry.ref, stagedPhoto && isCurrent) {
        if (stagedPhoto) {
            if (!isCurrent || image != null || failure != null) return@LaunchedEffect
            var input: ViewerInput? = null
            try {
                val openedFile = viewModel.files.photoInput(entry)
                input = openedFile
                val file = openedFile.file
                val preview = withContext(Dispatchers.IO) { openPhotoSource(file, photoPreviewPixels).use { it.preview.asImageBitmap() } }
                image = BitmapPainter(preview)
                onTextPicture(ImageTextPicture(preview.asAndroidBitmap()))
                onEditable(true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                failure = error.message ?: "This image could not be decoded"
            } catch (_: OutOfMemoryError) {
                failure = "This image is too large to preview"
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { input?.close() }
            }
            return@LaunchedEffect
        }
        var detail: PhotoSource? = null
        var vaultBytes: ByteArray? = null
        var hasFrames = false
        // A cancelled network read may still be finishing on the IO dispatcher.
        vault?.foreground?.lock()
        try {
            val cached = vault?.select(page)
            if (cached != null) {
                detail = cached.takeIf { it.holdsEncodedBytes }
                image = BitmapPainter(cached.preview.asImageBitmap())
                onTextPicture(ImageTextPicture(cached.preview, detail))
                onEditable(true)
            } else viewModel.files.readBytes(entry, limit = if (svg) MAX_SVG_BYTES.toLong() else MAX_PHOTO_BYTES,
                budgetNetwork = svg).fold(
                onSuccess = { bytes ->
                    if (entry.ref.isVaultEntry) vaultBytes = bytes
                    if (svg) {
                        val decoded = withContext(Dispatchers.Default) {
                            try {
                                SvgPreview.decode(bytes, checkActive = { ensureActive() }).asImageBitmap()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                ensureActive()
                                null
                            } catch (_: LinkageError) {
                                ensureActive()
                                null
                            }
                        }
                        if (decoded == null) failure = "This image could not be decoded"
                        else {
                            image = BitmapPainter(decoded)
                            onTextPicture(ImageTextPicture(decoded.asAndroidBitmap()))
                        }
                        return@fold
                    }
                    // Animated decode first: a still decode of a GIF yields only its first frame.
                    val gif = Gif.isGif(bytes)
                    val stillPhoto = photo && !gif && !isAnimatedWebp(bytes)
                    val moving = if (stillPhoto) null else withContext(Dispatchers.Default) { decodeAnimated(bytes) }
                    if (moving != null) {
                        animation = moving
                        image = DrawablePainter(moving)
                    } else {
                        val decoded = withContext(Dispatchers.Default) {
                            if (stillPhoto) {
                                try {
                                    val retain = bytes.size <= (Runtime.getRuntime().maxMemory() / 32).coerceAtMost(16L * 1024 * 1024)
                                    val source = openPhotoSource(bytes, photoPreviewPixels, retainDetail = retain)
                                    if (source.holdsEncodedBytes) detail = source
                                    source.preview.asImageBitmap()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    ensureActive()
                                    null
                                } catch (_: OutOfMemoryError) {
                                    ensureActive()
                                    null
                                }
                            } else decodeOriented(bytes)
                        }
                        if (decoded == null) failure = "This image could not be decoded"
                        else {
                            image = BitmapPainter(decoded)
                            onTextPicture(ImageTextPicture(decoded.asAndroidBitmap(), detail))
                            onEditable(stillPhoto)
                        }
                    }
                    val frames = if (gif) withContext(Dispatchers.Default) {
                        runCatching { Gif.frameCount(bytes) }.getOrDefault(0)
                    } else 0
                    if (frames > 1) {
                        hasFrames = true
                        onFrames(bytes)
                    }
                },
                onFailure = { failure = it.message ?: "This image could not be read" },
            )
            if (entry.ref.isVaultEntry) {
                if (detail == null && animation == null && !hasFrames) {
                    withContext(Dispatchers.Default) { vaultBytes?.fill(0) }
                    vaultBytes = null
                }
                if (image != null) {
                    val active = (image as? BitmapPainter)?.intrinsicSize
                    val bytes = if (active == null) (vaultBytes?.size ?: 0).toLong()
                        else active.width.toLong() * active.height.toLong() * 4L
                    vault?.afterDisplay(bytes, photoPreviewPixels)
                }
                viewModel.awaitViewerClose(entry.ref)
                (animation as? Animatable)?.stop()
                image = null
                animation = null
                onFrames(null)
                onEditable(false)
                onTextPicture(null)
            } else if (detail != null) awaitCancellation()
        } catch (_: OutOfMemoryError) {
            ensureActive()
            failure = "This image is too large to preview"
        } finally {
            try {
                withContext(NonCancellable + Dispatchers.IO) {
                    try { detail?.close() } finally { vaultBytes?.fill(0) }
                }
            } finally { vault?.foreground?.unlock() }
        }
    }

    val tapped by rememberUpdatedState(onTap)
    // A picture takes its own taps. One still loading, or refused, has nothing else to bring the bar back.
    val background = if (svg) Color(0xff808080) else Color.Black
    Box(Modifier.fillMaxSize().background(background).pointerInput(Unit) { detectTapGestures(onTap = { tapped() }) }) {
        image?.let { ZoomableImage(it, entry.name, entry.ref, resting = !isCurrent, onScaleChanged = onScaleChanged, onTap = onTap) }
        if (image == null && failure == null) LoadingImage(entry, vault)
        failure?.let {
            Text(it, Modifier.align(Alignment.Center).padding(24.dp), color = Color.White)
        }
    }
}

@Composable
private fun LoadingImage(entry: Entry, vault: VaultImagePreloader?) {
    // The settled page can still be waiting for the previous photo to release the foreground lock.
    val preview = vault?.previewFor(entry.ref)
    if (preview != null) {
        Image(preview.asImageBitmap(), entry.name, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
    } else {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = Color.White)
        }
    }
}

/**
 * [picture] fitted to the space, with pinch, drag and double-tap zoom. A fitted image leaves one-finger
 * drags to whatever pages it. [subject] is what the zoom belongs to; [resting] puts it back to fitted.
 */
@Composable
internal fun ZoomableImage(
    picture: Painter,
    description: String?,
    subject: Any?,
    modifier: Modifier = Modifier,
    resting: Boolean = false,
    onScaleChanged: (Float) -> Unit = {},
    detail: ZoomImageDetail? = null,
    panWithOneFinger: Boolean = true,
    showZoomControls: Boolean = false,
    imageBackground: Brush? = null,
    overlay: (@Composable (ZoomImageViewport) -> Unit)? = null,
    onTap: () -> Unit = {},
) {
    val tapped by rememberUpdatedState(onTap)
    val reportScale by rememberUpdatedState(onScaleChanged)
    var scale by remember(subject) { mutableFloatStateOf(1f) }
    var offset by remember(subject) { mutableStateOf(Offset.Zero) }
    var container by remember { mutableStateOf(IntSize.Zero) }

    LaunchedEffect(resting) { if (resting) { scale = 1f; offset = Offset.Zero; onScaleChanged(1f) } }

    val dimensions = detail?.size
    val intrinsic = dimensions?.let { Size(it.width.toFloat(), it.height.toFloat()) } ?: picture.intrinsicSize
    val fitted = remember(intrinsic, container) {
        val size = intrinsic
        if (size == Size.Unspecified || size.width <= 0f || size.height <= 0f ||
            container.width == 0 || container.height == 0
        ) {
            Size.Zero
        } else {
            val ratio = minOf(container.width / size.width, container.height / size.height)
            Size(size.width * ratio, size.height * ratio)
        }
    }
    val nativeScale = if (dimensions == null || fitted.width == 0f) 1f else dimensions.width / fitted.width
    val minScale = if (showZoomControls) minOf(1f, nativeScale) else 1f
    val maxScale = maxOf(12f, nativeScale * 2f)

    fun bounded(value: Offset, atScale: Float): Offset {
        val slackX = ((fitted.width * atScale) - container.width).coerceAtLeast(0f) / 2f
        val slackY = ((fitted.height * atScale) - container.height).coerceAtLeast(0f) / 2f
        return Offset(value.x.coerceIn(-slackX, slackX), value.y.coerceIn(-slackY, slackY))
    }

    var previousNativeScale by remember(subject) { mutableFloatStateOf(0f) }
    LaunchedEffect(nativeScale, showZoomControls) {
        if (showZoomControls && previousNativeScale > 0f && scale != 1f) {
            val resized = (scale * nativeScale / previousNativeScale).coerceIn(minScale, maxScale)
            offset = bounded(offset * (resized / scale), resized)
            scale = resized
        }
        previousNativeScale = nativeScale
    }

    val measureViewport = Modifier.onSizeChanged { container = it }
    val gestures = Modifier.pointerInput(subject, fitted, panWithOneFinger, minScale, maxScale) {
        awaitEachGesture {
            // Intercept pinches before a crop handle consumes their movement.
            val pass = if (panWithOneFinger) PointerEventPass.Main else PointerEventPass.Initial
            awaitFirstDown(requireUnconsumed = false, pass = pass)
            var claimed = false
            var travelled = 0f
            while (true) {
                val event = awaitPointerEvent(pass)
                val pressed = event.changes.count { it.pressed }
                if (pressed == 0) break
                val pinching = pressed >= 2
                if (!pinching && !panWithOneFinger) {
                    if (claimed) event.changes.forEach { if (it.positionChanged()) it.consume() }
                    continue
                }
                if (!pinching && scale <= FITTED && !claimed) continue
                val zoom = event.calculateZoom()
                val pan = event.calculatePan()
                val centroid = event.calculateCentroid(useCurrent = false)
                if (!claimed && !pinching) {
                    travelled += pan.getDistance()
                    if (travelled < viewConfiguration.touchSlop) continue
                }
                claimed = true
                val next = (scale * zoom).coerceIn(minScale, maxScale)
                offset = if (next != scale) {
                    // Keep the image point under the pinch centroid stationary.
                    val focus = centroid - Offset(container.width / 2f, container.height / 2f)
                    val ratio = next / scale
                    bounded(offset * ratio + focus * (1f - ratio) + pan, next)
                } else {
                    bounded(offset + pan, next)
                }
                scale = next
                if (scale <= FITTED) offset = Offset.Zero
                event.changes.forEach { if (it.positionChanged()) it.consume() }
            }
            // Changing the pager's input modifiers mid-pinch cancels the active pointer sequence.
            if (claimed) reportScale(scale)
        }
    }
    val taps = Modifier.pointerInput(subject, fitted, nativeScale) {
        detectTapGestures(
            onTap = { tapped() },
            onDoubleTap = { position ->
                if (scale > FITTED) {
                    scale = 1f
                    offset = Offset.Zero
                } else {
                    val focus = position - Offset(container.width / 2f, container.height / 2f)
                    scale = maxOf(3f, nativeScale)
                    offset = bounded(focus * (1f - scale), scale)
                }
                reportScale(scale)
            },
        )
    }
    if (detail != null || overlay != null || imageBackground != null) {
        val actualSize = dimensions?.takeIf { showZoomControls && fitted.width > 0f && scale == nativeScale }
        val width = actualSize?.width?.toFloat() ?: fitted.width * scale
        val height = actualSize?.height?.toFloat() ?: fitted.height * scale
        val translation = bounded(offset, scale)
        val origin = Offset((container.width - width) / 2f + translation.x, (container.height - height) / 2f + translation.y)
        val aligned = if (actualSize != null) Offset(origin.x.roundToInt().toFloat(), origin.y.roundToInt().toFloat()) else origin
        val viewport = ZoomImageViewport(Rect(aligned, Size(width, height)), container)
        Box(modifier.fillMaxSize().clipToBounds().then(measureViewport).then(gestures).then(taps)) {
            ZoomImageSurface(picture, description, detail, viewport, imageBackground)
            overlay?.invoke(viewport)
            if (showZoomControls && dimensions != null && fitted.width > 0f) {
                Surface(Modifier.align(Alignment.BottomEnd).padding(8.dp), shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh, tonalElevation = 2.dp) {
                    Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${(100f * scale / nativeScale).roundToInt().coerceAtLeast(1)}%",
                            Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.labelMedium)
                        TextButton(enabled = scale != 1f, onClick = {
                            scale = 1f
                            offset = Offset.Zero
                            reportScale(scale)
                        }) { Text("Fit") }
                        TextButton(enabled = scale != nativeScale, onClick = {
                            offset = bounded(offset * (nativeScale / scale), nativeScale)
                            scale = nativeScale
                            reportScale(scale)
                        }) { Text("1:1") }
                    }
                }
            }
        }
    } else {
        Image(picture, description, modifier.fillMaxSize().then(measureViewport).then(gestures)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
            }.then(taps), contentScale = ContentScale.Fit)
    }
}

private const val PREVIEW_SAMPLE_TARGET = 3000

private fun sampleSize(width: Int, height: Int, target: Int = PREVIEW_SAMPLE_TARGET): Int {
    var sample = 1
    while (maxOf(width, height) / (sample * 2) >= target) sample *= 2
    return sample
}

/** ImageDecoder (API 28+) applies EXIF orientation itself; the BitmapFactory path applies it by hand. */
internal fun decodeOriented(bytes: ByteArray, target: Int = PREVIEW_SAMPLE_TARGET): ImageBitmap? = runCatching {
    if (Build.VERSION.SDK_INT >= 28) {
        val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
        return@runCatching ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.setTargetSampleSize(sampleSize(info.size.width, info.size.height, target))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = false
        }.asImageBitmap()
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
        BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, target) })
        ?: return@runCatching null
    val degrees = runCatching {
        when (ExifInterface(ByteArrayInputStream(bytes))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
    }.getOrDefault(0f)
    if (degrees == 0f) decoded.asImageBitmap()
    else Bitmap.createBitmap(
        decoded, 0, 0, decoded.width, decoded.height,
        Matrix().apply { postRotate(degrees) }, true,
    ).asImageBitmap()
}.getOrNull()

/** Null unless the platform can animate it: GIF and animated WebP, on API 28+. */
internal fun decodeAnimated(bytes: ByteArray): Drawable? = runCatching {
    if (Build.VERSION.SDK_INT < 28) return@runCatching null
    val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
    ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
        decoder.setTargetSampleSize(sampleSize(info.size.width, info.size.height))
    } as? AnimatedImageDrawable
}.getOrNull()

/**
 * An AnimatedImageDrawable requests each new frame through [Drawable.Callback]; without one it
 * stays on its first frame. The callback here turns those requests into Compose invalidations.
 */
private class DrawablePainter(private val drawable: Drawable) : Painter() {
    private var repaint by mutableIntStateOf(0)
    private val handler = Handler(Looper.getMainLooper())

    init {
        drawable.callback = object : Drawable.Callback {
            override fun invalidateDrawable(who: Drawable) { repaint++ }
            override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) {
                handler.postAtTime(what, who, `when`)
            }
            override fun unscheduleDrawable(who: Drawable, what: Runnable) {
                handler.removeCallbacks(what, who)
            }
        }
    }

    override val intrinsicSize: Size
        get() = if (drawable.intrinsicWidth <= 0 || drawable.intrinsicHeight <= 0) Size.Unspecified
        else Size(drawable.intrinsicWidth.toFloat(), drawable.intrinsicHeight.toFloat())

    fun dispose() {
        drawable.callback = null
        handler.removeCallbacksAndMessages(drawable)
    }

    override fun DrawScope.onDraw() {
        drawIntoCanvas { canvas ->
            // Reading the state makes this draw re-run when the callback bumps it.
            repaint
            drawable.setBounds(0, 0, size.width.roundToInt(), size.height.roundToInt())
            drawable.draw(canvas.nativeCanvas)
        }
    }
}
