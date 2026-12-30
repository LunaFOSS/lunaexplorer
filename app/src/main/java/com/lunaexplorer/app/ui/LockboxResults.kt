package com.lunaexplorer.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.model.ThumbnailContext
import com.lunaexplorer.core.Entry

@Composable
internal fun LockboxResults(
    files: List<Pair<String, Entry>>,
    grid: Boolean,
    viewModel: BrowserViewModel,
    modifier: Modifier,
    selection: LockboxSelection?,
    onSelect: (Int) -> Unit,
    onOpen: (Entry) -> Unit,
    onReveal: (Entry) -> Unit,
    onInspect: (Entry) -> Unit,
) {
    val id = files.firstOrNull()?.second?.ref?.provider ?: return
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    if (id !in unlocked || !viewModel.isLockbox(id)) return

    fun reveal(entry: Entry) { if (viewModel.isLockbox(id)) onReveal(entry) }
    fun inspect(entry: Entry) { if (viewModel.isLockbox(id)) onInspect(entry) }
    fun Modifier.actions(index: Int, action: String, open: () -> Unit): Modifier {
        if (selection?.active == true) return toggleable(selection.selected(index), role = Role.Checkbox) { onSelect(index) }
        return combinedClickable(onClickLabel = action, role = Role.Button, onClick = open,
            onLongClickLabel = if (selection == null) null else "Select file",
            onLongClick = if (selection == null) null else { { onSelect(index) } })
    }

    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    // Only opaque, per-mount identifiers may become lazy item keys.
    val key = { index: Int -> files[index].second.ref.key }
    if (grid) {
        FastLazyVerticalGrid(GridCells.Adaptive(120.dp), modifier.fillMaxWidth(), state = gridState,
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(files.size, key = key) { index ->
                val entry = files[index].second
                if (entry.ref.provider == id) {
                    val checked = selection?.selected(index) == true
                    Surface(shape = RoundedCornerShape(10.dp), color = if (checked) MaterialTheme.colorScheme.secondaryContainer
                        else MaterialTheme.colorScheme.surfaceContainerLow) {
                        Column(Modifier.actions(index, "Open file") {
                            if (viewModel.isLockbox(id)) onOpen(entry)
                        }.padding(6.dp)) {
                            LockboxArtwork(entry, Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(7.dp)),
                                size = 108.dp, context = ThumbnailContext.LOCKBOX_GALLERY, networkReads = true)
                            Text(entry.name, Modifier.padding(start = 4.dp, top = 6.dp, end = 4.dp),
                                style = MaterialTheme.typography.bodyMedium, minLines = 2, maxLines = 2,
                                overflow = TextOverflow.Ellipsis)
                            Text(formatBytes(entry.size), Modifier.padding(start = 4.dp),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (selection?.active == true) Checkbox(checked, null, Modifier.align(Alignment.End).size(48.dp))
                            else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                IconButton(onClick = { inspect(entry) }) {
                                    Icon(Icons.Outlined.Info, "File details", Modifier.size(21.dp))
                                }
                                IconButton(onClick = { reveal(entry) }) {
                                    Icon(Icons.Outlined.FolderOpen, "Go to location", Modifier.size(21.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    } else {
        FastLazyColumn(modifier.fillMaxWidth(), state = listState, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
            items(files.size, key = key) { index ->
                val (path, entry) = files[index]
                if (entry.ref.provider == id) {
                    Row(Modifier.fillMaxWidth().actions(index, "Go to location") { reveal(entry) }
                        .padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        // Listing tag matches alone must not tell the server which files matched.
                        LockboxArtwork(entry, Modifier.size(40.dp).clip(RoundedCornerShape(5.dp)),
                            size = 40.dp, context = ThumbnailContext.LOCKBOX_LIST, networkReads = false)
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 10.dp)) {
                            Text(path, style = MaterialTheme.typography.bodyLarge)
                            val detail = entry.modified?.let { "${formatBytes(entry.size)} · ${formatDate(it)}" } ?: formatBytes(entry.size)
                            Text(detail, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (selection?.active == true) Checkbox(selection.selected(index), null, Modifier.size(48.dp))
                        else IconButton(onClick = { inspect(entry) }) {
                            Icon(Icons.Outlined.Info, "File details", Modifier.size(21.dp))
                        }
                    }
                    HorizontalDivider(Modifier.padding(start = 56.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .35f))
                }
            }
        }
    }
}

@Composable
internal fun LockboxPreview(entry: Entry, viewModel: BrowserViewModel, modifier: Modifier) {
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    if (entry.ref.provider !in unlocked || !viewModel.isLockbox(entry.ref.provider)) return
    LockboxArtwork(entry, modifier, size = 216.dp, context = ThumbnailContext.LOCKBOX_PREVIEW,
        networkReads = true, scale = ContentScale.Fit)
}

@Composable
private fun LockboxArtwork(entry: Entry, modifier: Modifier, size: Dp, context: ThumbnailContext, networkReads: Boolean,
    scale: ContentScale = ContentScale.Crop) {
    val pixels = with(LocalDensity.current) { size.roundToPx() }
    val thumbnail = rememberThumbnail(entry, pixels, context, networkReads = networkReads)
    Box(modifier, contentAlignment = Alignment.Center) {
        if (thumbnail != null) {
            Image(thumbnail, null, Modifier.fillMaxSize(), contentScale = scale)
        } else {
            val kind = fileKind(entry)
            KindIcon(kind.icon, kind.hue, null, plainSize = minOf(size, 38.dp), badgeSize = minOf(size, 56.dp),
                plainTint = fileColor(entry), label = badgeLabel(entry, kind)?.takeIf { it.length in 1..4 },
                fill = badgeFill(entry, kind))
        }
    }
}
