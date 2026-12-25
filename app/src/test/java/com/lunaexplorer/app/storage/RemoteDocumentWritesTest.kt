package com.lunaexplorer.app.storage

import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.storage.smb.FakeSmbConnector
import com.lunaexplorer.app.storage.smb.SmbAccount
import com.lunaexplorer.app.storage.smb.SmbStorageProvider
import com.lunaexplorer.app.ui.RobolectricBrowserRuntime
import com.lunaexplorer.core.OperationRequest
import java.io.FileNotFoundException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class RemoteDocumentWritesTest {
    private val runtime = RobolectricBrowserRuntime()
    private val app get() = RuntimeEnvironment.getApplication() as LunaApplication
    private val graph get() = app.graph
    private val account = SmbAccount(name = "Server", host = "nas", share = "media")
    private val server = FakeSmbConnector()
    private val remote = SmbStorageProvider({ listOf(account) }, { it }, server)
    private val name = "remote file.txt"
    private val file get() = runBlocking { requireNotNull(remote.child(remote.roots().single().ref, name)) }
    @Volatile private var writable = true

    @Before fun start() {
        runtime.prepare(app)
        graph.providers.register(remote)
        // Hold the worker so the test can inspect the queued edit and race it against an outside change.
        assertTrue(graph.queue.execution.tryLock(this))
        server.share.createFile(name)
        server.share.write(name).use { it.write("original".encodeToByteArray()) }
    }

    @After fun stop() {
        if (graph.queue.execution.holdsLock(this)) graph.queue.execution.unlock(this)
        runtime.release()
        remote.disconnect(account.id)
        graph.providers.register(graph.smb)
        graph.database.close()
    }

    private fun open(mode: String) = runBlocking {
        RemoteDocumentWrites.open(app, graph, file, mode, "selected-share", Handler(Looper.getMainLooper())) {
            if (!writable) throw FileNotFoundException("Access revoked")
        }
    }

    private fun contents(): String {
        val entry = file
        return runBlocking { remote.openRead(entry.ref).use { it.readBytes().decodeToString() } }
    }

    private fun awaitSave() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (graph.database.queue.value.none { it.status == "QUEUED" || it.status == "FAILED" }) {
            check(System.nanoTime() < deadline) { "The save did not finish staging" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    private fun publish(verified: Boolean = false): Boolean {
        awaitSave()
        return runBlocking {
            val request: OperationRequest = requireNotNull(graph.database.claimNext())
            assertEquals("selected-share", request.documentRootId)
            assertEquals(file.ref, request.expectedReplacement?.ref)
            assertEquals(verified, request.verify)
            assertEquals(verified, request.expectedSources.single().sha256 != null)
            val result = graph.engine.run(request)
            graph.database.finish(request.id, if (result.successful) "SUCCEEDED" else "FAILED", "done")
            graph.queue.discardFinishedInputs()
            result.successful
        }
    }

    @Test fun `a seekable edit of an SMB file remains private until close and verified publication`() {
        runBlocking { graph.database.saveSession(BrowserState(preferences = Preferences(verifyTransfers = true))) }
        ParcelFileDescriptor.AutoCloseOutputStream(open("rw")).use { out ->
            out.channel.position(3)
            out.write("XYZ".encodeToByteArray())
            assertEquals("original", contents())
            assertTrue(graph.database.queue.value.isEmpty())
            assertFalse(app.cacheDir.listFiles().orEmpty().any { it.name.startsWith("document-") })
        }
        assertTrue(publish(verified = true))
        assertEquals("oriXYZal", contents())
    }

    @Test fun `append preserves old bytes and write-only saves truncate the previous contents`() {
        for ((mode, expected) in listOf("wa" to "original!", "w" to "!", "wt" to "ab", "rwt" to "x")) {
            val value = if (mode == "wa") "!" else expected
            ParcelFileDescriptor.AutoCloseOutputStream(open(mode)).use { it.write(value.encodeToByteArray()) }
            assertTrue(publish())
            assertEquals(expected, contents())
        }
    }

    @Test fun `a change after the client opens the document cannot be overwritten on close`() {
        ParcelFileDescriptor.AutoCloseOutputStream(open("wt")).use { out ->
            out.write("edited".encodeToByteArray())
            val modified = requireNotNull(file.modified)
            server.share.write(name).use { it.write("replaced".encodeToByteArray()) }
            server.share.setModified(name, modified)
        }
        assertFalse(publish())
        assertEquals("replaced", contents())
    }

    @Test fun `switching the root to read only refuses new edits and reports a failed open edit`() {
        ParcelFileDescriptor.AutoCloseOutputStream(open("w")).use { out ->
            out.write("edited".encodeToByteArray())
            writable = false
        }
        awaitSave()
        assertEquals("FAILED", graph.database.queue.value.single().status)
        assertEquals("original", contents())
        assertThrows(FileNotFoundException::class.java) { open("rw") }
    }
}
