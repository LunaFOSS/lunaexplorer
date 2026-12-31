package com.lunaexplorer.app.storage.webdav

import com.lunaexplorer.app.storage.NetworkDocumentRoot
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificate
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificateException
import com.lunaexplorer.app.storage.cryptomator.readHttpChunk
import com.lunaexplorer.app.storage.cryptomator.validSegment
import com.lunaexplorer.app.storage.cryptomator.webDavHttpClient
import com.lunaexplorer.app.storage.storageHost
import com.lunaexplorer.core.BudgetedReads
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationControl
import com.lunaexplorer.core.ReadBudget
import com.lunaexplorer.core.ReadBudgetExceeded
import com.lunaexplorer.core.RetainedObjects
import com.lunaexplorer.core.RootKind
import com.lunaexplorer.core.StorageConcurrency
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageFailureDetail
import com.lunaexplorer.core.StorageHttpMethod
import com.lunaexplorer.core.StorageKind
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.StorageRoot
import com.lunaexplorer.core.mimeTypeForFileName
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.nio.channels.SeekableByteChannel
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal fun webDavDocumentRoot(accounts: List<WebDavAccount>, ref: NodeRef): NetworkDocumentRoot? {
    val id = ref.key.substringBefore(':')
    val account = accounts.singleOrNull { it.id == id } ?: return null
    if (account.validationError() != null) return null
    val scope = account.scope()
    val prefix = "$id:$scope:"
    return NetworkDocumentRoot.scoped(ref, listOf(scope), account.username.isNotEmpty()) {
        if (it.key.startsWith(prefix)) it.key.substring(prefix.length) else null
    }
}

internal class WebDavStorageProvider(
    private val accounts: () -> List<WebDavAccount>,
    private val savedLogin: (WebDavAccount) -> WebDavLogin?,
    transport: OkHttpClient = OkHttpClient(),
    private val certificateFor: (origin: String) -> WebDavCertificate? = { null },
) : StorageProvider, BudgetedReads {
    override val id = "webdav"
    override fun concurrency(ref: NodeRef): StorageConcurrency? {
        val item = try { place(ref) } catch (_: StorageException) { return null }
        return StorageConcurrency(storageHost(item.folder.host), StorageKind.NETWORK, item.parts, read = true,
            namespace = "webdav:${item.account.id}")
    }
    override val features = setOf(Feature.STABLE_KEYS, Feature.NETWORK)
    private val client = transport.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
    private val approvedClients = mutableMapOf<String, ApprovedClient>()

    fun invalidateApprovals() {
        synchronized(approvedClients) {
            approvedClients.values.forEach { it.client.connectionPool.evictAll() }
            approvedClients.clear()
        }
    }

    override suspend fun roots(): List<StorageRoot> = accounts().mapNotNull { account ->
        account.folder()?.let {
            StorageRoot(Place(account, it).ref, account.name.ifEmpty { it.host }, description = it.toString(),
                kind = RootKind.NETWORK, readOnly = true)
        }
    }

    suspend fun probe(account: WebDavAccount, login: WebDavLogin?, approval: WebDavCertificate? = null) {
        account.validationError()?.let { fail(StorageError.INVALID_NAME, it) }
        probe(Place(account, requireNotNull(account.folder())), login, approval)
    }

    suspend fun probe(ref: NodeRef, approval: WebDavCertificate? = null) {
        val item = place(ref)
        probe(item, savedLogin(item.account), approval)
    }

    private suspend fun probe(item: Place, login: WebDavLogin?, approval: WebDavCertificate?): Unit = withContext(Dispatchers.IO) {
        val stored = certificateFor(WebDavCertificate.originOf(item.folder))
        check(approval == null || stored == null || approval.matches(stored.leaf)) {
            "A different WebDAV certificate is remembered for this server"
        }
        val probeClient = webDavHttpClient(item.folder, approval ?: stored, client)
        try {
            if (properties(item, login = login, connection = probeClient)?.singleOrNull()?.directory != true) {
                fail(StorageError.NOT_FOUND, "WebDAV folder not found")
            }
        } finally {
            probeClient.connectionPool.evictAll()
        }
    }

    override suspend fun stat(ref: NodeRef): Entry = place(ref).let { item ->
        val found = properties(item)?.singleOrNull() ?: fail(StorageError.NOT_FOUND, "WebDAV item not found")
        item.entry(found)
    }

    override fun list(parent: NodeRef, complete: Boolean): Flow<List<Entry>> = flow {
        val item = place(parent)
        val contents = properties(item, children = true) ?: fail(StorageError.NOT_FOUND, "WebDAV folder not found")
        contents.chunked(256).forEach { batch -> emit(batch.map { item.child(it.name).entry(it) }) }
    }

    override suspend fun child(parent: NodeRef, name: String): Entry? {
        val item = place(parent).child(name)
        return properties(item)?.singleOrNull()?.let(item::entry)
    }

    override suspend fun parentOf(ref: NodeRef): NodeRef? = place(ref).let { item ->
        if (item.parts.isEmpty()) null else item.copy(parts = item.parts.dropLast(1)).ref
    }

    override suspend fun isDescendant(candidate: NodeRef, ancestor: NodeRef): Boolean {
        if (candidate.provider != id || ancestor.provider != id) return false
        val child = place(candidate)
        val parent = place(ancestor)
        return child.account.id == parent.account.id && child.parts.take(parent.parts.size) == parent.parts
    }

    private fun download(item: Place): Request.Builder {
        if (item.parts.isEmpty()) fail(StorageError.UNSUPPORTED, "A folder cannot be downloaded as a file")
        return request(item, item.url, savedLogin(item.account)).get()
    }

    // Range support varies by resource. Only readers with a fallback should probe it.
    override suspend fun openChannel(ref: NodeRef, budget: ReadBudget): SeekableByteChannel? =
        WebDavRangeReader(budget) { range, version ->
            val item = place(ref)
            val request = download(item).header("Range", range)
            if (version != null) request.header("If-Match", version)
            approvedConnection(item.folder).newCall(request.build())
        }.open()

    override suspend fun openRead(ref: NodeRef): InputStream = stream(ref, null)

    override suspend fun openRead(ref: NodeRef, budget: ReadBudget): InputStream = stream(ref, budget)

    private suspend fun stream(ref: NodeRef, budget: ReadBudget?): InputStream {
        budget?.checkCancelled()
        if (budget?.remaining == 0L) throw ReadBudgetExceeded(budget.max)
        val item = place(ref)
        val request = download(item).build()
        val operation = OperationControl.current
        return execute(connectionFor(item.folder), request, release = InputStream::close) { response, registration, call ->
            if (response.code != 200) failHttp("GET", response.code)
            val body = response.body!!
            val stream = body.byteStream()
            object : InputStream() {
                private val single = ByteArray(1)
                private var remaining = body.contentLength()

                override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xff

                override fun read(buffer: ByteArray, off: Int, len: Int): Int = operation.readHttpChunk {
                    if (len == 0) return@readHttpChunk 0
                    budget?.checkCancelled()
                    if (remaining == 0L) return@readHttpChunk -1
                    val wanted = if (remaining < 0) len else minOf(len.toLong(), remaining).toInt()
                    val got = budget?.read(wanted) { stream.read(buffer, off, it) } ?: stream.read(buffer, off, wanted)
                    if (remaining > 0 && got > 0) remaining -= got
                    if (got < 0) remaining = 0
                    got
                }

                override fun close() {
                    if (remaining != 0L) call.cancel()
                    try { stream.close() } finally { registration?.close() }
                }
            }
        }
    }

    override suspend fun create(parent: NodeRef, name: String, directory: Boolean, mimeType: String): Entry = readOnly()
    override suspend fun rename(ref: NodeRef, name: String): Entry = readOnly()
    override suspend fun delete(ref: NodeRef): Unit = readOnly()
    override suspend fun openWrite(ref: NodeRef): OutputStream = readOnly()
    override suspend fun commit(staged: NodeRef, parent: NodeRef, name: String, replace: Entry?, onRetained: RetainedObjects?): Entry = readOnly()

    private suspend fun properties(item: Place, children: Boolean = false, login: WebDavLogin? = savedLogin(item.account),
        connection: OkHttpClient? = null): List<WebDavProperties>? {
        val transport = connection ?: connectionFor(item.folder)
        val target = item.url
        val container = target.asFolder()
        var url = if (children) container else target
        while (true) {
            val request = request(item, url, login).method("PROPFIND", PROPERTIES)
                .header("Depth", if (children) "1" else "0").build()
            val result = execute(transport, request) { response, _, _ ->
                response.use {
                    when (it.code) {
                        404 -> return@use PropertiesResult.Missing
                        301, 308 -> {
                            if (url == container || it.header("Location")?.let(url::resolve) != container) {
                                fail(StorageError.IO, "WebDAV folder redirected")
                            }
                            return@use PropertiesResult.Slash
                        }
                        207 -> Unit
                        else -> failHttp("PROPFIND", it.code)
                    }
                    val entries = parseWebDavProperties(it.body!!.byteStream(), target, children)
                    if (entries.distinctBy { entry -> entry.name }.size != entries.size) {
                        fail(StorageError.IO, "WebDAV returned duplicate entries")
                    }
                    PropertiesResult.Listing(entries)
                }
            }
            when (result) {
                is PropertiesResult.Listing -> return result.entries
                PropertiesResult.Missing -> return null
                PropertiesResult.Slash -> url = container
            }
        }
    }

    private fun request(item: Place, url: HttpUrl, login: WebDavLogin?): Request.Builder =
        Request.Builder().url(url).header("Accept-Encoding", "identity").apply {
            if (item.account.username.isNotEmpty()) {
                if (login == null || login.scope != item.scope) fail(StorageError.AUTH, "WebDAV needs a saved password")
                header("Authorization", Credentials.basic(item.account.username, login.password, Charsets.UTF_8))
            }
        }

    private suspend fun connectionFor(folder: HttpUrl): OkHttpClient =
        withContext(Dispatchers.IO) { approvedConnection(folder) }

    private fun approvedConnection(folder: HttpUrl): OkHttpClient =
        synchronized(approvedClients) {
            val origin = WebDavCertificate.originOf(folder)
            val certificate = certificateFor(origin)
            require(certificate == null || certificate.origin == origin) { "Invalid WebDAV certificate approval" }
            val previous = approvedClients[origin]
            if (certificate != null && previous?.certificate?.matches(certificate.leaf) == true) {
                return@synchronized previous.client
            }
            approvedClients.remove(origin)?.client?.connectionPool?.evictAll()
            if (certificate == null) client
            else webDavHttpClient(folder, certificate, client).also { approvedClients[origin] = ApprovedClient(certificate, it) }
        }

    // PROPFIND consumes the response here. GET hands the cancellation registration to the open stream.
    private suspend fun <T> execute(connection: OkHttpClient, request: Request, release: ((T) -> Unit)? = null,
        parse: (Response, AutoCloseable?, Call) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val operation = continuation.context[OperationControl]
            if (operation?.cancelled == true) {
                continuation.cancel(CancellationException("Operation cancelled"))
                return@suspendCancellableCoroutine
            }
            val call = connection.newCall(request)
            val registration = operation?.onCancelIo(call::cancel)
            continuation.invokeOnCancellation {
                if (operation?.cancelled != true) call.cancel()
                registration?.close()
            }
            fun failed(error: Exception) {
                registration?.close()
                continuation.resumeWithException(if (operation?.cancelled == true)
                    CancellationException("Operation cancelled") else error.webDavError())
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = failed(e)

                override fun onResponse(call: Call, response: Response) {
                    try {
                        if (operation?.cancelled == true) throw CancellationException("Operation cancelled")
                        val value = parse(response, registration, call)
                        if (release == null) registration?.close()
                        continuation.resume(value) { _, abandoned, _ -> release?.invoke(abandoned) }
                    } catch (error: Exception) {
                        response.close()
                        failed(error)
                    }
                }
            })
        }

    private data class ApprovedClient(val certificate: WebDavCertificate, val client: OkHttpClient)

    private fun place(ref: NodeRef): Place {
        if (ref.provider != id) fail(StorageError.NOT_FOUND, "Invalid WebDAV location")
        val first = ref.key.indexOf(':')
        val second = ref.key.indexOf(':', first + 1)
        if (first <= 0 || second <= first) fail(StorageError.NOT_FOUND, "Invalid WebDAV location")
        val account = accounts().firstOrNull { it.id == ref.key.substring(0, first) }
            ?: fail(StorageError.NOT_FOUND, "WebDAV server was removed")
        account.validationError()?.let { fail(StorageError.INVALID_NAME, it) }
        val folder = requireNotNull(account.folder())
        val item = Place(account, folder, ref.key.substring(second + 1).let { if (it.isEmpty()) emptyList() else it.split('/') })
        if (item.scope != ref.key.substring(first + 1, second) || !item.parts.all(::validSegment)) {
            fail(StorageError.NOT_FOUND, "WebDAV location changed")
        }
        return item
    }

    private data class Place(
        val account: WebDavAccount,
        val folder: HttpUrl,
        val parts: List<String> = emptyList(),
        val scope: String = account.scope(folder),
    ) {
        val ref get() = NodeRef("webdav", "${account.id}:$scope:${parts.joinToString("/")}")
        val url get() = folder.newBuilder().apply { parts.forEach(::addPathSegment) }.build()

        fun child(name: String): Place {
            if (!validSegment(name)) fail(StorageError.INVALID_NAME, "Invalid WebDAV item name")
            return copy(parts = parts + name)
        }

        fun entry(item: WebDavProperties): Entry {
            val mime = when {
                item.directory -> "vnd.android.document/directory"
                else -> mimeTypeForFileName(item.name, item.mimeType?.substringBefore(';')?.trim())
            }
            return Entry(ref, if (parts.isEmpty()) account.name.ifEmpty { folder.host } else item.name,
                item.directory, item.size?.takeIf { it >= 0 }, item.modified, mime,
                if (item.directory) setOf(Capability.LIST) else setOf(Capability.READ),
                version = item.etag)
        }
    }

    private sealed interface PropertiesResult {
        data class Listing(val entries: List<WebDavProperties>) : PropertiesResult
        data object Missing : PropertiesResult
        data object Slash : PropertiesResult
    }

    private companion object {
        val PROPERTIES = """<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/><D:getlastmodified/><D:getetag/><D:getcontenttype/></D:prop></D:propfind>"""
            .toRequestBody("application/xml; charset=utf-8".toMediaType())
    }
}

internal class WebDavTlsFailure : IOException()

internal fun Exception.webDavError(): Exception = when (this) {
    is CancellationException, is StorageException, is WebDavCertificateException -> this
    is SSLException -> {
        val certificateFailure = this is SSLPeerUnverifiedException ||
            generateSequence<Throwable>(this) { it.cause }.any { it is CertificateException || it is CertPathValidatorException }
        StorageException(StorageError.IO, "Could not verify the WebDAV TLS connection",
            cause = if (certificateFailure) WebDavTlsFailure() else null)
    }
    is SocketTimeoutException -> StorageException(StorageError.TIMEOUT, "WebDAV connection timed out")
    else -> StorageException(StorageError.IO, "WebDAV request failed")
}

internal fun failHttp(method: String, code: Int): Nothing {
    val reason = when (code) {
        401 -> StorageError.AUTH
        403 -> StorageError.PERMISSION
        404 -> StorageError.NOT_FOUND
        429 -> StorageError.RATE_LIMITED
        else -> StorageError.IO
    }
    val detail = StorageHttpMethod.entries.find { it.name == method }?.let { StorageFailureDetail.Http(it, code) }
    throw StorageException(reason, "WebDAV server returned HTTP $code", detail = detail)
}

private fun fail(reason: StorageError, message: String): Nothing = throw StorageException(reason, message)
private fun readOnly(): Nothing = fail(StorageError.UNSUPPORTED, "WebDAV locations are read-only")
