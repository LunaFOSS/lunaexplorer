@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lunaexplorer.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.storage.b2.B2Account
import com.lunaexplorer.app.storage.smb.SmbAccount
import com.lunaexplorer.app.storage.transfer.TransferAccount
import com.lunaexplorer.app.storage.webdav.WebDavAccount
import com.lunaexplorer.core.isVaultEntry

@Composable
internal fun SettingsScreen(
    state: BrowserState,
    viewModel: BrowserViewModel,
    actions: LunaActions,
    onRecycleBin: () -> Unit,
    initialPage: SettingsPage? = null,
    onDismiss: () -> Unit,
) {
    val preferences = state.preferences
    val onChange = viewModel::setPreferences
    var location by remember(initialPage) { mutableStateOf(SettingsLocation(initialPage)) }
    val page = location.page
    val network = location.network
    val vaultKind = location.vaultKind
    val explorerSurface = location.explorerSurface
    val mediaCategories = location.detail == SettingsDetail.MEDIA
    var credentialOrigin by remember { mutableStateOf<SettingsLocation?>(null) }
    fun navigate(to: SettingsLocation) {
        if (to.page == SettingsPage.CREDENTIALS && page != SettingsPage.CREDENTIALS) credentialOrigin = location
        location = to
    }
    val onCredentials = { navigate(SettingsLocation(SettingsPage.CREDENTIALS)) }
    var searchOrigin by remember { mutableStateOf<SettingsLocation?>(null) }
    var searchResult by remember { mutableStateOf<SettingsHit?>(null) }
    var query by remember { mutableStateOf("") }
    val searching = searchOrigin != null && searchResult == null
    fun showResults() {
        searchResult = null
        searchOrigin?.let { location = it }
    }
    val openSearch = {
        if (searchOrigin == null) searchOrigin = location
        showResults()
    }
    var confirmReset by remember { mutableStateOf(false) }
    var editingColor by remember(page, preferences.theme) { mutableStateOf<ThemeColor?>(null) }
    val colorField = editingColor
    var editing by remember { mutableStateOf<Pair<SmbAccount, Boolean>?>(null) }
    var editingB2 by remember { mutableStateOf<Pair<B2Account, Boolean>?>(null) }
    var editingTransfer by remember { mutableStateOf<Pair<TransferAccount, Boolean>?>(null) }
    var editingWebDav by remember { mutableStateOf<Pair<WebDavAccount, Boolean>?>(null) }
    val webDavEditor = editingWebDav
    var confirmDiscard by remember { mutableStateOf(false) }
    var viewingLog by remember { mutableStateOf(false) }
    val procedureBack = remember { SettingsEditorBack() }
    val virtualFolderBack = remember { SettingsEditorBack() }
    var virtualFolderVault by remember { mutableStateOf(false) }
    val recordingLog by viewModel.debugLog.recording.collectAsState()
    val leave: () -> Unit = {
        when {
            searching -> {
                searchOrigin = null
                query = ""
            }
            webDavEditor != null -> editingWebDav = null
            colorField != null -> editingColor = null
            page == SettingsPage.PROCEDURES && procedureBack.action != null -> procedureBack.action?.invoke()
            page == SettingsPage.VIRTUAL_FOLDERS && virtualFolderBack.action != null -> virtualFolderBack.action?.invoke()
            searchResult?.location == location -> showResults()
            location.networkCredentials -> location = location.copy(networkCredentials = false)
            page == SettingsPage.CREDENTIALS && credentialOrigin != null -> {
                location = requireNotNull(credentialOrigin)
                credentialOrigin = null
            }
            vaultKind != null -> location = location.copy(vaultKind = null)
            location.detail != null || network != null || location.vaultFormat != null || explorerSurface != null ->
                location = SettingsLocation(page)
            page == initialPage && initialPage != null -> onDismiss()
            page != null -> location = SettingsLocation()
            else -> onDismiss()
        }
    }
    val searchScroll = remember(query) { ScrollState(0) }
    val resultScroll = remember(searchResult) { ScrollState(0) }
    val homeScroll = rememberScrollState()
    val pageScroll = remember(page) { ScrollState(0) }
    val thumbnailScroll = rememberScrollState()
    val colorScroll = remember(colorField) { ScrollState(0) }
    val explorerScroll = remember(explorerSurface) { ScrollState(0) }
    val categoriesScroll = rememberScrollState()
    LaunchedEffect(mediaCategories) { if (mediaCategories) categoriesScroll.scrollTo(0) }
    val networkScroll = rememberScrollState()
    val webDavScroll = remember(webDavEditor) { ScrollState(0) }
    val networkMenuScroll = rememberScrollState()
    val credentialScroll = remember(page, location.networkCredentials) { ScrollState(0) }
    val vaultFormatScroll = rememberScrollState()
    LaunchedEffect(network, vaultKind) { if (network != null || vaultKind != null) networkScroll.scrollTo(0) }
    // This window covers the one the browser's own message bar is drawn in.
    val messages = remember { SnackbarHostState() }
    LaunchedEffect(state.message) {
        state.message?.let {
            messages.showSnackbar(it, withDismissAction = true, duration = SnackbarDuration.Long)
            viewModel.dismissMessage()
        }
    }
    val protectWindow = vaultKind != null || page == SettingsPage.CREDENTIALS || webDavEditor != null ||
        page == SettingsPage.VIRTUAL_FOLDERS && preferences.blockVaultScreenshots &&
        (virtualFolderVault || state.virtualFolders.sources.any { it.ref.isVaultEntry } ||
            state.virtualFolders.folders.any { it.vaultRefs.isNotEmpty() })
    ProtectDialogOverview(protectWindow)
    val policy = if (protectWindow) SecureFlagPolicy.SecureOn else LocalVaultWindowPolicy.current
    FullScreenDialog(onDismissRequest = leave, securePolicy = policy, content = vaultDialogContent(if (protectWindow) true else null) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    ToolIcon(Icons.AutoMirrored.Outlined.ArrowBack, "Back", onClick = leave)
                    if (searching) SettingsSearchField(query, Modifier.weight(1f)) { query = it }
                    else {
                        val title = when {
                            colorField != null -> colorField.label
                            webDavEditor != null -> "WebDAV server"
                            location.networkCredentials -> "Network credentials"
                            else -> explorerSurface?.label ?: location.detail?.title ?: vaultKind?.displayName
                                ?: location.vaultFormat?.title ?: network?.title ?: page?.title ?: "Settings"
                        }
                        Text(title,
                            Modifier.weight(1f).padding(start = 8.dp),
                            style = MaterialTheme.typography.titleLarge)
                        if (page != null && webDavEditor == null && colorField == null) ToolIcon(Icons.Outlined.Search, "Search settings", onClick = openSearch)
                    }
                }
                if (page == null && !searching) SettingsSearchButton(openSearch)
                if (searching) {
                    Column(Modifier.weight(1f).fastVerticalScroll(searchScroll).padding(horizontal = 20.dp)) {
                        SettingsSearchResults(query) {
                            location = it.location
                            searchResult = it
                        }
                    }
                }
                // Keep an inline editor composed while the query is open so cancelling restores its draft.
                val pane = if (searching) Modifier.clearAndSetSemantics {}.layout { _, _ -> layout(0, 0) {} }
                    else Modifier.weight(1f)
                val contentScroll = when {
                    colorField != null -> colorScroll
                    webDavEditor != null -> webDavScroll
                    searchResult?.location == location -> resultScroll
                    page == null -> homeScroll
                    page == SettingsPage.EXPLORER -> explorerScroll
                    location.detail == SettingsDetail.THUMBNAILS -> thumbnailScroll
                    mediaCategories -> categoriesScroll
                    network != null || vaultKind != null -> networkScroll
                    location.vaultFormat != null -> vaultFormatScroll
                    page == SettingsPage.NETWORK -> networkMenuScroll
                    page == SettingsPage.CREDENTIALS -> credentialScroll
                    else -> pageScroll
                }
                SettingsScrollPane(contentScroll, pane) {
                    val anchor = searchResult?.takeIf { it.location == location }?.anchor
                    CompositionLocalProvider(LocalSettingsSearchAnchor provides anchor) {
                        if (webDavEditor != null) {
                            WebDavAccountEditor(webDavEditor.first, webDavEditor.second, viewModel, actions) { editingWebDav = null }
                        } else when (page) {
                            null -> SettingsHome(preferences, recordingLog) { navigate(SettingsLocation(it)) }

                            SettingsPage.ACCESS -> StorageAccessSettings(state, viewModel, actions)
                            SettingsPage.START -> StartSettings(preferences, state.directoryPath, onChange)
                            SettingsPage.APPEARANCE -> if (location.detail == SettingsDetail.THUMBNAILS) {
                                ThumbnailQualitySettings(preferences, onChange)
                            } else if (colorField == null) {
                                AppearanceSettings(preferences, onChange, onThumbnails = {
                                    location = location.copy(detail = SettingsDetail.THUMBNAILS)
                                }) { editingColor = it }
                            } else {
                                ThemeColorEditor(preferences, colorField, onDismiss = leave) { updated ->
                                    onChange(preferences.copy(customTheme = updated))
                                    editingColor = null
                                }
                            }
                            SettingsPage.HOME -> HomeSettings(preferences, onChange)
                            SettingsPage.SIDEBAR -> SidebarSettings(preferences, onChange)
                            SettingsPage.EXPLORER -> ExplorerActionsSettings(preferences, explorerSurface, onChange) {
                                location = location.copy(explorerSurface = it)
                            }
                            // A page of its own, not an AlertDialog: a text field in a dialog nested in this
                            // Dialog never goes idle.
                            SettingsPage.FILES -> if (mediaCategories) {
                                SwitchRow("Ignore dot files", preferences.ignoreDotFiles,
                                    "Leave names beginning with a dot out of the category views") {
                                    onChange(preferences.copy(ignoreDotFiles = it))
                                }
                                SwitchRow("Include .nomedia folders", preferences.includeNomedia) {
                                    onChange(preferences.copy(includeNomedia = it))
                                }
                                SettingsSectionHeading("File extensions")
                                CategoryExtras(preferences, onChange)
                                Spacer(Modifier.height(32.dp))
                            } else FileSettings(
                                state, onChange,
                                onMediaCategories = { location = location.copy(detail = SettingsDetail.MEDIA) },
                                onOpenDefaults = { location = location.copy(detail = SettingsDetail.DEFAULTS) },
                                onFolderViews = { location = location.copy(detail = SettingsDetail.FOLDERS) },
                            )
                            SettingsPage.VIRTUAL_FOLDERS -> VirtualFolderSettings(state, viewModel,
                                onProtectVault = { virtualFolderVault = it }, onBackChanged = { virtualFolderBack.action = it })
                            SettingsPage.VAULTS -> if (vaultKind == null) {
                                VaultSettings(preferences, viewModel, onChange, location, ::navigate)
                            } else key(vaultKind) { RemoteVaultSettings(vaultKind, viewModel, onDismiss) }
                            SettingsPage.OPEN_WITH -> OpenWithLunaSettings(state, viewModel.bookmarks, onChange)
                            SettingsPage.DOCUMENTS -> DocumentProviderSettings(state, viewModel, onChange)
                            SettingsPage.CREDENTIALS -> if (location.networkCredentials) {
                                NetworkCredentialEntries(state, viewModel, actions,
                                    editSmb = { editing = it to false }, editB2 = { editingB2 = it to false },
                                    editTransfer = { editingTransfer = it to false }, editWebDav = { editingWebDav = it to false })
                            } else CredentialVaultSettings(state, viewModel, actions,
                                manageNetwork = { location = location.copy(networkCredentials = true) }, discard = { confirmDiscard = true })
                            SettingsPage.NETWORK -> when (network) {
                                null -> NetworkSettings(state) { location = location.copy(network = it) }
                                NetworkKind.SMB -> SmbSettings(state, onChange, onCredentials) { account, isNew -> editing = account to isNew }
                                NetworkKind.B2 -> B2Settings(state, viewModel, onCredentials) { account, isNew -> editingB2 = account to isNew }
                                NetworkKind.WEBDAV -> WebDavSettings(state, viewModel, onCredentials) { account, isNew ->
                                    editingWebDav = account to isNew
                                }
                                NetworkKind.FTP, NetworkKind.SFTP, NetworkKind.SSH -> TransferSettings(requireNotNull(network), state, onChange, onCredentials) {
                                    account, isNew -> editingTransfer = account to isNew
                                }
                            }
                            SettingsPage.PLAYER -> PlayerSettings(preferences, onChange)
                            SettingsPage.AUDIO -> AudioPlayerSettings(preferences, onChange)
                            SettingsPage.PDF -> PdfSettings(preferences, onChange)
                            SettingsPage.TERMINAL -> TerminalSettings(preferences, onChange)
                            SettingsPage.DELETING -> DeletingSettings(state, viewModel, onRecycleBin)
                            SettingsPage.PROCEDURES -> ProcedureSettings(state, viewModel.procedures, viewModel.bookmarks, actions) {
                                procedureBack.action = it
                            }
                            SettingsPage.TRANSFER -> SettingsTransferPage(state, viewModel, actions, location.exportCategory)
                            SettingsPage.LOGS -> DebugLogSettings(recordingLog, viewModel) { viewingLog = true }
                            SettingsPage.ADVANCED -> AdvancedSettings(preferences, onChange, viewModel::showMessage) {
                                confirmReset = true
                            }
                            SettingsPage.ABOUT -> LunaAbout { location = location.copy(detail = SettingsDetail.LICENSES) }
                        }
                    }
                }
                BackHandler(enabled = searching, onBack = leave)

                if (!searching && location.detail == SettingsDetail.LICENSES) OpenSourceLicenses(leave)
                if (!searching && location.detail == SettingsDetail.FOLDERS) {
                    AlertDialog(
                        onDismissRequest = leave,
                        title = { Text("Per-folder display settings") },
                        text = {
                            Column(Modifier.fastVerticalScroll(rememberScrollState())) {
                                FolderViews(state, viewModel)
                            }
                        },
                        confirmButton = { TextButton(onClick = leave) { Text("Done") } },
                    )
                }
                if (!searching && location.detail == SettingsDetail.DEFAULTS) {
                    AlertDialog(
                        onDismissRequest = leave,
                        title = { Text("Default apps") },
                        text = {
                            Column(Modifier.fastVerticalScroll(rememberScrollState())) { OpenDefaultsSetting(viewModel) }
                        },
                        confirmButton = { TextButton(onClick = leave) { Text("Done") } },
                    )
                }
                editing?.let { (account, isNew) ->
                    SmbAccountEditor(account, isNew, viewModel, actions) { editing = null }
                }
                editingB2?.let { (account, isNew) ->
                    B2AccountEditor(account, isNew, viewModel, actions) { editingB2 = null }
                }
                editingTransfer?.let { (account, isNew) ->
                    TransferAccountEditor(account, isNew, viewModel, actions, terminal = network == NetworkKind.SSH) { editingTransfer = null }
                }
                if (viewingLog) DebugLogScreen(viewModel, state.directoryPath) { viewingLog = false }
                if (confirmDiscard) {
                    AlertDialog(
                        onDismissRequest = { confirmDiscard = false },
                        title = { Text("Discard the vault?") },
                        text = { Text("This removes saved network credentials, remembered vaults and their saved logins.") },
                        confirmButton = {
                            TextButton(onClick = { confirmDiscard = false; viewModel.runInBackground { viewModel.vault.discard() } }) { Text("Discard") }
                        },
                        dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Cancel") } },
                    )
                }
                if (confirmReset) {
                    AlertDialog(
                        onDismissRequest = { confirmReset = false },
                        title = { Text("Reset all settings?") },
                        text = {
                            Text("Every setting here, every folder's own view and sort, and the bookmarks " +
                                "these switches own go back to how they arrive. Your files, your own " +
                                "bookmarks and the access you have granted are untouched.")
                        },
                        confirmButton = {
                            TextButton(onClick = { confirmReset = false; viewModel.resetSettings() }) { Text("Reset") }
                        },
                        dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancel") } },
                    )
                }
            }
            SnackbarHost(messages, Modifier.align(Alignment.BottomCenter))
            }
        }
    })
}

private class SettingsEditorBack { var action: (() -> Unit)? = null }
