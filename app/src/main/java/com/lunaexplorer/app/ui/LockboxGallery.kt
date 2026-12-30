package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.lunaexplorer.app.model.ViewerKind
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal fun isLockboxImage(entry: Entry) = entry.ref.isVaultEntry && viewerFor(entry) == ViewerKind.IMAGE

// A replacement result set must drop both the old pager and its preloader. Never
// hash the paths or compare an entire list of matches on the composition thread.
private class GallerySource(private val files: List<Pair<String, Entry>>) {
    override fun equals(other: Any?) = other is GallerySource && files === other.files
    override fun hashCode() = System.identityHashCode(files)
}

private class GalleryPages(val images: List<Entry>, val start: Int)

// Editing tags replaces the result set. Keep the settled image only if it still matches.
internal class LockboxGalleryState(val initial: Entry) {
    var settled: NodeRef? = null
}

@Composable
internal fun LockboxGallery(
    state: LockboxGalleryState,
    files: List<Pair<String, Entry>>,
    viewModel: BrowserViewModel,
    onTagSearch: (String) -> Unit,
    onDetails: (Entry) -> Unit,
    dismiss: () -> Unit,
) {
    val entry = state.initial
    val id = entry.ref.provider
    val close by rememberUpdatedState(dismiss)
    LockboxTagScreen(id, viewModel, dismiss) {
        key(state, GallerySource(files)) {
            var pages by remember { mutableStateOf<GalleryPages?>(null) }
            LaunchedEffect(Unit) {
                if (!viewModel.isLockbox(id)) {
                    close()
                    return@LaunchedEffect
                }
                val settled = state.settled
                val selected = withContext(Dispatchers.Default) {
                    val images = ArrayList<Entry>()
                    var start = -1
                    for ((_, match) in files) {
                        ensureActive()
                        if (match.ref.provider != id || !isLockboxImage(match)) continue
                        if (match.ref == (settled ?: entry.ref) && (settled != null || match.version == entry.version))
                            start = images.size
                        images.add(match)
                    }
                    if (start < 0) null else GalleryPages(images, start)
                }
                ensureActive()
                if (selected == null || !viewModel.isLockbox(id)) close() else pages = selected
            }
            val loaded = pages
            if (loaded == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            } else {
                ImageGallery(loaded.images, loaded.start, viewModel, dismiss, onSettled = { state.settled = it.ref },
                    onTagSearch = onTagSearch) { current ->
                    if (viewModel.isLockbox(id)) onDetails(current)
                }
            }
        }
    }
}
