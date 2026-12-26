package com.lunaexplorer.app.storage

import android.app.Application
import com.lunaexplorer.app.storage.webdav.WebDavAccount
import com.lunaexplorer.app.storage.webdav.WebDavLogin
import com.lunaexplorer.app.storage.webdav.WebDavStorageProvider
import com.lunaexplorer.app.storage.webdav.folder
import com.lunaexplorer.app.storage.webdav.scope
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationControl
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageKind
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.StorageProviderContract
import java.io.IOException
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
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WebDavStorageProviderTest : StorageProviderContract() {
    private var account = WebDavAccount(name = "Nextcloud", url = "https://dav.example/remote.php/dav/files/user/")
    private var login: WebDavLogin? = null
    private val server = DavServer(account)
    private val knownPaths = mutableMapOf<NodeRef, List<String>>()
    override val writable = false
    override val provider: StorageProvider = WebDavStorageProvider({ listOf(account) }, { login }, server.transport)

    override suspend fun freshRoot(): NodeRef = provider.roots().single().ref.also { knownPaths[it] = emptyList() }
    override suspend fun seedFolder(parent: NodeRef, name: String): NodeRef = seed(parent, name, null)
    override suspend fun seedFile(parent: NodeRef, name: String, text: String): NodeRef = seed(parent, name, text)

    private suspend fun seed(parent: NodeRef, name: String, text: String?): NodeRef {
        val path = knownPaths.getValue(parent) + name
        server.data[path] = text
        return requireNotNull(provider.child(parent, name)).ref.also { knownPaths[it] = path }
    }

    @Test fun `discovering configured roots does not contact the server`() = runBlocking {
        assertTrue(provider.roots().single().readOnly)
        assertTrue(server.requests.isEmpty())
    }

    @Test fun `downloads overlap and cancelling before headers also stops pending metadata without affecting another job`() = runBlocking {
        val root = freshRoot()
        val stopping = seedFile(root, "stopping", "cancel")
        val sibling = seedFile(root, "sibling", "also cancel")
        val active = seedFile(root, "active", "continue")
        val storage = requireNotNull(provider.concurrency(stopping))
        assertEquals("dav.example", storage.endpoint)
        assertEquals(StorageKind.NETWORK, storage.kind)
        assertEquals(listOf("stopping"), storage.path)
        assertTrue(storage.read)
        assertFalse(storage.write || storage.delete)
        val started = CountDownLatch(3)
        server.beforeReply = { call ->
            if (call.request().url.pathSegments.last() != "active") {
                started.countDown()
                for (i in 0..1000) {
                    if (call.isCanceled()) break
                    Thread.sleep(5)
                }
                throw IOException("Interrupted")
            }
        }
        val operation = OperationControl()
        val calls = listOf(
            async(Dispatchers.IO + operation) { runCatching { provider.openRead(stopping).close() }.exceptionOrNull() },
            async(Dispatchers.IO + operation) { runCatching { provider.openRead(sibling).close() }.exceptionOrNull() },
            async(Dispatchers.IO + operation) { runCatching { provider.stat(stopping) }.exceptionOrNull() },
        )
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals("continue", provider.openRead(active).use { it.readBytes().decodeToString() })
        } finally { operation.cancel() }
        for (pending in calls) assertTrue(pending.await() is CancellationException)
        val count = server.requests.size
        withContext(operation) {
            assertTrue(runCatching { provider.openRead(stopping).close() }.exceptionOrNull() is CancellationException)
        }
        assertEquals(count, server.requests.size)
    }

    @Test fun `download remains cancellable after headers until its stream closes`() = runBlocking {
        val item = seedFile(freshRoot(), "item", "data")
        val calls = CopyOnWriteArrayList<Call>()
        server.beforeReply = { calls += it }
        val control = OperationControl()
        withContext(control) {
            provider.openRead(item).use { assertEquals(4, it.readBytes().size) }
            provider.openRead(item).use { stream ->
                control.cancel()
                withTimeout(5_000) { while (!calls.last().isCanceled()) delay(5) }
                assertFalse(calls.first().isCanceled())
                assertTrue(calls.last().isCanceled())
                assertThrows(CancellationException::class.java) { stream.read() }
            }
            Unit
        }
        assertEquals(4, provider.openRead(item).use { it.readBytes().size })
    }

    @Test fun `encoded names use the real DAV path and foreign hrefs stay out of a listing`() = runBlocking {
        val root = freshRoot()
        val folder = seedFolder(root, "Work #1")
        val name = "Résumé & 100%.txt"
        val ref = seedFile(folder, name, "document")
        server.extraListing = server.response("https://other.example/remote.php/dav/files/user/Work%20%231/foreign.txt", "foreign")
        assertEquals(listOf(name), provider.list(folder).toList().flatten().map { it.name })
        assertEquals("document", provider.openRead(ref).use { it.readBytes().decodeToString() })
        assertEquals("GET", server.requests.last().method)
        assertEquals(listOf("Work #1", name), server.requests.last().url.pathSegments.takeLast(2))
        assertTrue(server.requests.all { it.url.host == "dav.example" })
    }

    @Test fun `same resource trailing slash is accepted for folder stat`() = runBlocking {
        val parent = freshRoot()
        server.addSlash = true
        val folder = seedFolder(parent, "project")
        assertEquals(listOf("/project", "/project/"), server.requests.map { it.url.encodedPath.removePrefix(server.base.encodedPath.dropLast(1)) })
        assertTrue(provider.stat(folder).directory)
    }

    @Test fun `an arbitrary redirect cannot send the account password elsewhere`() = runBlocking {
        account = account.copy(username = "user")
        login = WebDavLogin(account.scope(), "application password")
        server.redirect = "https://other.example/steal"
        expect(StorageError.IO) { provider.list(freshRoot()).toList() }
        assertEquals(1, server.requests.size)
        assertEquals(Credentials.basic("user", "application password", Charsets.UTF_8),
            server.requests.single().header("Authorization"))
        assertEquals("dav.example", server.requests.single().url.host)
    }

    @Test fun `changed accounts cannot reuse a saved password or old node reference`() = runBlocking {
        account = account.copy(username = "user")
        login = WebDavLogin(account.scope(), "application password")
        val old = freshRoot()
        account = account.copy(url = "https://other.example/remote.php/dav/files/user/")
        assertNull(provider.concurrency(old))
        expect(StorageError.NOT_FOUND) { provider.stat(old) }
        expect(StorageError.AUTH) { provider.stat(freshRoot()) }
        assertTrue(server.requests.isEmpty())
    }

    private class DavServer(account: WebDavAccount) {
        val base = requireNotNull(account.folder())
        private val prefix = base.pathSegments.dropLast(1)
        val data = linkedMapOf<List<String>, String?>(emptyList<String>() to null)
        val requests = CopyOnWriteArrayList<Request>()
        var beforeReply: (Call) -> Unit = {}
        var redirect: String? = null
        var addSlash = false
        var extraListing = ""
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            beforeReply(chain.call())
            val parts = request.url.pathSegments.dropLastWhile(String::isEmpty).drop(prefix.size)
            val payload = data[parts]
            val location = redirect ?: if (addSlash && payload == null && !request.url.encodedPath.endsWith('/'))
                request.url.encodedPath + "/" else null
            if (location != null) reply(request, 301, "", location)
            else if (parts !in data) reply(request, 404, "")
            else when (request.method) {
                "GET" -> reply(request, 200, requireNotNull(payload))
                "PROPFIND" -> {
                    val children = if (request.header("Depth") == "1") data.entries.filter {
                        it.key.size == parts.size + 1 && it.key.dropLast(1) == parts
                    }.joinToString("") { response(href(it.key, it.value), it.value) } + extraListing else ""
                    reply(request, 207, "<D:multistatus xmlns:D=\"DAV:\">${response(href(parts, payload), payload)}$children</D:multistatus>")
                }
                else -> reply(request, 405, "")
            }
        }.build()

        private fun href(parts: List<String>, content: String?): String = base.newBuilder().apply {
            parts.forEach(::addPathSegment)
            if (parts.isNotEmpty() && content == null) addPathSegment("")
        }.build().encodedPath

        fun response(href: String, content: String?): String {
            val escaped = href.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            val properties = if (content == null) "<D:resourcetype><D:collection/></D:resourcetype>"
                else "<D:resourcetype/><D:getcontentlength>${content.toByteArray().size}</D:getcontentlength>"
            return "<D:response><D:href>$escaped</D:href><D:propstat><D:prop>$properties</D:prop>" +
                "<D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
        }

        private fun reply(request: Request, code: Int, body: String, location: String? = null): Response =
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("DAV")
                .body(body.toResponseBody()).apply { if (location != null) header("Location", location) }.build()
    }
}
