package com.lunaexplorer.app.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.SystemClock
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.isVaultEntry
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class VaultShares(private val context: Context, private val providers: ProviderRegistry,
    private val withinVaultDeadline: () -> Boolean = { true },
    private val now: () -> Long = SystemClock::elapsedRealtime) {
    private class Grant(val entry: Entry, val channel: SeekableByteChannel, val size: Long,
        val mountIds: Set<String> = setOf(entry.ref.provider), private val mounted: () -> Boolean) {
        @Volatile var valid = true
        var readers = 0
        var expires = Long.MAX_VALUE
        var timer: Job? = null

        fun checkAuthorized() {
            if (!valid || !mounted()) throw FileNotFoundException("Vault share expired")
        }

        fun checkOpen() {
            checkAuthorized()
            if (!channel.isOpen) throw FileNotFoundException("Vault share expired")
            checkAuthorized()
        }

        @Synchronized fun read(offset: Long, count: Int, bytes: ByteArray): Int {
            checkOpen()
            if (offset >= size) return 0
            val target = ByteBuffer.wrap(bytes, 0, minOf(count.toLong(), size - offset).toInt())
            try {
                channel.position(offset)
                while (target.hasRemaining()) {
                    checkOpen()
                    if (channel.read(target) <= 0) throw FileNotFoundException("Vault file changed")
                }
                checkOpen()
                return target.position()
            } catch (error: Throwable) {
                bytes.fill(0, 0, target.limit())
                throw error
            }
        }
    }

    private val grants = mutableMapOf<Uri, Grant>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun create(entry: Entry): Uri = create(listOf(entry)).single()

    // A remounted vault may have the same ID. The caller captures the mount before
    // producing the bytes so a new unlock cannot grant access to an old buffer.
    fun createPrepared(entry: Entry, channel: SeekableByteChannel, provider: StorageProvider): Uri =
        createPrepared(entry, channel, mapOf(entry to provider))

    // Every prepared item in a mixed share expires when any participating vault locks.
    fun createPrepared(entry: Entry, channel: SeekableByteChannel, mounts: Map<Entry, StorageProvider>): Uri {
        val uri = Uri.Builder().scheme("content").authority("${context.packageName}.stream")
            .appendPath(UUID.randomUUID().toString()).build()
        try {
            require(!entry.directory && Capability.READ in entry.capabilities)
            val owners = mounts.toMap()
            require(owners.isNotEmpty() && owners.keys.all { it.ref.isVaultEntry })
            val ids = owners.keys.mapTo(mutableSetOf()) { it.ref.provider }
            require(!entry.ref.isVaultEntry || entry.ref.provider in ids)
            fun mounted() = owners.all { (owner, provider) -> stillMounted(owner, provider) }
            if (!mounted()) throw FileNotFoundException("Vault locked")
            val size = channel.size()
            val grant = Grant(entry.copy(size = size), channel, size, ids, ::mounted)
            synchronized(grants) {
                grant.checkAuthorized()
                grants[uri] = grant
                expireWhenIdle(uri, grant)
            }
            return uri
        } catch (error: Throwable) {
            revoke(uri)
            channel.close()
            throw error
        }
    }

    suspend fun create(entries: List<Entry>): List<Uri> {
        val uris = ArrayList<Uri>(entries.size)
        val mounts = entries.map { providers.provider(it.ref) }
        try {
            withContext(Dispatchers.IO) {
                for ((index, entry) in entries.withIndex()) {
                    ensureActive()
                    require(entry.ref.isVaultEntry && !entry.directory && Capability.READ in entry.capabilities)
                    val uri = Uri.Builder().scheme("content").authority("${context.packageName}.stream")
                        .appendPath(UUID.randomUUID().toString()).build()
                    uris.add(uri)
                    pin(uri, entry, mounts[index])
                }
                uris.map(::lookup).forEach(Grant::checkOpen)
                synchronized(grants) {
                    for (uri in uris) expireWhenIdle(uri, lookup(uri))
                }
            }
            return uris
        } catch (error: Throwable) {
            uris.forEach(::revoke)
            throw error
        }
    }

    // The grant map must not call into a mounted provider or take the vault lock.
    private fun stillMounted(entry: Entry, provider: StorageProvider): Boolean =
        withinVaultDeadline() && try { providers.provider(entry.ref) === provider } catch (_: StorageException) { false }

    private suspend fun pin(uri: Uri, entry: Entry, provider: StorageProvider) {
        if (!stillMounted(entry, provider)) throw FileNotFoundException("Vault locked")
        suspend fun checkVersion() {
            if (entry.version == null || provider.stat(entry.ref).version != entry.version) {
                throw FileNotFoundException("Vault file changed. Select it again.")
            }
        }
        checkVersion()
        // Pin the handle before handing out a URI. The original path may later name a different file.
        val channel = provider.openChannel(entry.ref) ?: throw FileNotFoundException("Cannot share this vault file")
        try {
            checkVersion()
            val grant = Grant(entry, channel, channel.size()) { stillMounted(entry, provider) }
            synchronized(grants) {
                grant.checkAuthorized()
                grants[uri] = grant
            }
        } catch (error: Throwable) {
            channel.close()
            throw error
        }
    }

    private fun expireWhenIdle(uri: Uri, grant: Grant) {
        val timeout = ExternalStreamLeases.HANDOFF_TIMEOUT_MS
        grant.expires = now() + timeout
        grant.timer = scope.launch {
            delay(timeout)
            synchronized(grants) {
                if (grants[uri] === grant && now() >= grant.expires) revoke(uri)
            }
        }
    }

    private fun lookup(uri: Uri): Grant = synchronized(grants) {
        val grant = grants[uri] ?: throw FileNotFoundException("Vault share expired")
        if (now() >= grant.expires) {
            revoke(uri)
            throw FileNotFoundException("Vault share expired")
        }
        grant.checkAuthorized()
        grant
    }

    fun entry(uri: Uri): Entry = lookup(uri).also(Grant::checkOpen).entry

    fun revoke(uri: Uri) {
        val grant = synchronized(grants) {
            grants.remove(uri)?.also { it.valid = false; it.timer?.cancel() }
        } ?: return
        scope.launch {
            try { grant.channel.close() } catch (_: IOException) { }
            try { context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            catch (_: SecurityException) { }
        }
    }

    fun revokeMount(id: String) = synchronized(grants) {
        grants.filterValues { id in it.mountIds }.keys.forEach(::revoke)
    }

    fun open(uri: Uri, handler: Handler): ParcelFileDescriptor {
        val grant = synchronized(grants) {
            lookup(uri).also {
                it.readers++
                it.expires = Long.MAX_VALUE
                it.timer?.cancel()
            }
        }
        val released = AtomicBoolean()
        fun finished() {
            if (!released.compareAndSet(false, true)) return
            synchronized(grants) {
                if (--grant.readers == 0 && grants[uri] === grant) expireWhenIdle(uri, grant)
            }
        }
        try {
            grant.checkOpen()
            val callback = object : ProxyFileDescriptorCallback() {
                override fun onGetSize(): Long {
                    if (released.get()) throw ErrnoException("size", OsConstants.EBADF)
                    return try { grant.checkOpen(); grant.size }
                        catch (_: IOException) { throw ErrnoException("size", OsConstants.EBADF) }
                }

                override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                    if (released.get()) throw ErrnoException("read", OsConstants.EBADF)
                    return try { grant.read(offset, size, data) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { throw ErrnoException("read", OsConstants.EIO) }
                }

                override fun onRelease() = finished()
            }
            val storage = context.getSystemService(StorageManager::class.java)
            val descriptor = storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, handler)
            try { grant.checkOpen() }
            catch (error: Throwable) {
                try { descriptor.close() } catch (closing: IOException) { error.addSuppressed(closing) }
                throw error
            }
            return descriptor
        } catch (error: Throwable) {
            finished()
            throw error
        }
    }
}
