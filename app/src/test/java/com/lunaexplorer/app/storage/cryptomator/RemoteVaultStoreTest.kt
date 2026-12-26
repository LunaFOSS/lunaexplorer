package com.lunaexplorer.app.storage.cryptomator

import com.lunaexplorer.app.storage.FileVaults
import com.lunaexplorer.core.*
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RemoteVaultStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val folder = "https://dav.example/remote.php/dav/files/me/a%20vault".toHttpUrl()
    private val requests = CopyOnWriteArrayList<Request>()

    private fun transport(handle: (Request) -> Response) = OkHttpClient.Builder().addInterceptor { chain ->
        requests += chain.request()
        handle(chain.request())
    }.build()
    private fun reply(request: Request, code: Int, text: String = "", vararg headers: Pair<String, String>) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Vault test")
            .body(text.toResponseBody(null)).apply { headers.forEach { (name, value) -> header(name, value) } }.build()
    private fun dav(handle: (Request) -> Response) = WebDavVaultStore(folder, "me", "pass+word", temporary.root, transport(handle))
    private fun s3(handle: (Request) -> Response) =
        S3VaultStore("https://objects.example:9443".toHttpUrl(), "us-east-1", "archive", "vault +",
            "EXAMPLE", "example-secret", "session", temporary.root, transport(handle)) { Instant.parse("2013-05-24T00:00:00Z") }

    private fun davEntry(href: String, directory: Boolean, size: Int = 35, etag: String = "\"v1\"") = """<D:response><D:href>$href</D:href>
        <D:propstat><D:prop><D:resourcetype>${if (directory) "<D:collection/>" else ""}</D:resourcetype>
        <D:getcontentlength>$size</D:getcontentlength><D:getetag>$etag</D:getetag></D:prop>
        <D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"""
    private fun multistatus(vararg items: String) = """<D:multistatus xmlns:D="DAV:">${items.joinToString("")}</D:multistatus>"""

    @Test fun `testing a WebDAV login reads the vault configuration without publishing a root`() = runBlocking {
        val registry = ProviderRegistry(emptyList())
        val volumes = FileVaults(registry, { false }, {}, { 0L })
        serveWebDavVault(WebDavTlsIdentity()).use { server ->
            val connection = RemoteVaultConnection.WebDav(server.url, "reader", "server-secret")
            val certificate = assertThrows(WebDavCertificateException::class.java) {
                connection.openStore(temporary.root).use { it.stat(VAULT_FILE) }
            }.certificate
            val approved = RemoteVaultConnection.WebDav(server.url, "reader", "server-secret", certificate)
            val checked = volumes.testRemote(approved, temporary.root, "interop".encodeToByteArray())
            assertTrue(registry.all.isEmpty())
            assertTrue(volumes.unlocked.value.isEmpty())
            val root = volumes.openRemote(approved, temporary.root, "interop".encodeToByteArray(), create = false).root
            try { assertArrayEquals(volumes.passwordConfig(root.ref.provider), checked) }
            finally { volumes.lock() }
        }
    }

    @Test fun `an open vault uses the newly verified WebDAV password and certificate for subsequent listings`() = runBlocking {
        val registry = ProviderRegistry(emptyList())
        val volumes = FileVaults(registry, { false }, {}, { 0L })
        suspend fun open(server: WebDavTlsServer, password: String): FileVaults.Opened {
            val connection = RemoteVaultConnection.WebDav(server.url, "reader", password)
            val certificate = assertThrows(WebDavCertificateException::class.java) {
                connection.openStore(temporary.root).use { it.stat(VAULT_FILE) }
            }.certificate
            return volumes.openRemote(RemoteVaultConnection.WebDav(server.url, "reader", password, certificate),
                temporary.root, "interop".encodeToByteArray(), create = false, verifyExisting = true)
        }
        try {
            val (root, port) = serveWebDavVault(WebDavTlsIdentity()).use { server -> open(server, "server-secret").root to server.port }
            serveWebDavVault(WebDavTlsIdentity(), port, "changed").use { server ->
                assertEquals(root, open(server, "changed").root)
                server.requests.clear()
                val listing = registry.provider(root.ref).list(root.ref, complete = true).toList().flatten()
                assertTrue(listing.any { it.name == "Folder" })
                assertTrue(server.requests.isNotEmpty())
                assertTrue(server.requests.all { it.second == Credentials.basic("reader", "changed") })
            }
        } finally { volumes.lock() }
    }

    @Test fun `literal and escaped spaces identify the same WebDAV vault including trailing spaces`() {
        val prefix = "https://dav.example/dav/"
        val typed = RemoteVaultConnection.WebDav(prefix + " my Vault%20 1 ", "", "")
        val escaped = RemoteVaultConnection.WebDav(prefix + "%20my%20Vault%20%201%20", "", "")
        assertEquals(" my Vault  1 ", typed.folder.pathSegments.last())
        assertEquals(escaped.folder, typed.folder)
        assertEquals(escaped.locationId, typed.locationId)
        for (url in listOf(" $prefix", "https://da v.example/path", prefix + "Vault 1/../else", prefix + "Vault 1%2Felse")) {
            assertThrows(IllegalArgumentException::class.java) { RemoteVaultConnection.WebDav(url, "", "") }
        }
    }

    @Test fun `revoking DAV still discards all pending uploads when a response close is cancelled`() {
        val store = dav { request ->
            val bytes = object : okio.ForwardingSource(Buffer().writeByte(1)) {
                override fun close() { throw CancellationException() }
            }.buffer()
            reply(request, 200).newBuilder().body(object : okhttp3.ResponseBody() {
                override fun contentType() = null
                override fun contentLength() = 1L
                override fun source() = bytes
            }).build()
        }
        store.read("reader")
        val pending = List(2) { store.write("writer$it", false) }
        assertThrows(CancellationException::class.java) { store.close() }
        pending.forEach { output -> assertThrows(IOException::class.java) { output.write(1) } }
        assertEquals(listOf("GET"), requests.map { it.method })
    }

    @Test fun `cancelling a DAV upload aborts only its own call and releases its lock`() = runBlocking {
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            when (request.method) {
                "LOCK" -> reply(request, 200, "", "Lock-Token" to "<urn:test:token>")
                "PROPFIND" -> reply(request, 404)
                "PUT" -> {
                    started.countDown()
                    if (request.url.pathSegments.last() == "stopping") {
                        val start = System.nanoTime()
                        while (!chain.call().isCanceled()) {
                            check(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10))
                            Thread.sleep(5)
                        }
                        throw IOException("cancelled")
                    }
                    check(release.await(10, TimeUnit.SECONDS))
                    assertFalse(chain.call().isCanceled())
                    reply(request, 201)
                }
                "UNLOCK" -> reply(request, 204)
                else -> error(request.method)
            }
        }.build()
        WebDavVaultStore(folder, "", "", temporary.root, transport).use { store ->
            val stopping = OperationControl()
            val first = async(Dispatchers.IO + stopping) {
                store.write("first/stopping", false).use { it.write(1) }
            }
            val second = async(Dispatchers.IO + OperationControl()) {
                store.write("second/active", false).use { it.write(2) }
            }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                stopping.cancel()
                try {
                    first.await()
                    throw AssertionError("Upload did not stop")
                } catch (_: CancellationException) {
                    assertTrue(first.isCancelled)
                }
                assertEquals(1, requests.count { it.method == "UNLOCK" })
                assertFalse(second.isCompleted)
            } finally { release.countDown() }
            second.await()
            assertEquals(2, requests.count { it.method == "UNLOCK" })
            assertEquals(2, requests.count { it.method == "PUT" })
            assertTrue(temporary.root.list().orEmpty().isEmpty())
        }
    }

    @Test fun `DAV sibling uploads or deletes share a lock and finish before a competing MOVE`() = runBlocking {
        for (method in listOf("PUT", "DELETE")) {
            requests.clear()
            val started = CountDownLatch(2)
            val release = CountDownLatch(1)
            dav { request ->
                when (request.method) {
                    "LOCK" -> reply(request, 200, "", "Lock-Token" to "<urn:test:token>")
                    "PROPFIND" -> if (method == "PUT") reply(request, 404) else
                        reply(request, 207, multistatus(davEntry(request.url.encodedPath, false)))
                    method -> {
                        assertEquals("<$folder/parent/> (<urn:test:token>)", request.header("If"))
                        started.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        reply(request, if (method == "PUT") 201 else 204)
                    }
                    "UNLOCK" -> reply(request, 204)
                    "MOVE" -> reply(request, 201)
                    else -> error(request.method)
                }
            }.use { store ->
                store.DeletionLocks().use { locks ->
                    withContext(OperationControl()) {
                        val tasks = (0..1).map { index -> async(Dispatchers.IO) {
                            val path = "parent/file$index"
                            if (method == "PUT") store.write(path, false).use { it.write(index) }
                            else locks.withFileLock(path) { store.delete(path, false, "\"v1\"") }
                        } }
                        val move = try {
                            assertTrue(started.await(5, TimeUnit.SECONDS))
                            assertEquals(1, requests.count { it.method == "LOCK" })
                            assertFalse(requests.any { it.method == "UNLOCK" })
                            async(Dispatchers.IO) { store.move("parent/staged", "parent/published") }
                        } finally { release.countDown() }
                        tasks.forEach { it.await() }
                        move.await()
                    }
                }
                assertEquals(1, requests.count { it.method == "UNLOCK" })
                assertEquals(listOf("UNLOCK", "MOVE"), requests.takeLast(2).map { it.method })
            }
        }
    }

    @Test fun `parallel operation workers share the DAV lock across child cancellation scopes`() = runBlocking {
        val deleting = CountDownLatch(2)
        dav { request ->
            when (request.method) {
                "LOCK" -> reply(request, 200, "", "Lock-Token" to "<urn:test:token>")
                "PROPFIND" -> reply(request, 207, multistatus(davEntry(request.url.encodedPath, false)))
                "DELETE" -> {
                    deleting.countDown()
                    check(deleting.await(5, TimeUnit.SECONDS))
                    reply(request, 204)
                }
                "UNLOCK" -> reply(request, 204)
                else -> error(request.method)
            }
        }.use { store ->
            val memory = MemoryStorageProvider("provider")
            val files = List(2) { memory.file(memory.root, "file$it", "data") }
            store.DeletionLocks().use { locks ->
                val provider = object : StorageProvider by memory, CheckedDeletion {
                    override fun concurrency(ref: NodeRef) =
                        StorageConcurrency(id, StorageKind.VAULT, null, delete = true, server = store.server)
                    override suspend fun deleteChecked(entry: Entry) {
                        val path = "parent/${entry.name}"
                        locks.withFileLock(path) { store.delete(path, false, "\"v1\"") }
                    }
                }
                val registry = ProviderRegistry(listOf(provider))
                withContext(OperationControl(registry)) {
                    val result = OperationEngine(registry).run(OperationRequest(type = OperationType.DELETE, sources = files))
                    assertTrue(result.outcomes.toString(), result.successful)
                }
            }
            assertEquals(2, requests.count { it.method == "DELETE" })
            assertEquals(1, requests.count { it.method == "LOCK" })
            assertEquals(1, requests.count { it.method == "UNLOCK" })
        }
    }

    @Test fun `cancelling a DAV backup rename cannot interrupt the second half or start a new change`() = runBlocking {
        val control = OperationControl()
        dav { request ->
            assertEquals("MOVE", request.method)
            control.cancel()
            reply(request, 201)
        }.use { store ->
            withContext(control) {
                store.finishMutation {
                    store.move("old", "backup")
                    store.finishMutation { store.move("stage", "old") }
                }
                assertThrows(CancellationException::class.java) {
                    store.finishMutation { store.move("next", "backup2") }
                }
                assertEquals(2, requests.size)
            }
        }
    }

    @Test fun `DAV sibling deletes share bounded locks and release on failure without retrying`() {
        var deleted = 0
        dav { request ->
            when (request.method) {
                "LOCK" -> reply(request, 200, "", "Lock-Token" to "<urn:test:token>")
                "PROPFIND" -> reply(request, 207, multistatus(davEntry(request.url.encodedPath, false)))
                "DELETE" -> {
                    assertEquals("\"v1\"", request.header("If-Match"))
                    assertEquals("<${request.url.resolve("./")}> (<urn:test:token>)", request.header("If"))
                    reply(request, if (++deleted == 35) 423 else 204)
                }
                "UNLOCK" -> reply(request, 204)
                else -> error(request.method)
            }
        }.use { store ->
            val failure = assertThrows(StorageException::class.java) {
                store.DeletionLocks().use { locks ->
                    repeat(35) { index ->
                        val path = if (index < 33) "a/$index" else "ab/$index"
                        locks.withFileLock(path) { store.delete(path, false, "\"v1\"") }
                    }
                }
            }
            assertEquals(StorageError.CONFLICT, failure.reason)
        }
        assertEquals(35, deleted)
        assertEquals(35, requests.count { it.method == "PROPFIND" })
        assertEquals(3, requests.count { it.method == "LOCK" })
        assertEquals(3, requests.count { it.method == "UNLOCK" })
        assertEquals("UNLOCK", requests.last().method)
    }

    @Test fun `DAV short server timeouts prevent sibling lock reuse`() {
        dav { request ->
            when (request.method) {
                "LOCK" -> reply(request, 200, "", "Lock-Token" to "<urn:test:token>", "Timeout" to "Second-1")
                "PROPFIND" -> reply(request, 207, multistatus(davEntry(request.url.encodedPath, false)))
                "DELETE", "UNLOCK" -> reply(request, 204)
                else -> error(request.method)
            }
        }.use { store ->
            store.DeletionLocks().use { locks ->
                for (path in listOf("a/f1", "a/f2")) {
                    locks.withFileLock(path) { store.delete(path, false, "\"v1\"") }
                }
            }
        }
        assertEquals(2, requests.count { it.method == "LOCK" })
        assertEquals(2, requests.count { it.method == "UNLOCK" })
    }

    @Test fun `DAV cannot remove a different sized upload when the server supplies only weak etags`() {
        var locked = false
        dav { request ->
            when (request.method) {
                "LOCK" -> {
                    locked = true
                    reply(request, 200, "", "Lock-Token" to "<urn:test:token>")
                }
                "PROPFIND" -> reply(request, 207,
                    multistatus(davEntry(request.url.encodedPath, false, if (locked) 97 else 94, "W/\"same\"")))
                "UNLOCK" -> reply(request, 204)
                else -> error(request.method)
            }
        }.use { store ->
            val error = assertThrows(StorageException::class.java) { store.delete("entry.c9r", false) }
            assertEquals(StorageFailureDetail.Delete.CHANGED, error.detail)
            locked = false
            requests.clear()
            val node = CryptomatorNode("private", "entry.c9r", null, 94, 0, null)
            store.DeletionLocks().use { locks ->
                val failed = assertThrows(StorageException::class.java) {
                    locks.withFileLock(node.path) { store.deleteFile(node) }
                }
                assertEquals(StorageFailureDetail.Delete.CHANGED, failed.detail)
            }
            assertEquals(listOf("LOCK", "PROPFIND", "UNLOCK"), requests.map { it.method })
        }
    }

    @Test fun `a versioned DAV delete checks the version under the lock with one property request`() {
        val path = folder.encodedPath + "/entry.c9r"
        dav { request ->
            when (request.method) {
                "LOCK" -> reply(request, 200, "", "Lock-Token" to "<urn:test:token>")
                "PROPFIND" -> reply(request, 207, multistatus(davEntry(path, false)))
                "DELETE", "UNLOCK" -> reply(request, 204)
                else -> error(request.method)
            }
        }.use { it.delete("entry.c9r", false, "\"v1\"") }
        assertEquals(listOf("LOCK", "PROPFIND", "DELETE", "UNLOCK"), requests.map { it.method })
    }
    @Test fun `DAV retains a file replaced under the parent lock and records only a safe reason`() {
        dav { request ->
            when (request.method) {
                "LOCK" -> reply(request, 200, "", "Lock-Token" to "<urn:test:token>")
                "PROPFIND" -> reply(request, 207, multistatus(davEntry(request.url.encodedPath, false, etag = "\"new\"")))
                "UNLOCK" -> reply(request, 204)
                else -> error(request.method)
            }
        }.use { store ->
            val error = assertThrows(StorageException::class.java) { store.delete("private.c9r", false, "\"old\"") }
            assertEquals(StorageError.CONFLICT, error.reason)
            assertEquals(StorageFailureDetail.Delete.CHANGED, error.detail)
            assertFalse("private" in error.message.orEmpty())
        }
        assertEquals(listOf("LOCK", "PROPFIND", "UNLOCK"), requests.map { it.method })
    }

    private fun bucketResult(contents: String, truncated: Boolean = false) = """<ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
        <EncodingType>url</EncodingType><IsTruncated>$truncated</IsTruncated>$contents</ListBucketResult>"""

    @Test fun `missing vault configuration identifies the GET without exposing other paths or the response`() {
        val privatePath = "d/private-object"
        dav { reply(it, 404, "private server details") }.use { store ->
            for (name in listOf(VAULT_FILE, KEY_FILE, privatePath)) {
                val error = assertThrows(StorageException::class.java) { store.read(name).close() }
                assertEquals(StorageError.NOT_FOUND, error.reason)
                assertEquals(StorageFailureDetail.Http(StorageHttpMethod.GET, 404),
                    error.storageFailureDetail)
                val message = error.message.orEmpty()
                assertTrue(message.contains("404"))
                if (name != privatePath) {
                    assertTrue(message.contains("GET"))
                    assertTrue(message.contains(name))
                }
                assertFalse(message.contains(folder.host))
                assertFalse(message.contains(privatePath))
                assertFalse(message.contains("private server details"))
            }
        }
    }

    @Test fun `DAV bounds names to direct children and never follows hrefs to other hosts`() {
        dav { request ->
            assertEquals("PROPFIND", request.method)
            assertEquals("1", request.header("Depth"))
            assertEquals("Basic bWU6cGFzcyt3b3Jk", request.header("Authorization"))
            val path = "/remote.php/dav/files/me/a%20vault/d/"
            reply(request, 207, multistatus(davEntry(path, true), davEntry(path + "A%3D.c9r", false),
                davEntry("https://other.example${path}steal", false), davEntry(path + "sub/hidden", false)))
        }.use { assertEquals(listOf(CipherEntry("A=.c9r", false, 35, null, "\"v1\"")), it.list("d")) }
        assertEquals(1, requests.size)
    }

    @Test fun `DAV abort and lock discard uploads and competing creates cannot replace an entry`() {
        val bytes = byteArrayOf(1, 4, 9)
        val parent = folder.newBuilder().addPathSegment("").build()
        val store = dav { request ->
            when (request.method) {
                "LOCK" -> {
                    assertEquals(parent, request.url)
                    assertEquals("infinity", request.header("Depth"))
                    reply(request, 200, "", "Lock-Token" to "<urn:test:token>")
                }
                "PROPFIND" -> if (request.url.pathSegments.last() == "new") reply(request, 404)
                    else reply(request, 207, multistatus(davEntry(request.url.encodedPath, false)))
                "PUT" -> {
                    assertEquals("new", request.url.pathSegments.last())
                    assertEquals("<$parent> (<urn:test:token>)", request.header("If"))
                    assertEquals("*", request.header("If-None-Match"))
                    val buffer = Buffer()
                    request.body!!.writeTo(buffer)
                    assertArrayEquals(bytes, buffer.readByteArray())
                    reply(request, 201)
                }
                "UNLOCK" -> reply(request, 204)
                else -> error(request.method)
            }
        }
        store.write("first", false).also { it.write(bytes); it.abort(); it.close() }
        val competing = store.write("second", false)
        competing.write(bytes)
        val failure = assertThrows(StorageException::class.java) { competing.close() }
        assertEquals(StorageError.CONFLICT, failure.reason)
        assertFalse(failure.toString().contains("credentials"))
        store.write("new", false).use { it.write(bytes) }
        val pending = store.write("third", true)
        pending.write(bytes)
        assertTrue(temporary.root.list().orEmpty().isEmpty())
        store.close()
        pending.close()
        assertEquals(listOf("LOCK", "PROPFIND", "UNLOCK", "LOCK", "PROPFIND", "PUT", "UNLOCK"), requests.map { it.method })
    }

    @Test fun `DAV protects a collection from new children while deleting it`() {
        val path = folder.encodedPath + "/wrapper/"
        dav { request ->
            when (request.method) {
                "PROPFIND" -> reply(request, 207, multistatus(davEntry(path, true)))
                "LOCK" -> {
                    assertEquals("infinity", request.header("Depth"))
                    assertEquals("*", request.header("If-Match"))
                    reply(request, 200, "", "Lock-Token" to "<urn:uuid:test>")
                }
                "UNLOCK" -> reply(request, 204)
                "DELETE" -> {
                    assertEquals("<$folder/> (<urn:uuid:test>)", request.header("If"))
                    reply(request, 204)
                }
                else -> error(request.method)
            }
        }.use { it.delete("wrapper", directory = true) }
        assertEquals(listOf("PROPFIND", "LOCK", "PROPFIND", "PROPFIND", "DELETE", "UNLOCK"), requests.map { it.method })
    }

    @Test fun `a stale DAV backup listing stops folder removal without deleting the directory marker`() {
        val content = "d/AA/content"
        val wrapper = "d/AA/parent/name.c9r"
        val parent = "$folder/d/AA/"
        dav { request ->
            val path = request.url.encodedPath
            when (request.method) {
                "LOCK" -> {
                    assertEquals(parent, request.url.toString())
                    reply(request, 200, "", "Lock-Token" to "<urn:uuid:test>")
                }
                "PROPFIND" -> {
                    val self = davEntry(path, !path.endsWith(".c9r"))
                    val result = if (request.header("Depth") == "1") {
                        multistatus(self, davEntry(path + "dirid.c9r", false))
                    } else multistatus(self)
                    reply(request, 207, result)
                }
                "UNLOCK" -> reply(request, 204)
                "DELETE" -> {
                    assertEquals("<$parent> (<urn:uuid:test>)", request.header("If"))
                    assertEquals("\"v1\"", request.header("If-Match"))
                    assertTrue(path.endsWith("/dirid.c9r"))
                    reply(request, 204)
                }
                else -> error(request.method)
            }
        }.use { store ->
            val failure = assertThrows(StorageException::class.java) {
                store.withDeletionLocks(wrapper, content) {
                    store.delete("$content/dirid.c9r", false, "\"v1\"")
                    store.delete(content, true)
                    store.delete("$wrapper/dir.c9r", false, "\"v1\"")
                }
            }
            assertEquals(StorageFailureDetail.Delete.NOT_EMPTY, failure.detail)
        }
        assertEquals(1, requests.count { it.method == "LOCK" })
        assertEquals(1, requests.count { it.method == "DELETE" })
        assertEquals("UNLOCK", requests.last().method)
    }

    @Test fun `DAV compares the version under lock when a server ignores HTTP preconditions`() {
        val path = folder.encodedPath + "/file"
        dav { request ->
            when (request.method) {
                "LOCK" -> {
                    assertEquals(folder.encodedPath + "/", request.url.encodedPath)
                    reply(request, 200, "", "Lock-Token" to "<urn:uuid:parent>")
                }
                "PROPFIND" -> reply(request, 207, multistatus(davEntry(path, false)))
                "PUT" -> {
                    assertEquals("<$folder/> (<urn:uuid:parent>)", request.header("If"))
                    assertEquals("\"v1\"", request.header("If-Match"))
                    reply(request, 204)
                }
                "UNLOCK" -> reply(request, 204)
                else -> error(request.method)
            }
        }.use { store ->
            assertThrows(StorageException::class.java) { store.write("file", true, "\"v0\"").close() }
            assertFalse(requests.any { it.method == "PUT" })
            store.write("file", true, "\"v1\"").use { it.write(1) }
            assertEquals(1, requests.count { it.method == "PUT" })
        }
    }

    @Test fun `DAV publishes a directory to a collection URL without replacing anything`() {
        dav { request ->
            assertEquals("MOVE", request.method)
            assertEquals("$folder/temp/", request.url.toString())
            assertEquals("$folder/final.c9r/", request.header("Destination"))
            assertEquals("F", request.header("Overwrite"))
            reply(request, 412)
        }.use { store ->
            val failure = assertThrows(StorageException::class.java) { store.move("temp", "final.c9r", directory = true) }
            assertEquals(StorageError.CONFLICT, failure.reason)
        }
        assertEquals(1, requests.size)
    }

    @Test fun `DAV replaces a freshly created file only while its complete original ciphertext still matches under lock`() {
        val path = folder.encodedPath + "/fresh.c9r"
        var contents = "old"
        var tag = "W/\"v1\""
        var locked = false
        dav { request ->
            when (request.method) {
                "LOCK" -> {
                    locked = true
                    reply(request, 200, "", "Lock-Token" to "<urn:uuid:parent>")
                }
                "PROPFIND" -> {
                    assertTrue(locked)
                    reply(request, 207, multistatus(davEntry(path, false, size = 3, etag = tag)))
                }
                "GET" -> { assertTrue(locked); reply(request, 200, contents, "ETag" to tag) }
                "PUT" -> {
                    assertTrue(locked)
                    assertEquals("<$folder/> (<urn:uuid:parent>)", request.header("If"))
                    reply(request, 204)
                }
                "UNLOCK" -> { locked = false; reply(request, 204) }
                else -> error(request.method)
            }
        }.use { store ->
            fun publish(version: String?) = store.writeCreated("fresh.c9r", version, "new".encodeToByteArray()).use { it.write(1) }
            fun conflict(version: String?) {
                assertEquals(StorageError.CONFLICT, assertThrows(StorageException::class.java) { publish(version) }.reason)
                assertFalse(locked)
            }
            conflict(null)
            contents = "new!"
            conflict(null)
            tag = "\"v1\""
            contents = "old"
            conflict(tag)
            contents = "new"
            conflict("\"v0\"")
            assertFalse(requests.any { it.method == "PUT" })
            publish(null)
            tag = "W/\"v1\""
            publish(null)
            assertEquals(2, requests.count { it.method == "PUT" })
        }
    }

    @Test fun `S3 cancellation retains control of live responses only until the stream closes`() = runBlocking {
        val calls = mutableListOf<okhttp3.Call>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls += chain.call()
            reply(chain.request(), 200, "data")
        }.build()
        S3VaultStore("https://objects.example".toHttpUrl(), "us-east-1", "archive", "", "id", "secret", "",
            temporary.root, client).use { store ->
            val control = OperationControl()
            withContext(control) {
                store.read("closed").use { assertEquals(4, it.readBytes().size) }
                store.read("live").use { body ->
                    control.cancel()
                    withTimeout(5_000) { while (!calls.last().isCanceled()) delay(5) }
                    assertFalse(calls.first().isCanceled())
                    assertTrue(calls.last().isCanceled())
                    assertThrows(CancellationException::class.java) { body.read() }
                    assertThrows(CancellationException::class.java) { store.read("unused") }
                }
            }
            store.read("unrelated").use { assertEquals(4, it.readBytes().size) }
            assertEquals(3, calls.size)
        }
    }

    @Test fun `S3 signs ranged reads with encoded keys ports and a session token`() {
        s3 { request ->
            assertEquals("/archive/vault%20%2B/A%3D.c9r", request.url.encodedPath)
            assertEquals("session", request.header("x-amz-security-token"))
            // Independent botocore S3SigV4Auth vector for the request above.
            assertEquals("AWS4-HMAC-SHA256 Credential=EXAMPLE/20130524/us-east-1/s3/aws4_request, " +
                "SignedHeaders=host;range;x-amz-content-sha256;x-amz-date;x-amz-security-token, " +
                "Signature=1719e254bc2b7e9e16ed6479fe9d6e10e8d019e0277f75f74e972f1868756779", request.header("Authorization"))
            reply(request, 206, "data", "Content-Range" to "bytes 16-19/50")
        }.use { store -> store.read("A=.c9r", 16, 4).use { assertEquals("data", it.readBytes().decodeToString()) } }
    }

    @Test fun `rotating S3 signing credentials preserves an outstanding response and signs new reads with the verified key`() {
        s3 { reply(it, 200, "original") }.use { active ->
            active.read("file").use { outstanding ->
                val updated = S3VaultStore("https://objects.example:9443".toHttpUrl(), "us-east-1", "archive", "vault +",
                    "EXAMPLE", "rotated-secret", "rotated-token", temporary.root, transport { reply(it, 200, "updated") }) {
                    Instant.parse("2013-05-24T00:00:00Z")
                }
                val signed = updated.use {
                    it.read("file").use { response -> response.readBytes() }
                    active.adoptVerifiedConnection(it)
                    requests.last().header("Authorization")
                }
                assertEquals("original", outstanding.readBytes().decodeToString())
                assertEquals("updated", active.read("file").use { it.readBytes().decodeToString() })
                assertEquals(signed, requests.last().header("Authorization"))
                assertEquals("rotated-token", requests.last().header("x-amz-security-token"))
            }
        }
    }

    @Test fun `S3 listings combine pages and ignore the folder marker`() {
        s3 { request ->
            assertEquals("vault +/", request.url.queryParameter("prefix"))
            when (request.url.queryParameter("continuation-token")) {
                null -> reply(request, 200, bucketResult("""<Contents><Key>vault%20%2B%2F</Key></Contents>
                    <CommonPrefixes><Prefix>vault%20%2B%2Fd%2F</Prefix></CommonPrefixes>
                    <NextContinuationToken>A+/=</NextContinuationToken>""", truncated = true))
                "A+/=" -> {
                    assertTrue(request.url.encodedQuery!!.startsWith("continuation-token=A%2B%2F%3D&"))
                    reply(request, 200, bucketResult("""<Contents><Key>vault%20%2B%2Fmasterkey.cryptomator</Key><Size>17</Size></Contents>"""))
                }
                else -> error("Unexpected continuation token")
            }
        }.use { assertEquals(listOf(CipherEntry("d", true, null, null), CipherEntry("masterkey.cryptomator", false, 17, null)), it.list("")) }
    }

    @Test fun `S3 conditional updates require the original ETag and refuse a conflicting prefix`() {
        var folderExists = false
        s3 { request ->
            when (request.method) {
                "PUT" -> {
                    assertEquals("\"v1\"", request.header("If-Match"))
                    assertTrue(request.header("Authorization")!!.contains("host;if-match;"))
                    reply(request, 200)
                }
                "GET" -> reply(request, 200, bucketResult(if (folderExists) """<Contents><Key>vault%20%2B%2Fa%2F</Key></Contents>""" else ""))
                else -> error(request.method)
            }
        }.use { store ->
            store.write("a", true, "\"v1\"").use { it.write(1) }
            folderExists = true
            val conflict = assertThrows(StorageException::class.java) { store.write("a", true, "\"v1\"").close() }
            assertEquals(StorageError.CONFLICT, conflict.reason)
            assertEquals(1, requests.count { it.method == "PUT" })
        }
    }

    @Test fun `S3 refuses a stale vault delete before sending a conditional request`() {
        s3 { request ->
            when (request.method) {
                "HEAD" -> reply(request, 200, "", "ETag" to "\"new\"")
                "GET" -> reply(request, 200, bucketResult(""))
                "DELETE" -> {
                    assertEquals("\"new\"", request.header("If-Match"))
                    reply(request, 204)
                }
                else -> error(request.method)
            }
        }.use { store ->
            val failure = assertThrows(StorageException::class.java) { store.delete("a", false, "\"old\"") }
            assertEquals(StorageFailureDetail.Delete.CHANGED, failure.detail)
            assertFalse(requests.any { it.method == "DELETE" })
            store.delete("a", false, "\"new\"")
        }
        assertEquals(1, requests.count { it.method == "DELETE" })
    }

    @Test fun `S3 deletes a moved object only after verifying the exclusive copy against its source`() {
        var corrupt = true
        var writes = 0
        var removals = 0
        s3 { request ->
            when {
                request.url.encodedQuery != null -> reply(request, 200, bucketResult(""))
                request.method == "HEAD" -> reply(request, 200, "", "ETag" to "\"old\"")
                request.method == "GET" && request.url.pathSegments.last() == "old" -> {
                    assertEquals("\"old\"", request.header("If-Match"))
                    reply(request, 200, "ciphertext", "ETag" to "\"old\"")
                }
                request.method == "PUT" -> {
                    assertEquals("*", request.header("If-None-Match"))
                    val buffer = Buffer()
                    request.body!!.writeTo(buffer)
                    assertEquals("ciphertext", buffer.readUtf8())
                    writes++
                    reply(request, 200, "", "ETag" to "\"new\"")
                }
                request.method == "GET" -> {
                    assertEquals("\"new\"", request.header("If-Match"))
                    reply(request, 200, if (corrupt) "wrong!" else "ciphertext", "ETag" to "\"new\"")
                }
                request.method == "DELETE" -> {
                    assertEquals("old", request.url.pathSegments.last())
                    assertEquals("\"old\"", request.header("If-Match"))
                    removals++
                    reply(request, 204)
                }
                else -> error(request.method)
            }
        }.use { store ->
            assertThrows(StorageException::class.java) { store.move("old", "corrupt") }
            assertEquals(0, removals)
            corrupt = false
            store.move("old", "new")
            assertEquals(1, removals)
            assertEquals(2, writes)
        }
    }

    @Test fun `a server ignoring If-Match cannot supply a replacement through a shared read`() {
        var tag: String? = null
        dav { request ->
            assertEquals("\"granted\"", request.header("If-Match"))
            val headers = mutableListOf("Content-Range" to "bytes 0-2/3")
            tag?.let { headers += "ETag" to it }
            reply(request, 206, "new", *headers.toTypedArray())
        }.use { store ->
            for (etag in listOf(null, "\"replacement\"")) {
                tag = etag
                val failure = assertThrows(StorageException::class.java) { store.read("key", 0, 3, "\"granted\"") }
                assertEquals(StorageError.CONFLICT, failure.reason)
            }
            tag = "\"granted\""
            store.read("key", 0, 3, "\"granted\"").use { assertEquals("new", it.readBytes().decodeToString()) }
        }
    }

    @Test fun `a whole image read rejects an unexpected ciphertext length`() {
        dav { reply(it, 200, "unexpected") }.use { store ->
            assertThrows(IOException::class.java) { store.readWhole("payload", 4, null) }
        }
    }

    @Test fun `a server ignoring Range cannot serve a budgeted read`() {
        dav { reply(it, 200, "unexpected") }.use { store ->
            assertThrows(IOException::class.java) { store.read("payload", 16, 4) }
        }
        assertEquals("bytes=16-19", requests.single().header("Range"))
    }
}
