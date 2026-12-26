package com.lunaexplorer.app.storage.cryptomator

import com.lunaexplorer.app.storage.webdav.asFolder
import com.lunaexplorer.app.storage.webdav.parseWebDavProperties
import com.lunaexplorer.core.OperationControl
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageFailureDetail
import com.lunaexplorer.core.StorageFailureDetail.Delete
import java.io.File
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody

private class WebDavAuthorization(username: String, password: String) : VaultRequestAuthorization {
    init { require(':' !in username) { "Invalid WebDAV username" } }
    private val authorization = if (username.isEmpty() && password.isEmpty()) null else {
        val credentials = "$username:$password".toByteArray()
        try { Base64.getEncoder().encode(credentials) } finally { credentials.fill(0) }
    }
    override fun clear() { authorization?.fill(0) }
    override fun authorize(builder: Request.Builder) { authorization?.let { builder.header("Authorization", "Basic ${it.toString(Charsets.US_ASCII)}") } }
}

internal class WebDavVaultStore(private val folder: HttpUrl, username: String, password: String, stagingDirectory: File,
    transport: OkHttpClient = vaultHttpClient()) : RemoteVaultStore(stagingDirectory, transport, WebDavAuthorization(username, password)) {
    override val movable = true
    override val parallelFiles = true
    override val atomicReplace = false
    override fun url(path: String): HttpUrl = folder.newBuilder().apply { pathParts(path).forEach(::addPathSegment) }.build()

    override fun stat(path: String): CipherEntry? = properties(path, children = false)?.singleOrNull()
    override fun list(path: String): List<CipherEntry> = properties(path, children = true) ?: throw StorageException(StorageError.NOT_FOUND, "Vault folder not found")
    // The self entry in a depth-one PROPFIND already verifies the collection.
    override fun listFolder(path: String) = list(path)

    private fun properties(path: String, children: Boolean): List<CipherEntry>? {
        val target = url(path)
        val container = target.asFolder()
        val original = if (children) container else target
        fun get(targetUrl: HttpUrl) = request("PROPFIND", targetUrl, mapOf("Depth" to if (children) "1" else "0"),
            PROPERTIES, missing = true, accepted = setOf(207, 301, 308))
        var lease = get(original)
        if (lease.response.code in setOf(301, 308)) {
            val redirect = lease.use { original.resolve(it.response.header("Location").orEmpty()) }
            if (redirect != container || original == container) throw IOException("WebDAV folder redirected")
            lease = get(container)
        }
        return lease.use {
            if (it.response.code == 404) return null
            if (it.response.code != 207) throw IOException("Invalid WebDAV listing")
            parseWebDavProperties(it.response.body!!.byteStream(), target, children).map { item ->
                CipherEntry(item.name, item.directory, item.size, item.modified, item.etag?.takeIf(::strongETag))
            }
        }
    }

    override fun mkdir(path: String) = exclusive {
        require(path.isNotEmpty())
        request("MKCOL", url(path), accepted = setOf(201)).close()
    }
    private fun parent(path: String): HttpUrl {
        val parent = url(path.substringBeforeLast('/', ""))
        return if (parent.encodedPath.endsWith('/')) parent else parent.newBuilder().addPathSegment("").build()
    }

    private inner class ParentLock(val target: HttpUrl, private val token: String,
        private val started: Long, private val reuseNanos: Long) : AutoCloseable {
        // A folder's workers have independent cancellation handles but share one operation identity.
        val operation = OperationControl.current?.group
        val files = mutableSetOf<String>()
        var retainedBy: DeletionLocks? = null
        var uses = 0
        val condition = "<$target> ($token)"
        fun reusable() = uses < 32 && System.nanoTime() - started < reuseNanos
        override fun close() {
            try { request("UNLOCK", target, mapOf("Lock-Token" to token), accepted = setOf(204)).close() }
            catch (_: IOException) { /* The server expires the lock. */ }
        }
    }

    private fun acquire(target: HttpUrl): ParentLock {
        val started = System.nanoTime()
        val headers = mapOf("Depth" to "infinity", "If-Match" to "*", "Timeout" to "Second-120")
        val (status, token, timeout) = request("LOCK", target, headers, LOCK, accepted = setOf(200, 201)).use {
            Triple(it.response.code, it.response.header("Lock-Token"), it.response.header("Timeout"))
        }
        if (token == null || !LOCK_TOKEN.matches(token)) throw IOException("WebDAV lock unavailable")
        val seconds = when (timeout?.lowercase()) {
            null, "infinite" -> 120
            else -> timeout.lowercase().removePrefix("second-").toIntOrNull()?.coerceIn(0, 120) ?: 0
        }
        val lock = ParentLock(target, token, started, (seconds - 2).coerceIn(0, 20) * 1_000_000_000L)
        if (status != 200) {
            lock.close()
            deleteConflict(Delete.LOCK_CHANGED)
        }
        return lock
    }

    // A DAV lock covers descendants. MOVE, MKCOL and wrapper changes must wait for all file writes and deletes.
    private val structure = ReentrantReadWriteLock(true)
    private val parents = mutableMapOf<HttpUrl, ParentLock>()
    private val activeLocks = ThreadLocal<List<ParentLock>>()

    private fun exclusive(action: () -> Unit) = structure.write {
        synchronized(parents) {
            parents.values.forEach { it.close() }
            parents.clear()
        }
        action()
    }

    private fun discard(lock: ParentLock) {
        if (parents.remove(lock.target, lock)) lock.close()
    }

    private fun release(owner: DeletionLocks, except: HttpUrl? = null) = synchronized(parents) {
        parents.values.firstOrNull { it.retainedBy === owner && it.target != except }?.let { lock ->
            lock.retainedBy = null
            if (lock.files.isEmpty()) discard(lock)
        }
        Unit
    }

    private fun reserve(path: String, owner: DeletionLocks?): ParentLock? = synchronized(parents) {
        val target = parent(path)
        if (owner != null) release(owner, except = target)
        for (held in parents.values.toList()) {
            val other = held.target.encodedPath
            if (!target.encodedPath.startsWith(other) && !other.startsWith(target.encodedPath)) continue
            if (held.target == target && held.operation === OperationControl.current?.group && held.reusable() &&
                (held.operation != null || owner != null && held.retainedBy === owner)) continue
            if (held.files.isNotEmpty()) return null
            discard(held)
        }
        val lock = parents.getOrPut(target) { acquire(target) }
        if (!lock.files.add(path)) deleteConflict(Delete.BUSY)
        lock.uses++
        if (owner != null) lock.retainedBy = owner
        lock
    }

    private fun withFileLock(path: String, owner: DeletionLocks?, action: (ParentLock) -> Unit) {
        val used = structure.read {
            val lock = reserve(path, owner) ?: return@read false
            try { underLock(lock) { action(lock) } }
            finally {
                synchronized(parents) {
                    lock.files.remove(path)
                    if (lock.files.isEmpty() && (lock.retainedBy == null || !lock.reusable())) discard(lock)
                }
            }
            true
        }
        // Drain a conflicting or expired lock before requesting another. No mutation has been sent yet.
        if (!used) exclusive { acquire(parent(path)).use { lock -> underLock(lock) { action(lock) } } }
    }

    private fun underLock(lock: ParentLock, action: () -> Unit) {
        val previous = activeLocks.get()
        activeLocks.set(previous.orEmpty() + lock)
        try {
            action()
        } finally {
            if (previous == null) activeLocks.remove() else activeLocks.set(previous)
        }
    }

    private fun withParentLock(path: String, action: (String) -> Unit) {
        val target = parent(path)
        // All targets come from this store's base URL and have a trailing slash.
        val covering = activeLocks.get()?.firstOrNull { target.encodedPath.startsWith(it.target.encodedPath) }
        if (covering != null) action(covering.condition)
        else if (structure.isWriteLockedByCurrentThread) acquire(target).use { lock -> underLock(lock) { action(lock.condition) } }
        else withFileLock(path, null) { action(it.condition) }
    }

    /** Owned by one explicit delete. Only ordinary files in the same collection share a lock.
     * Each DELETE still carries the lock condition and rechecks the entry under the lock. */
    inner class DeletionLocks : AutoCloseable {
        fun withFileLock(path: String, action: () -> Unit) {
            withFileLock(path, this) { action() }
        }

        override fun close() = release(this)
    }

    override fun publish(path: String, replace: Boolean, expectedVersion: String?, body: RequestBody) {
        if (replace && expectedVersion == null) throw StorageException(StorageError.CONFLICT, "Vault file version unavailable",
            detail = StorageFailureDetail.MissingStrongETag)
        publish(path, replace, expectedVersion, body, null)
    }

    override fun writeCreated(path: String, expectedVersion: String?, initialCiphertext: ByteArray): VaultOutputStream {
        require(initialCiphertext.isNotEmpty())
        require(expectedVersion == null || strongETag(expectedVersion)) { "Invalid vault version" }
        val header = initialCiphertext.copyOf()
        return stageUpload(path) { body -> publish(path, true, expectedVersion, body, header) }
    }

    private fun publish(path: String, replace: Boolean, expectedVersion: String?, body: RequestBody, header: ByteArray?) {
        withParentLock(path) { condition ->
            val file = stat(path)
            if (replace && (file == null || file.directory || expectedVersion != null && file.version != expectedVersion))
                throw StorageException(StorageError.CONFLICT, "Vault file changed")
            if (!replace && file != null) throw StorageException(StorageError.CONFLICT, "Vault entry already exists")
            if (header != null) {
                // A new empty file consists entirely of its randomly generated encrypted header.
                if (file?.size != null && file.size != header.size.toLong() || !matchesHeader(path, header))
                    throw StorageException(StorageError.CONFLICT, "Vault file changed")
            }
            val guards = buildMap {
                put("If", condition)
                if (!replace) put("If-None-Match", "*")
                else file?.version?.let { put("If-Match", it) }
            }
            request("PUT", url(path), guards, body, accepted = setOf(200, 201, 204)).close()
        }
    }

    private fun matchesHeader(path: String, header: ByteArray): Boolean = read(path).use { input ->
        header.all { input.read() == it.toUByte().toInt() } && input.read() == -1
    }

    override fun withDeletionLocks(wrapper: String, content: String?, action: () -> Unit) = exclusive {
        // The content parent can contain the wrapper parent when their hashes share a prefix.
        // Acquire the wider lock first so a nested delete uses the existing token.
        if (content == null) withParentLock(wrapper) { action() }
        else withParentLock(content) { withParentLock(wrapper) { action() } }
    }

    override fun delete(path: String, directory: Boolean, expectedVersion: String?) {
        require(path.isNotEmpty())
        val expected = if (expectedVersion != null) CipherEntry(path.substringAfterLast('/'), directory, null, null, expectedVersion) else {
            val entry = stat(path) ?: throw StorageException(StorageError.NOT_FOUND, "Vault entry not found")
            if (entry.directory != directory) deleteConflict(Delete.CHANGED)
            entry
        }
        deleteChecked(path, expected)
    }

    fun deleteFile(node: CryptomatorNode) {
        require(node.path.isNotEmpty() && node.path == node.payload && !node.directory)
        deleteChecked(node.path, CipherEntry(node.path.substringAfterLast('/'), false, node.cipherSize, node.modified, node.version))
    }

    private fun deleteChecked(path: String, expected: CipherEntry) {
        val directory = expected.directory
        val version = expected.version
        val target = url(path).let { if (directory) it.newBuilder().addPathSegment("").build() else it }
        // DAV DELETE recurses. Hold the subtree against other writers while checking it is empty.
        withParentLock(path) { condition ->
            val current = stat(path)
            if (current == null || current.directory != directory || current.version != version)
                deleteConflict(Delete.CHANGED)
            if (!directory && version == null && (expected.size != null && current.size != expected.size ||
                    expected.modified != null && current.modified != expected.modified)) deleteConflict(Delete.CHANGED)
            if (directory && list(path).isNotEmpty()) deleteConflict(Delete.NOT_EMPTY)
            val guards = buildMap {
                put("If", condition)
                if (!directory && version != null) put("If-Match", version)
            }
            request("DELETE", target, guards, accepted = setOf(200, 204)).close()
        }
    }
    override fun move(from: String, to: String, directory: Boolean) = exclusive {
        require(from.isNotEmpty() && to.isNotEmpty())
        fun resource(path: String) = if (directory) url(path).newBuilder().addPathSegment("").build() else url(path)
        request("MOVE", resource(from), mapOf("Destination" to resource(to).toString(), "Overwrite" to "F"), accepted = setOf(201)).close()
    }
    private companion object {
        val LOCK_TOKEN = Regex("<[^<>\\s()]+>")
        val LOCK = """<D:lockinfo xmlns:D="DAV:"><D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/></D:locktype></D:lockinfo>"""
            .toRequestBody("application/xml; charset=utf-8".toMediaType())
        val PROPERTIES = """<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/><D:getlastmodified/><D:getetag/></D:prop></D:propfind>"""
            .toRequestBody("application/xml; charset=utf-8".toMediaType())
    }
}

internal fun httpTime(value: String): Long? = try { ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
    catch (_: DateTimeParseException) { null }
