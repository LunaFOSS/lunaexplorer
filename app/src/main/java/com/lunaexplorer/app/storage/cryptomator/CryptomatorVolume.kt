package com.lunaexplorer.app.storage.cryptomator

import com.google.common.io.BaseEncoding
import com.lunaexplorer.core.OperationControl
import com.lunaexplorer.core.ReadBudget
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageFailureDetail.Delete
import com.lunaexplorer.core.validateName
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.cryptomator.cryptolib.api.AuthenticationFailedException

internal data class CryptomatorNode(
    val name: String,
    val path: String,
    val dirId: String?,
    val cipherSize: Long?,
    val size: Long?,
    val modified: Long?,
    val link: Boolean = false,
    val version: String? = null,
    val directory: Boolean = dirId != null,
    val unavailable: Boolean = false,
    val unexpectedWrapper: Boolean = false,
) {
    val shortened: Boolean get() = path.endsWith(".c9s")
    val payload: String get() = when {
        directory -> "$path/dir.c9r"
        link -> "$path/symlink.c9r"
        shortened -> "$path/contents.c9r"
        else -> path
    }
}

internal class CreatedVaultNode(val node: CryptomatorNode, val initialCiphertext: ByteArray?) {
    fun matches(current: CryptomatorNode): Boolean =
        node == if (node.version == null) current.copy(version = null) else current
}

internal class CryptomatorVolume private constructor(
    private val store: CryptomatorStore,
    private val configuration: CryptomatorConfig,
) : AutoCloseable {
    private val cryptor = configuration.cryptor
    val config: ByteArray get() = configuration.token.copyOf()
    val keyFileDigest: ByteArray get() = configuration.keyDigest.copyOf()
    val settingsId = "cryptomator:${sha256(configuration.token).toHexString()}"
    val root = CryptomatorNode("", "", "", null, null, null)

    companion object {
        fun open(store: CryptomatorStore, password: ByteArray, create: Boolean): CryptomatorVolume {
            try {
                val config = CryptomatorConfig.load(store, password, create)
                val volume = CryptomatorVolume(store, config)
                try {
                    if (store.stat(volume.contentDirectory(""))?.directory != true) invalidVault()
                    return volume
                } catch (error: Throwable) {
                    config.cryptor.close()
                    throw error
                }
            } catch (error: Throwable) {
                store.close()
                throw error
            } finally { password.fill(0) }
        }

        internal fun initialize(store: CryptomatorStore, config: CryptomatorConfig) {
            store.mkdir("d")
            CryptomatorVolume(store, config).createContents("")
        }
    }

    private fun contentDirectory(id: String): String {
        val hash = cryptor.fileNameCryptor().hashDirectoryId(id)
        return "d/${hash.take(2)}/${hash.drop(2)}"
    }

    private fun directoryId(folder: CryptomatorNode): String = folder.dirId
        ?: throw StorageException(StorageError.NOT_FOUND, "Vault folder unavailable")

    private fun createContents(id: String) {
        val path = contentDirectory(id)
        val prefix = path.substringBeforeLast('/')
        if (store.stat(prefix) == null) {
            try { store.mkdir(prefix) }
            catch (error: StorageException) {
                if (error.reason != StorageError.CONFLICT || store.stat(prefix)?.directory != true) throw error
            }
        }
        store.mkdir(path)
        CryptomatorOutput(store.write("$path/dirid.c9r", false), cryptor).publish(id.encodeToByteArray())
    }

    private fun encryptedName(dir: String, name: String): String {
        name.encodeToByteArray(throwOnInvalidSequence = true)
        return cryptor.fileNameCryptor().encryptFilename(BaseEncoding.base64Url(), name, dir.encodeToByteArray()) + ".c9r"
    }

    private fun shortName(full: String): String {
        val hash = MessageDigest.getInstance("SHA-1").digest(full.encodeToByteArray())
        return BaseEncoding.base64Url().encode(hash) + ".c9s"
    }

    private fun path(dir: String, full: String): String {
        val name = if (full.length > configuration.shorteningThreshold) shortName(full) else full
        return "${contentDirectory(dir)}/$name"
    }

    fun listBatches(parent: CryptomatorNode, browsing: Boolean = false, browseRemote: Boolean = false, deleting: Boolean = false,
        checkActive: () -> Unit = {}): Sequence<List<CryptomatorNode>> {
        if (deleting) checkDeletion(parent)
        val id = directoryId(parent)
        val folder = contentDirectory(id)
        val entries = if (deleting) store.listDeletionContents(folder) else store.list(folder)
        if (deleting) checkContents(entries, requireEmpty = false)
        fun decode(entry: CipherEntry): CryptomatorNode? {
            checkActive()
            val shortened = entry.name.endsWith(".c9s")
            if (entry.name == "dirid.c9r" || (!shortened && !entry.name.endsWith(".c9r"))) return null
            if (!entry.name.substringBeforeLast('.').matches(ciphertextName)) invalidVault()
            val nodePath = "$folder/${entry.name}"
            val full = if (shortened) {
                if (!entry.directory) invalidVault()
                store.metadata("$nodePath/name.c9s", 8192).decodeToString().also {
                    if (shortName(it) != entry.name || !it.endsWith(".c9r")) invalidVault()
                }
            } else entry.name
            val name = try {
                cryptor.fileNameCryptor().decryptFilename(BaseEncoding.base64Url(), full.dropLast(4), id.encodeToByteArray())
            } catch (_: AuthenticationFailedException) { invalidVault() }
            if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\u0000' in name) invalidVault()
            return describe(name, nodePath, entry, browsing).also { if (deleting) checkDeletion(it) }
        }
        return entries.asSequence().chunked(if (browseRemote || deleting) 16 else 128).map { batch ->
            if (!browseRemote || batch.count { it.directory } < 2) batch.mapNotNull(::decode)
            else runBlocking(OperationControl.current ?: EmptyCoroutineContext) {
                val limits = OperationControl.current?.limits
                val workers = if (limits == null) listingIo else listingIo.limitedParallelism(minOf(limits.vault, limits.network))
                val directories = batch.map { entry -> if (entry.directory) async(workers) { decode(entry) } else null }
                batch.mapIndexedNotNull { index, entry ->
                    val pending = directories[index]
                    if (pending == null) decode(entry) else pending.await()
                }
            }
        }
    }

    fun child(parent: CryptomatorNode, name: String): CryptomatorNode? {
        val id = directoryId(parent)
        val full = encryptedName(id, name)
        val path = path(id, full)
        val entry = store.stat(path) ?: return null
        if (path.endsWith(".c9s") && store.metadata("$path/name.c9s", 8192).decodeToString() != full) invalidVault()
        return describe(name, path, entry)
    }

    fun folderChild(parent: CryptomatorNode, name: String): CryptomatorNode {
        val id = directoryId(parent)
        val full = encryptedName(id, name)
        val path = path(id, full)
        if (path.endsWith(".c9s") && store.metadata("$path/name.c9s", 8192).decodeToString() != full) invalidVault()
        val markers = store.listFolder(path)
        val payload = marker(markers) ?: throw StorageException(StorageError.IO, "Missing or invalid Cryptomator directory file")
        if (payload.name != "dir.c9r") throw StorageException(StorageError.NOT_FOUND, "Vault folder unavailable")
        return directory(name, path, modified = null, resolve = true, version = payload.version)
            .copy(unexpectedWrapper = !expectedWrapper(path, markers))
    }

    private fun marker(markers: List<CipherEntry>): CipherEntry? = markers.singleOrNull {
        it.name == "dir.c9r" || it.name == "symlink.c9r" || it.name == "contents.c9r"
    }?.takeUnless { it.directory }

    // Call after identifying one valid payload. Only shortened wrappers also have a name marker.
    private fun expectedWrapper(path: String, markers: List<CipherEntry>): Boolean =
        if (path.endsWith(".c9s")) markers.size == 2 && markers.any { it.name == "name.c9s" && !it.directory }
        else markers.size == 1

    private fun directory(name: String, path: String, modified: Long?, resolve: Boolean, version: String?): CryptomatorNode {
        val id = if (resolve) store.metadata("$path/dir.c9r", 36).also { bytes ->
            if (bytes.isEmpty() || bytes.any { it.toInt() !in 32..126 })
                throw StorageException(StorageError.IO, "Missing or invalid Cryptomator directory file")
        }.decodeToString() else null
        return CryptomatorNode(name, path, id, null, null, modified, version = version, directory = true)
    }

    private fun describe(name: String, path: String, entry: CipherEntry, browsing: Boolean = false): CryptomatorNode {
        fun unavailable(): CryptomatorNode {
            if (!browsing) throw StorageException(StorageError.IO, if (entry.directory) "Missing or invalid Cryptomator directory file"
                else "Invalid Cryptomator file")
            return CryptomatorNode(name, path, null, null, null, entry.modified, directory = entry.directory, unavailable = true)
        }
        if (!entry.directory) return file(name, path, entry) ?: unavailable()
        val markers = store.list(path)
        val payload = marker(markers) ?: return unavailable()
        val node = when (payload.name) {
            "dir.c9r" -> if (payload.size != null && payload.size !in 1L..36L) unavailable()
                else directory(name, path, entry.modified, resolve = !browsing, version = payload.version)
            "symlink.c9r" -> CryptomatorNode(name, path, null, payload.size, null, entry.modified, link = true, version = payload.version)
            else -> if (path.endsWith(".c9s")) file(name, path, payload) ?: unavailable() else unavailable()
        }
        return if (expectedWrapper(path, markers)) node else node.copy(unexpectedWrapper = true)
    }

    private fun file(name: String, path: String, entry: CipherEntry): CryptomatorNode? {
        val clearSize = entry.size?.let {
            try { cryptor.fileContentCryptor().cleartextSize(it - cryptor.fileHeaderCryptor().headerSize()) }
            catch (_: IllegalArgumentException) { return null }
        }
        return CryptomatorNode(name, path, null, entry.size, clearSize, entry.modified, version = entry.version)
    }

    private fun prepare(path: String, full: String, directory: Boolean, shortened: Boolean = path.endsWith(".c9s")) {
        if (directory || shortened) store.mkdir(path)
        if (shortened) store.write("$path/name.c9s", false).publish(full.encodeToByteArray())
    }

    fun create(parent: CryptomatorNode, name: String, directory: Boolean): CreatedVaultNode {
        validateName(name)
        val id = directoryId(parent)
        val full = encryptedName(id, name)
        val path = path(id, full)
        val shortened = path.endsWith(".c9s")
        val wrapped = directory || shortened
        if (wrapped && store.stat(path) != null) throw StorageException(StorageError.CONFLICT, "Vault entry already exists")
        fun createEntry(): ByteArray? {
            val childId = if (directory) UUID.randomUUID().toString().also(::createContents) else null
            val wrapper = if (wrapped && store.stageWrappers) "${path.substringBeforeLast('/')}/.luna-${UUID.randomUUID()}.partial" else path
            prepare(wrapper, full, directory, shortened)
            val header = if (childId != null) {
                store.write("$wrapper/dir.c9r", false).publish(childId.encodeToByteArray())
                null
            } else {
                val payload = if (shortened) "$wrapper/contents.c9r" else path
                CryptomatorOutput(store.write(payload, false), cryptor).use { it.encryptedHeader }
            }
            if (wrapper != path) store.move(wrapper, path, directory = true)
            return header
        }
        val header = if (wrapped) store.finishMutation { createEntry() } else createEntry()
        return CreatedVaultNode(child(parent, name) ?: invalidVault(), header)
    }

    fun rename(node: CryptomatorNode, parent: CryptomatorNode, name: String): CryptomatorNode {
        validateName(name)
        if (node == root || !store.movable) unsupportedVault()
        val id = directoryId(parent)
        val full = encryptedName(id, name)
        val path = path(id, full)
        if (path == node.path) return node
        if (!node.shortened && !path.endsWith(".c9s") && (node.payload == node.path || store.movableDirectories)) {
            store.move(node.path, path, directory = node.payload != node.path)
        } else {
            try {
                fun movePayload() {
                    prepare(path, full, node.directory || node.link)
                    val dest = node.copy(path = path, name = name)
                    store.move(node.payload, dest.payload)
                    store.finishMutation(committed = true) { removeWrapper(node) }
                }
                // Never strand a second directory ID pointing at the same encrypted tree.
                // Ordinary S3 file contents can still be cancelled during streaming.
                if (store is WebDavVaultStore || node.directory || node.link) store.finishMutation { movePayload() }
                else movePayload()
            } catch (error: StorageException) {
                // A wrapper spans multiple objects; the engine cannot retry this as a copy.
                if (error.reason == StorageError.UNSUPPORTED) throw StorageException(StorageError.IO, "Vault rename incomplete")
                throw error
            }
        }
        return try { child(parent, name) ?: invalidVault() } catch (error: StorageException) {
            throw StorageException(StorageError.IO, "Cannot read the published vault item", error)
        }
    }

    private fun removeWrapper(node: CryptomatorNode, nameVersion: String? = null) {
        if (node.shortened) {
            val remaining = store.list(node.path).singleOrNull()
            if (remaining == null || remaining.name != "name.c9s" || remaining.directory)
                deleteConflict(Delete.UNEXPECTED_WRAPPER)
            if (nameVersion != null && remaining.version != nameVersion) deleteConflict(Delete.CHANGED)
            store.delete("${node.path}/name.c9s", false, remaining.version)
        }
        if (node.payload != node.path) store.delete(node.path, true)
    }

    /** Used with the provider's fresh node. Recursive preflight also checks the raw list in listBatches. */
    fun checkDeletion(node: CryptomatorNode) {
        if (node.unavailable || node.directory && node.dirId == null) deleteConflict(Delete.INCOMPLETE)
        if (node.unexpectedWrapper) deleteConflict(Delete.UNEXPECTED_WRAPPER)
    }

    private fun checkContents(children: List<CipherEntry>, requireEmpty: Boolean): CipherEntry? {
        var backup: CipherEntry? = null
        var nonempty = false
        for (child in children) {
            when {
                child.name == "dirid.c9r" -> {
                    if (child.directory || backup != null) deleteConflict(Delete.UNEXPECTED_CONTENT)
                    backup = child
                }
                child.name.endsWith(".c9r") || child.directory && child.name.endsWith(".c9s") -> nonempty = true
                else -> deleteConflict(Delete.UNEXPECTED_CONTENT)
            }
        }
        if (requireEmpty && nonempty) deleteConflict(Delete.NOT_EMPTY)
        return backup
    }

    fun delete(node: CryptomatorNode) {
        if (node == root) unsupportedVault()
        checkDeletion(node)
        if (node.payload == node.path) {
            if (store is WebDavVaultStore) store.deleteFile(node) else store.delete(node.path, false, node.version)
            return
        }
        val content = node.dirId?.let(::contentDirectory)
        store.withDeletionLocks(node.path, content) {
            // The directory ID and shortened name are needed to recover their content. Validate both
            // locations before touching either, even if the caller already inspected the subtree.
            val markers = store.listFolder(node.path)
            val payload = marker(markers) ?: deleteConflict(Delete.INCOMPLETE)
            if (!expectedWrapper(node.path, markers)) deleteConflict(Delete.UNEXPECTED_WRAPPER)
            if (node.payload.substringAfterLast('/') != payload.name ||
                node.version != null && node.version != payload.version) deleteConflict(Delete.CHANGED)
            if (!node.directory && !node.link && node.version == null &&
                (node.cipherSize != null && node.cipherSize != payload.size ||
                    node.modified != null && node.modified != payload.modified)) deleteConflict(Delete.CHANGED)
            if (node.shortened) {
                val full = store.metadata("${node.path}/name.c9s", 8192).decodeToString()
                if (!full.endsWith(".c9r") || shortName(full) != node.path.substringAfterLast('/')) deleteConflict(Delete.CHANGED)
            }
            val backup = if (content != null) {
                if (store.metadata(node.payload, 36).decodeToString() != node.dirId) deleteConflict(Delete.CHANGED)
                checkContents(store.listDeletionContents(content), requireEmpty = true)
            } else null
            // Finish this entry once the first marker is removed. The next entry still observes cancellation.
            store.finishMutation {
                if (content != null) {
                    if (backup != null) store.delete("$content/dirid.c9r", false, backup.version)
                    store.delete(content, true)
                }
                store.delete(node.payload, false, payload.version)
                removeWrapper(node, markers.firstOrNull { it.name == "name.c9s" }?.version)
            }
        }
    }

    fun read(node: CryptomatorNode, offset: Long = 0, budget: ReadBudget? = null): CryptomatorInput {
        if (node.directory || node.link) unsupportedVault()
        return CryptomatorInput(store, node.payload, cryptor, node.cipherSize, node.version, offset, budget)
    }

    fun write(node: CryptomatorNode, initialCiphertext: ByteArray? = null): VaultOutputStream {
        if (node.directory || node.link || !store.writable) unsupportedVault()
        val sink = if (initialCiphertext == null) store.write(node.payload, true, node.version)
            else store.writeCreated(node.payload, node.version, initialCiphertext)
        return CryptomatorOutput(sink, cryptor)
    }

    fun replace(staged: CryptomatorNode, target: CryptomatorNode, checkActive: () -> Unit) {
        if (staged.directory || target.directory || staged.link || target.link ||
            target.version == null || staged.path == target.path) unsupportedVault()
        val source = store.stat(staged.payload) ?: throw StorageException(StorageError.NOT_FOUND, "Vault item unavailable")
        if (staged.version != source.version) throw StorageException(StorageError.CONFLICT, "Staged vault file changed")
        val output = store.write(target.payload, true, target.version)
        val expected = MessageDigest.getInstance("SHA-256")
        try {
            val input = store.read(staged.payload, expectedVersion = source.version)
            val size = DigestInputStream(input, expected).use { ciphertext ->
                val buffer = ByteArray(64 * 1024)
                var copied = 0L
                while (true) {
                    checkActive()
                    val n = ciphertext.read(buffer)
                    if (n < 0) break
                    if (n == 0) invalidVault()
                    output.write(buffer, 0, n)
                    copied += n
                }
                copied
            }
            if ((source.size != null && size != source.size) || store.stat(staged.payload) != source) {
                throw StorageException(StorageError.CONFLICT, "Staged vault file changed")
            }
            checkActive()
            store.finishMutation { output.close() }
        } catch (error: Throwable) {
            output.abort()
            throw error
        }
        // An atomic replacement has already overwritten the old bytes. Always complete its integrity check.
        store.finishMutation(committed = true) { verifyReplacement(target, expected) }
    }

    private fun verifyReplacement(target: CryptomatorNode, expected: MessageDigest) {
        val actual = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        val published = store.stat(target.payload) ?: throw StorageException(StorageError.NOT_FOUND, "Vault item unavailable")
        store.read(target.payload, expectedVersion = published.version).use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n == 0) invalidVault()
                actual.update(buffer, 0, n)
            }
        }
        if (!MessageDigest.isEqual(expected.digest(), actual.digest())) {
            throw StorageException(StorageError.IO, "Vault replacement failed verification")
        }
    }

    override fun close() {
        try { store.close() } finally { cryptor.close() }
    }
}

private val ciphertextName = Regex("[A-Za-z0-9_=-]+")
private val listingIo = Dispatchers.IO.limitedParallelism(4)
