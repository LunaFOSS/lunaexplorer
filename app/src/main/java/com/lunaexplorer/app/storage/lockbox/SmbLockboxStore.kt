package com.lunaexplorer.app.storage.lockbox

import com.lunaexplorer.core.OperationControl
import java.io.Closeable
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

// Only filesystem identifiers and stable metadata survive closing an SMB handle.
internal class LockboxSmbIdentity(
    private val volume: ByteArray,
    val file: Long,
    val bytes: Long,
    private val created: Long,
    private val written: Long,
    private val changed: Long,
    private val attributes: Long,
) {
    fun encode(): ByteArray {
        if (volume.size != 12 || volume.all { it == 0.toByte() } || file == 0L || file == -1L || bytes < 0 ||
            attributes and (0x400L or 0x10L) != 0L) throw LockboxException(LockboxException.CORRUPT)
        return ByteBuffer.allocate(volume.size + 5 * Long.SIZE_BYTES)
            .put(volume).putLong(file).putLong(bytes).putLong(created).putLong(written).putLong(changed).array()
    }
}

internal interface LockboxSmbShare : Closeable {
    fun begin() {}
    fun prepareFolder()
    fun open(name: String, create: Boolean, forRemoval: Boolean = false): LockboxSmbFile
    fun list(visit: (String, LockboxSmbIdentity) -> Unit)
    fun confirmRemoved(name: String)
    fun cancel()
}

internal interface LockboxSmbFile : Closeable {
    val length: Long
    fun identity(): LockboxSmbIdentity
    fun read(bytes: ByteArray, offset: Int, size: Int): Int
    fun write(bytes: ByteArray)
    fun flush()
    fun discard()
    fun renameToHead(replace: Boolean)
}

internal class SmbLockboxStore(
    private val share: LockboxSmbShare,
    override val writable: Boolean,
) : LockboxStore {
    constructor(endpoint: String, username: String, password: String, writable: Boolean) :
        this(DirectLockboxShare(LockboxSmbLocation.parse(endpoint), username, password), writable)

    private val serial = Any()
    private var active: Any? = null
    private var closed = false

    @Synchronized override fun cancel() {
        if (active == null) return
        active = null
        share.cancel()
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            cancel()
        }
        share.close()
    }

    private fun <T> operation(block: (renew: () -> Unit) -> T): T = synchronized(serial) {
        val owner = Any()
        val control = OperationControl.current
        synchronized(this) {
            if (closed) throw LockboxException(LockboxException.CLOSED)
            if (control?.cancelled == true) throw CancellationException("Operation cancelled")
            share.begin()
            active = owner
        }
        fun abort() {
            synchronized(this) { if (active === owner) cancel() }
        }
        var timeout = deadlines.schedule(::abort, 30, TimeUnit.SECONDS)
        fun renew() {
            if (timeout.cancel(false)) timeout = deadlines.schedule(::abort, 30, TimeUnit.SECONDS)
            checkActive()
        }
        val handle = control?.onCancelIo(::abort)
        try {
            checkActive()
            block(::renew).also { checkActive() }
        } catch (error: CancellationException) {
            throw error
        } catch (error: LockboxException) {
            throw error
        } catch (_: Exception) {
            throw LockboxException(LockboxException.UNAVAILABLE)
        } finally {
            synchronized(this) { active = null }
            timeout.cancel(false)
            handle?.close()
        }
    }

    @Synchronized private fun checkActive() {
        if (closed || active == null) throw LockboxException(LockboxException.CLOSED)
        if (OperationControl.current?.cancelled == true) throw CancellationException("Operation cancelled")
    }

    override fun prepareCreate() {
        prepareUpdate()
        operation { share.prepareFolder() }
    }

    @Synchronized override fun prepareUpdate() {
        if (closed) throw LockboxException(LockboxException.CLOSED)
        if (!writable) throw LockboxException(LockboxException.READ_ONLY)
    }

    override fun listObjects(limit: Int): ByteArray = operation { renew ->
        if (limit < 0) throw LockboxException(LockboxException.TOO_LARGE)
        val seen = hashSetOf<Long>()
        var count = 0
        lockboxListing(limit) {
            share.list { name, metadata ->
                checkActive()
                if (++count > 64 * 1024 * 1024) throw LockboxException(LockboxException.TOO_LARGE)
                if (count % 256 == 0) renew()
                if (name.length == 64 && name.all { it in '0'..'9' || it in 'a'..'f' }) {
                    if (!seen.add(metadata.file)) throw LockboxException(LockboxException.CORRUPT)
                    add(name, metadata.bytes, metadata.encode())
                }
            }
        }
    }

    override fun prepareCleanup() = prepareUpdate()

    override fun deleteObject(name: String, identity: ByteArray) {
        prepareCleanup()
        checkLockboxObject(name)
        operation {
            share.open(name, create = false, forRemoval = true).use { file ->
                if (!file.identity().encode().contentEquals(identity))
                    throw LockboxException(LockboxException.CONFLICT)
                checkActive()
                file.discard()
            }
            checkActive()
            share.confirmRemoved(name)
        }
    }

    override fun read(name: String, limit: Int): ByteArray {
        checkLockboxObject(name, allowHead = true)
        return operation { fetch(name, limit) }
    }

    override fun head(limit: Int): Array<ByteArray> = operation {
        val bytes = fetch(LOCKBOX_HEAD, limit)
        arrayOf(bytes, if (writable) revision(bytes) else byteArrayOf())
    }

    override fun create(name: String, bytes: ByteArray) {
        checkLockboxObject(name)
        checkLockboxWriteSize(bytes)
        prepareUpdate()
        operation { stage(name, bytes).close() }
    }

    override fun publish(expected: ByteArray?, bytes: ByteArray): ByteArray {
        checkLockboxWriteSize(bytes)
        prepareUpdate()
        if (expected != null && expected.size != 32) throw LockboxException(LockboxException.READ_ONLY)
        val next = revision(bytes)
        if (next.contentEquals(expected)) throw LockboxException(LockboxException.CONFLICT)

        var renamePending = false
        try {
            return operation {
                // The exclusive staging handle serializes writers across all direct SMB clients.
                stage(".llb-publish", bytes).use { file ->
                    try {
                        if (expected != null && !revision(fetch(LOCKBOX_HEAD, LOCKBOX_RECORD_LIMIT)).contentEquals(expected))
                            throw LockboxException(LockboxException.CONFLICT)
                        checkActive()
                        renamePending = true
                        try {
                            file.renameToHead(expected != null)
                        } catch (error: LockboxException) {
                            if (error.code == LockboxException.CONFLICT || error.code == LockboxException.UNAVAILABLE)
                                renamePending = false
                            throw error
                        }
                        file.flush()
                    } catch (error: Exception) {
                        // Once rename is in flight neither the object nor the staging name is safe to delete.
                        if (!renamePending) file.discard()
                        throw error
                    }
                }
                next
            }
        } catch (error: Exception) {
            if (renamePending) throw LockboxException(LockboxException.COMMIT_UNCERTAIN)
            throw error
        }
    }

    private fun fetch(name: String, limit: Int): ByteArray {
        checkActive()
        return share.open(name, false).use { file ->
            val size = file.length
            if (size < 0 || size > minOf(limit, LOCKBOX_RECORD_LIMIT)) throw LockboxException(LockboxException.TOO_LARGE)
            readExact(file, size.toInt())
        }
    }

    private fun stage(name: String, bytes: ByteArray): LockboxSmbFile {
        val file = share.open(name, true)
        try {
            if (file.length != 0L) throw LockboxException(LockboxException.CONFLICT)
            try {
                checkActive()
                file.write(bytes)
                file.flush()
                if (!readExact(file, bytes.size).contentEquals(bytes)) throw LockboxException(LockboxException.CORRUPT)
                return file
            } catch (error: Exception) {
                file.discard()
                throw error
            }
        } catch (error: Throwable) {
            file.close()
            throw error
        }
    }

    private fun readExact(file: LockboxSmbFile, size: Int): ByteArray {
        val result = ByteArray(size)
        val buffer = ByteArray(size.coerceIn(1, 64 * 1024))
        var offset = 0
        while (offset < size) {
            checkActive()
            val count = minOf(size - offset, buffer.size)
            val got = file.read(buffer, offset, count)
            if (got !in 1..count) throw LockboxException(LockboxException.CORRUPT)
            buffer.copyInto(result, offset, 0, got)
            offset += got
        }
        checkActive()
        if (file.read(buffer, size, 1) != -1) throw LockboxException(LockboxException.CORRUPT)
        return result
    }

    companion object {
        private val deadlines = ScheduledThreadPoolExecutor(1) {
            Thread(it, "Lockbox deadlines").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        fun normalize(endpoint: String): String = LockboxSmbLocation.parse(endpoint).url
        fun host(endpoint: String): String = LockboxSmbLocation.parse(endpoint).host
        private fun revision(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    }
}
