@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lunaexplorer.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.OpenCandidate
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.isVaultEntry
import com.lunaexplorer.app.model.*

@Composable
fun OpenSheet(
    entry: Entry,
    viewModel: BrowserViewModel,
    onInternal: (ViewerKind) -> Unit,
    onExternal: (OpenCandidate, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var declared by rememberSaveable(entry.ref) { mutableStateOf(entry.mimeType) }
    var always by rememberSaveable(entry.ref) { mutableStateOf(false) }
    var typePicker by rememberSaveable(entry.ref) { mutableStateOf(false) }
    var allViewers by rememberSaveable(entry.ref) { mutableStateOf(false) }
    var allApps by rememberSaveable(entry.ref) { mutableStateOf(false) }
    var candidates by remember(entry.ref) { mutableStateOf<List<OpenCandidate>?>(null) }
    var icons by remember(entry.ref) { mutableStateOf<Map<String, ImageBitmap>>(emptyMap()) }

    LaunchedEffect(entry.ref, declared) {
        candidates = null
        val found = viewModel.openWith.candidates(entry, declared)
        candidates = found
        icons = viewModel.openWith.icons(found).mapValues { it.value.asImageBitmap() }
    }

    fun saveDefault(target: String, label: String) {
        if (always) viewModel.openWith.remember(entry, target, declared, label)
    }

    OpenChooserSheet(onDismiss) {
        CompositionLocalProvider(LocalOverscrollFactory provides null) {
            Column(Modifier.fastVerticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                ScrollingText(entry.name, Modifier.padding(horizontal = 20.dp),
                    style = MaterialTheme.typography.titleMedium)
                Row(Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(declared, style = MaterialTheme.typography.bodySmall,
                        color = if (declared == entry.mimeType) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.primary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    TextButton(onClick = { typePicker = !typePicker }) {
                        Text(if (typePicker) "Done" else "Open as")
                    }
                }

                if (typePicker) {
                    FlowRow(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (declared != entry.mimeType) {
                            FilterChip(selected = false, onClick = { declared = entry.mimeType },
                                label = { Text("Actual") })
                        }
                        OPEN_AS_TYPES.forEach { (type, label) ->
                            FilterChip(selected = declared == type, onClick = { declared = type },
                                label = { Text(label) })
                        }
                    }
                }

                HorizontalDivider(Modifier.padding(vertical = 8.dp))

                val all = internalTargets(entry, LocalArchives.current)
                val declaredEntry = entry.copy(mimeType = declared)
                val suited = all.filter { it.matches(declaredEntry) }
                val recommended = recommendedViewer(entry, declaredEntry)
                // The hex viewer suits every file, so it alone does not make a file one Luna has a viewer for.
                val specific = suited.any { it.kind != ViewerKind.HEX }
                val shown = if (allViewers || !specific) all else suited
                val ordered = if (recommended == ViewerKind.JSON) shown.sortedBy { it.kind != recommended } else shown
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("IN LUNA", Modifier.weight(1f),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    if (shown.size < all.size || allViewers) {
                        TextButton(onClick = { allViewers = !allViewers }) {
                            Text(if (allViewers) "Fewer" else "All viewers")
                        }
                    }
                }
                ordered.forEach { target ->
                    OpenRow(
                        icon = target.icon,
                        title = target.title,
                        detail = target.detail,
                        highlight = recommended == target.kind,
                    ) {
                        saveDefault(target.key, target.title)
                        onInternal(target.kind)
                    }
                }

                if (!entry.ref.isVaultEntry) {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    Text("APPS", Modifier.padding(horizontal = 20.dp),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)

                    val apps = candidates
                    when {
                        apps == null -> Row(
                            Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(10.dp))
                            Text("Looking", style = MaterialTheme.typography.bodySmall)
                        }
                        apps.isEmpty() -> Text(
                            "No installed app handles $declared.",
                            Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        else -> {
                            val shownApps = if (allApps || apps.size <= 4) apps else apps.take(3)
                            shownApps.forEach { candidate ->
                                OpenRow(
                                    bitmap = icons[candidate.component],
                                    icon = Icons.Outlined.Android,
                                    title = candidate.label,
                                    detail = candidate.packageName,
                                    highlight = false,
                                ) {
                                    saveDefault(candidate.component, candidate.label)
                                    onExternal(candidate, declared)
                                }
                            }
                            if (apps.size > 4) {
                                TextButton(onClick = { allApps = !allApps }, modifier = Modifier.padding(horizontal = 12.dp)) {
                                    Text(if (allApps) "Fewer" else "All ${apps.size} apps")
                                }
                            }
                        }
                    }
                }
                if (!entry.ref.isVaultEntry) {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    Row(
                        Modifier.fillMaxWidth().clickable { always = !always }
                            .padding(horizontal = 20.dp, vertical = 4.dp).heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = always, onCheckedChange = { always = it })
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Always for ${defaultScope(entry)}", style = MaterialTheme.typography.bodyMedium)
                            Text("Reset in Settings", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

private fun defaultScope(entry: Entry): String {
    val extension = entry.name.substringAfterLast('.', "").lowercase()
    return if (extension.isNotEmpty()) ".$extension files" else entry.mimeType
}

@Composable
private fun OpenRow(
    icon: ImageVector,
    title: String,
    detail: String,
    highlight: Boolean,
    bitmap: ImageBitmap? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick)
            .heightIn(min = 56.dp).padding(horizontal = 20.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (bitmap != null) {
            Image(bitmap, null, Modifier.size(28.dp))
        } else {
            Icon(icon, null, Modifier.size(24.dp),
                tint = if (highlight) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (detail.isNotEmpty()) {
                Text(detail, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (highlight) {
            Icon(Icons.AutoMirrored.Outlined.OpenInNew, null, Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.primary)
        }
    }
}

private val OPEN_AS_TYPES = listOf(
    "text/plain" to "Text",
    "text/html" to "Web page",
    "text/markdown" to "Markdown",
    "application/rtf" to "RTF",
    "application/json" to "JSON",
    "application/xml" to "XML",
    "image/*" to "Image",
    "image/jpeg" to "JPEG image",
    "image/png" to "PNG image",
    "audio/*" to "Audio",
    "video/*" to "Video",
    "application/pdf" to "PDF",
    "application/zip" to "Zip archive",
    "application/vnd.android.package-archive" to "App installer",
    "application/epub+zip" to "EPUB book",
    "application/octet-stream" to "Raw data",
    "*/*" to "Anything",
)
