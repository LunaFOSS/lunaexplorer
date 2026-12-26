package com.lunaexplorer.app.storage.cryptomator

import com.lunaexplorer.app.storage.storageHost
import com.lunaexplorer.core.OperationControl
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageFailureDetail
import com.lunaexplorer.core.StorageHttpMethod
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

internal interface VaultRequestAuthorization {
    fun authorize(builder: Request.Builder)
    fun clear()
}

// A cancelled OkHttp call may still have buffered response bytes or surface a socket error.
internal inline fun OperationControl?.readHttpChunk(block: () -> Int): Int {
    if (this?.cancelled == true) throw CancellationException("Operation cancelled")
    try { return block() } catch (error: IOException) {
        if (this?.cancelled == true) throw CancellationException("Operation cancelled")
        throw error
    }
}

internal abstract class RemoteVaultStore(private val stagingDirectory: File, transport: OkHttpClient,
    authorization: VaultRequestAuthorization) : CryptomatorStore {
    private class Connection(val authorization: VaultRequestAuthorization, val client: OkHttpClient)
    private var connection = Connection(authorization, transport.newBuilder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .addNetworkInterceptor { chain ->
            val sent = chain.request().tag(AtomicBoolean::class.java)
            if (sent != null && sent.getAndSet(true)) throw IOException("Vault request was already sent")
            chain.proceed(chain.request())
        }.build())
    private val calls = mutableSetOf<Call>()
    private val leases = mutableSetOf<Closeable>()
    private val completingMutation = ThreadLocal<Boolean>()
    private var closed = false
    override val writable = true

    protected abstract fun url(path: String): HttpUrl
    val server: String get() = storageHost(url("").host)
    protected open fun checkFilePath(path: String) = Unit

    // A wrapper or a backup rename can span several requests. Vault lock still aborts all calls.
    override fun <T> finishMutation(committed: Boolean, action: () -> T): T {
        if (completingMutation.get() == true) return action()
        if (!committed && OperationControl.current?.cancelled == true) throw CancellationException("Operation cancelled")
        completingMutation.set(true)
        try { return action() } finally { completingMutation.remove() }
    }

    @Synchronized fun adoptVerifiedConnection(candidate: RemoteVaultStore) {
        check(!closed && !candidate.closed) { "Vault locked" }
        require(candidate !== this && javaClass == candidate.javaClass &&
            url("").toString().removeSuffix("/") == candidate.url("").toString().removeSuffix("/"))
        // The unpublished candidate takes the retired transport for disposal, without cancelling this store's calls.
        val retired = connection
        connection = candidate.connection
        candidate.connection = retired
        retired.authorization.clear()
    }

    protected fun request(method: String, url: HttpUrl, headers: Map<String, String> = emptyMap(), body: RequestBody? = null,
        missing: Boolean = false, accepted: Set<Int> = emptySet()): HttpLease {
        val control = if (method == "UNLOCK" || completingMutation.get() == true) null else OperationControl.current
        if (control?.cancelled == true) throw CancellationException("Operation cancelled")
        val call = synchronized(this) {
            if (closed) throw StorageException(StorageError.DISCONNECTED, "Vault locked")
            if (control?.cancelled == true) throw CancellationException("Operation cancelled")
            val builder = Request.Builder().url(url).method(method, body).header("Accept-Encoding", "identity")
            headers.forEach { (key, value) -> builder.header(key, value) }
            if (method !in setOf("HEAD", "GET", "PROPFIND")) builder.tag(AtomicBoolean::class.java, AtomicBoolean())
            connection.authorization.authorize(builder)
            connection.client.newCall(builder.build()).also { calls.add(it) }
        }
        // Let an issued lock or metadata mutation settle. Losing the reply can strand a token or hide a completed change.
        val cancellation = when (method) {
            "GET", "HEAD", "PROPFIND", "PUT" -> control?.onCancelIo(call::cancel)
            else -> null
        }
        try {
            if (control?.cancelled == true) throw CancellationException("Operation cancelled")
            val response = try { call.execute() }
            catch (error: WebDavCertificateException) { throw error }
            catch (error: StorageException) { throw error }
            catch (_: java.net.SocketTimeoutException) { throw StorageException(StorageError.TIMEOUT, "Vault connection timed out") }
            catch (_: IOException) { throw StorageException(StorageError.IO, "Vault connection failed") }
            val lease = HttpLease(response, call, cancellation)
            synchronized(this) {
                if (closed) { response.close(); throw StorageException(StorageError.DISCONNECTED, "Vault locked") }
                leases.add(lease)
            }
            if (response.code in accepted || (missing && response.code == 404) ||
                (accepted.isEmpty() && response.isSuccessful)) return lease
            val code = response.code
            lease.cancel()
            val reason = when (code) {
                401 -> StorageError.AUTH
                403 -> StorageError.PERMISSION
                404 -> StorageError.NOT_FOUND
                405 -> if (method == "MKCOL") StorageError.CONFLICT else StorageError.IO
                409, 412, 423 -> StorageError.CONFLICT
                429 -> StorageError.RATE_LIMITED
                507 -> StorageError.NO_SPACE
                else -> StorageError.IO
            }
            val detail = StorageHttpMethod.entries.find { it.name == method }?.let { StorageFailureDetail.Http(it, code) }
            throw StorageException(reason, "Vault server returned HTTP $code", detail = detail)
        } catch (error: Throwable) {
            cancellation?.close()
            synchronized(this) { calls.remove(call) }
            if (control?.cancelled == true && error is IOException) throw CancellationException("Operation cancelled")
            throw error
        }
    }

    protected inner class HttpLease(val response: Response, private val call: Call, private val cancellation: AutoCloseable?) : Closeable {
        fun cancel() { call.cancel(); close() }
        override fun close() {
            try { response.close() }
            finally {
                cancellation?.close()
                synchronized(this@RemoteVaultStore) { calls.remove(call); leases.remove(this) }
            }
        }
    }

    override fun readWhole(path: String, size: Long, expectedVersion: String?): InputStream =
        download(path, 0L, null, expectedVersion, size)

    override fun read(path: String, offset: Long, length: Long?, expectedVersion: String?): InputStream =
        download(path, offset, length, expectedVersion, null)

    private fun download(path: String, offset: Long, length: Long?, expectedVersion: String?, wholeSize: Long?): InputStream {
        require(path.isNotEmpty() && offset >= 0 && (length == null || length >= 0))
        if (length == 0L) return ByteArrayInputStream(byteArrayOf())
        val range = offset > 0 || length != null
        val end = length?.let { Math.addExact(offset, it - 1) }
        val headers = buildMap {
            if (expectedVersion != null) {
                if (!strongETag(expectedVersion)) throw StorageException(StorageError.CONFLICT, "Vault file version unavailable")
                put("If-Match", expectedVersion)
            }
            if (range) put("Range", "bytes=$offset-${end ?: ""}")
        }
        val lease = try { request("GET", url(path), headers, accepted = setOf(if (range) 206 else 200)) }
        catch (error: StorageException) {
            if (error.reason == StorageError.NOT_FOUND && (path == VAULT_FILE || path == KEY_FILE))
                throw StorageException(error.reason, "GET $path returned HTTP 404", error)
            throw error
        }
        try {
            if (expectedVersion != null && lease.response.header("ETag") != expectedVersion)
                throw StorageException(StorageError.CONFLICT, "Vault file changed")
            val body = lease.response.body!!
            val contentLength = body.contentLength()
            if (wholeSize != null && contentLength != wholeSize) throw IOException("Vault file size changed")
            var remaining = contentLength
            if (range) {
                val match = RANGE.matchEntire(lease.response.header("Content-Range").orEmpty())
                val first = match?.groupValues?.get(1)?.toLongOrNull()
                val last = match?.groupValues?.get(2)?.toLongOrNull()
                if (first != offset || last == null || last < first || last - first == Long.MAX_VALUE ||
                    (end != null && last > end))
                    throw IOException("Invalid byte range")
                remaining = last - first + 1
                if (contentLength >= 0 && contentLength != remaining) throw IOException("Invalid byte range length")
            }
            val operation = if (completingMutation.get() == true) null else OperationControl.current
            val stream = body.byteStream()
            return object : FilterInputStream(stream) {
                override fun read(): Int {
                    if (remaining == 0L) return -1
                    return operation.readHttpChunk { stream.read() }.also { if (it >= 0 && remaining > 0) remaining-- }
                }
                override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                    if (len == 0) return 0
                    if (remaining == 0L) return -1
                    val count = if (remaining < 0) len else minOf(len.toLong(), remaining).toInt()
                    return operation.readHttpChunk { stream.read(bytes, off, count) }
                        .also { if (it > 0 && remaining > 0) remaining -= it }
                }
                override fun close() {
                    if (remaining != 0L || contentLength < 0) lease.cancel() else lease.close()
                }
            }
        } catch (error: Throwable) { lease.cancel(); throw error }
    }

    override fun write(path: String, replace: Boolean, expectedVersion: String?): VaultOutputStream {
        require(expectedVersion == null || replace && strongETag(expectedVersion)) { "Invalid vault version" }
        return stageUpload(path) { body -> publish(path, replace, expectedVersion, body) }
    }

    protected fun stageUpload(path: String, publish: (RequestBody) -> Unit): VaultOutputStream {
        require(path.isNotEmpty())
        pathParts(path)
        val upload = synchronized(this) {
            if (closed) throw StorageException(StorageError.DISCONNECTED, "Vault locked")
            if (!stagingDirectory.isDirectory && !stagingDirectory.mkdirs() && !stagingDirectory.isDirectory)
                throw IOException("Vault upload space unavailable")
            val temp = File.createTempFile("cipher-", null, stagingDirectory)
            val file = try { RandomAccessFile(temp, "rw") } catch (error: Throwable) { temp.delete(); throw error }
            // An unlinked ciphertext file disappears even if the process dies during upload.
            if (!temp.delete()) { file.close(); throw IOException("Vault upload space unavailable") }
            file
        }
        val writer = object : VaultOutputStream(), Closeable {
            private var finished = false
            override fun write(b: Int) = upload.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = upload.write(b, off, len)
            override fun close() {
                synchronized(this) { if (finished) return; finished = true }
                try {
                    val body = object : RequestBody() {
                        override fun contentType() = OCTETS
                        override fun contentLength() = upload.length()
                        override fun isOneShot() = true
                        override fun writeTo(sink: BufferedSink) {
                            upload.seek(0)
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val n = upload.read(buffer)
                                if (n < 0) break
                                sink.write(buffer, 0, n)
                            }
                        }
                    }
                    publish(body)
                } finally { dispose() }
            }
            override fun abort() {
                synchronized(this) { finished = true }
                dispose()
            }
            private fun dispose() {
                try { upload.close() } finally { synchronized(this@RemoteVaultStore) { leases.remove(this) } }
            }
        }
        synchronized(this) {
            if (closed) { writer.abort(); throw StorageException(StorageError.DISCONNECTED, "Vault locked") }
            leases.add(writer)
        }
        return writer
    }

    protected open fun publish(path: String, replace: Boolean, expectedVersion: String?, body: RequestBody) {
        val conditions = when {
            !replace -> mapOf("If-None-Match" to "*")
            expectedVersion != null -> mapOf("If-Match" to expectedVersion)
            else -> emptyMap()
        }
        checkFilePath(path)
        request("PUT", url(path), conditions, body, accepted = setOf(200, 201, 204)).close()
        checkFilePath(path)
    }

    final override fun close() {
        val revocation = VaultRevocation()
        val (requests, pending) = synchronized(this) {
            if (closed) return
            closed = true
            revocation.release { connection.authorization.clear() }
            calls.toList() to leases.toList()
        }
        for (call in requests) revocation.release { call.cancel() }
        for (resource in pending) revocation.release {
            if (resource is VaultOutputStream) resource.abort() else resource.close()
        }
        revocation.release { connection.client.connectionPool.evictAll() }
        revocation.finish()
    }

    private companion object {
        val RANGE = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+|[*])", RegexOption.IGNORE_CASE)
        val OCTETS = "application/octet-stream".toMediaType()
    }
}

internal fun strongETag(tag: String) = tag.length >= 2 && tag.first() == '"' && tag.last() == '"' &&
    tag.substring(1, tag.lastIndex).all { it.code in 33..126 && it != '"' }
