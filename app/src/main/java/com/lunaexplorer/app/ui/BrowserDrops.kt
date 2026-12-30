package com.lunaexplorer.app.ui

import android.app.Activity
import android.content.ClipData
import android.content.ContentResolver
import android.net.Uri
import android.view.DragEvent
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.lunaexplorer.app.AppScreenLock
import com.lunaexplorer.core.NodeRef

@Composable
internal fun rememberBrowserDrops(viewModel: BrowserViewModel): BrowserDrops {
    val activity = LocalActivity.current
    val lock = LocalAppScreenLock.current
    return remember(activity, lock, viewModel) { BrowserDrops(activity, lock, viewModel) }
}

internal class BrowserDrops(
    private val activity: Activity?,
    private val lock: AppScreenLock?,
    private val viewModel: BrowserViewModel,
) {
    fun drop(event: DragEvent, destination: NodeRef, title: String): Boolean {
        if (event.action != DragEvent.ACTION_DROP || lock?.canAccess == false) return false
        val state = viewModel.state.value
        if (state.preferences.appScreenLock && lock == null || state.overlay != null || state.saveIncoming.isNotEmpty() ||
            state.vaultShare != null || state.deleteCheck != null || viewModel.operations.vaultPrompt.value != null) return false
        val local = event.localState
        if (local is LunaDrag && local.entries.isNotEmpty()) {
            val checking = viewModel.dropOnto(local.entries, destination, title)
            if (checking != null && lock != null) {
                val watch = lock.observeAccess { if (!lock.canAccess) checking.cancel() }
                checking.invokeOnCompletion { watch.close() }
            }
            return true
        }
        if (local != null || activity == null || activity.isFinishing || activity.isDestroyed) return false
        val clip = event.clipData ?: return false
        // DocumentsUI only puts a subset of very large selections in ClipData.
        if ((clip.description.extras?.getInt("jumboSelection-size", 0) ?: 0) > clip.itemCount) {
            viewModel.showMessage("Drop fewer files at once")
            return false
        }
        val files = droppedUris(clip)
        if (files.isNullOrEmpty()) {
            viewModel.showMessage("Drop files from another app")
            return false
        }
        // Android hands out the temporary grant only inside the drop callback.
        val grant = try { activity.requestDragAndDropPermissions(event) } catch (_: RuntimeException) { null }
        if (grant == null) {
            viewModel.showMessage("The other app didn’t grant access to these files")
            return false
        }
        viewModel.importDrop(files, destination) {
            // A dead system grant must not turn a queued copy into a failed save.
            try { grant.release() } catch (_: RuntimeException) { }
        }
        return true
    }
}

internal fun droppedUris(clip: ClipData): List<Uri>? {
    val files = linkedSetOf<Uri>()
    for (index in 0 until clip.itemCount) {
        val item = clip.getItemAt(index)
        val uri = item.uri ?: return null
        if (item.intent != null || uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrEmpty()) return null
        files.add(uri)
    }
    return files.toList()
}
