package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@Composable
internal fun WebDavApprovalSettings(viewModel: BrowserViewModel) {
    val approvals by viewModel.webDavApprovals.collectAsState()
    SectionHeading("Remembered certificate approvals")
    if (approvals.isEmpty()) Text("None", style = MaterialTheme.typography.bodyMedium)
    for (certificate in approvals) key(certificate.origin, certificate.sha256) {
        var inspecting by remember { mutableStateOf(false) }
        SettingsLink(certificate.origin, certificate.sha256) { inspecting = true }
        if (inspecting) WebDavCertificateDialog(certificate, { inspecting = false }) {
            viewModel.forgetWebDavApproval(certificate)
            inspecting = false
        }
    }
}

@Composable
internal fun WebDavCertificateDialog(certificate: WebDavCertificate, onDismiss: () -> Unit,
    onForget: (() -> Unit)? = null) {
    var pem by remember(certificate) { mutableStateOf(false) }
    FullScreenDialog(onDismissRequest = onDismiss, securePolicy = SecureFlagPolicy.SecureOn,
        content = vaultDialogContent(true) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                ToolBar("Certificate", onDismiss) {
                    if (onForget != null) TextButton(onClick = onForget) { Text("Forget approval") }
                }
                Text(certificate.origin, Modifier.padding(horizontal = 16.dp))
                Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(!pem, { pem = false }, label = { Text("Details") })
                    FilterChip(pem, { pem = true }, label = { Text("PEM") })
                }
                key(certificate, pem) {
                    val document by produceState<TextDocument?>(null) {
                        value = withContext(Dispatchers.Default) {
                            val text = if (pem) buildString {
                                appendLine("-----BEGIN CERTIFICATE-----")
                                certificate.base64Der.chunked(64).forEach { appendLine(it) }
                                append("-----END CERTIFICATE-----")
                            } else certificate.leaf.toString()
                            TextDocument.prepare(text) { ensureActive() }
                        }
                    }
                    document?.let { rows ->
                        SelectionContainer(Modifier.weight(1f)) {
                            LazyTextRows(rows, wrap = true, rowsTag = "certificateRows",
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)) {
                                rows.row(it, null)
                            }
                        }
                    } ?: LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
    })
}
