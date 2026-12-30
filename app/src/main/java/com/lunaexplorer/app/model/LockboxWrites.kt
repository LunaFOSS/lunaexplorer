package com.lunaexplorer.app.model

import com.lunaexplorer.app.storage.VaultKind

// The unlock form needs an identity before reading a remote header. Use the same canonical
// location digest as saved sign-ins, including the account, even for unremembered locations.
private val lockboxLocationDigest = Regex("[a-f0-9]{64}")
private val lockboxWriteKinds = mapOf(
    "Local" to VaultKind.LOCKBOX_LOCAL,
    "WebDAV" to VaultKind.LOCKBOX_WEBDAV,
    "SMB" to VaultKind.LOCKBOX_SMB,
)

internal fun VaultKind.lockboxWriteKey(locationId: String?): String? {
    if (locationId == null || !lockboxLocationDigest.matches(locationId)) return null
    val protocol = lockboxWriteKinds.entries.firstOrNull { it.value == this }?.key ?: return null
    return "$protocol:$locationId"
}

internal fun lockboxWriteKind(key: String): VaultKind? =
    lockboxWriteKinds[key.substringBefore(':')]?.takeIf { lockboxLocationDigest.matches(key.substringAfter(':', "")) }

internal fun Preferences.lockboxWritesFor(key: String?): Boolean =
    key != null && (lockboxWriteOverrides[key] ?: lockboxWritesByDefault)

internal fun Preferences.withLockboxWriteOverride(key: String, writable: Boolean?): Preferences {
    require(lockboxWriteKind(key) != null)
    return copy(lockboxWriteOverrides = if (writable == null) lockboxWriteOverrides - key
        else lockboxWriteOverrides + (key to writable))
}
