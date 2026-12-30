package com.lunaexplorer.app.storage

import android.os.SystemClock
import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.storage.cryptomator.CryptomatorStorageProvider
import com.lunaexplorer.app.storage.cryptomator.LocalCryptomatorStore
import com.lunaexplorer.app.storage.cryptomator.RemoteVaultConnection
import com.lunaexplorer.app.storage.gocryptfs.GocryptfsStorageProvider
import com.lunaexplorer.app.storage.lockbox.LockboxStorageProvider
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptCreation
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptStorageProvider
import com.lunaexplorer.app.work.VaultTimeoutAlarm
import com.lunaexplorer.app.work.VaultTimeoutAlarm.Registration
import com.lunaexplorer.core.LocalVaultBacking
import com.lunaexplorer.core.OperationControl
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.StorageRoot
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// A vault can lock during a blocking read, after bytes have reached the caller's buffer.
internal inline fun readVaultBytes(bytes: ByteArray, offset: Int, checkAccess: () -> Unit, read: () -> Int): Int {
    val count = read()
    try { checkAccess() }
    catch (failure: Throwable) {
        if (count > 0) bytes.fill(0, offset, offset + count)
        throw failure
    }
    return count
}

interface MountedFileVault : StorageProvider, LocalVaultBacking {
    var accessAllowed: () -> Boolean
    val configName: String?
    val vaultKind: VaultKind
    val defaultVaultTitle: String
    var rememberedTitle: String?
    val vaultTitle: String get() = rememberedTitle ?: defaultVaultTitle
    val remoteBookmark: Destination.RemoteVault? get() = null
    val rememberedVaultId: String? get() = remoteBookmark?.vaultId ?: backingPath?.let { RememberedVault.localId(vaultKind, it.path) }
    suspend fun configContents(): ByteArray
    suspend fun passwordConfig(): ByteArray = configContents()
    suspend fun lockAll()
}

class FileVaults internal constructor(
    private val providers: ProviderRegistry,
    private val interrupt: suspend (String) -> Boolean,
    private val notifyTimeout: (String) -> Unit,
    private val elapsedMillis: () -> Long = SystemClock::elapsedRealtime,
    private val alarm: VaultTimeoutAlarm? = null,
    private val clearThumbnails: (Set<String>) -> Unit = {},
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val mutex = Mutex()
    private val volumes = mutableMapOf<String, MountedFileVault>()
    private val openingLockboxes = mutableSetOf<OperationControl>()
    private val _unlocked = MutableStateFlow(emptySet<String>())
    val unlocked = _unlocked.asStateFlow()
    private val _screenshotExceptions = MutableStateFlow(emptySet<String>())
    val screenshotExceptions = _screenshotExceptions.asStateFlow()
    val timeoutMessage = MutableStateFlow<String?>(null)
    private var generation = 0L
    private var timer: Job? = null
    private val reports = mutableMapOf<Registration, Job>()
    @Volatile private var deadline = Long.MAX_VALUE

    fun background(minutes: Int): Unit = synchronized(volumes) {
        _screenshotExceptions.value = emptySet()
        if (deadline != Long.MAX_VALUE) return
        val at = elapsedMillis() + minutes.coerceAtLeast(0) * 60_000L
        deadline = at
        if (_unlocked.value.isNotEmpty()) alarm?.schedule(at, _unlocked.value)
        if (minutes <= 0) expire() else {
            timer = scope.launch(Dispatchers.Main.immediate) {
                delay((at - elapsedMillis()).coerceAtLeast(0))
                synchronized(volumes) { if (deadline == at && elapsedMillis() >= at) expire() }
            }
        }
        Unit
    }

    fun foreground(): Unit = synchronized(volumes) {
        timer?.cancel()
        val now = elapsedMillis()
        val pending = alarm?.pending()
        if (now >= deadline) expire()
        // A fresh process can reach the foreground before Android delivers its overdue alarm.
        if (pending != null && now >= pending.deadline && deadline == Long.MAX_VALUE) reportTimeout(pending)
        if (pending == null || pending !in reports) alarm?.cancel()
        deadline = Long.MAX_VALUE
    }

    private fun expire() = close(null, timedOut = true)

    internal fun onTimeoutAlarm(at: Long, mounts: Set<String>): Job? = synchronized(volumes) {
        val registration = Registration(at, mounts)
        if (alarm?.pending() != registration || elapsedMillis() < at) return null
        reports[registration]?.let { return it }
        if (deadline == at) return expire()
        // A killed process has already lost the keys, but queued work can still belong to its mounts.
        if (deadline != Long.MAX_VALUE || _unlocked.value.isNotEmpty()) return null
        reportTimeout(registration)
    }

    internal fun withinAccessDeadline(): Boolean = elapsedMillis() < deadline
    internal fun allowsAccess(id: String): Boolean = id in unlocked.value && withinAccessDeadline()

    private fun beforeDeadline(): Boolean {
        if (withinAccessDeadline()) return true
        // A background reader can wake from device sleep before the main-thread timer.
        synchronized(volumes) {
            if (withinAccessDeadline()) return true
            expire()
            return false
        }
    }

    internal suspend fun openedRoot(path: File): StorageRoot? = withContext(Dispatchers.IO) {
        providers.all.firstNotNullOfOrNull { provider ->
            val backing = (provider as? LocalVaultBacking)?.backingPath ?: return@firstNotNullOfOrNull null
            val matches = backing == path || try { Files.isSameFile(backing.toPath(), path.toPath()) }
                catch (_: IOException) { false }
            if (matches) provider.roots().singleOrNull() else null
        }
    }

    internal data class Opened(val root: StorageRoot, val newlyOpened: Boolean)

    internal suspend fun open(directory: File, password: ByteArray, create: Boolean,
        cryptomator: Boolean = false, verifyExisting: Boolean = false, acceptConfig: ((ByteArray) -> Boolean)? = null): Opened =
        mount(password, directory, null, acceptConfig, create, verifyExisting) { backing, _ ->
            openLocalProvider(requireNotNull(backing), password, create, cryptomator)
        }

    internal suspend fun openLocalLockbox(directory: File, cache: File, password: ByteArray, create: Boolean,
        writable: Boolean, cipher: Int = 1, verifyExisting: Boolean = false,
        acceptConfig: ((ByteArray) -> Boolean)? = null, checkpoint: String? = null): Opened =
        mount(password, directory, null, acceptConfig, create, verifyExisting, allowAlreadyOpen = checkpoint == null, lockboxWritable = writable) { backing, requested ->
            openingLockbox(requested) {
                LockboxStorageProvider.openLocal(requireNotNull(backing), cache, password, create, writable, cipher, checkpoint)
            }
        }

    internal suspend fun openLunaCrypt(file: File, cache: File, password: ByteArray, readOnly: Boolean,
        expectedConfigDigest: ByteArray? = null): Opened =
        mount(password, file, null, null, create = false, verifyExisting = false, allowAlreadyOpen = false) { backing, _ ->
            LunaCryptStorageProvider.open(requireNotNull(backing), password, creation = null, readOnly = readOnly,
                cache = cache, expectedConfigDigest = expectedConfigDigest)
        }

    internal suspend fun createLunaCrypt(file: File, cache: File, password: ByteArray, creation: LunaCryptCreation,
        confirmedLarge: Boolean, availableBytes: suspend () -> Long?): Opened =
        mount(password, file, null, null, create = true, verifyExisting = false) { backing, _ ->
            creation.checkSpace(availableBytes(), confirmedLarge)
            LunaCryptStorageProvider.open(requireNotNull(backing), password, creation, readOnly = false, cache = cache)
        }

    private suspend fun openLocalProvider(directory: File, password: ByteArray, create: Boolean, cryptomator: Boolean): MountedFileVault {
        if (cryptomator) return CryptomatorStorageProvider.open(LocalCryptomatorStore(directory), password, create,
            directory.name.ifEmpty { directory.path }, directory)
        val provider = GocryptfsStorageProvider()
        try { provider.unlock(directory, password, create) }
        catch (error: Throwable) { withContext(NonCancellable) { provider.lockAll() }; throw error }
        return provider
    }

    private suspend fun openRemoteProvider(connection: RemoteVaultConnection, cache: File, password: ByteArray,
        create: Boolean, requested: Long, checkpoint: String? = null): MountedFileVault = when (connection) {
        is RemoteVaultConnection.Cryptomator ->
            CryptomatorStorageProvider.open(connection.openStore(cache), password, create, connection.title, null, connection.bookmark)
        is RemoteVaultConnection.Lockbox -> openingLockbox(requested) {
            LockboxStorageProvider.open(connection.openStore(), password, create, connection.title, connection.bookmark,
                cache, connection.cipher, checkpoint)
        }
    }

    private suspend fun openingLockbox(requested: Long, open: () -> LockboxStorageProvider): LockboxStorageProvider {
        val control = OperationControl()
        var opened: LockboxStorageProvider? = null
        synchronized(volumes) {
            check(requested == generation && beforeDeadline()) { "Vault locked" }
            openingLockboxes += control
        }
        try {
            return control.runCancellable {
                check(!control.cancelled) { "Vault locked" }
                open().also { opened = it }
            }.also { check(!control.cancelled && beforeDeadline()) { "Vault locked" } }
        } catch (failure: Throwable) {
            withContext(NonCancellable) { opened?.lockAll() }
            throw failure
        } finally {
            synchronized(volumes) { openingLockboxes -= control }
        }
    }

    internal suspend fun openRemote(connection: RemoteVaultConnection, cache: File, password: ByteArray, create: Boolean,
        verifyExisting: Boolean = false, acceptConfig: ((ByteArray) -> Boolean)? = null, checkpoint: String? = null): Opened =
        mount(password, null, connection, acceptConfig, create, verifyExisting, allowAlreadyOpen = checkpoint == null) { _, requested ->
            openRemoteProvider(connection, cache, password, create, requested, checkpoint)
        }

    internal suspend fun testLocal(directory: File, password: ByteArray, cryptomator: Boolean): ByteArray = try {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val backing = directory.canonicalFile
                val active = if (cryptomator) null else openedRoot(backing)?.let { mounted(it.ref.provider) }
                if (active is GocryptfsStorageProvider) {
                    active.verifyPassword(password)
                    active.passwordConfig()
                } else readTestConfig(openLocalProvider(backing, password, create = false, cryptomator))
            }
        }
    } finally { password.fill(0) }

    internal suspend fun testLocalLockbox(directory: File, cache: File, password: ByteArray): ByteArray = try {
        val requested = synchronized(volumes) { generation }
        withContext(Dispatchers.IO) {
            mutex.withLock {
                readTestConfig(openingLockbox(requested) {
                    LockboxStorageProvider.openLocal(directory, cache, password, create = false, writable = false)
                })
            }
        }
    } finally { password.fill(0) }

    internal suspend fun testRemote(connection: RemoteVaultConnection, cache: File, password: ByteArray): ByteArray = try {
        val requested = synchronized(volumes) { generation }
        withContext(Dispatchers.IO) {
            readTestConfig(openRemoteProvider(connection, cache, password, create = false, requested = requested))
        }
    } finally { password.fill(0) }

    internal suspend fun testLunaCrypt(file: File, cache: File, password: ByteArray, expectedConfigDigest: ByteArray?): ByteArray = try {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val backing = file.canonicalFile
                check(openedRoot(backing) == null) { "Lock the vault before testing its password" }
                readTestConfig(LunaCryptStorageProvider.open(backing, password, creation = null, readOnly = true,
                    cache = cache, expectedConfigDigest = expectedConfigDigest))
            }
        }
    } finally { password.fill(0) }

    private suspend fun readTestConfig(provider: MountedFileVault): ByteArray = try { provider.passwordConfig() }
        finally { withContext(NonCancellable) { provider.lockAll() } }

    internal suspend fun openedRemoteRoot(id: String): StorageRoot? {
        val provider = synchronized(volumes) { volumes[id]?.takeIf { it.id in _unlocked.value } }
        return provider?.roots()?.singleOrNull()
    }

    private suspend fun mount(password: ByteArray, directory: File?, connection: RemoteVaultConnection?,
        acceptConfig: ((ByteArray) -> Boolean)?, create: Boolean, verifyExisting: Boolean,
        allowAlreadyOpen: Boolean = true,
        lockboxWritable: Boolean? = (connection as? RemoteVaultConnection.Lockbox)?.writable,
        unlock: suspend (File?, Long) -> MountedFileVault): Opened {
        val requested = synchronized(volumes) { generation }
        var opening: MountedFileVault? = null
        var registered = false
        var reserved: File? = null
        try {
            return withContext(Dispatchers.IO) {
                mutex.withLock {
                    val backing = if (lockboxWritable != null) directory?.vaultPasswordBacking(VaultKind.LOCKBOX_LOCAL)
                        else directory?.canonicalFile
                    val key = backing?.path ?: requireNotNull(connection).locationId
                    val previous = synchronized(volumes) {
                        check(requested == generation) { "Vault locked" }
                        volumes[key]
                    }
                    val existing = if (backing != null) openedRoot(backing) else previous?.roots()?.singleOrNull()
                    if (existing != null) {
                        check(!create) { "Vault already open" }
                        check(allowAlreadyOpen) { "Lock the vault before reopening it" }
                        val lockbox = providers.provider(existing.ref) as? LockboxStorageProvider
                        check(lockbox?.writable == lockboxWritable) {
                            "Lock the vault before changing write access"
                        }
                        if (!verifyExisting) return@withLock Opened(existing, newlyOpened = false)
                        val active = mounted(existing.ref.provider)
                        if (active is GocryptfsStorageProvider) {
                            active.verifyPassword(password)
                            if (acceptConfig != null) active.checkPasswordConfig(acceptConfig)
                        } else verifyReopenedVault(active, unlock(backing, requested), acceptConfig)
                        check(mounted(existing.ref.provider) === active && active.accessAllowed()) { "Vault locked" }
                        return@withLock Opened(existing, newlyOpened = false)
                    }
                    check(previous == null) { "Vault is locking" }
                    if (backing != null) {
                        providers.reserveVaultBacking(backing)
                        reserved = backing
                    }
                    val provider = unlock(backing, requested)
                    opening = provider
                    provider.accessAllowed = ::beforeDeadline
                    if (provider is LockboxStorageProvider) {
                        provider.onInvalidated = { lock(provider.id) }
                    }
                    if (acceptConfig != null) provider.checkPasswordConfig(acceptConfig)
                    val root = provider.roots().single()
                    currentCoroutineContext().ensureActive()
                    synchronized(volumes) {
                        check(requested == generation && provider.accessAllowed()) { "Vault locked" }
                        // Different locations can refer to the same catalog while using different publication locks.
                        if (provider is LockboxStorageProvider && provider.writable) {
                            check(volumes.values.none { other ->
                                other is LockboxStorageProvider && other.writable &&
                                    other.vaultSettingsId == provider.vaultSettingsId
                            }) { "Lock the other writable session before opening this LunaLockbox vault" }
                        }
                        providers.register(provider)
                        volumes[key] = provider
                        _unlocked.value += provider.id
                        registered = true
                        if (deadline != Long.MAX_VALUE) alarm?.schedule(deadline, _unlocked.value)
                    }
                    Opened(root, newlyOpened = true)
                }
            }
        } catch (error: Throwable) {
            if (registered) lock(requireNotNull(opening).id)
            else withContext(NonCancellable + Dispatchers.IO) {
                try { opening?.lockAll() } finally { reserved?.let(providers::releaseVaultBacking) }
            }
            throw error
        } finally {
            password.fill(0)
        }
    }

    private suspend fun verifyReopenedVault(active: MountedFileVault, candidate: MountedFileVault, accept: ((ByteArray) -> Boolean)?) {
        try {
            val config = active.passwordConfig()
            try { candidate.checkPasswordConfig { config.contentEquals(it) && accept?.invoke(it) != false } }
            finally { config.fill(0) }
            if (candidate is CryptomatorStorageProvider && candidate.remoteBookmark != null) {
                check(active is CryptomatorStorageProvider && mounted(active.id) === active && active.accessAllowed()) { "Vault locked" }
                active.adoptVerifiedRemoteConnection(candidate)
            }
        } finally { withContext(NonCancellable) { candidate.lockAll() } }
    }

    private suspend fun MountedFileVault.checkPasswordConfig(accept: (ByteArray) -> Boolean) {
        val config = passwordConfig()
        try { check(accept(config)) { "Vault configuration changed. Enter the vault password." } }
        finally { config.fill(0) }
    }

    fun lock(id: String? = null) { close(id, timedOut = false) }

    fun allowScreenshots(id: String, allow: Boolean) {
        synchronized(volumes) {
            if (!allow) _screenshotExceptions.value -= id
            else if (id in _unlocked.value && deadline == Long.MAX_VALUE) _screenshotExceptions.value = setOf(id)
        }
    }

    private fun mounted(id: String): MountedFileVault = synchronized(volumes) {
        checkNotNull(volumes.values.firstOrNull { it.id == id && id in _unlocked.value }) { "Vault locked" }
    }

    fun configName(id: String): String? = synchronized(volumes) {
        volumes.values.firstOrNull { it.id == id && id in _unlocked.value }?.configName
    }
    suspend fun configContents(id: String): ByteArray = mounted(id).configContents()
    suspend fun passwordConfig(id: String): ByteArray = mounted(id).passwordConfig()
    internal fun lockbox(id: String): LockboxStorageProvider? = synchronized(volumes) {
        if (!allowsAccess(id)) null
        else (volumes.values.firstOrNull { it.id == id } as? LockboxStorageProvider)?.takeIf { it.acceptsOperations }
    }
    internal fun hasLunaCryptDetails(id: String): Boolean = synchronized(volumes) {
        volumes.values.any { it.id == id && id in _unlocked.value && it is LunaCryptStorageProvider }
    }
    internal suspend fun lunaCryptDetails(id: String) = checkNotNull(mounted(id) as? LunaCryptStorageProvider).details()

    // Cache or alarm failures must not prevent revoking handles and queued inputs.
    private inline fun duringLock(action: () -> Unit) {
        try { action() }
        catch (_: Exception) { timeoutMessage.value = "Vault locked. Check the operation queue." }
    }

    private fun close(id: String?, timedOut: Boolean): Job? {
        val closing = synchronized(volumes) {
            if (id == null) {
                generation++
                openingLockboxes.forEach(OperationControl::cancel)
            }
            volumes.filterValues { it.id in _unlocked.value && (id == null || it.id == id) }.also { selected ->
                selected.values.forEach { provider ->
                    provider.accessAllowed = { false }
                    provider.rememberedTitle = null
                    providers.unregister(provider)
                }
                val ids = selected.values.map { it.id }.toSet()
                _screenshotExceptions.value -= ids
                _unlocked.value -= ids
                if (ids.isNotEmpty()) duringLock { clearThumbnails(ids) }
                if (!timedOut && ids.isNotEmpty() && deadline != Long.MAX_VALUE) duringLock {
                    if (_unlocked.value.isEmpty()) alarm?.cancel() else alarm?.schedule(deadline, _unlocked.value)
                }
            }
        }
        if (closing.isEmpty()) return null
        for ((key, provider) in closing) {
            scope.launch {
                val backing = provider.backingPath
                try { provider.lockAll() }
                catch (_: IOException) { timeoutMessage.value = "Vault locked. Check the operation queue." }
                finally {
                    synchronized(volumes) {
                        backing?.let(providers::releaseVaultBacking)
                        volumes.remove(key, provider)
                    }
                }
            }
        }
        val ids = closing.values.map { it.id }.toSet()
        return if (timedOut) reportTimeout(Registration(deadline, ids)) else scope.launch { reportClosed(ids, timedOut = false) }
    }

    private fun reportTimeout(registration: Registration): Job {
        reports[registration]?.let { return it }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                reportClosed(registration.mounts, timedOut = true)
                synchronized(volumes) { if (alarm?.pending() == registration) alarm.cancel() }
            } finally {
                synchronized(volumes) { reports.remove(registration) }
            }
        }
        reports[registration] = job
        job.start()
        return job
    }

    private suspend fun reportClosed(ids: Set<String>, timedOut: Boolean) = coroutineScope {
        val results = ids.map { id ->
            async {
                try { interrupt(id) }
                catch (_: Exception) { currentCoroutineContext().ensureActive(); null }
            }
        }.awaitAll()
        if (timedOut) {
            val message = when {
                true in results -> "Vault timeout expired. File operation interrupted."
                null in results -> "Vault locked. Check the operation queue."
                else -> "Vault locked after timeout."
            }
            timeoutMessage.value = message
            notifyTimeout(message)
        }
    }
}
