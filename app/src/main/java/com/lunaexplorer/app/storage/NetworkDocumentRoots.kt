package com.lunaexplorer.app.storage

import com.lunaexplorer.app.AppGraph
import com.lunaexplorer.app.model.BrowserState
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

    fun matches(graph: AppGraph): Boolean {
        val current = when (ref.provider) {
            "smb" -> smbDocumentRoot(graph.smbAccounts, ref)
            "ftp", "sftp" -> transferDocumentRoot(graph.transferAccounts, ref)
            "b2" -> b2DocumentRoot(graph.b2Accounts, ref)
            "webdav" -> webDavDocumentRoot(graph.webDavAccounts, ref)
            else -> null
        }
        return current?.endpoint == endpoint
    }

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
        val providers = setOf("smb", "ftp", "sftp", "b2", "webdav")

        fun resolve(state: BrowserState, ref: NodeRef): NetworkDocumentRoot? = when (ref.provider) {
            "smb" -> smbDocumentRoot(state.smbAccounts, ref)
            "ftp", "sftp" -> transferDocumentRoot(state.transferAccounts, ref)
            "b2" -> b2DocumentRoot(state.b2Accounts, ref)
            "webdav" -> webDavDocumentRoot(state.webDavAccounts, ref)
            else -> null
        }

        private fun below(path: String, parent: String) =
            parent.isEmpty() || path == parent || path.startsWith("$parent/")

        internal fun validPart(provider: String, part: String): Boolean =
            part.isNotEmpty() && part != "." && part != ".." &&
                part.none { it == '/' || it == '\\' || it == '\u0000' } &&
                (provider != "smb" || ':' !in part && part.any { it != '.' && it != ' ' }) &&
                (provider != "ftp" || '\r' !in part && '\n' !in part)

        internal fun scoped(ref: NodeRef, endpoint: List<String>, needsCredentials: Boolean,
            canWrite: Boolean = true, relative: (NodeRef) -> String?): NetworkDocumentRoot? {
            val path = relative(ref) ?: return null
            return NetworkDocumentRoot(ref, needsCredentials, canWrite, endpoint, relative, path)
                .takeIf { it.contains(ref) }
        }
    }
}
