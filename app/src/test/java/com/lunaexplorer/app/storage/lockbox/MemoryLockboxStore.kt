package com.lunaexplorer.app.storage.lockbox

import java.security.MessageDigest

internal open class MemoryLockboxStore(
    override val writable: Boolean = true,
    val objects: MutableMap<String, ByteArray> = mutableMapOf(),
) : LockboxStore {
    var closed = false
    override fun prepareCreate() {
        prepareUpdate()
        if (objects.isNotEmpty()) throw LockboxException(LockboxException.CONFLICT)
    }
    override fun prepareUpdate() {
        if (!writable) throw LockboxException(LockboxException.READ_ONLY)
    }
    override fun read(name: String, limit: Int) = synchronized(objects) {
        check(!closed)
        val bytes = objects[name] ?: throw LockboxException(LockboxException.NOT_FOUND)
        if (bytes.size > limit) throw LockboxException(LockboxException.CORRUPT)
        bytes.clone()
    }
    private fun revision(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    override fun head(limit: Int): Array<ByteArray> {
        val bytes = read("head.llb", limit)
        return arrayOf(bytes, if (writable) revision(bytes) else byteArrayOf())
    }
    override fun create(name: String, bytes: ByteArray) {
        synchronized(objects) {
            check(!closed && writable && name != "head.llb")
            if (name in objects) throw LockboxException(LockboxException.CONFLICT)
            objects[name] = bytes.clone()
        }
    }
    override fun publish(expected: ByteArray?, bytes: ByteArray) = synchronized(objects) {
        check(!closed && writable)
        val current = objects["head.llb"]?.let(::revision)
        if (!current.contentEquals(expected)) throw LockboxException(LockboxException.CONFLICT)
        objects["head.llb"] = bytes.clone()
        revision(bytes)
    }
    override fun cancel() {}
    override fun close() { closed = true }
}
