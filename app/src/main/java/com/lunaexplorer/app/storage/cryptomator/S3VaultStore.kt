package com.lunaexplorer.app.storage.cryptomator

import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageFailureDetail.Delete
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.blackholeSink
import okio.buffer
import okio.source

internal class S3VaultStore(base: HttpUrl, region: String, bucket: String, prefix: String, accessKey: String,
    secretKey: String, sessionToken: String, stagingDirectory: File, transport: OkHttpClient = vaultHttpClient(),
    now: () -> Instant = Instant::now) : RemoteVaultStore(stagingDirectory, transport, S3Authorization(region, accessKey, secretKey, sessionToken, now)) {
    private val bucketUrl = base.newBuilder().addEncodedPathSegment(encodeS3(bucket)).build()
    private val folder = if (prefix.isEmpty() || prefix.endsWith('/')) prefix else "$prefix/"
    override val movable = true
    override val parallelFiles = true
    override val movableDirectories = false

    private fun key(path: String): String {
        pathParts(path)
        return folder + path
    }
    private fun objectUrl(key: String) = bucketUrl.newBuilder().apply {
        // addEncodedPathSegment coalesces empty segments; S3 treats each slash as part of the key.
        encodedPath(bucketUrl.encodedPath + "/" + key.split('/').joinToString("/", transform = ::encodeS3))
    }.build()
    override fun url(path: String) = objectUrl(key(path))
    override fun stat(path: String): CipherEntry? {
        if (path.isEmpty()) return CipherEntry("", true, null, null)
        val name = pathParts(path).last()
        request("HEAD", url(path), missing = true, accepted = setOf(200)).use {
            if (it.response.code == 200) {
                checkFilePath(path)
                return CipherEntry(name, false, it.response.header("Content-Length")?.toLongOrNull(),
                    it.response.header("Last-Modified")?.let(::httpTime), it.response.header("ETag")?.takeIf(::strongETag))
            }
        }
        return if (page(key(path) + "/", null, firstOnly = true).found) CipherEntry(name, true, null, null) else null
    }

    override fun checkFilePath(path: String) {
        if (page(key(path) + "/", null, firstOnly = true).found)
            throw StorageException(StorageError.CONFLICT, "An S3 folder occupies this name")
    }

    override fun list(path: String): List<CipherEntry> {
        val prefix = if (path.isEmpty()) folder else key(path) + "/"
        val entries = linkedMapOf<String, CipherEntry>()
        val seen = mutableSetOf<String>()
        var continuation: String? = null
        do {
            val page = page(prefix, continuation)
            for (entry in page.entries) {
                val previous = entries.put(entry.name, entry)
                if (previous != null && previous.directory != entry.directory) throw StorageException(StorageError.CONFLICT, "Ambiguous S3 vault entry")
            }
            continuation = page.next
            if (continuation != null && !seen.add(continuation)) throw IOException("Repeated S3 page")
        } while (continuation != null)
        return entries.values.toList()
    }

    private data class Page(val entries: List<CipherEntry>, val next: String?, val found: Boolean)
    private fun page(prefix: String, continuation: String?, firstOnly: Boolean = false): Page {
        val params = sortedMapOf("delimiter" to "/", "encoding-type" to "url", "list-type" to "2", "prefix" to prefix)
        if (continuation != null) params["continuation-token"] = continuation
        if (firstOnly) params["max-keys"] = "1"
        val target = bucketUrl.newBuilder().encodedQuery(params.entries.joinToString("&") { "${it.key}=${encodeS3(it.value)}" }).build()
        return request("GET", target, accepted = setOf(200)).use {
            val contents = mutableListOf<Pair<String, CipherEntry>>()
            var encoded = false
            var truncated: Boolean? = null
            var next: String? = null
            listingXml(it.response.body!!.byteStream(), "ListBucketResult", "http://s3.amazonaws.com/doc/2006-03-01/") { item ->
                when (item.name) {
                    "EncodingType" -> encoded = item.text == "url"
                    "IsTruncated" -> truncated = item.text.toBooleanStrictOrNull()
                    "NextContinuationToken" -> next = item.text.takeIf(String::isNotEmpty)
                    "CommonPrefixes" -> {
                        val key = item.child("Prefix")?.text ?: throw IOException("Invalid S3 listing")
                        contents += key to CipherEntry("", true, null, null)
                    }
                    "Contents" -> {
                        val key = item.child("Key")?.text ?: throw IOException("Invalid S3 listing")
                        val size = item.child("Size")?.text?.toLongOrNull()
                        val modified = try { item.child("LastModified")?.text?.let { stamp -> Instant.parse(stamp).toEpochMilli() } }
                            catch (_: DateTimeParseException) { null }
                        contents += key to CipherEntry("", false, size, modified, item.child("ETag")?.text?.takeIf(::strongETag))
                    }
                }
            }
            if (truncated == null || (truncated == true && next == null)) throw IOException("Incomplete S3 listing")
            val entries = contents.mapNotNull { (raw, entry) ->
                val full = if (!encoded) raw else try { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }
                    catch (_: IllegalArgumentException) { throw IOException("Invalid S3 object key") }
                if (!full.startsWith(prefix)) throw IOException("Invalid S3 listing prefix")
                val name = full.removePrefix(prefix).let { part -> if (entry.directory) part.removeSuffix("/") else part }
                if (name.isEmpty()) return@mapNotNull null
                if (!validSegment(name)) throw IOException("Invalid S3 object key")
                entry.copy(name = name)
            }
            Page(entries, next.takeIf { truncated == true }, contents.isNotEmpty())
        }
    }

    override fun mkdir(path: String) {
        require(path.isNotEmpty())
        if (stat(path) != null) throw StorageException(StorageError.CONFLICT, "Vault entry already exists")
        request("PUT", objectUrl(key(path) + "/"), mapOf("If-None-Match" to "*"), byteArrayOf().toRequestBody(null),
            accepted = setOf(200, 201, 204)).close()
        request("HEAD", url(path), missing = true, accepted = setOf(200)).use {
            if (it.response.code == 200) throw StorageException(StorageError.CONFLICT, "An S3 file also occupies this name")
        }
    }

    override fun listDeletionContents(path: String): List<CipherEntry> {
        // An empty implicit prefix may have no marker. Reject an exact-key file before touching the backup.
        request("HEAD", url(path), missing = true, accepted = setOf(200)).use {
            if (it.response.code == 200) deleteConflict(Delete.CHANGED)
        }
        return list(path)
    }

    override fun delete(path: String, directory: Boolean, expectedVersion: String?) {
        require(path.isNotEmpty())
        val entry = stat(path)
        if (entry == null && directory) return
        if (entry == null) throw StorageException(StorageError.NOT_FOUND, "Vault item unavailable")
        if (entry.directory != directory || expectedVersion != null && expectedVersion != entry.version)
            deleteConflict(Delete.CHANGED)
        if (directory && list(path).isNotEmpty()) deleteConflict(Delete.NOT_EMPTY)
        val target = if (directory) objectUrl(key(path) + "/") else url(path)
        val version = if (!directory) entry.version else request("HEAD", target, missing = true, accepted = setOf(200)).use {
            if (it.response.code == 404) return
            it.response.header("ETag")?.takeIf(::strongETag)
        }
        if (version == null) throw StorageException(StorageError.IO, "S3 object version unavailable")
        request("DELETE", target, mapOf("If-Match" to version), accepted = setOf(200, 204)).close()
        if (directory && list(path).isNotEmpty()) deleteConflict(Delete.NOT_EMPTY)
    }
    override fun move(from: String, to: String, directory: Boolean) {
        require(from.isNotEmpty() && to.isNotEmpty() && from != to)
        val original = stat(from) ?: throw StorageException(StorageError.NOT_FOUND, "Vault item unavailable")
        if (original.directory) throw StorageException(StorageError.UNSUPPORTED, "Cannot move an S3 prefix")
        val version = original.version ?: throw StorageException(StorageError.UNSUPPORTED, "S3 object version unavailable")
        checkFilePath(to)
        val digest = MessageDigest.getInstance("SHA-256")
        val destinationVersion = request("GET", url(from), mapOf("If-Match" to version), accepted = setOf(200)).use { originalRead ->
            if (originalRead.response.header("ETag") != version) throw StorageException(StorageError.CONFLICT, "S3 source changed")
            val content = originalRead.response.body!!
            if (content.contentLength() < 0) throw StorageException(StorageError.UNSUPPORTED, "S3 object size unavailable")
            val body = object : RequestBody() {
                override fun contentLength() = content.contentLength()
                override fun contentType() = content.contentType()
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) {
                    DigestInputStream(content.byteStream(), digest).source().use { source -> sink.writeAll(source) }
                }
            }
            request("PUT", url(to), mapOf("If-None-Match" to "*"), body, accepted = setOf(200, 201)).use { created ->
                created.response.header("ETag")?.takeIf(::strongETag)
            }
        } ?: throw StorageException(StorageError.IO, "S3 destination version unavailable. Original retained.")
        val verified = MessageDigest.getInstance("SHA-256")
        request("GET", url(to), mapOf("If-Match" to destinationVersion), accepted = setOf(200)).use {
            if (it.response.header("ETag") != destinationVersion) throw StorageException(StorageError.CONFLICT, "S3 destination changed")
            DigestInputStream(it.response.body!!.byteStream(), verified).source().use { source ->
                blackholeSink().buffer().use { sink -> sink.writeAll(source) }
            }
        }
        if (!MessageDigest.isEqual(digest.digest(), verified.digest()))
            throw StorageException(StorageError.IO, "S3 copy verification failed. Original retained.")
        checkFilePath(to)
        try { request("DELETE", url(from), mapOf("If-Match" to version), accepted = setOf(200, 204)).close() }
        catch (_: IOException) { throw StorageException(StorageError.IO, "S3 copy verified. Check both names.") }
    }
}

private class S3Authorization(private val region: String, accessKey: String, secretKey: String, sessionToken: String,
    private val now: () -> Instant) : VaultRequestAuthorization {
    private val id = accessKey.toByteArray()
    private val secret = "AWS4$secretKey".toByteArray()
    private val token = sessionToken.toByteArray()
    override fun clear() { id.fill(0); secret.fill(0); token.fill(0) }
    override fun authorize(builder: Request.Builder) {
        val req = builder.build()
        val date = STAMP.format(now())
        val day = date.take(8)
        val hash = if (req.body == null || req.body!!.contentLength() == 0L) EMPTY_HASH else "UNSIGNED-PAYLOAD"
        val url = req.url
        val host = if (url.host.contains(':')) "[${url.host}]" else url.host
        val fields = sortedMapOf("host" to (if (url.port == 443) host else "$host:${url.port}"),
            "x-amz-content-sha256" to hash, "x-amz-date" to date)
        if (token.isNotEmpty()) fields["x-amz-security-token"] = token.toString(Charsets.US_ASCII)
        for (name in listOf("range", "if-match", "if-none-match")) req.header(name)?.let { fields[name] = it }
        val signedHeaders = fields.keys.joinToString(";")
        val headers = fields.entries.joinToString("") { "${it.key}:${it.value}\n" }
        val uri = "/" + url.pathSegments.joinToString("/") { encodeS3(it) }
        val canonical = listOf(req.method, uri, url.encodedQuery.orEmpty(), headers, signedHeaders, hash).joinToString("\n")
        val scope = "$day/$region/s3/aws4_request"
        val stringToSign = "AWS4-HMAC-SHA256\n$date\n$scope\n${sha256(canonical)}"
        var signingKey = hmac(secret, day)
        try {
            for (part in listOf(region, "s3", "aws4_request")) {
                val next = hmac(signingKey, part)
                signingKey.fill(0)
                signingKey = next
            }
            val signature = hmac(signingKey, stringToSign)
            try {
                fields.filterKeys { it.startsWith("x-amz-") }.forEach { (name, value) -> builder.header(name, value) }
                builder.header("Authorization", "AWS4-HMAC-SHA256 Credential=${id.toString(Charsets.US_ASCII)}/$scope, SignedHeaders=$signedHeaders, Signature=${signature.hex()}")
            } finally { signature.fill(0) }
        } finally { signingKey.fill(0) }
    }

    private companion object {
        val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", java.util.Locale.ROOT).withZone(ZoneOffset.UTC)
        val EMPTY_HASH = sha256("")
        fun sha256(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).hex()
        fun hmac(key: ByteArray, s: String): ByteArray = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(key, "HmacSHA256"))
        }.doFinal(s.toByteArray())
    }
}

private fun encodeS3(value: String) = buildString {
    val hex = "0123456789ABCDEF"
    for (byte in value.toByteArray()) {
        val n = byte.toInt() and 255
        val c = n.toChar()
        if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-._~") append(c)
        else { append('%'); append(hex[n shr 4]); append(hex[n and 15]) }
    }
}
