package com.lunaexplorer.app.ui

import android.content.ClipData
import android.content.Context
import android.view.View
import android.view.WindowManager.LayoutParams
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.lunaexplorer.app.AppGraph
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.PathAddressable
import com.lunaexplorer.core.RootKind
import com.lunaexplorer.core.isVaultEntry
import com.lunaexplorer.core.protectVaultBacking
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val FILE_DRAG_FLAGS = View.DRAG_FLAG_OPAQUE or View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ

internal fun startFileDrag(view: View, local: ClipData, shadow: View.DragShadowBuilder, payload: LunaDrag) {
    fun localDrag() { view.startDragAndDrop(local, shadow, payload, View.DRAG_FLAG_OPAQUE) }
    val owner = view.findViewTreeLifecycleOwner() ?: return localDrag()
    val token = view.windowToken ?: return localDrag()
    val application = view.context.applicationContext as? LunaApplication ?: return localDrag()
    if (!view.permitsFileDrag() || !canDragOut(payload.entries, application.graph)) return localDrag()

    payload.preparation = owner.lifecycleScope.launch {
        val clip = externalDragClip(application, application.graph, payload.entries)
        if (view.windowToken != token || !view.isShown || !view.hasWindowFocus() ||
            !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
        if (clip != null && view.permitsFileDrag()) {
            try {
                if (view.startDragAndDrop(clip, shadow, payload, FILE_DRAG_FLAGS)) return@launch
            } catch (_: RuntimeException) {
                // Android may reject the grant or the size of the selection.
            }
        }
        localDrag()
    }
}

internal fun View.permitsFileDrag(): Boolean =
    (rootView.layoutParams as? LayoutParams)?.flags?.and(LayoutParams.FLAG_SECURE) == 0

private fun canDragOut(entries: List<Entry>, graph: AppGraph): Boolean = entries.isNotEmpty() && entries.all {
    !it.ref.isVaultEntry && !it.directory && !it.link && Capability.READ in it.capabilities &&
        (it.ref.provider == graph.local.id || it.ref.provider == graph.saf.id)
}

// A drag might stay in Luna. Only use grants that need no foreground service or remote file access.
internal suspend fun externalDragClip(context: Context, graph: AppGraph, entries: List<Entry>): ClipData? =
    withContext(Dispatchers.IO) {
        if (!canDragOut(entries, graph)) return@withContext null
        try {
            val shared = graph.local.bases().filter { (root, _) ->
                root.kind == RootKind.INTERNAL || root.kind == RootKind.SD_CARD || root.kind == RootKind.USB
            }.map { File(it.second).toPath() }
            val privatePaths = context.getExternalFilesDirs(null).mapNotNull { it?.parentFile?.canonicalFile?.toPath() }
            fun privateFile(file: File): Boolean = privatePaths.any { file.toPath().startsWith(it) }
            val uris = entries.map { entry ->
                ensureActive()
                val ref = entry.ref
                graph.providers.protectVaultBacking(ref)
                if (ref.provider == graph.saf.id) {
                    val uri = graph.saf.contentUri(ref)
                    val authority = uri.authority?.substringAfterLast('@') ?: return@withContext null
                    if (authority.startsWith(context.packageName) ||
                        graph.saf.localPathForComparison(ref)?.canonicalFile?.let(::privateFile) == true) return@withContext null
                    uri
                } else {
                    val provider = graph.providers.provider(ref) as? PathAddressable ?: return@withContext null
                    val path = provider.pathOf(ref) ?: return@withContext null
                    val file = File(path).canonicalFile
                    if (shared.none { file.toPath().startsWith(it) } || privateFile(file) ||
                        !file.isFile || !file.canRead()) return@withContext null
                    FileProvider.getUriForFile(context, "${context.packageName}.files", file)
                }
            }
            val types = entries.map { it.mimeType }.distinct().toTypedArray()
            ClipData(FILE_DRAG_LABEL, types, ClipData.Item(uris.first())).apply {
                for (i in 1 until uris.size) addItem(ClipData.Item(uris[i]))
            }
        } catch (_: Exception) {
            ensureActive()
            null
        }
    }
