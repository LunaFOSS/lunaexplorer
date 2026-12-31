@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lunaexplorer.app.ui

import android.os.Build
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.hasDeviceScreenLock
import com.lunaexplorer.app.model.BookmarkList
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.OPERATION_HISTORY_LIMIT_RANGE
import com.lunaexplorer.app.model.OverwriteDeleteDefault
import com.lunaexplorer.app.model.TemporaryCopyMode
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.Screen
import com.lunaexplorer.app.model.ServedFolder
import com.lunaexplorer.app.model.SubtitleAppearance
import com.lunaexplorer.app.model.VideoExitBehavior
import com.lunaexplorer.app.model.canFavoriteForSaving
import com.lunaexplorer.app.storage.LunaDocumentsProvider
import com.lunaexplorer.app.storage.NetworkDocumentRoot
import com.lunaexplorer.app.storage.ViewerAdvertising
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

@Composable
internal fun StorageAccessSettings(state: BrowserState, viewModel: BrowserViewModel, actions: LunaActions) {
    val preferences = state.preferences
    val onChange = viewModel::setPreferences
    Text(
        if (state.fullAccess) "Luna can read and write all shared storage."
        else "Luna can only reach locations you add one at a time.",
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(10.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!state.fullAccess) FilledTonalButton(onClick = actions.requestFullAccess) { Text("Turn on full access") }
        OutlinedButton(onClick = { actions.grantFolder(state.directoryPath) }) { Text("Add a location") }
    }
    Spacer(Modifier.height(10.dp))
    SwitchRow("Show Root", preferences.showDeviceRoot,
        "Browse the parts of the filesystem Android leaves readable") {
        onChange(preferences.copy(showDeviceRoot = it))
    }
    // Before Android 11 those folders are open to Luna as they are.
    if (Build.VERSION.SDK_INT >= 30) {
        SwitchRow("Use Shizuku for Android/data and Android/obb", preferences.shizuku,
            if (preferences.shizuku) helperStatus(state.helper, viewModel.helperUid) else null) {
            onChange(preferences.copy(shizuku = it))
        }
        if (preferences.shizuku) helperAction(state.helper, viewModel, LocalContext.current)?.let { (label, act) ->
            OutlinedButton(onClick = act) { Text(label) }
            Spacer(Modifier.height(6.dp))
        }
    }
    SwitchRow("Show Luna's own data", viewModel.bookmarks.appDataOn(state),
        "Add a bookmark to Luna's app data folder. No other apps can access this " +
            "folder, but it is deleted if you uninstall Luna") {
        viewModel.setAppDataBookmark(it)
    }
}

@Composable
internal fun StartSettings(preferences: Preferences, directoryPath: String?, onChange: (Preferences) -> Unit) {
    val custom = preferences.startPath.isNotBlank()
    Text("Where Luna opens, and where back stops rather than going further.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    START_SCREENS.forEach { screen ->
        ChoiceRow(startLabel(screen), !custom && preferences.startScreen == screen) {
            onChange(preferences.copy(startScreen = screen, startPath = ""))
        }
    }
    ChoiceRow("Custom folder", custom) {
        onChange(preferences.copy(startScreen = Screen.BROWSER,
            startPath = preferences.startPath.ifBlank { directoryPath.orEmpty() }))
    }
    if (custom) {
        OutlinedTextField(
            value = preferences.startPath,
            onValueChange = { onChange(preferences.copy(startPath = it)) },
            label = { Text("Folder") }, singleLine = true,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Start folder" },
        )
    }
}

private val START_SCREENS = listOf(Screen.HOME, Screen.BROWSER, Screen.STORAGE, Screen.APPS, Screen.RECYCLE_BIN,
    Screen.PROCEDURES)

@Composable
internal fun DocumentProviderSettings(state: BrowserState, viewModel: BrowserViewModel, onChange: (Preferences) -> Unit) {
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    val preferences = state.preferences
    val folders = preferences.servedFolders

    SwitchRow("Serve folders to other apps", preferences.documentsProvider) {
        onChange(preferences.copy(documentsProvider = it))
    }
    folders.forEach { served ->
        val unavailable = remember(served, state.smbAccounts, state.transferAccounts, state.b2Accounts, state.webDavAccounts) {
            val root = served.remote?.let { NetworkDocumentRoot.resolve(state, it) }
            served.remote != null && (root == null || served.networkIdentity != root.identity)
        }
        ServedFolderRow(served, unavailable, onOpen = {
            adding = false
            editing = if (editing == served.identity) null else served.identity
        }) {
            if (editing == served.identity) editing = null
            onChange(preferences.copy(servedFolders = folders - served))
        }
        if (editing == served.identity) {
            ServedFolderEditor(viewModel, preferences.showHidden, served, onCancel = { editing = null }) { changed ->
                editing = null
                onChange(preferences.copy(servedFolders = folders.map { if (it == served) changed else it }))
            }
        }
    }
    Spacer(Modifier.height(6.dp))
    if (!adding) {
        OutlinedButton(onClick = { adding = true; editing = null }, modifier = Modifier.settingsSearchAnchor("Add a folder")) { Text("Add a folder") }
    } else {
        ServedFolderEditor(viewModel, preferences.showHidden, onCancel = { adding = false }) { added ->
            adding = false
            val prior = folders.find { it.identity == added.identity }
            val next = when {
                prior == null -> folders + added
                added.remote != null && prior.networkIdentity != added.networkIdentity ->
                    folders.map { if (it == prior) added else it }
                else -> return@ServedFolderEditor
            }
            onChange(preferences.copy(servedFolders = next))
        }
    }
}

@Composable
private fun ServedFolderRow(served: ServedFolder, unavailable: Boolean, onOpen: () -> Unit, onRemove: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp)
        .combinedClickable(onClick = onOpen, role = Role.Button),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(served.name.ifBlank { LunaDocumentsProvider.titleOf(served.path) },
                style = MaterialTheme.typography.bodyLarge)
            Text(served.path, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (unavailable) {
                Text("Connection changed or removed", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            } else if (served.remote != null || served.readOnly) {
                val type = NetworkKind.entries.find { it.id == served.remote?.provider }
                val access = if (served.readOnly) "Read only" else "Read and write"
                Text(listOfNotNull(type?.title, access).joinToString(" · "), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary)
            }
        }
        ToolIcon(Icons.Outlined.Close, "Remove ${served.path}", onClick = onRemove)
    }
}

private val servedFolderSaver = Saver<ServedFolder, String>(
    save = { Json.encodeToString(ServedFolder.serializer(), it) },
    restore = { Json.decodeFromString(ServedFolder.serializer(), it) },
)

@Composable
private fun ServedFolderEditor(viewModel: BrowserViewModel, showHidden: Boolean, initial: ServedFolder? = null,
    onCancel: () -> Unit, onDone: (ServedFolder) -> Unit) {
    var draft by rememberSaveable(initial?.identity, stateSaver = servedFolderSaver) {
        mutableStateOf(initial ?: ServedFolder(""))
    }
    if (initial == null) {
        var choosing by remember { mutableStateOf(false) }
        val common by produceState(emptyList<Pair<String, String>>()) { value = viewModel.files.commonFolders() }
        fun local(path: String) {
            draft = ServedFolder(path, draft.name, readOnly = draft.remote == null && draft.readOnly)
        }
        OutlinedTextField(
            value = draft.path, onValueChange = ::local, readOnly = draft.remote != null,
            label = { Text("Folder") }, singleLine = true,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Served folder" },
            trailingIcon = if (draft.remote == null) null else ({
                ToolIcon(Icons.Outlined.Close, "Clear network folder") { local("") }
            }),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AssistChip(onClick = { choosing = true }, label = { Text("Browse") },
                leadingIcon = { Icon(Icons.Outlined.FolderOpen, null, Modifier.size(18.dp)) })
            common.forEach { (title, path) -> SuggestionChip(onClick = { local(path) }, label = { Text(title) }) }
        }
        if (choosing) ReadableFolderChooser(viewModel, showHidden, onDismiss = { choosing = false }, serving = true) { ref, path ->
            if (viewModel.isLocalFolder(ref)) local(path)
            else NetworkDocumentRoot.resolve(viewModel.state.value, ref)?.let {
                draft = ServedFolder(path, draft.name, ref, networkIdentity = it.identity)
            }
            choosing = false
        }
    }
    OutlinedTextField(
        value = draft.name, onValueChange = { draft = draft.copy(name = it) }, singleLine = true,
        label = { Text("Name") }, placeholder = { Text(LunaDocumentsProvider.titleOf(draft.path)) },
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = if (initial == null) "Served folder name" else "Name for ${initial.path}"
        },
    )
    val remote = draft.remote
    val forcedReadOnly = remote != null && !NetworkDocumentRoot.supportsWrites(remote.provider)
    if (forcedReadOnly) {
        val type = NetworkKind.entries.find { it.id == remote?.provider }
        Text("${type?.title ?: "Network"} · Read only", style = MaterialTheme.typography.bodyMedium)
    } else {
        SwitchRow("Read only", draft.readOnly) { draft = draft.copy(readOnly = it) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { onDone(if (forcedReadOnly) draft.copy(readOnly = true) else draft) }, enabled = draft.path.isNotBlank()) { Text(if (initial == null) "Add" else "Save") }
        TextButton(onClick = onCancel) { Text("Cancel") }
    }
}

internal fun startLabel(screen: Screen): String = screen.title.ifEmpty { "Files" }

@Composable
internal fun DeletingSettings(state: BrowserState, viewModel: BrowserViewModel, onRecycleBin: () -> Unit) {
    val preferences = state.preferences
    val onChange = viewModel::setPreferences
    SwitchRow("Delete to the recycle bin", preferences.recycleBin,
        "Moves deleted items to a recycle bin on the same storage so you can restore them") {
        onChange(preferences.copy(recycleBin = it))
        viewModel.rememberForSession(recycleBin = it)
    }
    SwitchRow("Ask before deleting", preferences.confirmDelete) {
        onChange(preferences.copy(confirmDelete = it))
        viewModel.rememberForSession(confirmDelete = it)
    }
    SwitchRow("Large deletion warning", preferences.warnLargeDelete) {
        onChange(preferences.copy(warnLargeDelete = it))
    }
    if (preferences.warnLargeDelete) {
        Spacer(Modifier.height(10.dp))
        LargeDeleteField(preferences.largeDeleteGb) { onChange(preferences.copy(largeDeleteGb = it)) }
    }
    if (state.trashCount > 0) {
        Spacer(Modifier.height(4.dp))
        OutlinedButton(onClick = onRecycleBin) { Text("Open recycle bin (${state.trashCount})") }
    }
}

@Composable
private fun LargeDeleteField(saved: Int, onSave: (Int) -> Unit) {
    var typed by rememberSaveable { mutableStateOf(saved.toString()) }
    LaunchedEffect(saved) { typed = saved.toString() }
    fun parse(text: String): Int? = text.trim().toIntOrNull()?.takeIf { it >= 1 }
    OutlinedTextField(
        value = typed,
        onValueChange = { text ->
            typed = text
            parse(text)?.takeIf { it != saved }?.let(onSave)
        },
        label = { Text("Warn at") },
        suffix = { Text("GB") },
        singleLine = true,
        isError = parse(typed) == null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
internal fun OpenWithLunaSettings(state: BrowserState, bookmarks: Bookmarks, onChange: (Preferences) -> Unit) {
    val preferences = state.preferences
    SwitchRow("Save with Luna", preferences.offerSaveFiles) { onChange(preferences.copy(offerSaveFiles = it)) }
    SwitchRow("Sound picker", preferences.offerSoundPicker) { onChange(preferences.copy(offerSoundPicker = it)) }
    SettingsSectionHeading("File types")
    ViewerAdvertising.kinds.forEach { kind ->
        SwitchRow(kind.label, kind.key in preferences.openWithLuna) { on ->
            onChange(preferences.copy(openWithLuna = if (on) preferences.openWithLuna + kind.key else preferences.openWithLuna - kind.key))
        }
    }
    SettingsSectionHeading("Save with Luna favorites")
    for (list in BookmarkList.entries) {
        val folders = (if (list == BookmarkList.HOME) state.homeBookmarks else state.bookmarks)
            .filter { it.canFavoriteForSaving }
        if (folders.isEmpty()) continue
        SettingsSectionHeading(list.label, divider = false)
        for (bookmark in folders) {
            SwitchRow(bookmark.title, bookmark.saveFavorite) { pinned -> bookmarks.favoriteForSaving(bookmark, list, pinned) }
        }
    }
    if ((state.bookmarks + state.homeBookmarks).none { it.canFavoriteForSaving }) Text("No folder bookmarks")
}

@Composable
internal fun DebugLogSettings(recordingLog: Boolean, viewModel: BrowserViewModel, onViewLog: () -> Unit) {
    SwitchRow("Record local log", recordingLog) { viewModel.setDebugLogging(it) }
    Spacer(Modifier.height(6.dp))
    OutlinedButton(onClick = onViewLog) { Text("View log") }
}

@Composable
internal fun AdvancedSettings(
    preferences: Preferences,
    onChange: (Preferences) -> Unit,
    onMessage: (String) -> Unit,
    onReset: () -> Unit,
) {
    val context = LocalContext.current
    SettingsSectionHeading("Security", divider = false)
    SwitchRow("App screen lock", preferences.appScreenLock, "Other apps can still access files. Use encrypted vaults to protect files.") { enabled ->
        if (enabled && !hasDeviceScreenLock(context)) onMessage("Set a device screen lock first")
        else onChange(preferences.copy(appScreenLock = enabled))
    }
    Spacer(Modifier.height(12.dp))
    AppLockTimeout(preferences.appScreenLockTimeoutSeconds) { seconds ->
        onChange(preferences.copy(appScreenLockTimeoutSeconds = seconds))
    }
    SettingsSectionHeading("Playback")
    SwitchRow("Allow background playback while Luna is locked", preferences.playbackWhileAppLocked,
        "Vault playback stops when the vault locks.") {
        onChange(preferences.copy(playbackWhileAppLocked = it))
    }
    Spacer(Modifier.height(8.dp))
    SwitchRow("Allow picture in picture while Luna is locked", preferences.pipWhileAppLocked) {
        onChange(preferences.copy(pipWhileAppLocked = it))
    }
    SettingsSectionHeading("Navigation")
    SwitchRow("New tabs inherit history", preferences.inheritTabHistory) {
        onChange(preferences.copy(inheritTabHistory = it))
    }
    Spacer(Modifier.height(8.dp))
    SwitchRow("Open system Files in a new window", preferences.newSystemFilesWindow) {
        onChange(preferences.copy(newSystemFilesWindow = it))
    }
    SettingsSectionHeading("Operations")
    SwitchRow("Verify transfers by default", preferences.verifyTransfers,
        "Read saved files back and compare SHA-256. This can increase network usage.") {
        onChange(preferences.copy(verifyTransfers = it))
    }
    Spacer(Modifier.height(8.dp))
    OperationHistoryLimit(preferences.operationHistoryLimit) { limit ->
        onChange(preferences.copy(operationHistoryLimit = limit))
    }
    AdvancedMenu("Temporary local copies", preferences.temporaryCopies,
        TemporaryCopyMode.entries, TemporaryCopyMode::label) {
        onChange(preferences.copy(temporaryCopies = it))
    }
    if (preferences.temporaryCopies == TemporaryCopyMode.ASK) {
        Text("If Luna can’t ask, the operation is blocked.", style = MaterialTheme.typography.bodySmall)
    }
    AdvancedMenu("Overwrite before deleting by default", preferences.overwriteDeleteDefault,
        OverwriteDeleteDefault.entries, OverwriteDeleteDefault::label) {
        onChange(preferences.copy(overwriteDeleteDefault = it))
    }
    SettingsSectionHeading("Operation performance")
    val limits = (1..8).toList()
    AdvancedMenu("Simultaneous operations", preferences.simultaneousOperations, limits, Int::toString) {
        onChange(preferences.copy(simultaneousOperations = it))
    }
    AdvancedMenu("Transfers per server", preferences.networkTransfers, limits, Int::toString) {
        onChange(preferences.copy(networkTransfers = it))
    }
    AdvancedMenu("Transfers per local volume", preferences.localTransfers, limits, Int::toString) {
        onChange(preferences.copy(localTransfers = it))
    }
    AdvancedMenu("Transfers per vault", preferences.vaultTransfers, limits, Int::toString) {
        onChange(preferences.copy(vaultTransfers = it))
    }
    SwitchRow("Parallel B2 multipart uploads", preferences.parallelUploads) {
        onChange(preferences.copy(parallelUploads = it))
    }
    SettingsSectionHeading("Startup")
    SwitchRow("Request updated emoji font on startup", preferences.requestEmojiFontOnStartup,
        "Sends the font name “emojicompat-emoji-font” to the device’s font provider.") {
        onChange(preferences.copy(requestEmojiFontOnStartup = it))
    }
    SettingsSectionHeading("Reset")
    OutlinedButton(onClick = onReset, modifier = Modifier.settingsSearchAnchor("Reset all settings")) {
        Text("Reset all settings")
    }
}

@Composable
private fun AppLockTimeout(timeout: Int, onChange: (Int) -> Unit) {
    val title = "App lock timeout"
    Row(Modifier.fillMaxWidth().settingsSearchAnchor(title), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        if (timeout == 0) Text("Immediate", style = MaterialTheme.typography.bodyMedium)
    }
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TimeoutField("Hours", timeout, timeout / 3600, 3600, onChange)
        TimeoutField("Minutes", timeout, timeout / 60 % 60, 60, onChange)
        TimeoutField("Seconds", timeout, timeout % 60, 1, onChange)
    }
}

@Composable
private fun RowScope.TimeoutField(label: String, timeout: Int, value: Int, unitSeconds: Int, onChange: (Int) -> Unit) {
    val otherSeconds = timeout - value * unitSeconds
    val maximum = minOf(if (unitSeconds == 3600) Int.MAX_VALUE else 59, (Int.MAX_VALUE - otherSeconds) / unitSeconds)
    var typed by rememberSaveable(value) { mutableStateOf(if (value == 0) "" else value.toString()) }
    fun parse(text: String) = if (text.isEmpty()) 0 else text.toIntOrNull()?.takeIf { it in 0..maximum }
    val invalid = parse(typed) == null
    OutlinedTextField(
        value = typed,
        onValueChange = { text ->
            typed = text
            parse(text)?.takeIf { it != value }?.let { onChange(otherSeconds + it * unitSeconds) }
        },
        modifier = Modifier.weight(1f),
        label = { Text(label) },
        placeholder = { Text("0") },
        singleLine = true,
        isError = invalid,
        supportingText = if (invalid) { { Text("0–$maximum") } } else null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
}

@Composable
private fun <T> AdvancedMenu(title: String, selected: T, options: List<T>, label: (T) -> String,
    onCustom: (() -> Unit)? = null, onChange: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth().settingsSearchAnchor(title)) {
        Row(Modifier.fillMaxWidth().combinedClickable(role = Role.Button, onClick = { expanded = true })
            .semantics { contentDescription = title }.padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(label(selected), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }
            Icon(Icons.Outlined.ArrowDropDown, null)
        }
        FastDropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            for (option in options) {
                DropdownMenuItem(text = { Text(label(option)) }, onClick = {
                    expanded = false
                    onChange(option)
                })
            }
            if (onCustom != null) DropdownMenuItem(text = { Text("Custom…") }, onClick = {
                expanded = false
                onCustom()
            })
        }
    }
}

@Composable
private fun OperationHistoryLimit(limit: Int?, onChange: (Int?) -> Unit) {
    var custom by rememberSaveable(limit) { mutableStateOf<String?>(null) }
    AdvancedMenu("Operation history limit", limit, listOf(null, 25, 50, 100, 250, 500),
        label = { if (it == null) "Keep all" else "Keep latest $it" },
        onCustom = { custom = limit?.toString().orEmpty() }) {
        custom = null
        onChange(it)
    }
    custom?.let { text ->
        val range = OPERATION_HISTORY_LIMIT_RANGE
        val count = text.toIntOrNull()?.takeIf { it in range }
        OutlinedTextField(value = text, onValueChange = { custom = it },
            modifier = Modifier.fillMaxWidth(), label = { Text("Entries") },
            placeholder = { Text("${range.first}–${range.last}") },
            singleLine = true, isError = text.isNotEmpty() && count == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = { custom = null }) { Text("Cancel") }
            TextButton(enabled = count != null, onClick = {
                custom = null
                onChange(requireNotNull(count))
            }) { Text("Apply") }
        }
    }
}

@Composable
internal fun OpenSourceLicenses(onDismiss: () -> Unit) {
    val assets = LocalContext.current.assets
    val scope = rememberCoroutineScope()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val asset = if (tab == 0) "third-party-notices.txt" else "luna-license.txt"
    val session = remember(assets, asset) {
        TextEditorSession.forText(asset, SettingsDetail.LICENSES.title, scope, "Could not read licenses", CodeLanguage.PLAIN_TEXT) {
            withContext(Dispatchers.IO) { assets.open(asset).bufferedReader().use { it.readText() } }
        }
    }
    DisposableEffect(session) { onDispose { session.close() } }
    TextEditorScreen(session, code = false, onDismiss = onDismiss, onScheme = {}, copySubject = null) {
        PrimaryTabRow(selectedTabIndex = tab) {
            Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Third-party notices") })
            Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("App license") })
        }
    }
}

@Composable
internal fun PlayerGestureSettings(preferences: Preferences, onChange: (Preferences) -> Unit) {
    SwitchRow("Double tap controls", preferences.playerDoubleTap) {
        onChange(preferences.copy(playerDoubleTap = it))
    }
    SwitchRow("Swipe to seek", preferences.playerSwipeSeek) {
        onChange(preferences.copy(playerSwipeSeek = it))
    }
    SwitchRow("Volume gesture", preferences.playerVolumeGesture) {
        onChange(preferences.copy(playerVolumeGesture = it))
    }
    SwitchRow("Brightness gesture", preferences.playerBrightnessGesture) {
        onChange(preferences.copy(playerBrightnessGesture = it))
    }
}

@Composable
internal fun TerminalSettings(preferences: Preferences, onChange: (Preferences) -> Unit) {
    SwitchRow("Disable keyboard suggestions", preferences.terminalDisableSuggestions) {
        onChange(preferences.copy(terminalDisableSuggestions = it))
    }
    SwitchRow("Tap to open keyboard", preferences.terminalTapOpensKeyboard) {
        onChange(preferences.copy(terminalTapOpensKeyboard = it))
    }
}

@Composable
internal fun AudioPlayerSettings(preferences: Preferences, onChange: (Preferences) -> Unit) {
    SwitchRow("Background play", preferences.audioBackground) {
        onChange(preferences.copy(audioBackground = it))
    }
}

@Composable
internal fun PlayerSettings(preferences: Preferences, onChange: (Preferences) -> Unit) {
    SettingsSectionHeading("Default exit behavior", divider = false)
    VideoExitBehavior.entries.forEach { behavior ->
        ChoiceRow(behavior.label, preferences.videoExitBehavior == behavior) {
            onChange(preferences.copy(videoExitBehavior = behavior))
        }
    }
    SettingsSectionHeading("Gestures")
    PlayerGestureSettings(preferences, onChange)
    SettingsSectionHeading("Subtitle appearance")
    val appearance = preferences.subtitleAppearance
    val onAppearance = { changed: SubtitleAppearance -> onChange(preferences.copy(subtitleAppearance = changed)) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SubtitleAppearancePreview(appearance, Modifier.fillMaxWidth().height(120.dp))
        SubtitleAppearanceControls(appearance, onAppearance)
        TextButton(onClick = { onAppearance(SubtitleAppearance()) }) { Text("Reset appearance") }
    }
    Spacer(Modifier.height(32.dp))
}
