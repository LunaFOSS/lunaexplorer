package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.lunaexplorer.core.Entry

@Composable
internal fun VaultDragApproval(entries: List<Entry>, onDismiss: () -> Unit, onApprove: () -> Unit) {
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = onDismiss,
        title = { Text("Drag outside vault?") },
        text = {
            Column(Modifier.fastVerticalScroll(rememberScrollState())) {
                Text(entries.singleOrNull()?.name ?: "${entries.size} files", maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("Other apps can see file types when you start dragging.")
                Text(if (entries.size == 1) "The receiving app can read and keep a decrypted copy."
                    else "The receiving app can read and keep decrypted copies.")
            }
        },
        confirmButton = { TextButton(onClick = onApprove) { Text("Allow once") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
