package com.lunaexplorer.app.storage.lunacrypt

import java.io.IOException
import java.io.InputStream

internal data class LunaCryptNativeEntry(val path: String, val size: Long, val directory: Boolean, val revision: Long)

internal enum class LunaCryptMountPhase(val description: String) {
    DESTINATION("check the destination"),
    TEMPORARY_FILE("create the temporary vault file"),
    LOCK("lock the vault file"),
    SIZE("set the vault file size"),
    INITIALIZE("write the vault"),
    SYNC_FILE("save the vault file"),
    PUBLISH("publish the vault file"),
    SYNC_DIRECTORY("save the destination directory"),
    OPEN("open the vault file"),
    READ("read the vault file"),
    CREATE_FILE("create the vault file"),
}

internal class LunaCryptNativeException(result: Int) : IOException("LunaCrypt error $result") {
    val code = result and 0xff
    val errno = (result ushr 8) and 0xff
    val phase = LunaCryptMountPhase.entries.getOrNull((result ushr 16) - 1)

    companion object {
        const val INVALID = 1
        const val NOT_FOUND = 2
        const val CONFLICT = 3
        const val READ_ONLY = 4
        const val CORRUPT = 5
        const val AUTHENTICATION = 6
        const val UNAVAILABLE = 7
        const val COMMIT_UNCERTAIN = 8
        const val IO = 9
        const val READ_REVOKED = 10
        const val INTERNAL = 11
        const val NO_SPACE = 12
        const val PERMISSION = 13
        const val BACKING_UNSUPPORTED = 14
        const val CREATE_FAILED = 15
        const val LOCKED_KEY = 16
        const val BACKING_BUSY = 17
        const val CREDENTIAL_CHANGED = 18
        const val KDF = 19
    }
}

internal object NativeLunaCrypt {
    init { System.loadLibrary("luna_vault") }

    external fun create(path: String, password: ByteArray, size: Long, chunkSize: Int, cipher: Int,
        metadataCapacity: Long, fill: Boolean, memoryKiB: Int, passes: Int, lanes: Int): Long
    external fun open(path: String, password: ByteArray, readOnly: Boolean, expectedConfigDigest: ByteArray? = null): Long
    external fun close(handle: Long)
    external fun passwordConfig(handle: Long): ByteArray
    external fun details(handle: Long): LongArray
    external fun namesEqual(first: String, second: String): Boolean
    external fun stat(handle: Long, path: String): LunaCryptNativeEntry?
    external fun list(handle: Long, path: String): Array<LunaCryptNativeEntry>
    external fun mkdir(handle: Long, path: String)
    external fun addFile(handle: Long, path: String, size: Long, input: InputStream)
    external fun move(handle: Long, source: String, destination: String)
    external fun remove(handle: Long, path: String)
    external fun removeMany(handle: Long, paths: CharArray, count: Int, generation: Long)
    external fun availableBytes(handle: Long): Long
    external fun openReader(handle: Long, path: String): Long
    external fun readerRead(reader: Long, position: Long, buffer: ByteArray, offset: Int, length: Int): Int
    external fun closeReader(reader: Long)
    external fun publish(handle: Long, source: String, expectedSourceRevision: Long, destination: String,
        expectedDestinationRevision: Long)
}
