package com.lunaexplorer.app.ui

import android.app.Application
import android.net.Uri
import com.lunaexplorer.app.AppGraph
import com.lunaexplorer.app.data.*
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.VirtualFolderConfig
import com.lunaexplorer.app.model.inFileVault
import com.lunaexplorer.app.storage.Secrets
import com.lunaexplorer.app.storage.VaultPasswordImportException
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.ConflictPolicy
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.PathAddressable
import com.lunaexplorer.core.isVaultEntry
import com.lunaexplorer.core.validateName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private fun networkSecret(id: String) = id.startsWith("network.") && SettingsRegistry.unit(id)?.sensitive == true

private val TransferSource.hasProtectedVaultData get() =
    vaultPasswords.isNotEmpty() || rememberedVaults.isNotEmpty() || remoteVaultCredentials.isNotEmpty()

/** An import writes through the ordinary setters, so it has the same side effects as changing each setting by hand. */
class SettingsTransfer(
    private val application: Application,
    private val graph: AppGraph,
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<BrowserState>,
    private val resolver: PathResolver,
    private val vault: VaultAccess,
    private val accounts: SmbAccounts,
    private val b2: B2Accounts,
    private val servers: TransferAccounts,
    private val persist: () -> Unit,
    private val message: (String) -> Unit,
    private val setPreferences: (Preferences) -> Unit,
    private val importVirtualFolders: (VirtualFolderConfig) -> Unit,
    private val refreshAccess: () -> Unit,
) {
    private val _preview = MutableStateFlow<TransferPreview?>(null)
    val preview: StateFlow<TransferPreview?> = _preview

    private val _unlocked = MutableStateFlow(false)
    val unlocked: StateFlow<Boolean> = _unlocked

    fun canCarryPasswords(): Boolean = graph.vault.canLock() || graph.vault.secrets.value != null

    /** [withPasswords] only has an effect while the vault is already open; this never opens it. */
    fun snapshot(withPasswords: Boolean = false): TransferSource {
        val current = state.value
        return TransferSource(
            preferences = current.preferences,
            bookmarks = current.bookmarks.filterNot { it.inFileVault },
            homeBookmarks = current.homeBookmarks.filterNot { it.inFileVault },
            folderViews = current.folderViews,
            virtualFolders = current.virtualFolders.persistent(),
            smbAccounts = current.smbAccounts,
            b2Accounts = current.b2Accounts,
            transferAccounts = current.transferAccounts,
            webDavAccounts = current.webDavAccounts,
            webDavCertificates = current.webDavCertificates,
            procedures = graph.procedures.procedures.value,
            vaultLocked = current.vaultLocked,
            openDefaults = _openDefaults.value,
            recordingLog = graph.debugLog.enabled,
            hasVaultPasswords = _hasVaultPasswords.value,
            hasRememberedVaults = _hasRememberedVaults.value,
            hasRemoteVaultCredentials = _hasRemoteVaultCredentials.value,
            // A secret can outlive its account when that was removed with the vault shut; it does not travel.
            passwords = if (withPasswords) graph.vault.secrets.value?.smbPasswords.orEmpty()
                .filterKeys { id -> current.smbAccounts.any { it.id == id } } else emptyMap(),
            transferCredentials = if (withPasswords) graph.vault.secrets.value?.transferCredentials.orEmpty()
                .filterKeys { id -> current.transferAccounts.any { it.id == id } } else emptyMap(),
            webDavLogins = if (withPasswords) graph.vault.secrets.value?.webDavLogins.orEmpty()
                .filter { (id, login) -> current.webDavAccounts.any { it.id == id && it.accepts(login) } } else emptyMap(),
            b2Keys = if (withPasswords) graph.vault.secrets.value?.b2Keys.orEmpty()
                .filterKeys { id -> current.b2Accounts.any { it.id == id } } else emptyMap(),
        )
    }

    /** Loaded asynchronously because the read shares the database lock. A flow, so the chooser redraws on arrival. */
    private val _openDefaults = MutableStateFlow<List<OpenDefault>>(emptyList())
    val openDefaults: StateFlow<List<OpenDefault>> = _openDefaults
    private val _hasVaultPasswords = MutableStateFlow(false)
    val hasVaultPasswords: StateFlow<Boolean> = _hasVaultPasswords
    private val _hasRememberedVaults = MutableStateFlow(false)
    val hasRememberedVaults: StateFlow<Boolean> = _hasRememberedVaults
    private val _hasRemoteVaultCredentials = MutableStateFlow(false)
    val hasRemoteVaultCredentials: StateFlow<Boolean> = _hasRemoteVaultCredentials

    fun loadOpenDefaults() { scope.launch {
        refreshOpenDefaults()
        withContext(Dispatchers.IO) {
            val remembered = graph.rememberedVaults.hasAny()
            _hasRememberedVaults.value = remembered
            _hasVaultPasswords.value = remembered && graph.fileVaultPasswords.hasAny(includeStaged = false)
            _hasRemoteVaultCredentials.value = remembered && graph.remoteVaultCredentials.hasAny()
        }
        graph.procedures.refresh()
    } }

    private suspend fun refreshOpenDefaults() {
        _openDefaults.value = try { graph.database.openDefaults() } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            emptyList()
        }
    }

    /** Whether [unlockForExport] opened a vault that was shut, and so has it to shut again. */
    private var openedForExport = false

    /** Opens the vault so an export can carry passwords. The caller must have authenticated the user first. */
    fun unlockForExport(ids: Set<String>): Boolean {
        val needsNetwork = ids.any(::networkSecret)
        val wasOpen = vault.isOpen
        val opened = !needsNetwork || vault.open()
        openedForExport = openedForExport || (needsNetwork && opened && !wasOpen)
        _unlocked.value = opened
        if (!opened) message("The stored passwords could not be read")
        return opened
    }

    private fun forgetUnlock() {
        if (openedForExport) vault.close()
        openedForExport = false
        _unlocked.value = false
    }

    /** Count of finished exports. The screen watches this because it may have been rebuilt since it started one. */
    private val _exported = MutableStateFlow(0)
    val exported: StateFlow<Int> = _exported

    internal fun exportToFolder(folder: NodeRef, name: String, ids: Set<String>, withPasswords: Boolean,
        verify: Boolean? = null, onDone: (Boolean) -> Unit = {}) {
        scope.launch {
            var count = 0
            val written = try {
                val document = createExportDocument(ids, withPasswords)
                count = document.values.size
                val operationId = withContext(Dispatchers.IO) {
                    queueExport(folder, name, document, verify)
                }
                val rows = graph.database.queue.first { items ->
                    items.none { it.id == operationId && (it.status == "QUEUED" || it.status == "RUNNING") }
                }
                check(rows.any { it.id == operationId && it.status == "SUCCEEDED" })
                true
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                false
            }
            message(if (written) "Exported $count ${if (count == 1) "setting" else "settings"}"
            else "The settings could not be written")
            if (written) _exported.value++
            onDone(written)
        }
    }

    internal suspend fun createExportDocument(ids: Set<String>, withPasswords: Boolean): TransferDocument {
        val selected = ids.filterTo(mutableSetOf()) { withPasswords || SettingsRegistry.unit(it)?.sensitive != true }
        val source = try {
            val networkSecrets = selected.any(::networkSecret)
            if (selected.any { SettingsRegistry.unit(it)?.sensitive == true }) check(_unlocked.value)
            if (networkSecrets) check(vault.isOpen)
            withContext(Dispatchers.IO) {
                val catalog = graph.rememberedVaults
                synchronized(catalog) {
                    snapshot(networkSecrets).copy(
                        vaultPasswords = if (VAULT_PASSWORDS in selected)
                            catalog.exportLocalPasswords().also { check(it.isNotEmpty()) } else emptyList(),
                        rememberedVaults = if (REMEMBERED_VAULTS in selected)
                            catalog.exportLocations().also { check(it.isNotEmpty()) } else emptyList(),
                        remoteVaultCredentials = if (REMOTE_VAULT_CREDENTIALS in selected)
                            catalog.exportRemoteCredentials().also { check(it.isNotEmpty()) } else emptyList(),
                    )
                }
            }
        } finally { forgetUnlock() }
        return withContext(Dispatchers.IO) {
            TransferCodec.export(source, selected, app = versionName(), written = System.currentTimeMillis())
        }
    }

    private suspend fun queueExport(folder: NodeRef, name: String, document: TransferDocument, verify: Boolean?): String {
        validateName(name)
        val provider = graph.providers.provider(folder)
        require(!folder.isVaultEntry && Feature.NETWORK !in provider.features)
        val destination = provider.stat(folder)
        require(destination.directory && Capability.CREATE in destination.capabilities)
        val path = (provider as? PathAddressable)?.pathOf(folder)
        require(path == null || !graph.incoming.ownsDirectory(path))
        val bytes = TransferCodec.encode(document).encodeToByteArray()
        return graph.settingsExportInputs.withQueuedInput(name, "application/json", bytes, graph.database::pendingSources) { source ->
            val request = OperationRequest(type = OperationType.COPY, sources = listOf(source), destination = folder,
                name = name, conflictPolicy = ConflictPolicy.KEEP_BOTH, verify = verify)
            try {
                graph.queue.enqueue(request, "Export settings")
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (graph.database.request(request.id) == null) throw failure
            }
            request.id
        }
    }

    private var importReader: Job? = null

    fun openForImport(source: Uri, onDone: (Boolean) -> Unit): Job {
        dropImport()
        return scope.launch {
            val document = withContext(Dispatchers.IO) {
                try {
                    application.contentResolver.openInputStream(source)?.use { stream ->
                        val bytes = stream.readBytes()
                        try {
                            ensureActive()
                            TransferCodec.decode(bytes.decodeToString())
                        } finally { bytes.fill(0) }
                    }
                } catch (_: Exception) {
                    ensureActive()
                    null
                }
            }
            if (document == null) {
                message("That file is not a Luna settings export")
                onDone(false); return@launch
            }
            if (!document.readable) {
                message("That export was written by a newer Luna")
                onDone(false); return@launch
            }
            refreshOpenDefaults()
            graph.procedures.refresh()
            val here = snapshot()
            // transferPathCheck is global: point it at real storage only while the preview is built.
            val known = withContext(Dispatchers.IO) { reachablePaths(document) }
            transferPathCheck = PathCheck { path -> path in known }
            val read = try { SettingsPreviewer.of(document, here) } finally {
                transferPathCheck = PathCheck { true }
            }
            _preview.value = read
            onDone(true)
        }.also { importReader = it }
    }

    /** Paths in [document] that this device can reach. One batch, so the preview does not hit storage per row. */
    private suspend fun reachablePaths(document: TransferDocument): Set<String> {
        val wanted = mutableSetOf<String>()
        val here = snapshot()
        document.values.forEach { (id, value) ->
            val unit = SettingsRegistry.unit(id) ?: return@forEach
            unit.items?.invoke(value, here)?.forEach { item ->
                if (item.probe.isNotBlank()) wanted += item.probe
            }
        }
        val installed by lazy {
            runCatching {
                application.packageManager.getInstalledPackages(0).mapTo(HashSet()) { it.packageName }
            }.getOrDefault(emptySet())
        }
        return wanted.filterTo(HashSet()) { path ->
            when {
                path.startsWith(APP_TARGET) -> {
                    val target = path.removePrefix(APP_TARGET)
                    // A component name carries the package before the slash.
                    installed.any { it == target.substringBefore('/') }
                }
                // Paths are used exactly as written.
                path.startsWith("/") -> runCatching { File(path).exists() }.getOrDefault(false)
                else -> resolver.locate(path) != null
            }
        }
    }

    fun dropImport() {
        importReader?.cancel()
        importReader = null
        _preview.value = null
    }

    fun needsAuthentication(chosen: Set<String>, items: Map<String, Set<String>>): Boolean {
        val read = _preview.value ?: return false
        val before = snapshot()
        val after = SettingsPreviewer.apply(read, before, chosen, items).source
        val changesLock = after.vaultLocked != before.vaultLocked && (!after.vaultLocked || vault.canLock())
        val writesSecrets = after.passwords != before.passwords || after.b2Keys != before.b2Keys ||
            after.transferCredentials != before.transferCredentials
        return changesLock || after.hasProtectedVaultData || (writesSecrets && !vault.usable())
    }

    fun import(chosen: Set<String>, items: Map<String, Set<String>>, authenticated: Boolean = false, onDone: () -> Unit) {
        val read = _preview.value ?: return
        scope.launch {
            val before = snapshot()
            val result = SettingsPreviewer.apply(read, before, chosen, items)
            val after = result.source
            if (!authenticated && after.hasProtectedVaultData) {
                message(when {
                    after.rememberedVaults.isNotEmpty() -> "Authenticate to import remembered vaults"
                    after.remoteVaultCredentials.isNotEmpty() -> "Authenticate to import saved remote vault credentials"
                    else -> "Authenticate to import saved vault passwords"
                })
                return@launch
            }

            // Lists and accounts first, so the preference write below publishes settled state. vaultLocked is
            // not copied: it identifies the vault's key and may only change through setLocked, which re-encrypts.
            state.update {
                it.copy(
                    bookmarks = after.bookmarks,
                    homeBookmarks = after.homeBookmarks,
                    folderViews = after.folderViews,
                    smbAccounts = after.smbAccounts,
                    b2Accounts = after.b2Accounts,
                    transferAccounts = after.transferAccounts,
                    webDavAccounts = after.webDavAccounts,
                    webDavCertificates = after.webDavCertificates,
                )
            }
            accounts.apply()
            b2.apply()
            servers.apply()
            graph.webDavAccounts = after.webDavAccounts
            graph.applyWebDavCertificates(after.webDavCertificates)
            // Another key or bucket sees other files, so listings saved under the old one go.
            after.b2Accounts.forEach { arrived ->
                val held = before.b2Accounts.firstOrNull { it.id == arrived.id }
                if (held != null && (held.keyId != arrived.keyId || held.bucket != arrived.bucket)) b2.clearCache(arrived.id)
            }

            if (after.openDefaults != before.openDefaults) {
                after.openDefaults.forEach {
                    runCatching { graph.database.rememberOpenDefault(it.key, it.target, it.mime, it.label) }
                }
            }
            val refusals = mutableListOf<Pair<String, String>>()
            var applied = result.applied.size
            if (after.rememberedVaults.isNotEmpty()) {
                try {
                    withContext(Dispatchers.IO) { graph.rememberedVaults.importLocations(after.rememberedVaults) }
                    _hasRememberedVaults.value = true
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    applied--
                    refusals += requireNotNull(SettingsRegistry.unit(REMEMBERED_VAULTS)).label to "they could not be written"
                }
            }
            if (after.remoteVaultCredentials.isNotEmpty()) {
                try {
                    withContext(Dispatchers.IO) { graph.rememberedVaults.importRemoteCredentials(after.remoteVaultCredentials) }
                    _hasRemoteVaultCredentials.value = true
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    applied--
                    refusals += requireNotNull(SettingsRegistry.unit(REMOTE_VAULT_CREDENTIALS)).label to
                        if (error is IllegalArgumentException) "remember the matching vault locations first" else "they could not be written"
                }
            }
            if (after.vaultPasswords.isNotEmpty()) {
                val label = requireNotNull(SettingsRegistry.unit(VAULT_PASSWORDS)).label
                try {
                    withContext(Dispatchers.IO) { graph.rememberedVaults.importLocalPasswords(after.vaultPasswords) }
                    _hasVaultPasswords.value = true
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    val installed = (error as? VaultPasswordImportException)?.imported ?: 0
                    if (installed == 0) applied--
                    else _hasVaultPasswords.value = true
                    refusals += label to if (error is IllegalArgumentException) "remember the matching vault locations first"
                        else "$installed of ${after.vaultPasswords.size} written"
                }
            }
            if (after.procedures != before.procedures) {
                try {
                    graph.procedures.replace(after.procedures)
                    graph.procedureScheduler.synchronize()
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    refusals += "Stored procedures" to "they could not be written"
                }
            }
            // A secret whose account no longer exists is dropped.
            if (after.passwords != before.passwords) {
                val known = state.value.smbAccounts.mapTo(HashSet()) { it.id }
                writeSecrets(after.passwords, known, "server") {
                    it.copy(smbPasswords = (it.smbPasswords + after.passwords).filterKeys { id -> id in known })
                }?.let { refusals += "Stored passwords" to it }
            }
            if (after.b2Keys != before.b2Keys) {
                val known = state.value.b2Accounts.mapTo(HashSet()) { it.id }
                writeSecrets(after.b2Keys, known, "account") {
                    it.copy(b2Keys = (it.b2Keys + after.b2Keys).filterKeys { id -> id in known })
                }?.let { refusals += "Stored B2 keys" to it }
            }
            if (after.transferCredentials != before.transferCredentials) {
                val known = state.value.transferAccounts.mapTo(HashSet()) { it.id }
                writeSecrets(after.transferCredentials, known, "server") {
                    it.copy(transferCredentials = (it.transferCredentials + after.transferCredentials).filterKeys { id -> id in known })
                }?.let { refusals += "Stored FTP/SFTP credentials" to it }
            }
            if (after.webDavLogins != before.webDavLogins) {
                val known = state.value.webDavAccounts.associateBy { it.id }
                writeSecrets(after.webDavLogins, known.keys, "server") {
                    it.copy(webDavLogins = (it.webDavLogins + after.webDavLogins)
                        .filter { (id, login) -> known[id]?.accepts(login) == true })
                }?.let { refusals += "Stored WebDAV passwords" to it }
            }
            // Passwords first, then the lock: relocking rewrites the file the passwords just went into.
            if (after.vaultLocked != before.vaultLocked && !vault.setLocked(after.vaultLocked)) {
                refusals += requireNotNull(SettingsRegistry.unit("network.vaultLocked")).label to "the vault could not be rewritten"
            }
            if (after.recordingLog != before.recordingLog) graph.debugLog.setRecording(after.recordingLog)

            withContext(Dispatchers.IO) {
                (before.transferAccounts + after.transferAccounts).map { it.id }.distinct().forEach {
                    graph.ftp.disconnect(it)
                    graph.sftp.disconnect(it)
                }
            }

            // Preferences last, through setPreferences for its side effects.
            if (after.virtualFolders != before.virtualFolders) importVirtualFolders(after.virtualFolders)
            setPreferences(after.preferences)
            persist()
            refreshAccess()

            message(summary(result, applied, refusals))
            if (_preview.value === read) {
                _preview.value = null
                onDone()
            }
        }
    }

    private fun <T> writeSecrets(incoming: Map<String, T>, known: Set<String>, owner: String, merge: (Secrets) -> Secrets): String? {
        if (!vault.open()) return "the vault is locked"
        val secrets = graph.vault.secrets.value ?: return "the vault could not be read"
        val orphaned = incoming.keys.count { it !in known }
        return runCatching {
            graph.vault.save(merge(secrets), state.value.vaultLocked)
            if (orphaned > 0) "$orphaned had no $owner here to belong to" else null
        }.getOrElse { "they could not be written" }
    }

    private fun summary(result: TransferResult, applied: Int, refusals: List<Pair<String, String>>): String {
        val head = "Imported $applied ${if (applied == 1) "setting" else "settings"}"
        val unreadable = "${result.refused.size} could not be read".takeIf { result.refused.isNotEmpty() }
        val failed = refusals.joinToString("; ") { (what, why) -> "$what: $why" }.ifBlank { null }
        return listOfNotNull(head, unreadable, failed).joinToString("  ·  ")
    }

    private fun versionName(): String = runCatching {
        application.packageManager.getPackageInfo(application.packageName, 0).versionName.orEmpty()
    }.getOrDefault("")
}
