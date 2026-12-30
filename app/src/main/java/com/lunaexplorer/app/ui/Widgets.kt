@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lunaexplorer.app.ui

import android.content.ClipData
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Article
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import com.lunaexplorer.app.model.formatByteCount
import com.lunaexplorer.app.model.ThumbnailContext
import com.lunaexplorer.app.model.on
import com.lunaexplorer.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

@Composable
internal fun rememberThumbnail(entry: Entry, targetPx: Int, context: ThumbnailContext,
    folders: Boolean = false, networkReads: Boolean = true): ImageBitmap? {
    val loader = LocalThumbnails.current
    val limits = LocalNetworkThumbnails.current
    val network = remember(loader, entry.ref) { loader?.networkOf(entry.ref) }
    val vault = entry.ref.isVaultEntry
    val sizePx = context.pixels(LocalThumbnailPercentages.current, targetPx, vault, network != null)
    val vaultLimit = LocalVaultThumbnailLimits.current[entry.ref.provider] ?: 0L
    val limit = when {
        network == null -> Long.MAX_VALUE
        vault -> minOf(vaultLimit, limits[network]?.bytes ?: Long.MAX_VALUE)
        else -> limits.on(network).bytes
    }
    val unlocked = LocalUnlockedVaults.current.takeIf { vault }
    val accessible = !vault || LocalVaultThumbnailsVisible.current &&
        (unlocked == null || entry.ref.provider in unlocked.collectAsState().value)
    val version = entry.version
    // Folder previews are only loaded when the caller asks; they need a tile-sized slot to be legible.
    val supported = accessible && loader != null && (folders || !entry.directory) && loader.supports(entry, limit, vaultLimit)
    // Not keyed by sizePx: a UI zoom step changes it, and the old bitmap stays up until the new one is ready.
    var bitmap by remember(entry.ref, entry.modified, entry.size, version, supported, vaultLimit, limit) {
        mutableStateOf(if (supported) loader?.cached(entry, sizePx, limit, vaultLimit)?.asImageBitmap() else null)
    }
    var shownPx by remember(entry.ref, entry.modified, entry.size, version, supported) { mutableIntStateOf(sizePx) }
    LaunchedEffect(entry.ref, entry.modified, entry.size, version, sizePx, supported, limit, vaultLimit, unlocked, networkReads) {
        if (!supported) return@LaunchedEffect
        if (!networkReads && network != null) {
            bitmap = loader?.cached(entry, sizePx, limit, vaultLimit)?.asImageBitmap()
            shownPx = sizePx
        } else if ((bitmap == null || shownPx != sizePx) && (unlocked == null || entry.ref.provider in unlocked.value)) {
            val loaded = loader?.load(entry, sizePx, limit, vaultLimit)
            if (loaded != null && (unlocked == null || entry.ref.provider in unlocked.value)) {
                bitmap = loaded.asImageBitmap()
                shownPx = sizePx
            }
        }
    }
    return bitmap
}

/** LRU of rendered app icons. Misses are cached as null so each name is looked up once. */
private val appIcons = object : LinkedHashMap<String, ImageBitmap?>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: Map.Entry<String, ImageBitmap?>) = size > 300
}

private val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")

private fun looksLikePackage(name: String): Boolean = name.length in 3..255 && PACKAGE_NAME.matches(name)

internal fun cachedAppIcon(packageName: String): ImageBitmap? = synchronized(appIcons) { appIcons[packageName] }

internal fun appIcon(context: Context, packageName: String): ImageBitmap? {
    synchronized(appIcons) { if (appIcons.containsKey(packageName)) return appIcons[packageName] }
    val rendered = runCatching {
        val drawable = context.packageManager.getApplicationIcon(packageName)
        val pixels = 128
        val bitmap = Bitmap.createBitmap(pixels, pixels, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, pixels, pixels)
        drawable.draw(Canvas(bitmap))
        bitmap.asImageBitmap()
    }.getOrNull()
    synchronized(appIcons) { appIcons[packageName] = rendered }
    return rendered
}

@Composable
internal fun rememberAppIcon(entry: Entry): ImageBitmap? {
    val wanted = entry.directory && !entry.ref.isVaultEntry && looksLikePackage(entry.name)
    val context = LocalContext.current
    var icon by remember(entry.name, wanted) {
        mutableStateOf(if (wanted) cachedAppIcon(entry.name) else null)
    }
    LaunchedEffect(entry.name, wanted) {
        if (wanted && icon == null) icon = withContext(Dispatchers.IO) { appIcon(context, entry.name) }
    }
    return icon
}

@Composable
internal fun ToolIcon(icon: ImageVector, description: String, enabled: Boolean = true, onClick: () -> Unit) {
    TooltipBox(positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(description) } }, state = rememberTooltipState()) {
        IconButton(onClick = onClick, enabled = enabled) {
            Icon(icon, contentDescription = description, modifier = Modifier.size(21.dp))
        }
    }
}

internal typealias FileKind = com.lunaexplorer.core.FileKind

internal fun fileKind(entry: Entry): FileKind = entry.fileKind

internal val FileKind.icon: ImageVector
    get() = when (this) {
        FileKind.FOLDER -> Icons.Outlined.Folder
        FileKind.IMAGE -> Icons.Outlined.Image
        FileKind.VIDEO -> Icons.Outlined.Movie
        FileKind.AUDIO -> Icons.Outlined.AudioFile
        FileKind.PDF -> Icons.Outlined.PictureAsPdf
        FileKind.WORD -> Icons.AutoMirrored.Outlined.Article
        FileKind.SHEET -> Icons.Outlined.TableChart
        FileKind.SLIDES -> Icons.Outlined.Slideshow
        FileKind.EBOOK -> Icons.AutoMirrored.Outlined.MenuBook
        FileKind.CODE -> Icons.Outlined.Code
        FileKind.DATA -> Icons.Outlined.DataObject
        FileKind.SHELL -> Icons.Outlined.Terminal
        FileKind.DATABASE -> Icons.Outlined.Storage
        FileKind.FONT -> Icons.Outlined.FontDownload
        FileKind.SUBTITLE -> Icons.Outlined.Subtitles
        FileKind.CERTIFICATE -> Icons.Outlined.Key
        FileKind.VAULT -> Icons.Outlined.Lock
        FileKind.DISK -> Icons.Outlined.Album
        FileKind.PACKAGE -> Icons.Outlined.Android
        FileKind.LINK -> Icons.Outlined.Link
        FileKind.ARCHIVE -> Icons.Outlined.FolderZip
        FileKind.TEXT -> Icons.Outlined.Description
        FileKind.OTHER -> Icons.AutoMirrored.Outlined.InsertDriveFile
    }

internal val FileKind.hue: Hue
    get() = when (this) {
        FileKind.FOLDER -> Hue.FOLDER
        FileKind.IMAGE -> Hue.IMAGE
        FileKind.VIDEO -> Hue.VIDEO
        FileKind.AUDIO -> Hue.AUDIO
        FileKind.PDF -> Hue.PDF
        FileKind.WORD -> Hue.WORD
        FileKind.SHEET -> Hue.SHEET
        FileKind.SLIDES -> Hue.SLIDES
        FileKind.EBOOK -> Hue.EBOOK
        FileKind.CODE -> Hue.CODE
        FileKind.DATA -> Hue.DATA
        FileKind.SHELL -> Hue.SHELL
        FileKind.DATABASE -> Hue.DATABASE
        FileKind.FONT -> Hue.FONT
        FileKind.SUBTITLE -> Hue.VIDEO
        FileKind.CERTIFICATE -> Hue.CERTIFICATE
        FileKind.VAULT -> Hue.VAULT
        FileKind.DISK -> Hue.ARCHIVE
        FileKind.PACKAGE -> Hue.PACKAGE
        FileKind.LINK -> Hue.PLAIN
        FileKind.ARCHIVE -> Hue.ARCHIVE
        FileKind.TEXT -> Hue.DOCUMENT
        FileKind.OTHER -> Hue.PLAIN
    }

/** Badge fills for languages with a colour people already associate with them; the rest use [Hue.CODE]. */
private val LANGUAGE_FILL: Map<String, Color> = buildMap {
    fun all(fill: Long, vararg extensions: String) = extensions.forEach { put(it, Color(fill)) }
    all(0xFF3572A5, "py")
    all(0xFFF0DB4F, "js", "mjs", "cjs", "jsx")
    all(0xFF3178C6, "ts", "tsx")
    all(0xFF7F52FF, "kt", "kts")
    all(0xFFB07219, "java")
    all(0xFFB7410E, "rs")
    all(0xFF0090B8, "go")
    all(0xFF546E7A, "c", "h")
    all(0xFFD81B60, "cpp", "cc", "cxx", "hpp", "hxx")
    all(0xFF178600, "cs")
    all(0xFFA31515, "rb")
    all(0xFF4F5D95, "php")
    all(0xFFF05138, "swift")
    all(0xFF00897B, "dart")
    all(0xFF3D3DC8, "lua")
    all(0xFFE34C26, "html", "htm")
    all(0xFF663399, "css", "scss", "sass", "less")
    all(0xFFC77700, "sql")
    all(0xFF2E8B57, "vue")
}

internal fun badgeFill(entry: Entry, kind: FileKind): Color? =
    if (kind == FileKind.CODE) LANGUAGE_FILL[entry.name.substringAfterLast('.', "").lowercase()] else null

internal fun badgeLabel(entry: Entry, kind: FileKind): String? =
    entry.name.substringAfterLast('.', "").takeIf { (kind == FileKind.CODE || kind == FileKind.DATA) && it.length in 1..4 }?.uppercase()

@Composable
internal fun fileColor(entry: Entry) = when {
    entry.directory -> MaterialTheme.colorScheme.primary
    entry.capabilities.isEmpty() -> MaterialTheme.colorScheme.outline
    entry.mimeType.startsWith("image/") || entry.mimeType.startsWith("video/") -> MaterialTheme.colorScheme.secondary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

internal fun formatBytes(bytes: Long?): String = bytes?.let(::formatByteCount) ?: "Unknown size"

internal fun formatDate(millis: Long): String = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(millis))

/** Copies plain text. LocalClipboard's setter suspends; this keeps click handlers plain. */
@Composable
internal fun rememberCopyText(): (String) -> Unit {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    return remember(clipboard, scope) {
        fun(text: String) { scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("", text))) } }
    }
}

@Composable
internal fun VerifyCheckbox(checked: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    CompactCheckbox("Verify (SHA-256)", checked, modifier, enabled, onChange)
}

@Composable
internal fun CompactCheckbox(title: String, checked: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true,
    onChange: (Boolean) -> Unit) {
    Row(modifier.heightIn(min = 48.dp).toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
        Spacer(Modifier.width(4.dp))
        Text(title, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun SwitchRow(title: String, checked: Boolean, subtitle: String? = null, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().settingsSearchAnchor(title).heightIn(min = 52.dp).combinedClickable(onClick = { onChange(!checked) }, role = Role.Switch),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = checked, onCheckedChange = onChange, modifier = Modifier.semantics { contentDescription = title })
    }
}

@Composable
internal fun SwitchRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) = SwitchRow(title, checked, null, onChange)

@Composable
internal fun SortDirectionRow(descending: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .clickable(role = Role.Button) { onChange(!descending) },
        verticalAlignment = Alignment.CenterVertically) {
        Icon(if (descending) Icons.Outlined.ArrowDownward else Icons.Outlined.ArrowUpward,
            null, Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Text(if (descending) "Descending" else "Ascending", style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
internal fun SectionHeading(text: String) {
    Spacer(Modifier.height(22.dp))
    Text(text.uppercase(), Modifier.settingsSearchAnchor(text), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
    Spacer(Modifier.height(6.dp))
}

@Composable
internal fun SheetAction(
    icon: ImageVector,
    title: String,
    detail: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val ink = if (enabled) MaterialTheme.colorScheme.onSurface
    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    val quiet = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant
    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
    Row(Modifier.fillMaxWidth().combinedClickable(enabled = enabled, onClick = onClick, role = Role.Button)
        .heightIn(min = 56.dp).padding(horizontal = 20.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(22.dp), tint = quiet)
        Spacer(Modifier.width(18.dp))
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = ink)
            if (detail != null) {
                Text(detail, style = MaterialTheme.typography.bodySmall, color = quiet)
            }
        }
    }
}

// Register Back inside the sheet window after Material so it dismisses instead of collapsing.
@Composable
internal fun BottomSheet(
    onDismiss: () -> Unit,
    expanded: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = expanded)
    val scope = rememberCoroutineScope()
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState,
        properties = ModalBottomSheetProperties(securePolicy = LocalVaultWindowPolicy.current)) {
        BackHandler {
            // Dismiss only if the hide animation ran to completion.
            scope.launch { sheetState.hide() }.invokeOnCompletion { if (!sheetState.isVisible) onDismiss() }
        }
        content()
    }
}
