package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.model.ExplorerAction
import com.lunaexplorer.app.model.ExplorerAction.*
import com.lunaexplorer.app.model.ExplorerMenus
import com.lunaexplorer.app.model.ExplorerSurface
import com.lunaexplorer.core.Entry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class LockboxAction(val id: ExplorerAction) {
    TAGS(LOCKBOX_TAGS), MOVE(MOVE_WITHIN_LOCKBOX), DELETE(ExplorerAction.DELETE);

    val label get() = id.labelFor(ExplorerSurface.LOCKBOX_BAR)
}

// Indices belong to one immutable, sorted result set. Selecting all never copies its file list.
@Stable
internal class LockboxSelection(private val files: List<Pair<String, Entry>>, val version: Long) {
    private val total = files.size
    val id = files.first().second.ref.provider
    var active by mutableStateOf(false)
        private set
    var preparing by mutableStateOf(false)
    private var all by mutableStateOf(false)
    private val exceptions = mutableStateMapOf<Int, Unit>()
    val count get() = if (all) total - exceptions.size else exceptions.size
    val full get() = count == total

    fun selected(index: Int) = all != exceptions.containsKey(index)

    fun toggle(index: Int) {
        if (preparing) return
        if (exceptions.remove(index) == null) exceptions[index] = Unit
        active = true
    }

    fun start(all: Boolean) {
        this.all = all
        exceptions.clear()
        active = true
    }

    fun stop() {
        preparing = false
        active = false
        all = false
        exceptions.clear()
    }

    fun snapshot(): suspend () -> List<Pair<String, Entry>> {
        val default = all
        val changes = exceptions.toMap()
        return {
            val context = currentCoroutineContext()
            when {
                default && changes.isEmpty() -> files
                !default && changes.size < total / 8 -> changes.keys.sorted().map { context.ensureActive(); files[it] }
                else -> files.filterIndexed { index, _ ->
                    context.ensureActive()
                    default != changes.containsKey(index)
                }
            }
        }
    }
}

internal class LockboxBatch(
    val action: LockboxAction,
    val version: Long,
    val selectedFiles: suspend () -> List<Pair<String, Entry>>,
)

@Composable
internal fun LockboxSelectionBar(
    selection: LockboxSelection,
    viewModel: BrowserViewModel,
    menus: ExplorerMenus,
    writable: Boolean,
    onReveal: (Entry) -> Unit,
    onOpen: (Entry) -> Unit,
    onBatch: (LockboxBatch) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val bar = ExplorerSurface.LOCKBOX_BAR
    val more = ExplorerSurface.LOCKBOX_MORE
    var menu by remember { mutableStateOf<SelectionCapabilities?>(null) }
    var dialog by remember { mutableStateOf<Pair<ExplorerAction, SelectionCapabilities>?>(null) }
    val ready = selection.count > 0 && !selection.preparing
    fun current() = selection.active && viewModel.lockboxVersion(selection.id)?.value == selection.version
    fun canWrite() = writable && current() && viewModel.canSetLockboxTags(selection.id)
    fun batch(action: LockboxAction) {
        if (canWrite()) onBatch(LockboxBatch(action, selection.version, selection.snapshot()))
    }
    fun resolve(tools: List<ExplorerAction> = emptyList(), use: (SelectionCapabilities) -> Unit) {
        if (!ready || !current()) return
        val snapshot = selection.snapshot()
        selection.preparing = true
        scope.launch {
            val resolved = withContext(Dispatchers.Default) {
                val entries = snapshot().map {
                    ensureActive()
                    if (it.second.ref.provider != selection.id) return@withContext null
                    it.second
                }
                SelectionCapabilities(entries, writable = writable, allowRename = entries.size == 1).also {
                    it.prepareFileTools(tools)
                }
            }
            selection.preparing = false
            if (resolved != null && resolved.resolved && current()) use(resolved)
        }
    }

    fun action(id: ExplorerAction, surface: ExplorerSurface, files: SelectionCapabilities): SelectionActionItem? {
        val single = files.single
        fun item(run: () -> Unit) = SelectionActionItem(id, id.labelFor(surface), true, run)
        return when (id) {
            OPEN -> if (single != null && files.canOpenAs) item { onOpen(single) } else null
            GO_TO_LOCATION -> if (single != null) item { onReveal(single) } else null
            LOCKBOX_TAGS -> if (writable) item { batch(LockboxAction.TAGS) } else null
            MOVE_WITHIN_LOCKBOX -> if (files.canMove) item { batch(LockboxAction.MOVE) } else null
            else -> files.fileAction(id, surface, viewModel,
                transfer = { viewModel.operations.copyLockboxEntries(files.entries, it) },
                share = { viewModel.shareEntries(files.entries) },
                delete = { batch(LockboxAction.DELETE) },
                dialog = { dialog = it to files })
        }
    }

    val moreActions = menus.actions(more)
    ToolBar("${selection.count} selected", selection::stop) {
        TextButton(enabled = !selection.preparing, onClick = { selection.start(!selection.full) }) {
            Text(if (selection.full) "Select none" else "Select all")
        }
        if (moreActions.isNotEmpty()) Box {
            ToolIcon(Icons.Outlined.MoreVert, "More", enabled = ready) { resolve(moreActions) { menu = it } }
            menu?.let { files ->
                FastDropdownMenu(expanded = true, onDismissRequest = { menu = null }) {
                    val items = moreActions.mapNotNull { action(it, more, files) }
                    if (items.isEmpty()) DropdownMenuItem(text = { Text("No actions") }, enabled = false, onClick = {})
                    for (item in items) FileMenuItem(item, active = ::current) { menu = null }
                }
            }
        }
    }
    if (selection.preparing) LinearProgressIndicator(Modifier.fillMaxWidth())
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        for (id in menus.actions(bar)) {
            val native = LockboxAction.entries.firstOrNull { it.id == id }
            if (native != null && !writable) continue
            LockboxShortcut(id.labelFor(bar), id.actionIcon, ready, destructive = id == DELETE) {
                if (native != null) batch(native)
                else resolve { files -> action(id, bar, files)?.activate?.invoke() }
            }
        }
    }
    dialog?.let { (tool, files) ->
        FileActionDialog(tool, files.entries, viewModel, dismiss = { dialog = null }, canRename = ::canWrite)
    }
}

@Composable
private fun RowScope.LockboxShortcut(label: String, icon: ImageVector, enabled: Boolean, destructive: Boolean = false,
    onClick: () -> Unit) {
    TextButton(modifier = Modifier.weight(1f), enabled = enabled, onClick = onClick,
        contentPadding = PaddingValues(2.dp),
        colors = ButtonDefaults.textButtonColors(contentColor = if (destructive)
            MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null, Modifier.size(20.dp))
            Text(label, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium)
        }
    }
}
