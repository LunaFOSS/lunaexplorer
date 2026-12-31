package com.lunaexplorer.app

import com.lunaexplorer.app.storage.NetworkAccounts
import android.app.Application
import android.os.Build
import com.lunaexplorer.app.data.FileAnnotations
import com.lunaexplorer.app.data.LunaDatabase
import com.lunaexplorer.app.data.ProcedureStore
import com.lunaexplorer.app.debug.DebugLog
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.storage.ApkInstaller
import com.lunaexplorer.app.storage.AppInventory
import com.lunaexplorer.app.storage.CredentialVault
import com.lunaexplorer.app.storage.ClipFiles
import com.lunaexplorer.app.storage.MetadataShareFiles
import com.lunaexplorer.app.storage.RemoteFailure
import com.lunaexplorer.app.storage.DeviceStorage
import com.lunaexplorer.app.storage.FileInspector
import com.lunaexplorer.app.storage.FileVaults
import com.lunaexplorer.app.storage.FileVaultPasswords
import com.lunaexplorer.app.storage.RemoteVaultCredentials
import com.lunaexplorer.app.storage.RememberedVaults
import com.lunaexplorer.app.storage.IncomingStorageProvider
import com.lunaexplorer.app.storage.LunaDocumentsProvider
import com.lunaexplorer.app.storage.TemporaryCopies
import com.lunaexplorer.app.model.TemporaryCopyMode
import com.lunaexplorer.app.storage.KeystoreVaultKeys
import com.lunaexplorer.app.storage.LocalRoot
import com.lunaexplorer.app.storage.LocalStorageProvider
import com.lunaexplorer.app.storage.MemoryOperationInputs
import com.lunaexplorer.app.storage.MediaIndex
import com.lunaexplorer.app.storage.OpenTargets
import com.lunaexplorer.app.storage.PathProbe
import com.lunaexplorer.app.storage.SafStorageProvider
import com.lunaexplorer.app.storage.Shortcuts
import com.lunaexplorer.app.storage.StorageAnalysis
import com.lunaexplorer.app.storage.SystemNames
import com.lunaexplorer.app.storage.SystemProbe
import com.lunaexplorer.app.storage.ThumbnailLoader
import com.lunaexplorer.app.storage.VaultShares
import com.lunaexplorer.app.storage.VaultSubtitleInputs
import com.lunaexplorer.app.storage.VaultIncomingInputs
import com.lunaexplorer.app.storage.VaultKeys
import com.lunaexplorer.app.storage.VirtualFolderIndex
import com.lunaexplorer.app.storage.b2.B2Account
import com.lunaexplorer.app.storage.b2.B2Connector
import com.lunaexplorer.app.storage.b2.B2ListingCache
import com.lunaexplorer.app.storage.b2.B2SdkConnector
import com.lunaexplorer.app.storage.b2.B2StorageProvider
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificate
import com.lunaexplorer.app.storage.shizuku.AssistedLocalProvider
import com.lunaexplorer.app.storage.shizuku.ShizukuGateway
import com.lunaexplorer.app.storage.shizuku.ShizukuLink
import com.lunaexplorer.app.storage.shizuku.SystemShizuku
import com.lunaexplorer.app.storage.smb.SmbAccount
import com.lunaexplorer.app.storage.smb.SmbConnector
import com.lunaexplorer.app.storage.smb.SmbStorageProvider
import com.lunaexplorer.app.storage.smb.SmbjConnector
import com.lunaexplorer.app.storage.transfer.FtpConnector
import com.lunaexplorer.app.storage.transfer.SshjConnector
import com.lunaexplorer.app.storage.transfer.TransferAccount
import com.lunaexplorer.app.storage.transfer.TransferConnector
import com.lunaexplorer.app.storage.transfer.TransferCredentials
import com.lunaexplorer.app.storage.transfer.TransferStorageProvider
import com.lunaexplorer.app.storage.transfer.TransferProtocol
import com.lunaexplorer.app.storage.storageUri
import com.lunaexplorer.app.storage.webdav.WebDavAccount
import com.lunaexplorer.app.storage.webdav.WebDavStorageProvider
import com.lunaexplorer.app.work.OperationQueue
import com.lunaexplorer.app.work.VaultNotifications
import com.lunaexplorer.app.work.VaultTimeoutAlarm
import com.lunaexplorer.app.work.ProcedureScheduler
import com.lunaexplorer.core.ArchiveEngine
import com.lunaexplorer.core.ArchiveProvider
import com.lunaexplorer.core.DigestEngine
import com.lunaexplorer.core.FolderSizer
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationEngine
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.RecycleBin
import com.lunaexplorer.core.SearchEngine
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.VAULT_PROVIDER_PREFIX
import com.lunaexplorer.core.sweepArchiveStaging
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class AppGraph(
    private val application: Application,
    probe: PathProbe = SystemProbe,
    smbConnector: SmbConnector = SmbjConnector(),
    b2Connector: B2Connector = B2SdkConnector(),
    vaultKeys: VaultKeys = KeystoreVaultKeys(application),
    shizukuGateway: ShizukuGateway = SystemShizuku(application),
    ftpConnector: TransferConnector = FtpConnector(),
    sftpConnector: TransferConnector = SshjConnector(),
) : NetworkAccounts {
    val debugLog: DebugLog = DebugLog.installed ?: DebugLog.install(application)
    val database = LunaDatabase(application)
    internal val temporaryCopies = TemporaryCopies({ LunaDocumentsProvider.writeFlagsChanged(application) }) {
        database.loadSession()?.preferences?.temporaryCopies ?: TemporaryCopyMode.ALLOW
    }
    val local = LocalStorageProvider(names = SystemNames(application), probe = probe)
    val saf = SafStorageProvider(application)
    // Swept at startup: a process killed mid-read leaves its staged archive copies behind.
    private val archiveStaging: File = File(application.cacheDir, "archive-stage")
        .apply { mkdirs(); sweepArchiveStaging(this) }
    // The registry is looked up lazily because it is built below and contains this provider.
    val insideArchives: ArchiveProvider = ArchiveProvider({ providers }, stagingDirectory = archiveStaging,
        beforeCopy = temporaryCopies::requireCopy)
    val vault = CredentialVault(File(application.filesDir, "vault/credentials"), vaultKeys)
    internal val fileVaultPasswords = FileVaultPasswords(File(application.noBackupFilesDir, "vault-passwords"), vaultKeys)
    internal val remoteVaultCredentials = RemoteVaultCredentials(File(application.noBackupFilesDir, "remote-vault-credentials"), vaultKeys)
    internal val rememberedVaults = RememberedVaults(File(application.noBackupFilesDir, "remembered-vaults"), vaultKeys, fileVaultPasswords, remoteVaultCredentials)
    @Volatile override var smbAccounts: List<SmbAccount> = emptyList()
    val smb = SmbStorageProvider(
        accounts = { smbAccounts },
        withPassword = { account -> vault.secrets.value?.let { account.copy(password = it.smbPasswords[account.id].orEmpty()) } },
        connector = smbConnector,
    )
    @Volatile override var b2Accounts: List<B2Account> = emptyList()
    val b2 = B2StorageProvider(
        accounts = { b2Accounts },
        withKey = { account -> vault.secrets.value?.let { account.copy(applicationKey = it.b2Keys[account.id].orEmpty()) } },
        connector = b2Connector,
        beforeCopy = temporaryCopies::requireCopy,
        cache = B2ListingCache(File(application.cacheDir, "b2-listings")),
        // Swept at startup: a process killed mid-upload leaves the part it was holding behind.
        staging = File(application.cacheDir, "b2-uploads").apply { deleteRecursively(); mkdirs() },
    )
    @Volatile override var transferAccounts: List<TransferAccount> = emptyList()
    private fun transferCredentials(account: TransferAccount): TransferCredentials {
        if (account.anonymous && account.protocol == TransferProtocol.FTP) {
            return TransferCredentials()
        }
        val secrets = vault.secrets.value ?: throw RemoteFailure(StorageError.AUTH, "The vault is locked")
        return secrets.transferCredentials[account.id] ?: TransferCredentials()
    }
    val ftp = TransferStorageProvider("ftp", { transferAccounts }, ::transferCredentials, ftpConnector)
    val sftp = TransferStorageProvider("sftp", { transferAccounts }, ::transferCredentials, sftpConnector)
    @Volatile override var webDavAccounts: List<WebDavAccount> = emptyList()
    private val webDavTrustLock = Any()
    private var webDavTrustRestored = false
    private var rememberedWebDavCertificates: Map<String, String> = emptyMap()
    private val sessionWebDavCertificates = mutableMapOf<String, WebDavCertificate>()
    internal val webDav = WebDavStorageProvider({ webDavAccounts },
        { account -> vault.secrets.value?.webDavLogins?.get(account.id) }, certificateFor = ::webDavCertificate)
    val incoming = IncomingStorageProvider(application, temporaryCopies::requireCopy)
    val shizuku = ShizukuLink(shizukuGateway, CoroutineScope(SupervisorJob() + Dispatchers.Default), roots = { local.definitions() })
    // [local] stays the plain provider for callers that only map paths; everything that opens files goes through the registry.
    private val assistedLocal = AssistedLocalProvider(local, application.packageName) { shizuku.files }
    internal val clipFiles = ClipFiles(File(application.filesDir, "video-clips"), probe)
    private fun vaultAccessAllowed(id: String) = fileVaults.allowsAccess(id)
    internal val vaultSubtitleInputs = VaultSubtitleInputs(::vaultAccessAllowed)
    internal val vaultIncomingInputs = VaultIncomingInputs(File(application.cacheDir, "vault-incoming"), incoming, ::vaultAccessAllowed)
    internal val vaultImageInputs = MemoryOperationInputs("${VAULT_PROVIDER_PREFIX}image-inputs", "Image", ::vaultAccessAllowed)
    internal val vaultChecksumInputs = MemoryOperationInputs("${VAULT_PROVIDER_PREFIX}checksum-inputs", "Checksum manifest", ::vaultAccessAllowed)
    internal val settingsExportInputs = MemoryOperationInputs("settings-export-inputs", "Settings")
    val providers: ProviderRegistry = ProviderRegistry(listOf(assistedLocal, saf, insideArchives, smb, b2, b2.versionFiles, ftp, sftp, webDav, incoming,
        clipFiles.provider, vaultSubtitleInputs, vaultIncomingInputs, vaultImageInputs, vaultChecksumInputs, settingsExportInputs))
    internal val virtualIndex = VirtualFolderIndex(application, providers)
    @Volatile internal var virtualSourceProviders = emptySet<String>()
    internal val virtualFolderChanges = Channel<Set<NodeRef>>(Channel.UNLIMITED)

    /** Whether Android closes [ref] to file managers (Android/data and Android/obb since Android 11). */
    fun closedToApps(ref: NodeRef): Boolean = assistedLocal.closes(ref)
    internal val annotations = FileAnnotations(database, providers, clipFiles.provider.id)
    val procedures = ProcedureStore(application)
    val procedureScheduler = ProcedureScheduler(application, procedures)
    val queue = OperationQueue(application, database) {
        clipFiles.discardFinished(database::pendingSources)
        incoming.discardFinishedCopies(database::pendingSources)
        vaultSubtitleInputs.discardFinished(database::pendingSources)
        vaultIncomingInputs.discardFinished(database::pendingSources)
        vaultImageInputs.discardFinished(database::pendingSources)
        vaultChecksumInputs.discardFinished(database::pendingSources)
        settingsExportInputs.discardFinished(database::pendingSources)
    }
    internal val vaultShares = VaultShares(application, providers, withinVaultDeadline = { fileVaults.withinAccessDeadline() })
    internal val metadataShares = MetadataShareFiles(application)
    val fileVaults: FileVaults = FileVaults(providers, { id ->
        var failed = false
        var cancelled: kotlinx.coroutines.CancellationException? = null
        for (revoke in listOf(vaultShares::revokeMount, vaultSubtitleInputs::revoke, vaultIncomingInputs::revoke,
            vaultImageInputs::revoke, vaultChecksumInputs::revoke, virtualIndex::lockVault)) {
            try { revoke(id) }
            catch (stop: kotlinx.coroutines.CancellationException) { cancelled = stop }
            catch (_: Exception) { failed = true }
        }
        val interrupted = queue.closeVault(id)
        cancelled?.let { throw it }
        check(!failed) { "Vault cleanup incomplete" }
        interrupted
    }, VaultNotifications(application)::post,
        alarm = VaultTimeoutAlarm(application), clearThumbnails = { thumbnails.clearVaultThumbnails(it) })
    val archives = ArchiveEngine(providers, stagingDirectory = archiveStaging,
        beforeCopy = temporaryCopies::requireCopy)
    val engine = OperationEngine(providers, archives = archives)
    val search = SearchEngine(providers)
    val sizer = FolderSizer(providers)
    val thumbnails: ThumbnailLoader = ThumbnailLoader(application, providers, isVaultUnlocked = ::vaultAccessAllowed)
    val recycleBin = RecycleBin(providers)
    val inspector = FileInspector(application, providers)
    val digests = DigestEngine(providers)
    val media = MediaIndex(application, local)
    val analysis = StorageAnalysis(application)
    val apps = AppInventory(application)
    val installer = ApkInstaller(application, providers)
    val openTargets = OpenTargets(application)
    val shortcuts = Shortcuts(application)

    suspend fun uriFor(ref: NodeRef) = storageUri(application, providers, ref)

    @Volatile var additionalRoots: List<LocalRoot> = emptyList()
        set(value) { field = value; refreshRoots(deviceRootVisible) }

    @Volatile private var deviceRootVisible = true
    @Volatile var appDataVisible = false
        set(value) { field = value; refreshRoots(deviceRootVisible) }

    internal val appScreenLockSettings = MutableStateFlow<AppScreenLockSettings?>(null)
    internal val appScreenLockGrace = AppScreenLockGrace()

    // Must stay below the properties refreshRoots reads; initializers run in declaration order.
    init { runCatching { refreshRoots(includeDeviceRoot = true) } }

    fun refreshRoots(includeDeviceRoot: Boolean) {
        deviceRootVisible = includeDeviceRoot
        local.updateRoots(
            DeviceStorage.volumes(application, includeDeviceRoot) +
                listOfNotNull(if (appDataVisible) DeviceStorage.appData(application) else null) +
                additionalRoots,
        )
        shizuku.rootsChanged()
    }

    fun hasFullAccess(): Boolean = DeviceStorage.hasFullAccess(application)

    internal fun restoreAccounts(session: BrowserState) {
        smbAccounts = session.smbAccounts
        b2Accounts = session.b2Accounts
        transferAccounts = session.transferAccounts
        webDavAccounts = session.webDavAccounts
        applyWebDavCertificates(session.webDavCertificates, restore = true)
    }

    internal fun applyWebDavCertificates(certificates: Map<String, String>, restore: Boolean = false) {
        val changed = synchronized(webDavTrustLock) {
            if (restore && webDavTrustRestored) return
            webDavTrustRestored = true
            val previous = rememberedWebDavCertificates
            (previous.keys + certificates.keys).forEach { origin ->
                if (previous[origin] != certificates[origin]) sessionWebDavCertificates.remove(origin)
            }
            rememberedWebDavCertificates = certificates
            previous != certificates
        }
        if (changed) webDav.invalidateApprovals()
    }

    internal fun trustWebDavForSession(certificate: WebDavCertificate) {
        synchronized(webDavTrustLock) {
            val origin = certificate.origin
            val existing = rememberedWebDavCertificates[origin] ?: sessionWebDavCertificates[origin]?.base64Der
            check(existing == null || existing == certificate.base64Der) { "WebDAV server certificate changed" }
            if (existing != null) return
            sessionWebDavCertificates[origin] = certificate
        }
        webDav.invalidateApprovals()
    }

    private fun webDavCertificate(origin: String): WebDavCertificate? {
        val der = synchronized(webDavTrustLock) {
            rememberedWebDavCertificates[origin] ?: return sessionWebDavCertificates[origin]
        }
        return checkNotNull(WebDavCertificate.fromSaved(origin, der)) { "Invalid remembered WebDAV certificate" }
    }

    private val storageInitialization = Mutex()
    @Volatile private var storageInitialized = false

    suspend fun prepareForWork() = storageInitialization.withLock {
        if (storageInitialized) return@withLock
        val saved = database.loadSession()
        withContext(Dispatchers.IO) {
            if (saved != null) {
                restoreAccounts(saved)
                virtualSourceProviders = saved.virtualFolders.sources.mapTo(HashSet()) { it.ref.provider }
                appDataVisible = saved.preferences.showAppData
                refreshRoots(saved.preferences.showDeviceRoot)
                shizuku.setEnabled(saved.preferences.shizuku && Build.VERSION.SDK_INT >= 30)
                if (!saved.vaultLocked) {
                    try { vault.open(locked = false) }
                    catch (error: Exception) {
                        currentCoroutineContext().ensureActive()
                    }
                }
            }
        }
        storageInitialized = true
    }
}
