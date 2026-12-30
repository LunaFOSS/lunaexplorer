package com.lunaexplorer.app.ui

import android.content.ActivityNotFoundException
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.lunaexplorer.app.storage.PreparedMetadataShare
import com.lunaexplorer.app.storage.metadataFormat
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal fun vaultShareWarning(count: Int) = if (count == 1)
    "Opening Android’s share menu can reveal the filename and a decrypted preview before you choose an app. The receiving app can keep a copy."
else "Opening Android’s share menu can reveal filenames and decrypted previews before you choose an app. The receiving app can keep copies."

@Composable
internal fun ShareWithoutMetadataDialog(entries: List<Entry>, viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val browser by viewModel.state.collectAsState()
    val vaultIds = remember(entries) { entries.mapNotNull { it.ref.takeIf { ref -> ref.isVaultEntry }?.provider }.toSet() }
    val formats = remember(entries) { entries.mapNotNull(::metadataFormat) }
    val hasPhotos = formats.any { it.photo != null }
    val hasVideo = formats.any { it.photo == null }
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val locked = !unlocked.containsAll(vaultIds)
    val dismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(locked) { if (locked) dismiss() }
    if (locked) return

    val privateContent = vaultIds.isNotEmpty()
    val askVault = privateContent && !browser.session.skipVaultShareWarning
    var erase by remember(entries) { mutableStateOf(emptySet<MetadataErase>()) }
    var removeVideoTags by remember(entries) { mutableStateOf(false) }
    var preparing by remember(entries) { mutableStateOf(false) }
    var failure by remember(entries) { mutableStateOf<String?>(null) }
    LaunchedEffect(entries, preparing) {
        if (!preparing) return@LaunchedEffect
        var prepared: PreparedMetadataShare? = null
        try {
            val photoChanges = if (hasPhotos) erase.photoMetadataChanges() else null
            val next = viewModel.files.prepareMetadataShare(entries, photoChanges, removeVideoTags)
            prepared = next
            ensureActive()
            check(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) { "Return to Luna to share" }
            check(viewModel.unlockedFileVaults.value.containsAll(vaultIds)) { "Vault locked" }
            context.startActivity(next.intent)
            prepared = null
            dismiss()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ActivityNotFoundException) {
            ensureActive()
            failure = "No installed app can share this file type"
        } catch (error: Exception) {
            ensureActive()
            failure = error.message ?: "Could not prepare a clean share"
        } catch (_: OutOfMemoryError) {
            ensureActive()
            failure = "The selected files are too large to clean"
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { prepared?.discard?.invoke() }
        }
    }
    val screenshots = LocalVaultScreenshots.current
    val secure = if (vaultIds.any { screenshots.dialog(it) == SecureFlagPolicy.SecureOn })
        SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit
    ProtectDialogOverview(privateContent && screenshots.block)
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Share without metadata") },
        properties = DialogProperties(securePolicy = secure),
        text = vaultDialogContent(privateContent) {
            when {
                failure != null -> Text(requireNotNull(failure), color = MaterialTheme.colorScheme.error)
                preparing -> LinearProgressIndicator(Modifier.fillMaxWidth())
                else -> Column(Modifier.fastVerticalScroll(rememberScrollState())) {
                    if (hasPhotos) {
                        if (hasVideo) Text("Photos", style = MaterialTheme.typography.titleSmall)
                        MetadataErase.entries.forEach { option ->
                            MetadataEraseOptionRow(option, erase) { checked ->
                                erase = if (checked) erase + option else erase - option
                            }
                        }
                    }
                    if (hasVideo) {
                        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp)
                            .toggleable(removeVideoTags, role = Role.Checkbox) { removeVideoTags = it },
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Video container tags")
                                Text("Audio and video streams may contain embedded metadata.",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            Checkbox(removeVideoTags, onCheckedChange = null)
                        }
                    }
                    if (askVault) Text(vaultShareWarning(entries.size))
                }
            }
        }, confirmButton = {
            if (failure != null) TextButton(onClick = onDismiss) { Text("Close") }
            else if (!preparing) TextButton(
                enabled = (!hasPhotos || erase.isNotEmpty()) && (!hasVideo || removeVideoTags),
                onClick = { preparing = true }) { Text("Continue") }
        }, dismissButton = {
            if (failure == null) TextButton(onClick = onDismiss) { Text("Cancel") }
        })
}
