package com.lunaexplorer.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import com.lunaexplorer.app.model.Bookmark
import com.lunaexplorer.app.model.BookmarkList
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.VaultLocked
import com.lunaexplorer.app.storage.RememberedVault
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
internal fun VaultHubDialog(viewModel: BrowserViewModel, management: Overlay.ManageVaults? = null, authenticate: suspend () -> Boolean) {
    ProtectDialogOverview(true)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<RememberedVault>?>(null) }
    val source = management ?: Overlay.VaultHub
    val authenticateCredential = LocalAuthenticateFileVault.current
    var editing by remember { mutableStateOf<RememberedVault?>(null) }
    var bookmarking by remember { mutableStateOf<Bookmark?>(null) }
    var forgetting by remember { mutableStateOf<RememberedVault?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var prompting by remember { mutableStateOf(false) }
    var stoppedDuringPrompt by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    fun dismiss() {
        if (viewModel.state.value.overlay != source) return
        when {
            management == null -> viewModel.dismissOverlay()
            management.fromCredentialSettings -> viewModel.showOverlay(Overlay.CredentialSettings)
            else -> viewModel.showOverlay(Overlay.VaultSettings)
        }
    }
    suspend fun authenticateHere(prompt: suspend () -> Boolean = authenticate): Boolean {
        stoppedDuringPrompt = false
        prompting = true
        try {
            if (!prompt()) {
                if (editing == null && (entries == null || stoppedDuringPrompt)) dismiss()
                if (!viewModel.vault.canLock()) viewModel.showMessage("Set a screen lock on this device first")
                return false
            }
            lifecycle.withResumed { }
            if (viewModel.state.value.overlay != source) return false
            if (editing != null && entries == null) entries = viewModel.listRememberedVaults()
            return true
        } finally { prompting = false }
    }
    fun run(action: suspend () -> Unit) {
        if (working) return
        failure = null
        working = true
        job = scope.launch {
            try { action() }
            catch (error: Exception) {
                ensureActive()
                failure = error.message ?: "Could not open vault"
            } finally { working = false }
        }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                if (editing != null) entries = null
                if (prompting) stoppedDuringPrompt = true
                else {
                    entries = null
                    bookmarking = null
                    forgetting = null
                    job?.cancel()
                    if (editing == null) dismiss()
                }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    fun enter() = run {
        if (authenticateHere()) entries = viewModel.listRememberedVaults()
    }
    LaunchedEffect(Unit) { enter() }

    fun browseDirectory(vault: RememberedVault) = run {
        val path = if (vault.containerFile) requireNotNull(File(vault.path).parent) { "Vault folder unavailable" }
            else vault.path
        val location = viewModel.localVaultLocation(path)
        if (viewModel.state.value.overlay == source) {
            viewModel.dismissOverlay()
            viewModel.navigate(location)
        }
    }

    fun leaveEditor(updated: RememberedVault? = null) {
        val original = editing ?: return
        if (updated != null) entries = entries?.map { if (it.id == original.id) updated else it }
        editing = null
        failure = null
        if (entries == null) enter()
    }
    val back: () -> Unit = { if (editing == null) dismiss() else leaveEditor() }
    val proposal = bookmarking
    if (proposal != null) {
        val state by viewModel.state.collectAsState()
        CompositionLocalProvider(LocalVaultWindowPolicy provides SecureFlagPolicy.SecureOn) {
            PrivateVaultContent(true) {
                AddBookmarkDialog(proposal, BookmarkList.SIDEBAR, viewModel, state.preferences.showHidden,
                    onDismiss = { bookmarking = null }) { title, destination, list ->
                    val suggested = proposal.title.takeIf { destination.sameAs(proposal.destination) }
                    viewModel.bookmarks.addVaultBookmark(title, destination, list, suggested)
                    bookmarking = null
                }
            }
        }
        return
    }
    FullScreenDialog(onDismissRequest = back, securePolicy = SecureFlagPolicy.SecureOn,
        content = vaultDialogContent(true) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                val editor = editing
                ToolBar(when {
                    editor != null -> "Edit vault"
                    management != null -> "Remembered vaults"
                    else -> "Vault hub"
                }, back) {
                    if (management == null && entries != null && editor == null) {
                        ToolIcon(Icons.Outlined.Settings, "Vault settings", enabled = !working) { viewModel.showOverlay(Overlay.VaultSettings) }
                    }
                }
                if (editor != null) key(editor.id) {
                    Column(Modifier.fillMaxWidth().fastVerticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        RememberedVaultEditor(editor, viewModel, { authenticateHere(authenticateCredential) },
                            onSaved = { leaveEditor(it) }, onCancel = { leaveEditor() })
                    }
                } else {
                    if (working && !prompting) LinearProgressIndicator(Modifier.fillMaxWidth())
                    failure?.let {
                        Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error)
                        if (entries == null) TextButton(enabled = !working, onClick = ::enter) { Text("Retry") }
                    }
                    entries?.takeUnless { prompting && stoppedDuringPrompt }?.let { vaults ->
                        if (vaults.isEmpty()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Icon(Icons.Outlined.Lock, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
                                Text("No remembered vaults", style = MaterialTheme.typography.titleMedium)
                            }
                        } else FastLazyVerticalGrid(if (management == null) GridCells.Adaptive(156.dp) else GridCells.Fixed(1),
                            Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(vaults, key = { it.id }) { vault ->
                                RememberedVaultItem(vault, managing = management != null, enabled = !working,
                                    open = { run { viewModel.showVaultLogin(vault) } },
                                    edit = { failure = null; editing = vault }, openDirectory = { browseDirectory(vault) },
                                    bookmark = { bookmarking = viewModel.bookmarks.vaultProposal(vault) }, forget = { forgetting = vault })
                            }
                        }
                    }
                }
            }
        }
        forgetting?.let { vault ->
            AlertDialog(onDismissRequest = { forgetting = null }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                title = { Text("Forget vault?") }, text = { Text("${vault.title} · Remove location and saved credentials") },
                confirmButton = { TextButton(onClick = {
                    forgetting = null
                    run {
                        try { viewModel.forgetRememberedVault(vault.id) } catch (_: VaultLocked) {
                            if (!authenticateHere()) return@run
                            viewModel.forgetRememberedVault(vault.id)
                        }
                        entries = entries?.filterNot { it.id == vault.id }
                    }
                }) { Text("Forget") } },
                dismissButton = { TextButton(onClick = { forgetting = null }) { Text("Cancel") } })
        }
    })
}

@Composable
private fun RememberedVaultItem(vault: RememberedVault, managing: Boolean, enabled: Boolean, open: () -> Unit,
    edit: () -> Unit, openDirectory: () -> Unit, bookmark: () -> Unit, forget: () -> Unit) {
    val local = vault.local
    val icon = when (vault.kind) {
        VaultKind.GOCRYPTFS -> Icons.Outlined.Key
        VaultKind.CRYPTOMATOR, VaultKind.LUNACRYPT, VaultKind.LOCKBOX_LOCAL -> Icons.Outlined.Lock
        VaultKind.WEBDAV, VaultKind.LOCKBOX_WEBDAV, VaultKind.LOCKBOX_SMB -> Icons.Outlined.Dns
        VaultKind.S3 -> Icons.Outlined.Cloud
    }
    val actions: @Composable () -> Unit = {
        var menu by remember { mutableStateOf(false) }
        Box {
            ToolIcon(Icons.Outlined.MoreVert, "Actions for ${vault.title}", enabled = enabled) { menu = true }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(text = { Text("Open vault") }, leadingIcon = { Icon(Icons.Outlined.LockOpen, null) },
                    onClick = { menu = false; open() })
                DropdownMenuItem(text = { Text("Edit vault") }, leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                    onClick = { menu = false; edit() })
                DropdownMenuItem(text = { Text("Bookmark vault") }, leadingIcon = { Icon(Icons.Outlined.BookmarkBorder, null) },
                    onClick = { menu = false; bookmark() })
                if (local) DropdownMenuItem(text = { Text("Go to vault directory") },
                    leadingIcon = { Icon(Icons.Outlined.FolderOpen, null) }, onClick = { menu = false; openDirectory() })
                DropdownMenuItem(text = { Text("Forget vault") }, leadingIcon = { Icon(Icons.Outlined.DeleteOutline, null) },
                    onClick = { menu = false; forget() })
            }
        }
    }
    if (managing) {
        ListItem(headlineContent = { Text(vault.title) }, supportingContent = { Text(vault.kind.displayName) },
            leadingContent = { Icon(icon, null) }, trailingContent = actions, modifier = Modifier.clickable(enabled = enabled, onClick = edit))
    } else Surface(onClick = open, enabled = enabled, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().heightIn(min = 140.dp).padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.SpaceBetween) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                KindIcon(icon, if (local) Hue.VAULT else Hue.NETWORK, null, plainSize = 32.dp, badgeSize = 42.dp,
                    plainTint = if (local) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary)
                Spacer(Modifier.weight(1f))
                actions()
            }
            Column(Modifier.padding(top = 10.dp, end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(vault.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(vault.kind.displayName, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
