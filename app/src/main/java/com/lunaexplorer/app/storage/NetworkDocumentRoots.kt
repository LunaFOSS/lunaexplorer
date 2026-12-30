package com.lunaexplorer.app.storage

import com.lunaexplorer.app.storage.b2.B2Account
import com.lunaexplorer.app.storage.smb.SmbAccount
import com.lunaexplorer.app.storage.transfer.TransferAccount
import com.lunaexplorer.app.storage.webdav.WebDavAccount
import com.lunaexplorer.app.storage.b2.b2DocumentRoot
import com.lunaexplorer.app.storage.smb.smbDocumentRoot
import com.lunaexplorer.app.storage.transfer.transferDocumentRoot
import com.lunaexplorer.app.storage.webdav.webDavDocumentRoot
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageProvider
import java.io.FileNotFoundException
import java.security.MessageDigest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

// Adapters that normally follow links need a separate lookup for exported documents.
internal interface DocumentStat {
    suspend fun documentStat(ref: NodeRef): Entry
}

interface NetworkAccounts {
    val smbAccounts: List<SmbAccount>
    val b2Accounts: List<B2Account>
    val transferAccounts: List<TransferAccount>
    val webDavAccounts: List<WebDavAccount>
}

// Android enumerates roots even when the user hasn't opened a server or unlocked its credentials.
internal class NetworkDocumentRoot private constructor(
    val ref: NodeRef,
    val needsCredentials: Boolean,
    val canWrite: Boolean,
    private val endpoint: List<String>,
    private val relative: (NodeRef) -> String?,
    private val folder: String,
) {
    val identity: String by lazy {
        val fields = Json.encodeToString(listOf(ref.provider, ref.key) + endpoint)
        MessageDigest.getInstance("SHA-256").digest(fields.toByteArray()).toHexString()
    }

    fun matches(graph: NetworkAccounts): Boolean = resolve(graph, ref)?.endpoint == endpoint

    fun acceptsName(name: String): Boolean = validPart(ref.provider, name)

    private fun checked(candidate: NodeRef): String? {
        if (candidate.provider != ref.provider) return null
        val path = relative(candidate) ?: return null
        return path.takeIf { below(it, folder) && (it.isEmpty() || it.split('/').all(::acceptsName)) }
    }

    fun contains(candidate: NodeRef): Boolean = checked(candidate) != null

    fun contains(parent: NodeRef, candidate: NodeRef): Boolean {
        val base = checked(parent) ?: return false
        return below(checked(candidate) ?: return false, base)
    }

    suspend fun verify(provider: StorageProvider, candidate: NodeRef): Entry {
        if (provider.id != ref.provider || !contains(candidate)) throw FileNotFoundException("Outside the served folder")
        val entry = if (provider is DocumentStat) provider.documentStat(candidate) else provider.stat(candidate)
        if (entry.ref != candidate || entry.link || candidate == ref && !entry.directory) {
            throw FileNotFoundException("Unavailable in the served folder")
        }
        return entry
    }

    companion object {
        private class Protocol(
            val writable: Boolean,
            val root: (NetworkAccounts, NodeRef) -> NetworkDocumentRoot?,
        )

        private val transfer = Protocol(writable = true) { accounts, ref -> transferDocumentRoot(accounts.transferAccounts, ref) }
        private val protocols = mapOf(
            "smb" to Protocol(writable = true) { accounts, ref -> smbDocumentRoot(accounts.smbAccounts, ref) },
            "ftp" to transfer,
            "sftp" to transfer,
            "b2" to Protocol(writable = true) { accounts, ref -> b2DocumentRoot(accounts.b2Accounts, ref) },
            "webdav" to Protocol(writable = false) { accounts, ref -> webDavDocumentRoot(accounts.webDavAccounts, ref) },
        )
        val providers = protocols.keys

        fun supportsWrites(provider: String): Boolean = protocols[provider]?.writable == true

        fun resolve(state: NetworkAccounts, ref: NodeRef): NetworkDocumentRoot? =
            protocols[ref.provider]?.root?.invoke(state, ref)

        private fun below(path: String, parent: String) =
            parent.isEmpty() || path == parent || path.startsWith("$parent/")

        internal fun validPart(provider: String, part: String): Boolean =
            part.isNotEmpty() && part != "." && part != ".." &&
                part.none { it == '/' || it == '\\' || it == '\u0000' } &&
                (provider != "smb" || ':' !in part && part.any { it != '.' && it != ' ' }) &&
                (provider != "ftp" || '\r' !in part && '\n' !in part)

        internal fun scoped(ref: NodeRef, endpoint: List<String>, needsCredentials: Boolean,
            relative: (NodeRef) -> String?): NetworkDocumentRoot? {
            val canWrite = protocols[ref.provider]?.writable ?: return null
            val path = relative(ref) ?: return null
            return NetworkDocumentRoot(ref, needsCredentials, canWrite, endpoint, relative, path)
                .takeIf { it.contains(ref) }
        }
    }
}
