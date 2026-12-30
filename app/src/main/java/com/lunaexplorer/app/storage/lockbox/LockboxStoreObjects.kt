package com.lunaexplorer.app.storage.lockbox

import java.io.File
import java.security.MessageDigest

internal const val LOCKBOX_HEAD = "head.llb"
// LunaLockbox caps its largest head at a cascade header, 256 pins and 65,536 page references.
internal const val LOCKBOX_RECORD_LIMIT = 24 + 32 + 56 + 8 + 256 * 32 + 8 + 65_536 * 36 + 56

// Only the identity and wrapped master key remain stable across catalog updates.
internal fun lockboxPasswordConfig(head: ByteArray): ByteArray {
    val length = 24 + 32 + if (head.getOrNull(7)?.toInt() == 3) 56 else 40
    if (head.size < length || head.size > LOCKBOX_RECORD_LIMIT) throw LockboxException(LockboxException.CORRUPT)
    return MessageDigest.getInstance("SHA-256").apply { update(head, 0, length) }.digest()
}

internal fun lockboxPasswordConfig(directory: File): ByteArray =
    LocalLockboxStore(directory, writable = false).use { store ->
        val head = store.read(LOCKBOX_HEAD, LOCKBOX_RECORD_LIMIT)
        try { lockboxPasswordConfig(head) } finally { head.fill(0) }
    }

internal fun lockboxSettingsId(config: ByteArray) = "lockbox:${config.toHexString()}"

internal fun checkLockboxObject(name: String, allowHead: Boolean = false) {
    if (allowHead && name == LOCKBOX_HEAD) return
    if (name.length != 64 || name.any { it !in '0'..'9' && it !in 'a'..'f' })
        throw LockboxException(LockboxException.INVALID)
}

internal fun checkLockboxWriteSize(bytes: ByteArray) {
    if (bytes.isEmpty()) throw LockboxException(LockboxException.INVALID)
    if (bytes.size > LOCKBOX_RECORD_LIMIT) throw LockboxException(LockboxException.TOO_LARGE)
}

internal class LockboxListing(private val limit: Int) {
    private val bytes = java.io.ByteArrayOutputStream()
    private val out = java.io.DataOutputStream(bytes)
    private val seen = hashSetOf<String>()

    fun add(name: String, size: Long, identity: ByteArray) {
        checkLockboxObject(name)
        if (identity.size !in 1..4096 || size < 0 || !seen.add(name)) throw LockboxException(LockboxException.CORRUPT)
        if (bytes.size() > limit - 42 - identity.size) throw LockboxException(LockboxException.TOO_LARGE)
        out.write(name.hexToByteArray())
        out.writeLong(size)
        out.writeShort(identity.size)
        out.write(identity)
    }

    fun result(): ByteArray = bytes.toByteArray()
}

internal fun lockboxListing(limit: Int, block: LockboxListing.() -> Unit) =
    LockboxListing(limit).apply(block).result()
