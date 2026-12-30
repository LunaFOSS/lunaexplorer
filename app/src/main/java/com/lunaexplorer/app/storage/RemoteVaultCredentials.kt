package com.lunaexplorer.app.storage

import com.lunaexplorer.app.storage.cryptomator.RemoteVaultConnection
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificate
import java.io.File
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

internal fun VaultKind.remoteConnection(
    endpoint: String, region: String, bucket: String, prefix: String, username: String, serverPassword: String,
    sessionToken: String, writable: Boolean = false, approvedCertificate: WebDavCertificate? = null, cipher: Int = 1,
): RemoteVaultConnection = when (this) {
    VaultKind.WEBDAV -> RemoteVaultConnection.WebDav(endpoint, username, serverPassword, approvedCertificate)
    VaultKind.S3 -> RemoteVaultConnection.S3(endpoint, region, bucket, prefix, username, serverPassword, sessionToken)
    VaultKind.LOCKBOX_WEBDAV, VaultKind.LOCKBOX_SMB ->
        RemoteVaultConnection.Lockbox(this, endpoint, username, serverPassword, writable, approvedCertificate, cipher)
    else -> throw IllegalArgumentException("Expected a remote vault")
}

@Serializable
data class SavedRemoteVaultCredentials(
    val location: RememberedVault,
    val username: String = location.account,
    val serverPassword: String,
    val password: String,
    val sessionToken: String = "",
) {
    val id get() = location.id
    val title get() = location.title
    fun matchesConfig(contents: ByteArray) = location.matchesConfig(contents)

    internal fun remoteConnection(writable: Boolean = false, approvedCertificate: WebDavCertificate? = null) =
        location.kind.remoteConnection(location.endpoint, location.region, location.bucket, location.prefix,
            username, serverPassword, sessionToken, writable, approvedCertificate)

    fun valid(): Boolean {
        if (password.isEmpty() || !location.valid() || location.account.isNotEmpty() && location.account != username) return false
        when (location.kind) {
            VaultKind.WEBDAV -> if (':' in username || sessionToken.isNotEmpty()) return false
            VaultKind.LOCKBOX_WEBDAV -> if (':' in username || sessionToken.isNotEmpty() ||
                username.isEmpty() && serverPassword.isNotEmpty()) return false
            VaultKind.LOCKBOX_SMB -> if (username.isEmpty() || serverPassword.isEmpty() || sessionToken.isNotEmpty()) return false
            VaultKind.S3 -> Unit
            else -> return false
        }
        return try { remoteConnection().locationId == id } catch (_: IllegalArgumentException) { false }
    }

    override fun toString() = "SavedRemoteVaultCredentials"
}

internal class RemoteVaultCredentials(file: File, keys: VaultKeys) {
    @Serializable private class Login(val serverPassword: String, val password: String, val sessionToken: String, val configDigest: String)
    private val records = VaultRecordFile(file)
    private val protection = VaultRecordCipher(keys)
    private fun domain(id: String) = "luna.remote-vault-credentials.v1:$id"

    @Synchronized fun hasAny() = records.exists()
    @Synchronized fun hasSaved(id: String) = id in index()
    @Synchronized fun read(location: RememberedVault) = index()[location.id]?.let { open(location, it) }
    @Synchronized fun save(record: SavedRemoteVaultCredentials) = importCredentials(listOf(record))
    @Synchronized fun snapshot(id: String): () -> Unit {
        val previous = index()[id]
        return {
            synchronized(this) {
                val current = index().toMutableMap()
                if (current[id] != previous) {
                    if (previous == null) current.remove(id) else current[id] = previous
                    write(current)
                }
            }
        }
    }

    @Synchronized fun forget(id: String) {
        val entries = index().toMutableMap()
        if (entries.remove(id) != null) write(entries)
    }
    @Synchronized fun forgetAll() = records.delete()

    @Synchronized fun importCredentials(records: List<SavedRemoteVaultCredentials>) {
        require(records.all { it.valid() && it.username == it.location.account } && records.distinctBy { it.id }.size == records.size) { "Invalid saved vault credentials" }
        if (records.isEmpty()) return
        val merged = index().toMutableMap()
        for (record in records) {
            val login = Login(record.serverPassword, record.password, record.sessionToken, record.location.configDigest)
            val sealed = protection.encode(2, domain(record.id), Login.serializer(), login)
            merged[record.id] = Base64.getEncoder().encodeToString(sealed)
        }
        write(merged)
    }

    private fun index(): Map<String, String> {
        val bytes = records.read() ?: return emptyMap()
        return try { Json.decodeFromString<Map<String, String>>(bytes.decodeToString()) }
            catch (_: SerializationException) { throw VaultUnreadable("Invalid saved vault credentials") }
    }

    private fun open(location: RememberedVault, encrypted: String): SavedRemoteVaultCredentials {
        val bytes = try { Base64.getDecoder().decode(encrypted) }
            catch (_: IllegalArgumentException) { throw VaultUnreadable("Invalid saved vault credentials") }
        val record = if (bytes.firstOrNull() == 1.toByte()) {
            val previous = protection.decode(1, domain(location.id), bytes, SavedRemoteVaultCredentials.serializer())
            if (!previous.location.copy(account = location.account).sameCredentialTarget(location)) throw VaultUnreadable("Saved credentials belong to a different vault")
            previous.copy(location = location)
        } else {
            val saved = protection.decode(2, domain(location.id), bytes, Login.serializer())
            if (saved.configDigest != location.configDigest) throw VaultUnreadable("Vault configuration changed. Enter the vault password.")
            SavedRemoteVaultCredentials(location, location.account, saved.serverPassword, saved.password, saved.sessionToken)
        }
        if (record.id != location.id || !record.valid()) throw VaultUnreadable("Invalid saved vault credentials")
        return record
    }

    private fun write(entries: Map<String, String>) {
        if (entries.isEmpty()) records.delete() else records.write(Json.encodeToString(entries).toByteArray())
    }
}
