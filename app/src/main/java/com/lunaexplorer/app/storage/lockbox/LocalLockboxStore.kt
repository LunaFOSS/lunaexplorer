package com.lunaexplorer.app.storage.lockbox

import com.lunaexplorer.core.OperationControl
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException

internal object LocalLockboxBridge {
    init { System.loadLibrary("luna_vault") }

    external fun invoke(handle: Long, action: Int, name: String, limit: Int,
        expected: ByteArray?, bytes: ByteArray?, output: Array<ByteArray?>?): Long
}

internal class LocalLockboxStore(private val directory: File, override val writable: Boolean) : LockboxStore {
    private val generation = AtomicLong()
    private val handle = AtomicLong(open(directory, writable))

    override fun prepareCreate() { call(PREPARE_CREATE) }
    override fun prepareUpdate() { call(PREPARE_UPDATE) }

    override fun read(name: String, limit: Int): ByteArray {
        checkLockboxObject(name, allowHead = true)
        return checkNotNull(call(READ, name, limit)[0])
    }

    override fun head(limit: Int): Array<ByteArray> {
        val result = call(HEAD, limit = limit)
        return arrayOf(checkNotNull(result[0]), checkNotNull(result[1]))
    }

    override fun create(name: String, bytes: ByteArray) {
        checkLockboxObject(name)
        checkLockboxWriteSize(bytes)
        call(CREATE, name, bytes = bytes)
    }

    override fun publish(expected: ByteArray?, bytes: ByteArray): ByteArray {
        checkLockboxWriteSize(bytes)
        if (expected != null && expected.size != 32) throw LockboxException(LockboxException.READ_ONLY)
        return call(PUBLISH, expected = expected, bytes = bytes)[0]
            ?: throw LockboxException(LockboxException.COMMIT_UNCERTAIN)
    }

    private fun call(action: Int, name: String = "", limit: Int = 0,
        expected: ByteArray? = null, bytes: ByteArray? = null): Array<ByteArray?> {
        val epoch = generation.get()
        val id = handle.get()
        if (id == 0L) throw LockboxException(LockboxException.CLOSED)
        if (OperationControl.current?.cancelled == true) throw CancellationException("Operation cancelled")
        if (!writable && action != READ && action != HEAD && action != IDENTITY) throw LockboxException(LockboxException.READ_ONLY)
        val result = arrayOfNulls<ByteArray>(2)
        checked(LocalLockboxBridge.invoke(id, action, name, limit, expected, bytes, result), action)
        // Never lose a successful head revision to cancellation after the atomic rename.
        if (action != PUBLISH) {
            if (handle.get() != id) throw LockboxException(LockboxException.CLOSED)
            if (generation.get() != epoch || OperationControl.current?.cancelled == true)
                throw CancellationException("Operation cancelled")
        }
        return result
    }

    override fun cancel() { generation.incrementAndGet() }

    fun <T> maintenance(block: (String) -> T): T {
        val identity = checkNotNull(call(IDENTITY)[0]).decodeToString()
        val id = handle.getAndSet(-1L)
        if (id <= 0) {
            handle.compareAndSet(-1L, 0)
            throw LockboxException(LockboxException.CLOSED)
        }
        try {
            checked(LocalLockboxBridge.invoke(id, CLOSE, "", 0, null, null, null), CLOSE)
            return block(identity)
        } finally {
            if (handle.get() == -1L) {
                val next = open(directory, writable)
                if (!handle.compareAndSet(-1L, next)) LocalLockboxBridge.invoke(next, CLOSE, "", 0, null, null, null)
                else if (checkNotNull(call(IDENTITY)[0]).decodeToString() != identity) {
                    close()
                    throw LockboxException(LockboxException.CONFLICT)
                }
            }
        }
    }

    override fun close() {
        val id = handle.getAndSet(0L)
        if (id > 0L) checked(LocalLockboxBridge.invoke(id, CLOSE, "", 0, null, null, null), CLOSE)
    }

    private companion object {
        const val OPEN_READ = 1
        const val OPEN_WRITE = 2
        const val CLOSE = 3
        const val PREPARE_CREATE = 4
        const val PREPARE_UPDATE = 5
        const val READ = 6
        const val HEAD = 7
        const val CREATE = 8
        const val PUBLISH = 9
        const val IDENTITY = 10

        fun open(directory: File, writable: Boolean): Long {
            val action = if (writable) OPEN_WRITE else OPEN_READ
            return checked(LocalLockboxBridge.invoke(0, action, directory.absolutePath, 0, null, null, null), action)
        }

        fun checked(value: Long, action: Int): Long {
            if (value >= 0L) return value
            val result = (-value).toInt()
            if (result != LockboxException.UNAVAILABLE) throw localLockboxFailure(result)
            val step = when (action) {
                OPEN_READ, OPEN_WRITE -> "open or lock the folder"
                PREPARE_CREATE, PREPARE_UPDATE -> "inspect the folder"
                READ, HEAD -> "read a vault record"
                CREATE -> "create a vault record"
                PUBLISH -> "lock or update the catalog"
                else -> throw LockboxException(result)
            }
            throw LockboxException(result, "LunaLockbox could not $step")
        }
    }
}

internal fun localLockboxFailure(result: Int): LockboxException {
    val code = result and 0xff
    val errno = (result ushr 8) and 0xff
    val phase = result ushr 16
    if (code == LockboxException.CONFLICT && (phase == 2 || phase == 4)) {
        return LockboxException(code, "LunaLockbox is busy. Try again when the other operation finishes.")
    }
    if (code != LockboxException.UNAVAILABLE && code != LockboxException.COMMIT_UNCERTAIN) return LockboxException(code)
    val step = when (phase) {
        1 -> "open the folder"
        2 -> "lock the folder"
        3 -> "inspect storage"
        4 -> "lock the catalog for writing"
        5 -> "read a vault record"
        6 -> "create a vault record"
        7 -> "write a vault record"
        8 -> "publish a vault record"
        9 -> "confirm the write"
        else -> return LockboxException(code)
    }
    val reason = when (errno) {
        0 -> ""
        1, 13, 30 -> " (access denied, OS error $errno)"
        28, 122 -> " (storage full, OS error $errno)"
        38, 95 -> " (unsupported by storage, OS error $errno)"
        else -> " (OS error $errno)"
    }
    val warning = if (code == LockboxException.COMMIT_UNCERTAIN) ". Reopen the vault and check before retrying." else ""
    return LockboxException(code, "LunaLockbox could not $step$reason$warning")
}
