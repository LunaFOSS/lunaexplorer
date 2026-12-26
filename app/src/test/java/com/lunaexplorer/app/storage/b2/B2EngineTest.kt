package com.lunaexplorer.app.storage.b2

import com.lunaexplorer.core.ItemStatus
import com.lunaexplorer.core.MemoryStorageProvider
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationEngine
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.StorageProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
class B2EngineTest {
    @get:Rule val temporary = TemporaryFolder()

    private val backend = FakeB2Backend("media")
    private val account = B2Account(id = "cloud", name = "Cloud", keyId = "key-id", bucket = "media")
    private val b2 by lazy {
        B2StorageProvider({ listOf(account) }, { it.copy(applicationKey = "s") }, FakeB2Connector(backend),
            B2ListingCache(temporary.newFolder("listings")), temporary.newFolder("uploads"))
    }
    private val device = MemoryStorageProvider("device")
    private val bucket = NodeRef("b2", "cloud:media:")

    private fun engine(source: StorageProvider = device) = OperationEngine(ProviderRegistry(listOf(source, b2, b2.versionFiles)))

    private fun stored(): Map<String, Int> = backend.buckets.getValue("media").mapValues { it.value.size }.filterValues { it > 0 }

    @Test fun `an external replacement inside a B2 prefix survives rollback or move publication`() = runBlocking {
        for (type in listOf(OperationType.MOVE, OperationType.COPY)) {
            val name = type.name
            val folder = device.folder(device.root, name)
            val file = device.file(folder, "one", "data")
            var changed = false
            val result = engine().run(OperationRequest(type = type, sources = listOf(folder),
                destination = bucket, verify = false)) { event ->
                if (!changed && event is com.lunaexplorer.core.OperationEvent.Progress && event.currentName == name &&
                    event.bytesCopied == 4L) {
                    changed = true
                    backend.put("media", "$name/one", "edit")
                    if (type == OperationType.COPY) throw IOException("Stopping before publish")
                }
            }
            assertTrue(changed)
            assertFalse(result.successful)
            assertEquals("edit", backend.text("media", "$name/one"))
            assertEquals("data", device.text(file))
        }
    }

    @Test fun `same bucket copies use the pinned server version and preserve verification when requested`() = runBlocking {
        val source = NodeRef("b2", "cloud:media:original")
        backend.put("media", "original", "abc")
        val copy = OperationRequest(type = OperationType.COPY, sources = listOf(source), destination = bucket,
            name = "fast", verify = false)
        val result = engine().run(copy)
        assertTrue(result.outcomes.toString(), result.successful)
        assertEquals("abc", backend.text("media", "fast"))
        assertEquals(0L, backend.bytesDownloaded)
        assertTrue(engine().run(copy.copy(name = "checked", verify = true)).successful)
        assertEquals("abc", backend.text("media", "checked"))
        assertEquals(6L, backend.bytesDownloaded)
        assertEquals(mapOf("original" to 1, "fast" to 1, "checked" to 1), stored())
    }

    @Test fun `deleting nested B2 prefixes handles disappearing folders and both empty markers`() = runBlocking {
        backend.put("media", "tree/empty/", "")
        backend.put("media", "tree/empty/.bzEmpty", "")
        backend.put("media", "tree/nested/deep/file", "bytes")
        backend.put("media", "treehouse", "different")

        val result = engine().run(OperationRequest(type = OperationType.DELETE,
            sources = listOf(NodeRef("b2", "cloud:media:tree"))))

        assertTrue(result.outcomes.toString(), result.successful)
        assertEquals(mapOf("treehouse" to 1), stored())
        assertEquals(0L, backend.bytesDownloaded)
    }

    @Test fun `same bucket moves and renames stream both versions only on request`() = runBlocking {
        val target = NodeRef("b2", "cloud:media:target")
        backend.put("media", "target/.bzEmpty", "")
        for (verify in listOf(null, false, true)) {
            val name = "file-$verify"
            val data = "x".repeat(300_000)
            backend.put("media", name, data)
            val before = backend.bytesDownloaded
            val move = engine().run(OperationRequest(type = OperationType.MOVE, verify = verify,
                sources = listOf(NodeRef("b2", "cloud:media:$name")), destination = target))
            assertTrue(move.outcomes.toString(), move.successful)
            val expected = if (verify == true) data.length * 2L else 0L
            assertEquals(before + expected, backend.bytesDownloaded)

            val rename = engine().run(OperationRequest(type = OperationType.RENAME, verify = verify,
                sources = listOf(requireNotNull(move.outcomes.single().destination)), destination = target,
                name = "$name-new", keepVersions = true))
            assertTrue(rename.outcomes.toString(), rename.successful)
            assertEquals(before + expected * 2, backend.bytesDownloaded)
            assertEquals(data, backend.text("media", "target/$name-new"))
            assertEquals(listOf(true, false), backend.versionsOf("media", "target/$name").map { it.hidden })
        }
    }

    @Test fun `an older version downloads by id and restores as the newest version`() = runBlocking {
        backend.put("media", "report.txt", "first")
        backend.put("media", "report.txt", "second")
        val history = b2.versionHistory(NodeRef("b2", "cloud:media:report.txt"))
        val older = history.versions.single { !it.current }
        val download = engine().run(OperationRequest(type = OperationType.COPY,
            sources = listOf(older.entry.ref), destination = device.root))
        assertTrue(download.successful)
        assertEquals("first", device.text(download.outcomes.single().destination!!))

        val downloaded = backend.bytesDownloaded
        val restore = engine().run(b2.restoreVersion(history, older))
        assertTrue(restore.outcomes.joinToString { it.message.orEmpty() }, restore.successful)
        assertEquals(downloaded, backend.bytesDownloaded)
        assertEquals(listOf("first", "second", "first"),
            backend.versionsOf("media", "report.txt").map { it.bytes.decodeToString() })
    }

    @Test fun `restoring a hidden version can recreate its folders`() = runBlocking {
        backend.put("media", "archive/2024/report.txt", "archived")
        backend.bucket("media").hide("archive/2024/report.txt")
        val file = b2.hiddenVersionFiles(bucket, null).files.single()
        assertEquals("archive/2024/report.txt", file.relativePath)
        val history = b2.versionHistory(file.ref)

        assertTrue(engine().run(b2.restoreVersion(history, history.versions.single())).successful)
        assertEquals("archived", backend.text("media", "archive/2024/report.txt"))
        assertEquals(listOf(false, true, false), backend.versionsOf("media", "archive/2024/report.txt").map { it.hidden })
    }

    @Test fun `a newer published version or an expired source stops restoration`() = runBlocking {
        backend.put("media", "report.txt", "first")
        backend.put("media", "report.txt", "second")
        val history = b2.versionHistory(NodeRef("b2", "cloud:media:report.txt"))
        val older = history.versions.single { !it.current }
        backend.put("media", "report.txt", "third")
        assertFalse(engine().run(b2.restoreVersion(history, older)).successful)
        assertEquals("third", backend.text("media", "report.txt"))

        val refreshed = b2.versionHistory(history.file)
        backend.bucket("media").delete(B2Version("report.txt", older.entry.version!!))
        assertFalse(engine().run(b2.restoreVersion(refreshed, older)).successful)
        assertEquals("third", backend.text("media", "report.txt"))
    }

    @Test fun `a folder copied in arrives whole, under its own name and nothing else`() = runBlocking {
        val album = device.folder(device.root, "album")
        device.file(album, "a.jpg", "a")
        device.file(device.folder(album, "day2"), "b.jpg", "b")

        val result = engine().run(OperationRequest(type = OperationType.COPY, sources = listOf(album), destination = bucket))

        assertTrue(result.outcomes.joinToString { it.message.orEmpty() }, result.successful)
        assertEquals("a", backend.text("media", "album/a.jpg"))
        assertEquals("b", backend.text("media", "album/day2/b.jpg"))
        assertEquals("One version of each, and no staging name left", setOf("album/.bzEmpty", "album/a.jpg", "album/day2/.bzEmpty", "album/day2/b.jpg"),
            stored().keys)
        assertTrue(stored().values.all { it == 1 })
    }

    @Test fun `a folder with no marker moves out, and its last file takes it along`() = runBlocking {
        backend.put("media", "trip/day1/a.jpg", "a")
        backend.put("media", "trip/b.jpg", "b")

        val result = engine().run(OperationRequest(type = OperationType.MOVE,
            sources = listOf(NodeRef("b2", "cloud:media:trip")), destination = device.root))

        assertTrue(result.outcomes.joinToString { it.message.orEmpty() }, result.successful)
        val moved = device.childRef(device.root, "trip")!!
        assertEquals("b", device.text(device.childRef(moved, "b.jpg")!!))
        assertTrue("The source is removed outright", stored().isEmpty())
    }

    @Test fun `the same move keeping versions hides the source instead`() = runBlocking {
        backend.put("media", "trip/b.jpg", "b")

        val result = engine().run(OperationRequest(type = OperationType.MOVE,
            sources = listOf(NodeRef("b2", "cloud:media:trip")), destination = device.root, keepVersions = true))

        assertTrue(result.successful)
        assertEquals(listOf(true, false), backend.versionsOf("media", "trip/b.jpg").map { it.hidden })
    }

    @Test fun `a copy that fails leaves no staging data, hidden or otherwise`() = runBlocking {
        val file = device.file(device.root, "film.mkv", "0123456789")
        val failing = object : StorageProvider by device {
            override suspend fun openRead(ref: NodeRef): InputStream = object : InputStream() {
                private var sent = 0
                override fun read(): Int = if (sent++ < 4) 'x'.code else throw IOException("The card was pulled")
            }
        }

        val result = engine(failing).run(OperationRequest(type = OperationType.COPY, sources = listOf(file),
            destination = bucket, keepVersions = true))

        assertEquals(ItemStatus.FAILED, result.outcomes.single().status)
        assertFalse("Hidden staging data would be stored, billed and never listed: ${stored()}", stored().keys.any { ".luna-" in it })
    }
}
