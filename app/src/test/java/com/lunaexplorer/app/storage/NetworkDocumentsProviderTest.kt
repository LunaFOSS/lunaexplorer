package com.lunaexplorer.app.storage

import android.content.pm.ProviderInfo
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.system.ErrnoException
import com.lunaexplorer.app.AppGraph
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.ServedFolder
import com.lunaexplorer.app.model.TemporaryCopyMode
import com.lunaexplorer.app.storage.b2.B2Account
import com.lunaexplorer.app.storage.b2.B2ListingCache
import com.lunaexplorer.app.storage.b2.B2StorageProvider
import com.lunaexplorer.app.storage.b2.FakeB2Connector
import com.lunaexplorer.app.storage.smb.FakeSmbConnector
import com.lunaexplorer.app.storage.smb.SmbAccount
import com.lunaexplorer.app.storage.smb.SmbStorageProvider
import com.lunaexplorer.app.storage.transfer.FakeTransferConnector
import com.lunaexplorer.app.storage.transfer.TransferAccount
import com.lunaexplorer.app.storage.transfer.TransferProtocol
import com.lunaexplorer.app.storage.webdav.WebDavAccount
import com.lunaexplorer.app.storage.webdav.WebDavStorageProvider
import com.lunaexplorer.app.storage.webdav.scope
import com.lunaexplorer.app.ui.RobolectricBrowserRuntime
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageProvider
import java.io.FileNotFoundException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ContentProviderController
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class, shadows = [CapturedStreamProxy::class])
class NetworkDocumentsProviderTest {
    private val runtime = RobolectricBrowserRuntime()
    private val app get() = RuntimeEnvironment.getApplication() as LunaApplication
    private val graph get() = app.graph
    private val authority get() = LunaDocumentsProvider.authority(app)
    private val account = SmbAccount(id = "nas", name = "House", host = "nas.local", username = "user")
    private val backend = FakeSmbConnector()
    private val smb = SmbStorageProvider({ graph.smbAccounts }, { if (graph.vault.open) it else null }, backend)
    private val base = NodeRef("smb", "nas:media:public")
    private val share = ServedFolder("House/media/public", "Movies", remote = base)
    private lateinit var controller: ContentProviderController<LunaDocumentsProvider>
    private val provider get() = controller.get()

    private fun publish(vararg folders: ServedFolder, connection: SmbAccount = account, enabled: Boolean = true) {
        val original = BrowserState(smbAccounts = listOf(account))
        val pinned = folders.map {
            it.copy(networkIdentity = requireNotNull(NetworkDocumentRoot.resolve(original, requireNotNull(it.remote))).identity)
        }
        val state = BrowserState(smbAccounts = listOf(connection), vaultLocked = true,
            preferences = Preferences(documentsProvider = enabled, servedFolders = pinned))
        runBlocking { graph.database.saveSession(state) }
        LunaDocumentsProvider.rootsChanged(app)
    }

    @Before fun start() {
        runtime.prepare(app)
        graph.providers.register(smb)
        with(backend.share) {
            mkdir("public")
            createFile("public/film.mp4")
            write("public/film.mp4").use { it.write("original".encodeToByteArray()) }
            mkdir("private")
            createFile("private/unshared.txt")
        }
        publish(share)
        controller = Robolectric.buildContentProvider(LunaDocumentsProvider::class.java).create(ProviderInfo().apply {
            authority = LunaDocumentsProvider.authority(app)
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        })
    }

    @After fun stop() {
        ShadowBinder.reset()
        if (graph.queue.execution.holdsLock(this)) graph.queue.execution.unlock(this)
        runtime.release()
        controller.shutdown()
        smb.disconnect(account.id)
        graph.providers.register(graph.smb)
        graph.database.close()
    }

    private data class Item(val id: String, val flags: Int)
    private fun roots() = provider.queryRoots(null).use { rows ->
        buildMap {
            while (rows.moveToNext()) {
                val title = rows.getString(rows.getColumnIndexOrThrow(Root.COLUMN_TITLE))
                put(title, Item(rows.getString(rows.getColumnIndexOrThrow(Root.COLUMN_DOCUMENT_ID)),
                    rows.getInt(rows.getColumnIndexOrThrow(Root.COLUMN_FLAGS))))
            }
        }
    }
    private fun children(id: String) = provider.queryChildDocuments(id, null, null as String?).use { rows ->
        assertNull(rows.extras.getString(DocumentsContract.EXTRA_ERROR))
        buildMap {
            while (rows.moveToNext()) {
                val title = rows.getString(rows.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME))
                put(title, Item(rows.getString(rows.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)),
                    rows.getInt(rows.getColumnIndexOrThrow(Document.COLUMN_FLAGS))))
            }
        }
    }

    @Test fun `enumeration is offline and protected shares stop serving even a connected reader on credential lock`() {
        val root = roots().getValue("Movies")
        assertEquals(0, root.flags and (Root.FLAG_LOCAL_ONLY or Root.FLAG_SUPPORTS_CREATE))
        assertEquals(Document.MIME_TYPE_DIR, provider.getDocumentType(root.id))
        provider.queryChildDocuments(root.id, null, null as String?).use {
            assertEquals(0, it.count)
            assertTrue(it.extras.getString(DocumentsContract.EXTRA_ERROR).orEmpty().contains("Unlock"))
        }
        assertEquals(0, backend.connections)
        graph.vault.open(false)
        val file = children(root.id).getValue("film.mp4")
        assertEquals(0, file.flags)
        assertEquals(1, backend.connections)
        val manager = Shadow.extract<CapturedStreamProxy>(app.getSystemService(StorageManager::class.java))
        ShadowBinder.setCallingPid(Process.myPid() + 1)
        provider.openDocument(file.id, "r", null).use {
            val proxy = requireNotNull(manager.callback)
            try {
                val slice = ByteArray(4)
                assertEquals(4, proxy.onRead(3, 4, slice))
                assertEquals("gina", slice.decodeToString())
                graph.vault.close()
                assertThrows(ErrnoException::class.java) { proxy.onRead(0, 4, slice) }
                assertThrows(FileNotFoundException::class.java) { provider.openDocument(file.id, "r", null) }
                graph.vault.open(false)
                assertThrows(ErrnoException::class.java) { proxy.onRead(0, 4, slice) }
            } finally { proxy.onRelease() }
        }
    }

    @Test fun `a read-only nested share grants no mutation through its own tree or forged siblings`() {
        val outer = ServedFolder("House/media", "Everything", NodeRef("smb", "nas:media:"), readOnly = false)
        publish(outer, share)
        graph.vault.open(false)
        val roots = roots()
        val parent = roots.getValue("Everything")
        val readOnly = roots.getValue("Movies")
        val file = children(readOnly.id).getValue("film.mp4")
        val otherId = children(children(parent.id).getValue("public").id).getValue("film.mp4").id
        assertTrue(provider.isChildDocument(readOnly.id, file.id))
        assertFalse(provider.isChildDocument(readOnly.id, otherId))
        assertThrows(UnsupportedOperationException::class.java) { provider.openDocument(file.id, "rwt", null) }
        assertThrows(UnsupportedOperationException::class.java) { provider.createDocument(readOnly.id, "text/plain", "bad") }
        assertThrows(UnsupportedOperationException::class.java) { provider.deleteDocument(file.id) }
        assertThrows(UnsupportedOperationException::class.java) { provider.renameDocument(file.id, "bad") }
        val outside = LunaDocumentsProvider.idOf(NodeRef("smb", "nas:media:private/unshared.txt"))
        val forged = file.id.substringBefore(":smb:") + ":" + outside
        for (id in listOf(outside, forged)) {
            assertFalse(provider.isChildDocument(readOnly.id, id))
            assertThrows(FileNotFoundException::class.java) { provider.openDocument(id, "r", null) }
        }
        publish(outer)
        assertThrows(FileNotFoundException::class.java) { provider.openDocument(file.id, "r", null) }
        publish(outer, connection = account.copy(host = "replacement.local"))
        assertTrue(roots().isEmpty())
        assertThrows(FileNotFoundException::class.java) { provider.queryDocument(otherId, null) }
        publish(outer, enabled = false)
        assertTrue(roots().isEmpty())
    }

    @Test fun `changing access during a slow SMB lookup stops a pending delete`() {
        publish(share.copy(readOnly = false))
        graph.vault.open(false)
        val file = children(roots().getValue("Movies").id).getValue("film.mp4")
        graph.providers.register(object : StorageProvider by smb, DocumentStat {
            override suspend fun documentStat(ref: NodeRef) = smb.documentStat(ref).also { publish(share) }
        })
        LunaDocumentsProvider.rootsChanged(app)
        assertThrows(FileNotFoundException::class.java) { provider.deleteDocument(file.id) }
        assertNotNull(backend.share.stat("public/film.mp4"))
    }

    @Test fun `FTP SFTP B2 and WebDAV roots list offline and read only their own documents`() {
        val ftp = FakeTransferConnector().apply { put("test.txt", "ftp") }
        val sftp = FakeTransferConnector().apply { put("test.txt", "sftp") }
        val b2 = FakeB2Connector().apply { backend.put("media", "test.txt", "b2") }
        val dav = WebDavAccount(id = "dav", url = "https://storage.example/files/")
        val state = BrowserState(
            transferAccounts = listOf(
                TransferAccount(id = "anon", host = "ftp.example", protocol = TransferProtocol.FTP, anonymous = true),
                TransferAccount(id = "ssh", host = "ssh.example", hostKeyFingerprint = "saved"),
            ),
            b2Accounts = listOf(B2Account(id = "cloud", name = "Cloud", keyId = "identifier")),
            webDavAccounts = listOf(dav),
        )
        val refs = listOf(NodeRef("ftp", "anon:"), NodeRef("sftp", "ssh:"), NodeRef("b2", "cloud:media:"),
            NodeRef("webdav", "dav:${dav.scope()}:"))
        val folders = refs.map { ref ->
            ServedFolder("Files", ref.provider, ref, readOnly = false,
                networkIdentity = requireNotNull(NetworkDocumentRoot.resolve(state, ref)).identity)
        }
        var davCalls = 0
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            davCalls++
            val request = chain.request()
            fun item(path: String, properties: String) =
                "<D:response><D:href>/files/$path</D:href><D:propstat><D:prop>$properties</D:prop>" +
                    "<D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
            val directory = item("", "<D:resourcetype><D:collection/></D:resourcetype>")
            val file = item("test.txt", "<D:resourcetype/><D:getcontentlength>6</D:getcontentlength>")
            val entries = when {
                request.header("Depth") == "1" -> directory + file
                request.url.encodedPath.endsWith("test.txt") -> file
                else -> directory
            }
            val get = request.method == "GET"
            val body = if (get) "webdav" else "<D:multistatus xmlns:D=\"DAV:\">$entries</D:multistatus>"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (get) 200 else 207)
                .message("DAV").body(body.toResponseBody()).build()
        }.build()
        val testGraph = AppGraph(app, PathProbe.OF_FILESYSTEM, b2Connector = b2, ftpConnector = ftp, sftpConnector = sftp)
        try {
            testGraph.providers.register(WebDavStorageProvider({ testGraph.webDavAccounts }, { null }, transport))
            runBlocking {
                testGraph.database.saveSession(state.copy(preferences = Preferences(documentsProvider = true, servedFolders = folders)))
            }
            LunaDocumentsProvider.graphOverride = { testGraph }
            LunaDocumentsProvider.rootsChanged(app)
            val published = roots()
            assertEquals(refs.map { it.provider }.toSet(), published.keys)
            assertEquals(0, ftp.sessionsOpened.get() + sftp.sessionsOpened.get() + b2.keysSeen.size + davCalls)
            testGraph.vault.open(false)
            for ((name, root) in published) {
                assertEquals(0, root.flags and Root.FLAG_LOCAL_ONLY)
                assertEquals(name != "webdav", root.flags and Root.FLAG_SUPPORTS_CREATE != 0)
                val file = children(root.id).getValue("test.txt")
                assertEquals(listOf(root), published.values.filter { provider.isChildDocument(it.id, file.id) })
                val descriptor = provider.openDocument(file.id, "r", null)
                awaitPipeBytes(descriptor, name.length)
                assertEquals(name, ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes().decodeToString() })
                if (name == "webdav") {
                    assertEquals(0, file.flags)
                    assertThrows(UnsupportedOperationException::class.java) { provider.openDocument(file.id, "w", null) }
                }
            }
        } finally {
            LunaDocumentsProvider.graphOverride = null
            testGraph.ftp.disconnect("anon")
            testGraph.sftp.disconnect("ssh")
            testGraph.b2.disconnect("cloud")
            testGraph.vault.close()
            testGraph.database.close()
        }
    }

    private fun waitForStatus(status: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (graph.database.queue.value.singleOrNull()?.status != status) {
            val row = graph.database.queue.value.singleOrNull()
            check(System.nanoTime() < deadline) { "Expected $status but found ${row?.status}: ${row?.detail}" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    @Test fun `unavailable working copies prevent empty remote files without blocking directory operations`() {
        publish(share.copy(readOnly = false))
        graph.vault.open(false)
        for (mode in listOf(TemporaryCopyMode.BLOCK, TemporaryCopyMode.ASK)) {
            graph.temporaryCopies.update(mode)
            val root = roots().getValue("Movies")
            assertEquals(0, root.flags and Root.FLAG_SUPPORTS_CREATE)
            provider.queryDocument(root.id, null).use { row ->
                assertTrue(row.moveToFirst())
                assertEquals(0, row.getInt(row.getColumnIndexOrThrow(Document.COLUMN_FLAGS)) and Document.FLAG_DIR_SUPPORTS_CREATE)
            }
            val existing = children(root.id).getValue("film.mp4")
            assertEquals(0, existing.flags and Document.FLAG_SUPPORTS_WRITE)
            assertTrue(existing.flags and Document.FLAG_SUPPORTS_RENAME != 0)
            assertTrue(existing.flags and Document.FLAG_SUPPORTS_DELETE != 0)
            assertThrows(UnsupportedOperationException::class.java) { provider.createDocument(root.id, "text/plain", "failed.txt") }
            assertNull(backend.share.stat("public/failed.txt"))
            val folder = provider.createDocument(root.id, Document.MIME_TYPE_DIR, "folder")
            provider.deleteDocument(folder)
        }
    }

    private fun <T> answer(allow: Boolean, action: () -> T): T = runBlocking {
        val result = async(Dispatchers.IO) { action() }
        val question = withTimeout(5000) { graph.temporaryCopies.prompt.filterNotNull().first() }
        graph.temporaryCopies.respond(question, allow)
        result.await()
    }

    @Test fun `a save as approval precedes creation and covers only the first edit of that document`() {
        publish(share.copy(readOnly = false))
        graph.vault.open(false)
        graph.temporaryCopies.update(TemporaryCopyMode.ASK)
        graph.temporaryCopies.attach(this)
        val root = roots().getValue("Movies")
        assertTrue(root.flags and Root.FLAG_SUPPORTS_CREATE != 0)
        assertThrows(UnsupportedOperationException::class.java) {
            answer(false) { provider.createDocument(root.id, "text/plain", "declined.txt") }
        }
        assertNull(backend.share.stat("public/declined.txt"))
        val id = answer(true) { provider.createDocument(root.id, "text/plain", "save.txt") }
        graph.temporaryCopies.detach(this)
        provider.queryDocument(id, null).use { row ->
            assertTrue(row.moveToFirst())
            assertTrue(row.getInt(row.getColumnIndexOrThrow(Document.COLUMN_FLAGS)) and Document.FLAG_SUPPORTS_WRITE != 0)
        }
        val listing = children(root.id)
        val existing = listing.getValue("film.mp4")
        assertThrows(UnsupportedOperationException::class.java) { provider.openDocument(existing.id, "w", null) }
        assertThrows(UnsupportedOperationException::class.java) { provider.openDocument(listing.getValue("save.txt").id, "w", null) }
        ParcelFileDescriptor.AutoCloseOutputStream(provider.openDocument(id, "w", null)).use {
            it.write("hello".encodeToByteArray())
        }
        waitForStatus("SUCCEEDED")
        assertThrows(UnsupportedOperationException::class.java) { provider.openDocument(id, "w", null) }
        assertEquals(5L, backend.share.stat("public/save.txt")?.size)
    }

    @Test fun `switching to Block invalidates an unused save as approval`() {
        publish(share.copy(readOnly = false))
        graph.vault.open(false)
        graph.temporaryCopies.update(TemporaryCopyMode.ASK)
        graph.temporaryCopies.attach(this)
        val root = roots().getValue("Movies")
        val id = answer(true) { provider.createDocument(root.id, "text/plain", "save.txt") }
        graph.temporaryCopies.update(TemporaryCopyMode.BLOCK)
        graph.temporaryCopies.detach(this)
        assertThrows(UnsupportedOperationException::class.java) { provider.openDocument(id, "w", null) }
    }

    @Test fun `approved B2 document upload can finish after the editor leaves Luna`() {
        val connector = FakeB2Connector().apply { backend.put("media", "test.txt", "before") }
        val cloud = B2Account(id = "cloud", name = "Cloud", keyId = "key-id", bucket = "media")
        val state = BrowserState(b2Accounts = listOf(cloud))
        val base = NodeRef("b2", "cloud:media:")
        val folder = ServedFolder("Files", "Cloud", base, readOnly = false,
            networkIdentity = requireNotNull(NetworkDocumentRoot.resolve(state, base)).identity)
        val b2 = B2StorageProvider({ listOf(cloud) }, { it.copy(applicationKey = "test") }, connector,
            B2ListingCache(app.cacheDir.resolve("test-b2-listings")), app.cacheDir.resolve("test-b2-upload"),
            beforeCopy = graph.temporaryCopies::requireCopy)
        graph.providers.register(b2)
        try {
            runBlocking {
                graph.database.saveSession(state.copy(preferences = Preferences(documentsProvider = true,
                    servedFolders = listOf(folder), temporaryCopies = TemporaryCopyMode.ASK)))
            }
            LunaDocumentsProvider.rootsChanged(app)
            graph.vault.open(false)
            graph.temporaryCopies.update(TemporaryCopyMode.ASK)
            graph.temporaryCopies.attach(this)
            val file = children(roots().getValue("Cloud").id).getValue("test.txt")
            val descriptor = answer(true) { provider.openDocument(file.id, "w", null) }
            graph.temporaryCopies.detach(this)
            ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { it.write("after".encodeToByteArray()) }
            waitForStatus("SUCCEEDED")
            assertEquals("after", connector.backend.text("media", "test.txt"))
            assertThrows(UnsupportedOperationException::class.java) { provider.openDocument(file.id, "w", null) }
        } finally {
            b2.disconnect(cloud.id)
            graph.providers.register(graph.b2)
        }
    }

    @Test fun `Android can create edit retrieve rename and delete an SMB file through the published folder`() {
        publish(share.copy(readOnly = false))
        graph.vault.open(false)
        val parent = roots().getValue("Movies")
        assertTrue(parent.flags and Root.FLAG_SUPPORTS_CREATE != 0)
        val id = provider.createDocument(parent.id, "text/plain", "new.txt")
        val child = children(parent.id).getValue("new.txt")
        assertEquals(id, child.id)
        assertTrue(child.flags and Document.FLAG_SUPPORTS_WRITE != 0)
        ParcelFileDescriptor.AutoCloseOutputStream(provider.openDocument(id, "wt", null)).use {
            it.write("hello".encodeToByteArray())
        }
        waitForStatus("SUCCEEDED")
        val renamed = requireNotNull(provider.renameDocument(id, "saved.txt"))
        val descriptor = provider.openDocument(renamed, "r", null)
        awaitPipeBytes(descriptor, 5)
        assertEquals("hello", ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes().decodeToString() })
        assertThrows(UnsupportedOperationException::class.java) { provider.deleteDocument(parent.id) }
        provider.deleteDocument(renamed)
        assertNull(backend.share.stat("public/saved.txt"))
    }

    @Test fun `revoking a folder while its editor save is queued prevents publication`() {
        publish(share.copy(readOnly = false))
        graph.vault.open(false)
        val file = children(roots().getValue("Movies").id).getValue("film.mp4")
        assertTrue(graph.queue.execution.tryLock(this))
        ParcelFileDescriptor.AutoCloseOutputStream(provider.openDocument(file.id, "w", null)).use {
            it.write("edited".encodeToByteArray())
        }
        waitForStatus("QUEUED")
        publish(share)
        graph.queue.execution.unlock(this)
        waitForStatus("FAILED")
        assertEquals(8L, backend.share.stat("public/film.mp4")?.size)
    }
}
