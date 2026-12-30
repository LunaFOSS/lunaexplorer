package com.lunaexplorer.app.storage.lockbox

import com.lunaexplorer.app.storage.cryptomator.WebDavCertificate
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificateException
import com.lunaexplorer.app.storage.cryptomator.vaultHttpClient
import com.lunaexplorer.app.storage.cryptomator.webDavHttpClient
import com.lunaexplorer.core.OperationControl
import java.net.Proxy
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink

internal class WebDavLockboxStore(
    private val folder: HttpUrl,
    username: String,
    password: String,
    override val writable: Boolean,
    approvedCertificate: WebDavCertificate? = null,
    transport: OkHttpClient = vaultHttpClient(),
) : LockboxStore {
    init {
        require(folder.isHttps && folder.username.isEmpty() && folder.password.isEmpty() &&
            folder.query == null && folder.fragment == null && ':' !in username && username.none(Char::isISOControl) &&
            password.none(Char::isISOControl) && (username.isNotEmpty() || password.isEmpty())) { "Invalid WebDAV connection" }
    }

    private val client = webDavHttpClient(folder, approvedCertificate, transport.newBuilder().proxy(Proxy.NO_PROXY)
        .cache(null).callTimeout(90, TimeUnit.SECONDS).build())
    private var authorization = if (username.isEmpty()) null else Credentials.basic(username, password, Charsets.UTF_8)
    private val calls = mutableSetOf<Call>()
    private var closed = false
    private var generation = 0L
    @Volatile private var checked = false
    @Volatile private var deleteChecked = false

    private fun checkActive(epoch: Long) {
        if (closed || generation != epoch) throw LockboxException(LockboxException.UNAVAILABLE)
        if (OperationControl.current?.cancelled == true) throw CancellationException("Operation cancelled")
    }

    private fun requestGroup() = synchronized(this) {
        checkActive(generation)
        Requests(generation)
    }

    override fun cancel() {
        val active = synchronized(this) {
            generation++
            calls.toList()
        }
        active.forEach(Call::cancel)
    }

    override fun close() {
        synchronized(this) {
            closed = true
            authorization = null
        }
        cancel()
        client.connectionPool.evictAll()
    }

    override fun prepareCreate() {
        prepareUpdate()
        requestGroup().requireAbsent(LOCKBOX_HEAD)
    }

    override fun prepareUpdate() {
        synchronized(this) { checkActive(generation) }
        if (!writable) throw LockboxException(LockboxException.READ_ONLY)
    }

    override fun read(name: String, limit: Int): ByteArray {
        checkLockboxObject(name, allowHead = true)
        return requestGroup().request(name) { it.bounded(limit) }
    }

    override fun head(limit: Int): Array<ByteArray> = requestGroup().request(LOCKBOX_HEAD) {
        val bytes = it.bounded(limit)
        val revision = if (writable) revision(bytes, it.strongTag()) else byteArrayOf()
        arrayOf(bytes, revision)
    }

    override fun create(name: String, bytes: ByteArray) {
        checkLockboxObject(name)
        checkLockboxWriteSize(bytes)
        prepareUpdate()
        with(requestGroup()) {
            if (!checked) requireAbsent(name)
            checkConditions()
            putVerified(name, null, bytes)
        }
    }

    override fun publish(expected: ByteArray?, bytes: ByteArray): ByteArray {
        prepareUpdate()
        checkLockboxWriteSize(bytes)
        val old = expected?.let {
            if (it.size !in (DIGEST_BYTES + 2)..(DIGEST_BYTES + MAX_ETAG_BYTES)) throw LockboxException(LockboxException.READ_ONLY)
            it.decodeToString(DIGEST_BYTES).also(::checkStrongTag)
        }
        with(requestGroup()) {
            if (old == null) requireAbsent(LOCKBOX_HEAD)
            else request(LOCKBOX_HEAD) {
                val current = it.bounded(LOCKBOX_RECORD_LIMIT)
                if (!revision(current, it.strongTag()).contentEquals(expected)) throw LockboxException(LockboxException.CONFLICT)
            }
            checkConditions()
            val tag = putVerified(LOCKBOX_HEAD, old, bytes)
            if (tag == old) throw LockboxException(LockboxException.COMMIT_UNCERTAIN)
            return revision(bytes, tag)
        }
    }

    override fun listObjects(limit: Int): ByteArray {
        val group = requestGroup()
        return group.request("", prepare = {
            header("Depth", "1")
            method("PROPFIND", PROPERTIES.toRequestBody("application/xml; charset=utf-8".toMediaType()))
        }) { response ->
            if (response.code != 207 || response.header("Content-Range") != null ||
                response.headers("Content-Encoding").any { !it.equals("identity", true) })
                throw LockboxException(LockboxException.UNAVAILABLE)
            val body = response.body ?: throw LockboxException(LockboxException.UNAVAILABLE)
            lockboxListing(limit) {
                webDavInventory(folder, body.byteStream(), body.contentLength(), group::checkCurrent) { name, length, tag ->
                    checkStrongTag(tag)
                    add(name, length, tag.encodeToByteArray())
                }
            }
        }
    }

    override fun prepareCleanup() {
        prepareUpdate()
        requestGroup().checkDelete()
    }

    override fun deleteObject(name: String, identity: ByteArray) {
        checkLockboxObject(name)
        val tag = identity.decodeToString()
        checkStrongTag(tag)
        prepareUpdate()
        with(requestGroup()) {
            checkDelete()
            when (deleteIf(name, tag)) {
                200, 204 -> Unit
                404, 412 -> throw LockboxException(LockboxException.CONFLICT)
                else -> throw LockboxException(LockboxException.UNAVAILABLE)
            }
        }
    }

    private inner class Requests(private val epoch: Long) {
        fun checkCurrent() = synchronized(this@WebDavLockboxStore) { checkActive(epoch) }

        fun <T> request(name: String, bytes: ByteArray? = null, expected: String? = null,
            prepare: Request.Builder.() -> Unit = {}, read: (Response) -> T): T {
            val call = synchronized(this@WebDavLockboxStore) {
                checkActive(epoch)
                val request = Request.Builder().url(folder.newBuilder().addPathSegment(name).build())
                    .header("Accept-Encoding", "identity")
                    .header("Cache-Control", "no-cache, no-store, no-transform")
                authorization?.let { request.header("Authorization", it) }
                if (bytes != null) {
                    if (expected == null) request.header("If-None-Match", "*") else request.header("If-Match", expected)
                    request.put(object : RequestBody() {
                        override fun isOneShot() = true
                        override fun contentType() = "application/octet-stream".toMediaType()
                        override fun contentLength() = bytes.size.toLong()
                        override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
                    })
                }
                client.newCall(request.apply(prepare).build()).also { calls.add(it) }
            }
            val handle = OperationControl.current?.onCancelIo(call::cancel)
            try {
                return call.execute().use { response ->
                    try {
                        val result = read(response)
                        synchronized(this@WebDavLockboxStore) { checkActive(epoch) }
                        result
                    } catch (error: Throwable) {
                        call.cancel()
                        throw error
                    }
                }
            } catch (error: WebDavCertificateException) {
                throw error
            } catch (error: CancellationException) {
                throw error
            } catch (error: LockboxException) {
                throw error
            } catch (_: Exception) {
                throw LockboxException(LockboxException.UNAVAILABLE)
            } finally {
                handle?.close()
                synchronized(this@WebDavLockboxStore) { calls.remove(call) }
            }
        }

        fun requireAbsent(name: String) = request(name) {
            when (it.code) {
                404 -> Unit
                200 -> throw LockboxException(LockboxException.CONFLICT)
                else -> throw LockboxException(LockboxException.UNAVAILABLE)
            }
        }

        // Both negative tests use identical bytes on the reserved probe, never a live object.
        fun checkConditions() {
            if (checked) return
            val actual = request(PROBE) {
                if (it.code == 404) null else it.verify(PROBE_BYTES, null)
            } ?: putVerified(PROBE, null, PROBE_BYTES)
            val wrong = if (actual == "\"0\"") "\"1\"" else "\"0\""
            for (condition in listOf(null, wrong)) {
                request(PROBE, PROBE_BYTES, condition) {
                    if (it.code != 412) throw LockboxException(LockboxException.READ_ONLY)
                }
            }
            request(PROBE) { it.verify(PROBE_BYTES, actual) }
            checked = true
        }

        fun checkDelete() {
            if (deleteChecked) return
            checkConditions()
            val actual = request(PROBE) { it.verify(PROBE_BYTES, null) }
            val wrong = if (actual == "\"0\"") "\"1\"" else "\"0\""
            if (deleteIf(PROBE, wrong) != 412) throw LockboxException(LockboxException.READ_ONLY)
            request(PROBE) { it.verify(PROBE_BYTES, actual) }
            deleteChecked = true
        }

        fun deleteIf(name: String, tag: String) = request(name, prepare = {
            header("If-Match", tag)
            method("DELETE", object : RequestBody() {
                override fun isOneShot() = true
                override fun contentType() = null
                override fun contentLength() = 0L
                override fun writeTo(sink: BufferedSink) = Unit
            })
        }) {
            if (it.code == 200) it.bounded(64 * 1024)
            it.code
        }

        fun putVerified(name: String, expected: String?, bytes: ByteArray): String {
            var uncertain = name == LOCKBOX_HEAD
            try {
                val written = request(name, bytes, expected) {
                    when (it.code) {
                        409, 412, 423 -> {
                            uncertain = false
                            throw LockboxException(LockboxException.CONFLICT)
                        }
                        401, 403, 405 -> {
                            uncertain = false
                            throw LockboxException(if (it.code == 401) LockboxException.UNAVAILABLE else LockboxException.READ_ONLY)
                        }
                    }
                    val accepted = if (expected == null) it.code == 201 else it.code == 200 || it.code == 204
                    if (!accepted) throw LockboxException(LockboxException.UNAVAILABLE)
                    if (it.header("ETag") == null) null else it.strongTag()
                }
                return request(name) { it.verify(bytes, written) }
            } catch (error: Exception) {
                if (uncertain) throw LockboxException(LockboxException.COMMIT_UNCERTAIN)
                throw error
            }
        }
    }

    private fun Response.bounded(limit: Int): ByteArray {
        if (code == 404) throw LockboxException(LockboxException.NOT_FOUND)
        if (code != 200 || header("Content-Range") != null || headers("Content-Encoding").any { !it.equals("identity", true) })
            throw LockboxException(LockboxException.UNAVAILABLE)
        val maximum = minOf(limit, LOCKBOX_RECORD_LIMIT).toLong()
        val body = body ?: throw LockboxException(LockboxException.CORRUPT)
        if (maximum < 0 || body.contentLength() > maximum) throw LockboxException(LockboxException.CORRUPT)
        val result = Buffer()
        val source = body.source()
        while (result.size <= maximum) {
            if (source.read(result, minOf(16_384L, maximum + 1 - result.size)) < 0) {
                if (body.contentLength() >= 0 && result.size != body.contentLength()) throw LockboxException(LockboxException.CORRUPT)
                return result.readByteArray()
            }
        }
        throw LockboxException(LockboxException.CORRUPT)
    }

    private fun Response.verify(bytes: ByteArray, written: String?): String {
        val tag = strongTag()
        if ((written != null && written != tag) || !bounded(bytes.size).contentEquals(bytes))
            throw LockboxException(LockboxException.CORRUPT)
        return tag
    }

    private fun Response.strongTag() = headers("ETag").singleOrNull()?.also(::checkStrongTag)
        ?: throw LockboxException(LockboxException.READ_ONLY)

    private fun checkStrongTag(value: String) {
        if (value.length !in 2..MAX_ETAG_BYTES || value.first() != '"' || value.last() != '"' ||
            (1 until value.lastIndex).any { value[it].code !in 33..126 || value[it] == '"' })
            throw LockboxException(LockboxException.READ_ONLY)
    }

    private companion object {
        // A server can reuse an apparently strong ETag for different content.
        // Bind the local revision to the ciphertext too. Only the ETag goes on the wire.
        const val DIGEST_BYTES = 32
        const val MAX_ETAG_BYTES = 4096
        fun revision(bytes: ByteArray, tag: String) =
            MessageDigest.getInstance("SHA-256").digest(bytes) + tag.encodeToByteArray()

        const val PROPERTIES = """<propfind xmlns="DAV:"><prop><resourcetype/><getcontentlength/><getetag/></prop></propfind>"""
        const val PROBE = ".llb-conditions"
        val PROBE_BYTES = "LunaLockbox conditional PUT check\n".encodeToByteArray()
    }
}
