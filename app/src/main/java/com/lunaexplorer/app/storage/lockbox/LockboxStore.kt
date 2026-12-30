package com.lunaexplorer.app.storage.lockbox

import java.io.Closeable
import java.io.IOException

// Only public object names, encrypted records and opaque revisions cross this boundary.
internal interface LockboxStore : Closeable {
    val writable: Boolean
    fun prepareCreate()
    fun prepareUpdate()
    fun read(name: String, limit: Int): ByteArray
    fun head(limit: Int): Array<ByteArray>
    fun create(name: String, bytes: ByteArray)
    fun publish(expected: ByteArray?, bytes: ByteArray): ByteArray
    fun listObjects(limit: Int): ByteArray = throw LockboxException(LockboxException.READ_ONLY)
    fun prepareCleanup(): Unit = throw LockboxException(LockboxException.READ_ONLY)
    fun deleteObject(name: String, identity: ByteArray): Unit = throw LockboxException(LockboxException.READ_ONLY)
    fun cancel()
}

internal class LockboxException(val code: Int, detail: String? = null) : IOException(detail ?: when (code) {
    INVALID -> "Invalid LunaLockbox path, tag or query"
    NOT_FOUND -> "LunaLockbox item unavailable"
    CONFLICT -> "LunaLockbox changed. Lock and reopen the vault"
    READ_ONLY -> "LunaLockbox is read-only"
    CORRUPT -> "LunaLockbox data is incomplete or damaged"
    AUTHENTICATION -> "Wrong vault password or damaged LunaLockbox data"
    COMMIT_UNCERTAIN -> "Save outcome unknown. Reopen the vault and check before retrying"
    CLOSED -> "LunaLockbox session closed. Reopen the vault"
    TOO_LARGE -> "LunaLockbox limit exceeded"
    HISTORY -> "Trusted checkpoint does not match this vault"
    CLEANUP -> "Cleanup incomplete. Reopen and verify the vault"
    PROTECTION -> "Cannot secure LunaLockbox key memory"
    else -> "LunaLockbox storage unavailable"
}) {
    companion object {
        const val INVALID = 1
        const val NOT_FOUND = 2
        const val CONFLICT = 3
        const val READ_ONLY = 4
        const val CORRUPT = 5
        const val AUTHENTICATION = 6
        const val UNAVAILABLE = 7
        const val COMMIT_UNCERTAIN = 8
        const val CLOSED = 9
        const val TOO_LARGE = 10
        const val PROTECTION = 16
        const val HISTORY = 20
        const val CLEANUP = 21
    }
}
