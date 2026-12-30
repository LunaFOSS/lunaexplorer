package com.lunaexplorer.app.storage.lockbox

import com.lunaexplorer.app.storage.cryptomator.WebDavCertificate
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificateException
import com.lunaexplorer.app.storage.cryptomator.WebDavTlsServer
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class WebDavLockboxStoreTest {
    private val folder = "https://nas.example/path/a%20vault/".toHttpUrl()
    private val objectId = "a".repeat(64)
    private val head = "head.llb"
    private val probe = ".llb-conditions"
    private val old = "old".encodeToByteArray()
    private val next = "new".encodeToByteArray()
    private val requests = mutableListOf<Request>()
    private val files = mutableMapOf<String, ByteArray>()
    private fun store(writable: Boolean = true, serve: (Request) -> Response = ::server): WebDavLockboxStore {
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            serve(request)
        }.build()
        return WebDavLockboxStore(folder, "me", "secret", writable, null, transport)
    }

    private fun reply(request: Request, code: Int, bytes: ByteArray = byteArrayOf(), vararg etags: String): Response =
        Response.Builder().request(request).code(code).protocol(Protocol.HTTP_1_1).message("server-secret")
            .body(bytes.toResponseBody()).apply { etags.forEach { addHeader("ETag", it) } }.build()

    private val Request.file get() = url.pathSegments.last()
    private fun server(request: Request): Response {
        assertEquals("/path/a%20vault/" + request.file, request.url.encodedPath)
        assertEquals(Credentials.basic("me", "secret"), request.header("Authorization"))
        assertEquals("identity", request.header("Accept-Encoding"))
        assertTrue("no-store" in request.header("Cache-Control").orEmpty())
        val previous = files[request.file]
        val etag = "\"" + previous.contentHashCode() + "\""
        if (request.method == "GET") return if (previous == null) reply(request, 404) else reply(request, 200, previous, etag)
        assertEquals("PUT", request.method)
        if (request.header("If-None-Match") == "*") {
            if (previous != null) return reply(request, 412)
        } else if (request.header("If-Match") != etag || previous == null) return reply(request, 412)
        val buffer = Buffer()
        request.body!!.writeTo(buffer)
        files[request.file] = buffer.readByteArray()
        return reply(request, if (previous == null) 201 else 204)
    }

    private val inventory = """
        <?xml version="1.0" encoding="UTF-8"?>
        <D:multistatus xmlns:D="DAV:" xmlns="DAV:">
          <response>
            <href>/path/a%20vault/</href>
            <propstat><prop><D:resourcetype><collection/></D:resourcetype></prop>
            <status>HTTP/1.1 200 OK</status></propstat>
            <propstat><prop><getcontentlength/></prop><status>HTTP/1.1 404 Not Found</status></propstat>
          </response>
          <response>
            <href>https://nas.example/path/a%20vault/$objectId</href>
            <propstat><prop>
              <resourcetype/>
              <getetag>&quot;a&amp;b&#34;</getetag>
              <getcontentlength>104</getcontentlength>
            </prop><status>HTTP/2 200 OK</status></propstat>
          </response>
        </D:multistatus>
    """.trimIndent()

    @Test fun inventoryRequiresOneCompleteListingOfDirectChildrenAndNeverFollowsServerUrls() {
        fun list(xml: String, limit: Int = 256, status: Int = 207, header: String? = null): ByteArray =
            store(writable = false) { req ->
                assertEquals("PROPFIND", req.method)
                assertEquals("1", req.header("Depth"))
                assertEquals(folder, req.url)
                reply(req, status, xml.encodeToByteArray()).newBuilder().apply {
                    if (header != null) addHeader(header, "partial")
                }.build()
            }.use { it.listObjects(limit) }
        val expected = lockboxListing(256) { add(objectId, 104, "\"a&b\"".encodeToByteArray()) }
        assertArrayEquals(expected, list(inventory))
        for (name in listOf(probe, head, "unrelated")) assertEquals(0, list(inventory.replace(objectId, name)).size)
        for (bad in listOf("https://other.host/", "//nas.example/", "/path/a%20vault/../../", "/path/a%20vault/%2F",
            "/path/a%20vault2/", "/path/a%20vault/?", "/path/a%20vault/other/")) {
            assertThrows(IOException::class.java) { list(inventory.replace(folder.toString(), bad)) }
        }
        for (bad in listOf(
            inventory.replace("DAV:", "other:"),
            inventory.replace("UTF-8", "ISO-8859-1"),
            inventory.replace("1.0", "1.1"),
            inventory.substringBefore("</D:multistatus>"),
            inventory.replace("HTTP/2 200 OK", "HTTP/2 403 Denied"),
            inventory.replace("<getetag>", "<getetag>W/"),
            inventory.replace("104", "-104"),
            inventory.replace("<getetag>", "<getetag>\"other\"</getetag><getetag>"),
            inventory.replace("<resourcetype/>", "<resourcetype><collection/></resourcetype>"),
            inventory.replace("<response>", "<response xml:base=\"/other/\">"),
            inventory.replace("<D:multistatus", "<!DOCTYPE unsafe><D:multistatus"),
            inventory.replace("a&amp;b", "x".repeat(70_000)),
            inventory.replace(objectId, "$objectId/"),
            inventory.replace("</D:multistatus>", "<response>" + inventory.substringAfterLast("<response>")),
        )) assertThrows(IOException::class.java) { list(bad) }
        assertThrows(IOException::class.java) { list(inventory, limit = 2) }
        assertThrows(IOException::class.java) { list(inventory, status = 302) }
        assertThrows(IOException::class.java) { list(inventory, header = "Content-Range") }
        assertThrows(IOException::class.java) { list(inventory, header = "Content-Encoding") }
    }

    @Test fun cleanupRefusesServersIgnoringDeleteConditionsAndNeverSendsUnconditionalDeletion() {
        val tag = "\"current\"".encodeToByteArray()
        store(writable = false).use { disabled ->
            assertThrows(IOException::class.java) { disabled.prepareCleanup() }
            assertThrows(IOException::class.java) { disabled.deleteObject(objectId, tag) }
        }
        store().use { store ->
            for (bad in listOf("", "*", "W/\"old\"", "\"a\", \"b\"")) {
                assertThrows(IOException::class.java) { store.deleteObject(objectId, bad.encodeToByteArray()) }
            }
            assertThrows(IOException::class.java) { store.deleteObject(head, tag) }
        }
        assertTrue(requests.isEmpty())
        store { req ->
            if (req.method == "DELETE") reply(req, 204) else server(req)
        }.use { assertThrows(IOException::class.java) { it.deleteObject(objectId, tag) } }
        assertTrue(requests.all { it.file == probe })
        requests.clear()
        var status = 200
        store { req ->
            if (req.method != "DELETE") server(req)
            else if (req.file == probe) {
                assertNotNull(req.header("If-Match"))
                reply(req, 412)
            } else {
                assertEquals(objectId, req.file)
                assertEquals(tag.decodeToString(), req.header("If-Match"))
                reply(req, status)
            }
        }.use {
            it.prepareCleanup()
            it.deleteObject(objectId, tag)
            status = 204
            it.deleteObject(objectId, tag)
            for (failure in listOf(404, 412, 423, 503)) {
                status = failure
                val error = assertThrows(LockboxException::class.java) { it.deleteObject(objectId, tag) }
                if (failure == 412 || failure == 404) assertEquals(LockboxException.CONFLICT, error.code)
            }
        }
        assertEquals(1, requests.count { it.file == probe && it.method == "DELETE" })
        assertEquals(6, requests.count { it.file == objectId && it.method == "DELETE" })
    }

    @Test fun approvalMustPrecedeSendingCredentialsAndPinsTheExactCertificate() {
        fun open(server: WebDavTlsServer, certificate: WebDavCertificate? = null) =
            WebDavLockboxStore(server.url.toHttpUrl(), "me", "secret", false, certificate).use { it.head(100)[0] }

        val (port, approval) = WebDavTlsServer { exchange ->
            assertEquals("/vault/head.llb", exchange.requestURI.path)
            exchange.sendResponseHeaders(200, old.size.toLong())
            exchange.responseBody.write(old)
        }.use { server ->
            val challenge = assertThrows(WebDavCertificateException::class.java) { open(server) }.certificate
            assertTrue(server.requests.isEmpty())
            val saved = requireNotNull(WebDavCertificate.fromSaved(challenge.origin, challenge.base64Der))
            assertArrayEquals(old, open(server, saved))
            assertEquals(listOf("GET" to Credentials.basic("me", "secret")), server.requests)
            server.port to saved
        }
        WebDavTlsServer(port = port).use { server ->
            assertThrows(IOException::class.java) { open(server, approval) }
            assertTrue(server.requests.isEmpty())
        }
    }

    @Test fun readOnlyDoesNotProbeOrExposeARevision() {
        files[head] = old
        store(false).use { store ->
            assertTrue(store.head(32)[1].isEmpty())
            assertThrows(IOException::class.java) { store.prepareCreate() }
            assertThrows(IOException::class.java) { store.publish(null, next) }
            assertThrows(IOException::class.java) { store.create(objectId, next) }
        }
        assertEquals(listOf(head), requests.map { it.file })
    }

    @Test fun publicationVerifiesTheProbeImmutableObjectsAndHeadAndRejectsStaleEdits() {
        store().use { store ->
            store.prepareCreate()
            assertEquals(listOf(head), requests.map { it.file })
            val first = store.publish(null, old)
            assertArrayEquals(first, store.head(32)[1])
            store.create(objectId, next)
            assertArrayEquals(next, store.read(objectId, next.size))
            assertThrows(IOException::class.java) { store.create(objectId, old) }
            assertArrayEquals(next, files[objectId])
            val second = store.publish(first, next)
            assertFalse(first.contentEquals(second))
            val stale = assertThrows(LockboxException::class.java) { store.publish(first, old) }
            assertEquals(LockboxException.CONFLICT, stale.code)
            assertEquals(listOf("GET", "PUT", "GET", "PUT", "PUT", "GET"), requests.filter { it.file == probe }.map { it.method })
            assertEquals(2, requests.count { it.file == head && it.method == "PUT" })
            assertArrayEquals(next, files[head])
        }
    }

    @Test fun reusedStrongTagCannotOverwriteAChangedHead() {
        files[head] = old
        store { request ->
            val response = server(request)
            if (request.file == head && request.method == "GET")
                response.newBuilder().header("ETag", "\"fixed\"").build()
            else response
        }.use { store ->
            val revision = store.head(32)[1]
            val concurrent = "alt".encodeToByteArray()
            files[head] = concurrent
            val error = assertThrows(LockboxException::class.java) { store.publish(revision, next) }
            assertEquals(LockboxException.CONFLICT, error.code)
            assertTrue(requests.none { it.method == "PUT" })
            assertArrayEquals(concurrent, files[head])
        }
    }

    @Test fun aServerIgnoringEitherPreconditionNeverReceivesVaultWrites() {
        for (ignored in listOf("If-Match", "If-None-Match")) {
            files.clear()
            requests.clear()
            store { req ->
                if (req.file == probe && probe in files && req.header(ignored) != null) reply(req, 204)
                else server(req)
            }.use { store ->
                assertThrows(IOException::class.java) { store.publish(null, old) }
                assertTrue(requests.none { it.method == "PUT" && it.file != probe })
            }
        }
    }

    @Test fun ambiguousRevisionsAndOutOfNamespaceNamesFailClosed() {
        store().use { store ->
            for (name in listOf("../outside", ".llb-publish", probe, objectId.uppercase())) {
                assertThrows(IOException::class.java) { store.read(name, 32) }
                assertThrows(IOException::class.java) { store.create(name, old) }
            }
            assertThrows(IOException::class.java) { store.create(head, old) }
            for (rev in listOf("*", "W/\"0\"", "\"a\", \"b\"", "\"multi\nline\"", "")) {
                assertThrows(IOException::class.java) { store.publish(ByteArray(32) + rev.encodeToByteArray(), old) }
            }
            assertTrue(requests.isEmpty())
        }
        store { req -> reply(req, 200, old, "\"x\"", "\"y\"") }.use { store ->
            assertThrows(IOException::class.java) { store.head(32) }
            assertTrue(requests.none { it.method == "PUT" })
        }
    }

    @Test fun invalidBodiesFailAndServerMessagesAreRedacted() {
        for (bad in listOf("Content-Range" to "bytes 0-2/5", "Content-Encoding" to "gzip")) {
            store { req -> reply(req, 200, old).newBuilder().header(bad.first, bad.second).build() }.use {
                assertThrows(IOException::class.java) { it.read(objectId, 32) }
            }
        }
        store { req -> reply(req, 200, old) }.use {
            assertThrows(IOException::class.java) { it.read(objectId, 2) }
        }
        store { throw IOException("server-secret") }.use {
            val error = assertThrows(IOException::class.java) { it.head(32) }
            assertFalse(error.stackTraceToString().contains("server-secret"))
        }
    }

    @Test fun lostHeadResponseAndReadbackMismatchAreUncertainAndNeverRetried() {
        for (lostReply in listOf(true, false)) {
            requests.clear()
            files.clear()
            store { req ->
                val response = server(req)
                if (req.file == head && req.method == "PUT") {
                    if (lostReply) throw IOException("server-secret")
                    files[head] = old
                }
                response
            }.use { store ->
                val error = assertThrows(LockboxException::class.java) { store.publish(null, next) }
                assertEquals(LockboxException.COMMIT_UNCERTAIN, error.code)
                assertEquals(1, requests.count { it.method == "PUT" && it.file == head })
            }
        }
    }

    @Test fun cancellationInterruptsThePendingCallAndLockPreventsReopening() = runBlocking {
        val entered = CountDownLatch(1)
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            entered.countDown()
            val stop = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!chain.call().isCanceled() && System.nanoTime() < stop) Thread.sleep(5)
            throw IOException("private URL")
        }.build()
        val store = WebDavLockboxStore(folder, "", "", false, null, client)
        val pending = async(Dispatchers.IO) { assertThrows(IOException::class.java) { store.head(32) } }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        store.cancel()
        withTimeout(2000) { pending.await() }
        store.close()
        assertThrows(IOException::class.java) { store.head(32) }
        assertEquals(1, calls.get())
    }
}
