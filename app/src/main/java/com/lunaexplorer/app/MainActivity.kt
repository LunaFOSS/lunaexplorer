package com.lunaexplorer.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import com.lunaexplorer.app.storage.OpenCandidate
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import com.lunaexplorer.app.storage.Shortcuts
import com.lunaexplorer.app.storage.ViewerAdvertising
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lunaexplorer.app.storage.DeviceStorage
import com.lunaexplorer.app.storage.ExternalStreamService
import com.lunaexplorer.app.storage.ShareStream
import com.lunaexplorer.app.storage.fileShareChooser
import com.lunaexplorer.app.storage.storageUri
import com.lunaexplorer.app.ui.ActivityPictureInPicture
import com.lunaexplorer.app.ui.BrowserViewModel
import com.lunaexplorer.app.ui.FilePickerActions
import com.lunaexplorer.app.ui.LocalAppScreenLock
import com.lunaexplorer.app.ui.LocalPictureInPicture
import com.lunaexplorer.app.ui.LocalVaultOverview
import com.lunaexplorer.app.ui.LocalVaultThumbnailsVisible
import com.lunaexplorer.app.ui.VaultOverview
import com.lunaexplorer.app.ui.LunaActions
import com.lunaexplorer.app.ui.LunaApp
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.work.OperationNotifications
import com.lunaexplorer.app.work.ProcedureNotifications
import com.lunaexplorer.app.terminal.TerminalService
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.UUID

private fun Intent.opensOperations() = action == ProcedureNotifications.ACTION || action == OperationNotifications.ACTION

open class MainActivity : FragmentActivity() {
    private val graph get() = (application as LunaApplication).graph
    private lateinit var vm: BrowserViewModel
    private val requestedFolder = mutableStateOf<String?>(null)
    private val requestedFile = mutableStateOf<ViewerAdvertising.FileRequest?>(null)
    private val requestedQueue = mutableStateOf(false)
    private val requestedTerminal = mutableStateOf(false)
    private var filePicker: FilePickerRequest? = null
    private var returningFiles by mutableStateOf(false)
    private lateinit var pictureInPicture: ActivityPictureInPicture
    private lateinit var authentication: DeviceAuthentication
    private lateinit var screenLock: AppScreenLock
    private val vaultOverview = VaultOverview(this)
    private var resumed = false
    private var topResumed = true
    private var vaultThumbnailsForeground by mutableStateOf(false)

    private fun vaultThumbnailForeground(foreground: Boolean) {
        if (!foreground) graph.thumbnails.setVaultThumbnailsForeground(false)
        vaultThumbnailsForeground = foreground
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        vaultOverview.windowFocusChanged(hasFocus)
        if (hasFocus) window.decorView.requestApplyInsets()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        window.decorView.requestApplyInsets()
    }

    @androidx.annotation.RequiresApi(30)
    private fun useSettledBrowserInsets() {
        // Rotation can interrupt bar animations and leave Compose waiting for onEnd before applying new insets.
        findViewById<View>(android.R.id.content).setWindowInsetsAnimationCallback(
            object : WindowInsetsAnimation.Callback(DISPATCH_MODE_STOP) {
                override fun onProgress(insets: WindowInsets, runningAnimations: List<WindowInsetsAnimation>) = insets
            }
        )
    }

    override fun onUserLeaveHint() {
        if (::pictureInPicture.isInitialized) pictureInPicture.leaving()
        vaultThumbnailForeground(false)
        super.onUserLeaveHint()
    }

    override fun onPause() {
        resumed = false
        vaultThumbnailForeground(false)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        vaultThumbnailForeground(topResumed)
    }

    @androidx.annotation.RequiresApi(29)
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        topResumed = isTopResumedActivity
        if (!topResumed && ::pictureInPicture.isInitialized) pictureInPicture.leaving()
        vaultThumbnailForeground(resumed && topResumed)
        if (::screenLock.isInitialized) screenLock.topResumed(isTopResumedActivity)
        super.onTopResumedActivityChanged(isTopResumedActivity)
    }

    // App-launched activities also trigger auto-enter PiP; startActivity routes through this override.
    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        if (::pictureInPicture.isInitialized) pictureInPicture.launching(true)
        try {
            super.startActivityForResult(intent, requestCode, options)
        } catch (error: RuntimeException) {
            // Nothing pauses this activity when the launch fails, so nothing would clear the flag.
            if (::pictureInPicture.isInitialized) pictureInPicture.launching(false)
            throw error
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        Shortcuts.folderFrom(intent)?.let { requestedFolder.value = it }
        ViewerAdvertising.fileRequestFrom(intent)?.let { requestedFile.value = it }
        if (intent.opensOperations()) requestedQueue.value = true
        if (intent.action == TerminalService.ACTION_OPEN) requestedTerminal.value = true
    }

    override fun onStart() {
        if (::vm.isInitialized && ++startedBrowsers == 1) graph.fileVaults.foreground()
        super.onStart()
    }

    override fun onStop() {
        if (::vm.isInitialized && --startedBrowsers == 0 && !isChangingConfigurations) {
            graph.fileVaults.background(vm.state.value.preferences.vaultLockTimeoutMinutes)
        }
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (this is FilePickerActivity) {
            filePicker = runCatching { FilePickerRequest.from(intent) }.getOrNull()
            if (filePicker == null) { finish(); return }
        }
        val request = filePicker
        val appGraph = graph
        vm = ViewModelProvider(this, viewModelFactory {
            initializer { BrowserViewModel(application, appGraph, request?.let { { ref -> it.allowsLocation(ref, appGraph.providers) } }) }
        })[BrowserViewModel::class.java]
        authentication = DeviceAuthentication(this)
        requestedFolder.value = Shortcuts.folderFrom(intent)
        // On recreation the ViewModel already holds whatever this intent opened.
        if (savedInstanceState == null) requestedFile.value = ViewerAdvertising.fileRequestFrom(intent)
        if (savedInstanceState == null) requestedQueue.value = intent.opensOperations()
        if (savedInstanceState == null) requestedTerminal.value = intent.action == TerminalService.ACTION_OPEN
        pictureInPicture = ActivityPictureInPicture(this)
        screenLock = AppScreenLock(this, vaultOverview, appGraph.appScreenLockGrace)
        lifecycleScope.launch {
            combine(vm.state, appGraph.appScreenLockSettings) { state, liveLock ->
                if (!state.ready) null
                else if (request != null && liveLock != null) liveLock
                else state.preferences.appScreenLockSettings
            }.filterNotNull().collect(screenLock::configure)
        }
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 30) useSettledBrowserInsets()
        setContent {
            val state by vm.state.collectAsStateWithLifecycle()
            val canAccess = screenLock.canAccess
            val showVaultThumbnails = vaultThumbnailsForeground && canAccess
            SideEffect {
                graph.thumbnails.setVaultThumbnailsForeground(vaultThumbnailsForeground && screenLock.canAccess)
            }
            val volumes = graph.fileVaults
            val timeoutMessage by volumes.timeoutMessage.collectAsStateWithLifecycle()
            LaunchedEffect(timeoutMessage) {
                timeoutMessage?.let { message ->
                    vm.showMessage(message)
                    volumes.timeoutMessage.compareAndSet(message, null)
                }
            }
            val pendingQueue by requestedQueue
            LaunchedEffect(canAccess, pendingQueue) {
                if (canAccess && pendingQueue) {
                    requestedQueue.value = false
                    vm.showOverlay(Overlay.Queue)
                }
            }
            val pendingTerminal by requestedTerminal
            LaunchedEffect(canAccess, pendingTerminal) {
                if (canAccess && pendingTerminal) {
                    requestedTerminal.value = false
                    vm.showOverlay(Overlay.Terminal())
                }
            }

            // Wait for the session to be restored, or the restored tab would replace these.
            val pending by requestedFolder
            LaunchedEffect(canAccess, pending) {
                val path = pending
                if (canAccess && path != null) {
                    requestedFolder.value = null
                    vm.goTo(path)
                }
            }
            val pendingFile by requestedFile
            LaunchedEffect(canAccess, pendingFile) {
                val request = pendingFile
                if (canAccess && request != null) {
                    requestedFile.value = null
                    when (request) {
                        is ViewerAdvertising.ViewRequest -> vm.openExternal(request.uri, request.type, request.save)
                        is ViewerAdvertising.ShareRequest -> vm.openShared(request.uris, request.type)
                    }
                }
            }
            val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                if (result.resultCode == RESULT_OK) result.data?.let { data -> data.data?.let { vm.grantFolder(it, data.flags) } }
            }
            val settingsReader = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) vm.transfer.openForImport(uri) { }
            }
            val legacyStorage = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { vm.refreshAccess() }
            val fullAccess = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                vm.refreshAccess()
                val fallback = DeviceStorage.legacyPermissions()
                if (!DeviceStorage.hasFullAccess(this@MainActivity) && fallback.isNotEmpty()) legacyStorage.launch(fallback)
            }
            LifecycleResumeEffect(Unit) {
                vm.refreshAccess()
                onPauseOrDispose { }
            }

            var notificationRequested by rememberSaveable { mutableStateOf(false) }
            val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
                if (allowed) TerminalService.refreshNotification()
                else vm.showMessage("Enable notifications in Android settings to see background progress.")
            }
            val working = state.operations.any { it.status == "QUEUED" || it.status == "RUNNING" }
            val unlockedVaults by volumes.unlocked.collectAsStateWithLifecycle()
            val playbackAlerts = state.preferences.run {
                appScreenLock && (!playbackWhileAppLocked || !pipWhileAppLocked)
            }
            val needsNotifications = working || unlockedVaults.isNotEmpty() || playbackAlerts
            LaunchedEffect(needsNotifications, canAccess) {
                if (request == null && !notificationRequested && canAccess && needsNotifications && Build.VERSION.SDK_INT >= 33 &&
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    notificationRequested = true
                    notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }

            if (!screenLock.hasOpened) return@setContent
            val pip = pictureInPicture.takeUnless { request != null }
            CompositionLocalProvider(LocalPictureInPicture provides pip, LocalVaultOverview provides vaultOverview,
                LocalVaultThumbnailsVisible provides showVaultThumbnails, LocalAppScreenLock provides screenLock) {
                LunaApp(vm, LunaActions(
                    filePicker = request?.let {
                        FilePickerActions(it.allowMultiple, { entry -> it.accepts(entry, graph.providers) }, returningFiles, ::finish)
                    },
                    grantFolder = { path ->
                        try {
                            folderPicker.launch(DeviceStorage.pickerIntent(this, path))
                        } catch (_: ActivityNotFoundException) {
                            vm.showMessage("This device does not provide Android's folder picker")
                        }
                    },
                    shareFiles = ::shareFiles,
                    openWith = { entry, candidate, type -> openEntry(entry, type, candidate) },
                    shareReport = { id -> shareReport(id, vm) },
                    requestNotifications = {
                        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this@MainActivity,
                                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                            notificationRequested = true
                            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    requestFullAccess = {
                        val intents = DeviceStorage.fullAccessSettingsIntents(this)
                        if (intents.isEmpty()) {
                            val permissions = DeviceStorage.legacyPermissions()
                            if (permissions.isEmpty()) vm.showMessage("This Android version has no broader storage access to grant")
                            else legacyStorage.launch(permissions)
                        } else if (!launchFirst(intents) { fullAccess.launch(it) }) {
                            vm.showMessage("This device does not expose the all-files access setting")
                        }
                    },
                    unlockVault = { onDone -> lifecycleScope.launch {
                        onDone(authentication.authenticate("Unlock Luna's credentials",
                            "The passwords and keys for your accounts are kept behind this"))
                    } },
                    authenticateFileVault = { authentication.authenticate("Vault password") },
                    authenticateVaultHub = { authentication.authenticate("Remembered vaults") },
                    openSettings = {
                        try {
                            // Some providers hand JSON out under a generic type, so take anything.
                            settingsReader.launch(arrayOf("application/json", "text/plain", "*/*"))
                        } catch (_: ActivityNotFoundException) {
                            vm.showMessage("This device has no file picker")
                        }
                    },
                    openSystemBrowser = { path ->
                        val intents = DeviceStorage.systemBrowseIntents(this, path, state.preferences.newSystemFilesWindow)
                        if (!launchFirst(intents) { startActivity(it) }) {
                            try {
                                folderPicker.launch(DeviceStorage.pickerIntent(this, path, forSystemBrowser = true))
                            } catch (_: ActivityNotFoundException) {
                                vm.showMessage("No installed app can browse this folder")
                            }
                        }
                    },
                )) { secure, protectRecents ->
                    vaultOverview.browser(protectRecents, secure)
                }
            }
        }
    }

    override fun onDestroy() {
        vaultOverview.close()
        if (::authentication.isInitialized) authentication.close()
        super.onDestroy()
    }

    private inline fun launchFirst(intents: List<Intent>, launch: (Intent) -> Unit): Boolean {
        for (intent in intents) {
            try {
                launch(intent)
                return true
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
        }
        return false
    }

    private fun shareReport(id: String, vm: BrowserViewModel) {
        lifecycleScope.launch {
            try {
                graph.temporaryCopies.requireCopy("Luna needs a local copy of the report to share with another app.")
                val report = withContext(Dispatchers.IO) {
                    val directory = File(cacheDir, "reports").apply { mkdirs() }
                    directory.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 86_400_000L }?.forEach { it.delete() }
                    File(directory, "LunaExplorer-operation-${UUID.randomUUID()}.txt").also {
                        graph.database.exportReport(id, it)
                    }
                }
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", report)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"; putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri("Luna operation report", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "Share operation report"))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { vm.showMessage("Could not export report: ${error.message}") }
        }
    }

    private suspend fun shareFiles(entries: List<Entry>): String? {
        if (entries.isEmpty()) return null
        val request = filePicker
        if (request != null) {
            if (returningFiles || !screenLock.canAccess) return null
            if ((!request.allowMultiple && entries.size != 1) || entries.any { !request.accepts(it, graph.providers) }) {
                return "Choose a file that matches the request"
            }
            returningFiles = true
        }
        val vaultFiles = entries.filter { it.ref.isVaultEntry }
        var vaultUris = emptyList<Uri>()
        var handoff: Closeable? = null
        return try {
            val ordinary = withContext(Dispatchers.IO) {
                entries.filterNot { it.ref.isVaultEntry }.associate { entry ->
                    val current = graph.providers.provider(entry.ref).stat(entry.ref)
                    require(!current.directory && Capability.READ in current.capabilities) { "Choose a readable file to open or share" }
                    require(request == null || request.accepts(current, graph.providers)) { "File type or location changed" }
                    entry.ref to ShareStream(current, storageUri(this@MainActivity, graph.providers, entry.ref))
                }
            }
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return null
            if (vaultFiles.isNotEmpty()) vaultUris = graph.vaultShares.create(vaultFiles)
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return null
            handoff = ExternalStreamService.prepareShares(this, ordinary.values.map { it.uri to it.entry.name })
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return null
            if (vaultFiles.any { !graph.fileVaults.allowsAccess(it.ref.provider) }) return "Vault locked"
            val grants = vaultUris.iterator()
            val files = entries.map { entry ->
                if (entry.ref.isVaultEntry) {
                    val uri = grants.next()
                    ShareStream(graph.vaultShares.entry(uri), uri)
                } else ordinary.getValue(entry.ref)
            }
            if (request == null) startActivity(fileShareChooser(files))
            else {
                if (!screenLock.canAccess || isFinishing) return null
                require(files.all { request.accepts(it.entry, graph.providers) }) { "File type or location changed" }
                setResult(RESULT_OK, filePickerResult(files))
                finish()
            }
            vaultUris = emptyList()
            handoff = null
            null
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: ActivityNotFoundException) { "No installed app can share this file type" }
        catch (error: Exception) {
            when {
                request != null && vaultFiles.isEmpty() -> "Could not return the selected files: ${error.message}"
                vaultFiles.isEmpty() && entries.size == 1 -> "Could not share the file: ${error.message}"
                vaultFiles.isEmpty() -> "Could not share the files: ${error.message}"
                error is java.io.FileNotFoundException -> "Vault file unavailable. Select it again."
                entries.size == 1 -> "Could not share the vault file"
                else -> "Could not share the selected files"
            }
        } finally {
            vaultUris.forEach(graph.vaultShares::revoke)
            handoff?.close()
            if (request != null) returningFiles = false
        }
    }

    private fun openEntry(entry: Entry, typeOverride: String?, candidate: OpenCandidate) {
        lifecycleScope.launch {
            var handoff: Closeable? = null
            try {
                val current = withContext(Dispatchers.IO) { graph.providers.provider(entry.ref).stat(entry.ref) }
                require(!current.directory && Capability.READ in current.capabilities) { "Choose a readable file to open or share" }
                val uri = storageUri(this@MainActivity, graph.providers, current.ref)
                val declared = typeOverride?.takeIf { it.contains('/') } ?: current.mimeType
                val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, declared)
                intent.clipData = ClipData.newRawUri(current.name, uri)
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val streamingType = declared.takeIf { it.startsWith("audio/") || it.startsWith("video/") }
                    ?: current.mimeType
                handoff = ExternalStreamService.prepare(this@MainActivity, uri, current.name, streamingType, share = false)
                intent.setComponent(ComponentName(candidate.packageName, candidate.activityName))
                startActivity(intent)
                // Opening the URI acquires descriptor leases; an unused handoff expires automatically.
                handoff = null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: ActivityNotFoundException) { vm.showMessage("No installed app can open this file type") }
            catch (error: Exception) { vm.showMessage("Could not open the file: ${error.message}") }
            finally { handoff?.close() }
        }
    }

    private companion object { var startedBrowsers = 0 }
}
