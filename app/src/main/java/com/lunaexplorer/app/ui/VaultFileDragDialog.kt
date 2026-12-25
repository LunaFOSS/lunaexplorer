package com.lunaexplorer.app.ui

import android.content.ClipData
import android.content.ClipDescription
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.view.DragEvent
import android.view.WindowManager.LayoutParams
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.storage.ExternalStreamLeases
import com.lunaexplorer.app.storage.VaultShares
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

// A successful lift only starts the gesture. Ownership passes to VaultShares on a successful drop.
internal class VaultFileDrag(private val shares: VaultShares, val entries: List<Entry>) {
    private var grants = emptyList<Uri>()
    private var clip: ClipData? = null
    private var cancelDrag: (() -> Unit)? = null
    private var closed = false

    suspend fun prepare(ordinary: ClipData?) {
        check(!closed && clip == null)
        val vault = entries.filter { it.ref.isVaultEntry }
        require(vault.isNotEmpty() && entries.size == vault.size + (ordinary?.itemCount ?: 0))
        val pinned = shares.create(vault)
        if (closed) {
            pinned.forEach(shares::revoke)
            return
        }
        grants = pinned
        try {
            val uris = pinned.iterator()
            var index = 0
            val items = entries.map { entry ->
                if (entry.ref.isVaultEntry) ClipData.Item(uris.next()) else requireNotNull(ordinary).getItemAt(index++)
            }
            clip = ClipData(FILE_DRAG_LABEL, entries.map { it.mimeType }.distinct().toTypedArray(), items.first()).apply {
                for (i in 1 until items.size) addItem(items[i])
                if (Build.VERSION.SDK_INT >= 33) description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
        } catch (failure: Throwable) {
            cancel()
            throw failure
        }
    }

    fun start(cancel: () -> Unit, launch: (ClipData, Int) -> Boolean): Boolean {
        val data = clip ?: return false
        clip = null
        try {
            grants.forEach { shares.entry(it) }
            cancelDrag = cancel
            if (launch(data, FILE_DRAG_FLAGS)) return true
        } catch (failure: CancellationException) {
            ended(false)
            throw failure
        } catch (_: Exception) {
            // A vault can lock between preparing the files and touching the handle.
        }
        ended(false)
        return false
    }

    fun ended(delivered: Boolean) {
        closed = true
        clip = null
        if (!delivered || cancelDrag == null) grants.forEach(shares::revoke)
        cancelDrag = null
        grants = emptyList()
    }

    fun cancel() {
        val cancel = cancelDrag
        ended(false)
        runCatching { cancel?.invoke() }
    }
}

@Composable
internal fun VaultFileDragDialog(entries: List<Entry>, onDismiss: () -> Unit) {
    ProtectDialogOverview(true)
    // A global drag exposes its clip to Android before we know the receiving app.
    var approved by remember(entries) { mutableStateOf(false) }
    if (!approved) {
        VaultDragApproval(entries, onDismiss) { approved = true }
        return
    }
    val app = LocalContext.current.applicationContext as LunaApplication
    val graph = app.graph
    val lock = LocalAppScreenLock.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val dismiss by rememberUpdatedState(onDismiss)
    val drag = remember(entries) { VaultFileDrag(graph.vaultShares, entries.toList()) }
    val mounts = remember(drag) { entries.filter { it.ref.isVaultEntry }.map { it.ref.provider }.toSet() }
    val unlocked by graph.fileVaults.unlocked.collectAsState()
    val available = lock?.canAccess == true && unlocked.containsAll(mounts)
    var ready by remember(drag) { mutableStateOf(false) }
    var failed by remember(drag) { mutableStateOf(false) }
    fun close() { drag.cancel(); dismiss() }
    DisposableEffect(drag, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) close()
        }
        lifecycle.addObserver(observer)
        val watch = lock?.observeAccess { if (!lock.canAccess) close() }
        onDispose {
            watch?.close()
            lifecycle.removeObserver(observer)
            drag.cancel()
        }
    }
    LaunchedEffect(drag, available) {
        if (!available) { close(); return@LaunchedEffect }
        try {
            val ordinary = drag.entries.filterNot { it.ref.isVaultEntry }
            val clip = if (ordinary.isEmpty()) null else requireNotNull(externalDragClip(app, graph, ordinary))
            drag.prepare(clip)
            ready = true
            delay(ExternalStreamLeases.HANDOFF_TIMEOUT_MS)
            close()
        } catch (_: Exception) {
            ensureActive()
            drag.cancel()
            failed = true
        }
    }
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = ::close,
        title = { Text("Drag outside Luna") },
        text = {
            when {
                failed -> Text("Could not share the selected files")
                !ready -> Text("Preparing files…")
                else -> VaultDragHandle(drag, allowed = {
                    lock?.canAccess == true && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        graph.fileVaults.unlocked.value.containsAll(mounts)
                }, onFailure = { failed = true }, onEnded = { dismiss() })
            }
        },
        confirmButton = { TextButton(onClick = ::close) { Text(if (failed) "Close" else "Cancel") } },
    )
}

@Composable
private fun VaultDragHandle(drag: VaultFileDrag, allowed: () -> Boolean, onFailure: () -> Unit, onEnded: () -> Unit) {
    val view = LocalView.current
    val scale = LocalDensity.current.density
    val direction = LocalLayoutDirection.current
    val colours = dragColours()
    val icon = DragVisual(rememberVectorPainter(Icons.Outlined.Description), MaterialTheme.colorScheme.onSurface, false)
    DisposableEffect(view, drag) {
        val root = view.rootView
        root.setOnDragListener { _, event ->
            if (event.localState !== drag) return@setOnDragListener false
            when (event.action) {
                DragEvent.ACTION_DRAG_ENDED -> {
                    drag.ended(event.result)
                    onEnded()
                    true
                }
                DragEvent.ACTION_DROP -> false
                else -> true
            }
        }
        onDispose { root.setOnDragListener(null) }
    }
    fun lift(): Boolean {
        val flags = (view.rootView.layoutParams as? LayoutParams)?.flags ?: 0
        if (!allowed() || !view.hasWindowFocus() || flags and LayoutParams.FLAG_SECURE == 0) {
            drag.cancel()
            onFailure()
            return false
        }
        val started = drag.start(view::cancelDragAndDrop) { data, grantFlags ->
            val shadow = DragTile(view, scale, direction, icon, drag.entries.size, colours)
            view.startDragAndDrop(data, shadow, drag, grantFlags)
        }
        if (!started) onFailure()
        return started
    }
    Surface(Modifier.fillMaxWidth().lunaLongPress(view, drag) { lift() }.semantics { onLongClick { lift() } },
        shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.tertiaryContainer) {
        Text("Hold and drag to another app", Modifier.padding(20.dp), textAlign = TextAlign.Center)
    }
}
