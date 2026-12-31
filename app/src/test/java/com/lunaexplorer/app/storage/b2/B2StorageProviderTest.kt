package com.lunaexplorer.app.storage.b2

import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.KeepVersions
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationControl
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageRun
import com.lunaexplorer.core.TransferLimits
import com.lunaexplorer.core.StorageException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class B2StorageProviderTest {
    @get:Rule val temporary = TemporaryFolder()

    private val backend = FakeB2Backend("media")
    private val connector = FakeB2Connector(backend)
    private var account = B2Account(id = "cloud", name = "Cloud", keyId = "key-id", bucket = "media",
        options = B2Options(partMegabytes = 0))
    private var unlocked = true
    private var pageSize = 1000
    private val provider by lazy {
        B2StorageProvider({ listOf(account) }, { if (unlocked) it.copy(applicationKey = "secret") else null },
            connector, B2ListingCache(temporary.newFolder("listings")), temporary.newFolder("uploads"), pageSize)
    }
    private val root = NodeRef("b2", "cloud:media:")

    private fun at(path: String) = NodeRef("b2", "cloud:media:$path")

    private fun using(testBucket: B2Bucket) = B2StorageProvider({ listOf(account) }, { it.copy(applicationKey = "s") },
        B2Connector { object : B2Session by connector.connect(it) { override fun bucket(name: String) = testBucket } },
        B2ListingCache(temporary.newFolder()), temporary.newFolder())

    private suspend fun names(folder: NodeRef): List<String> = provider.list(folder, complete = true).toList().flatten().map { it.name }

    private suspend fun refused(reason: StorageError, action: suspend () -> Unit) {
        try { action(); fail("Expected $reason") } catch (error: StorageException) { assertEquals(reason, error.reason) }
    }

    @Test fun `a folder is whatever shares a prefix, and its marker is not a child`() = runBlocking {
        backend.put("media", "photos/2024/a.jpg", "a")
        backend.put("media", "photos/.bzEmpty", "")
        backend.put("media", "notes.txt", "n")

        assertEquals(listOf("photos", "notes.txt"), names(root))
        assertEquals(listOf("2024"), names(at("photos")))
        assertTrue(provider.stat(at("photos/2024")).directory)
        refused(StorageError.NOT_FOUND) { provider.stat(at("photos/2023")) }
    }

    @Test fun `the marker object other tools write for a folder is not a nameless file inside it`() = runBlocking {
        backend.put("media", "photos/", "")
        backend.put("media", "photos/a.jpg", "a")

        assertEquals(listOf("a.jpg"), names(at("photos")))
        refused(StorageError.NOT_FOUND) { provider.stat(NodeRef("b2", "cloud:media:photos/")) }
    }

    @Test fun `deleting an empty B2 folder removes both marker formats and protects marker data`() = runBlocking {
        backend.put("media", "first/", "")
        backend.put("media", "first/.bzEmpty", "")
        backend.put("media", "other/", "payload")
        provider.deleteChecked(provider.stat(at("first")))
        assertTrue(backend.versionsOf("media", "first/").isEmpty())
        assertTrue(backend.versionsOf("media", "first/.bzEmpty").isEmpty())
        refused(StorageError.CONFLICT) { provider.delete(at("other")) }
        assertEquals("payload", backend.text("media", "other/"))
    }

    @Test fun `deleting a B2 folder never removes a file that has taken its name`() = runBlocking {
        backend.put("media", "directory/child", "payload")
        val selected = provider.stat(at("directory"))
        names(at("directory"))
        backend.put("media", "directory", "new")
        refused(StorageError.CONFLICT) { provider.statForDeletion(selected.ref) }
        refused(StorageError.CONFLICT) { provider.deleteChecked(selected) }
        assertEquals("new", backend.text("media", "directory"))
        assertEquals("payload", backend.text("media", "directory/child"))
    }

    @Test fun `recursive deletion rejects a shadowed folder even across B2 page boundaries`() = runBlocking {
        pageSize = 1
        backend.put("media", "group/entry", "file")
        backend.put("media", "group/entry/sub", "child")
        val selected = provider.stat(at("group"))
        refused(StorageError.CONFLICT) { provider.listForDeletion(selected).toList() }
    }

    @Test fun `recursive deletion rejects data in a hidden marker before deleting visible children`() = runBlocking {
        backend.put("media", "group/.bzEmpty", "payload")
        backend.put("media", "group/entry", "file")
        val selected = provider.stat(at("group"))
        refused(StorageError.CONFLICT) { provider.listForDeletion(selected).toList() }
    }

    @Test fun `checked file deletion validates the version list without a separate object lookup`() = runBlocking {
        backend.put("media", "data", "first")
        val original = provider.stat(at("data"))
        backend.put("media", "data", "other")
        val bucket = backend.bucket("media")
        val counted = using(object : B2Bucket by bucket {
            override fun stat(key: String): B2Item? = error("Unexpected second lookup")
        })
        refused(StorageError.CONFLICT) { counted.deleteChecked(original) }
        assertEquals("other", backend.text("media", "data"))
        counted.deleteChecked(provider.stat(at("data")))
        assertTrue(backend.versionsOf("media", "data").isEmpty())
    }

    @Test fun `a failed purge cannot expose an older version at the current name`() = runBlocking {
        backend.put("media", "data", "old")
        backend.put("media", "data", "current")
        val bucket = backend.bucket("media")
        var deleted = 0
        val interrupted = using(object : B2Bucket by bucket {
            override fun delete(version: B2Version) {
                if (deleted++ == 1) throw B2Failure(StorageError.PERMISSION, "Denied")
                bucket.delete(version)
            }
        })
        refused(StorageError.PERMISSION) { interrupted.deleteChecked(provider.stat(at("data"))) }
        assertEquals("current", backend.text("media", "data"))
    }

    @Test fun `cancelling a direct B2 delete stops a version purge before the next request`() = runBlocking {
        backend.put("media", "data", "old")
        backend.put("media", "data", "current")
        val control = OperationControl()
        val real = backend.bucket("media")
        val remote = using(object : B2Bucket by real {
            override fun delete(version: B2Version) {
                real.delete(version)
                control.cancel()
            }
        })
        try {
            withContext(control) { remote.delete(at("data")) }
            fail("Expected cancellation")
        } catch (_: CancellationException) { }
        assertEquals(1, backend.versionsOf("media", "data").size)
        assertEquals("current", backend.text("media", "data"))
    }

    @Test fun `a B2 hide refuses to cover a different version`() = runBlocking {
        backend.put("media", "data", "first")
        val original = provider.stat(at("data"))
        backend.put("media", "data", "other")
        refused(StorageError.CONFLICT) { withContext(KeepVersions()) { provider.deleteChecked(original) } }
        assertEquals("other", backend.text("media", "data"))
    }

    @Test fun `a folder cannot be published under another name`() = runBlocking {
        val staged = provider.create(root, ".stage.partial", directory = true)

        refused(StorageError.UNSUPPORTED) { provider.commit(staged.ref, root, "album", replace = null) }
    }

    @Test fun `a folder that goes with its last file leaves every saved listing above it`() = runBlocking {
        backend.put("media", "a/b/only.txt", "x")
        provider.list(root).toList(); provider.list(at("a")).toList()

        provider.delete(at("a/b/only.txt"))

        assertEquals(emptyList<String>(), provider.list(root).toList().flatten().map { it.name })
    }

    @Test fun `a name that is both an object and a prefix is listed once, as the file`() = runBlocking {
        backend.put("media", "report", "the file")
        backend.put("media", "report/appendix.txt", "beneath it")

        val listed = provider.list(root, complete = true).toList().flatten()
        assertEquals(listOf("report"), listed.map { it.name })
        assertFalse(listed.single().directory)
    }

    @Test fun `delete removes every version unless the run asks to keep them`() = runBlocking {
        backend.put("media", "a.txt", "old"); backend.put("media", "a.txt", "new")
        backend.put("media", "b.txt", "old"); backend.put("media", "b.txt", "new")

        provider.delete(at("a.txt"))
        withContext(KeepVersions()) { provider.delete(at("b.txt")) }

        assertTrue("A plain delete leaves nothing stored", backend.versionsOf("media", "a.txt").isEmpty())
        assertEquals("A kept delete adds a hide marker above both versions", listOf(true, false, false),
            backend.versionsOf("media", "b.txt").map { it.hidden })
        assertEquals("Either way the name is gone from the folder", emptyList<String>(), names(root))
    }

    @Test fun `a hidden file spanning pages appears once and current files and folder markers stay out`() = runBlocking {
        pageSize = 2
        backend.auth = B2Auth("account", namePrefix = "Project/")
        val names = listOf("Project/a.txt", "Project/b.txt", "Project/c.txt")
        val bucket = backend.bucket("media")
        backend.put("media", "Project/.bzEmpty", "")
        bucket.hide("Project/.bzEmpty")
        backend.put("media", names[0], "visible")
        backend.put("media", names[1], "old")
        bucket.hide(names[1])
        bucket.hide(names[1])
        backend.put("media", names[2], "superseded")
        bucket.hide(names[2])
        backend.put("media", names[2], "current")
        backend.put("media", "Outside.txt", "hidden outside the key prefix")
        bucket.hide("Outside.txt")

        val first = provider.hiddenVersionFiles(root, null)
        assertEquals(1, backend.versionListCalls)
        assertTrue(first.files.isEmpty())
        val found = first.files.toMutableList()
        var cursor = first.next
        while (cursor != null) {
            val page = provider.hiddenVersionFiles(root, cursor)
            found += page.files
            cursor = page.next
        }
        assertEquals(listOf("Project/b.txt"), found.map { it.relativePath })
        assertTrue(backend.versionListCalls > 1)
    }

    @Test fun `a key that may not delete hides instead, and is not offered rename`() = runBlocking {
        backend.auth = B2Auth("account", capabilities = setOf("listFiles", "readFiles", "writeFiles"))
        backend.put("media", "a.txt", "kept")

        val entry = provider.stat(at("a.txt"))
        assertTrue(Capability.DELETE in entry.capabilities)
        assertFalse("Rename needs the original removed", Capability.RENAME in entry.capabilities)
        provider.delete(at("a.txt"))

        assertEquals(listOf(true, false), backend.versionsOf("media", "a.txt").map { it.hidden })
    }

    @Test fun `a folder that vanished with its last object deletes without complaint`() = runBlocking {
        backend.put("media", "loose/only.txt", "x")
        provider.delete(at("loose/only.txt"))

        provider.delete(at("loose"))
        assertEquals(emptyList<String>(), names(root))
    }

    @Test fun `a scoped bucket label is not inferred from the remote bucket name`() {
        assertNull(provider.concurrency(root)?.inferredName)
        assertEquals("final", provider.concurrency(at("folder/final"))?.inferredName)
        assertEquals(listOf("media", "folder", "final"), provider.concurrency(at("folder/final"))?.path)
    }

    @Test fun `renaming a folder moves everything beneath it and leaves no version behind`() = runBlocking {
        backend.put("media", "trip/day1/a.jpg", "a")
        backend.put("media", "trip/b.jpg", "b")
        backend.put("media", "tripod.txt", "not inside trip")

        val renamed = provider.rename(at("trip"), "holiday")

        assertTrue(renamed.directory)
        assertEquals("a", backend.text("media", "holiday/day1/a.jpg"))
        assertEquals("b", backend.text("media", "holiday/b.jpg"))
        assertTrue(backend.versionsOf("media", "trip/b.jpg").isEmpty())
        assertEquals("A name that only shares the prefix's letters is not part of the folder",
            "not inside trip", backend.text("media", "tripod.txt"))
    }

    @Test fun `B2 folder moves overlap server copies but remove nothing until every copy succeeds`() = runBlocking {
        backend.put("media", "trip/a", "a")
        backend.put("media", "trip/b", "b")
        val real = backend.bucket("media")
        val started = CountDownLatch(2)
        val copied = AtomicInteger()
        val remote = using(object : B2Bucket by real {
            override fun copy(from: B2Item, toKey: String): B2Item {
                started.countDown()
                check(started.await(5, TimeUnit.SECONDS))
                return synchronized(real) { real.copy(from, toKey).also { copied.incrementAndGet() } }
            }
            override fun versions(key: String) = synchronized(real) { real.versions(key) }
            override fun delete(version: B2Version) = synchronized(real) {
                assertEquals(2, copied.get())
                real.delete(version)
            }
        })
        val control = OperationControl(ProviderRegistry(listOf(remote)), TransferLimits(network = 2))
        withContext(control) { remote.rename(at("trip"), "holiday") }
        assertEquals("a", backend.text("media", "holiday/a"))
        assertEquals("b", backend.text("media", "holiday/b"))
        assertNull(backend.text("media", "trip/a"))
        assertNull(backend.text("media", "trip/b"))
    }

    @Test fun `cancelling an unchecked B2 move after the server copy preserves its source`() = runBlocking {
        backend.put("media", "before", "one")
        val control = OperationControl()
        val real = backend.bucket("media")
        val remote = using(object : B2Bucket by real {
            override fun copy(from: B2Item, toKey: String) = real.copy(from, toKey).also { control.cancel() }
        })
        try {
            withContext(control) { remote.rename(at("before"), "after") }
            fail("Expected cancellation")
        } catch (_: CancellationException) { }
        assertEquals("one", backend.text("media", "before"))
        assertEquals("one", backend.text("media", "after"))
    }

    @Test fun `an unchecked prefix move cannot hide a new upload or remove the original after a lost copy`() = runBlocking {
        for (changed in listOf("trip/a", "holiday/a")) {
            backend.put("media", "trip/a", "original")
            val real = backend.bucket("media")
            val remote = using(object : B2Bucket by real {
                override fun copy(from: B2Item, toKey: String) = real.copy(from, toKey).also {
                    backend.put("media", changed, "edited")
                }
            })
            refused(StorageError.CONFLICT) {
                withContext(KeepVersions()) { remote.rename(at("trip"), "holiday") }
            }
            assertEquals(if (changed == "trip/a") "edited" else "original", backend.text("media", "trip/a"))
            assertEquals(if (changed == "holiday/a") "edited" else "original", backend.text("media", "holiday/a"))
            real.hide("holiday/a")
        }
    }

    @Test fun `a mismatch late in a verified folder rename keeps every source`() = runBlocking {
        backend.put("media", "trip/a.jpg", "a")
        backend.put("media", "trip/b.jpg", "b")
        val real = backend.bucket("media")
        val checked = using(object : B2Bucket by real {
            override fun open(item: B2Item, from: Long): InputStream =
                if (item.key == "holiday/b.jpg") "X".byteInputStream() else real.open(item, from)
        })

        refused(StorageError.IO) {
            withContext(StorageRun(verify = true)) { checked.rename(at("trip"), "holiday") }
        }
        assertEquals("a", backend.text("media", "trip/a.jpg"))
        assertEquals("b", backend.text("media", "trip/b.jpg"))
    }

    @Test fun `verified move reads pinned versions and refuses to remove a concurrently edited source`() = runBlocking {
        val original = backend.put("media", "before", "one")
        val opened = mutableListOf<String>()
        val real = backend.bucket("media")
        val checked = using(object : B2Bucket by real {
            override fun copy(from: B2Item, toKey: String) = real.copy(from, toKey).also {
                backend.put("media", from.key, "two")
            }

            override fun open(item: B2Item, from: Long): InputStream {
                opened += item.fileId
                return real.open(item, from)
            }
        })

        refused(StorageError.CONFLICT) {
            withContext(StorageRun(verify = true)) { checked.relocate(at("before"), root, "after") }
        }
        assertEquals(listOf(original.fileId, real.stat("after")!!.fileId), opened)
        assertEquals("two", backend.text("media", "before"))
        assertEquals("one", backend.text("media", "after"))
    }

    @Test fun `a version arriving between verification and source removal is never purged`() = runBlocking {
        backend.put("media", "before", "original")
        val real = backend.bucket("media")
        val checked = using(object : B2Bucket by real {
            override fun versions(key: String): List<B2Version> {
                backend.put("media", key, "edited")
                return real.versions(key)
            }
        })

        refused(StorageError.CONFLICT) {
            withContext(StorageRun(verify = true)) { checked.rename(at("before"), "after") }
        }
        assertEquals(listOf("edited", "original"), backend.versionsOf("media", "before").map { it.bytes.decodeToString() })
    }

    @Test fun `cancelling a verified server copy closes the download and keeps the original`() = runBlocking {
        backend.put("media", "before", "one")
        val stop = Job()
        var closed = false
        val real = backend.bucket("media")
        val checked = using(object : B2Bucket by real {
            override fun open(item: B2Item, from: Long): InputStream {
                val input = real.open(item, from)
                if (item.key != "after") return input
                return object : FilterInputStream(input) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int =
                        super.read(b, off, len).also { stop.cancel() }
                    override fun close() { closed = true; super.close() }
                }
            }
        })

        try {
            withContext(stop + StorageRun(verify = true)) { checked.rename(at("before"), "after") }
            fail("Expected cancellation")
        } catch (_: CancellationException) { }
        assertTrue(closed)
        assertEquals("one", backend.text("media", "before"))
    }

    @Test fun `a folder move that fails midway names what was copied and removes nothing`() = runBlocking {
        backend.put("media", "trip/a.jpg", "a")
        backend.put("media", "trip/b.jpg", "b")
        var calls = 0
        val real = backend.bucket("media")
        val flaky = object : B2Bucket by real {
            override fun copy(from: B2Item, toKey: String): B2Item {
                if (++calls == 2) throw B2Failure(StorageError.IO, "connection reset")
                return real.copy(from, toKey)
            }
        }
        val flakyProvider: B2StorageProvider? = B2StorageProvider({ listOf(account) }, { it.copy(applicationKey = "s") },
            B2Connector { object : B2Session by connector.connect(it) { override fun bucket(name: String) = flaky } },
            B2ListingCache(temporary.newFolder("l2")), temporary.newFolder("u2"))
        flakyProvider!!.list(root).toList()
        val failure = try { flakyProvider.rename(at("trip"), "holiday"); null } catch (error: StorageException) { error }

        assertTrue("The message must say how far it got: ${failure?.message}", failure?.message.orEmpty().contains("1 of 2"))
        assertTrue("What did land is listed, not hidden behind the saved listing",
            "holiday" in flakyProvider!!.list(root).toList().flatten().map { it.name })
        assertEquals("a", backend.text("media", "trip/a.jpg"))
        assertEquals("b", backend.text("media", "trip/b.jpg"))
    }

    @Test fun `writing a created file leaves exactly one version`() = runBlocking {
        val created = provider.create(root, "draft.txt", directory = false)
        provider.openWrite(created.ref).use { it.write("content".toByteArray()) }

        assertEquals("content", backend.text("media", "draft.txt"))
        assertEquals("The empty placeholder from create must not linger", 1, backend.versionsOf("media", "draft.txt").size)
    }

    @Test fun `an earlier writer cannot remove a different placeholder at the same path`() = runBlocking {
        val created = provider.create(root, "draft.txt", directory = false)
        val first = provider.openWrite(created.ref)
        backend.bucket("media").delete(B2Version("draft.txt", requireNotNull(created.version)))
        val newer = provider.create(root, "draft.txt", directory = false)
        first.use { it.write("old writer".toByteArray()) }
        assertTrue(backend.bucket("media").versions("draft.txt").any { it.fileId == newer.version })
    }

    @Test fun `an empty published document remains a version when edited later`() = runBlocking {
        val created = provider.create(root, "empty.txt", directory = false)
        provider.finishDocumentCreation(created.ref)
        provider.openWrite(created.ref).use { it.write("edited".toByteArray()) }

        assertEquals("edited", backend.text("media", "empty.txt"))
        assertEquals(2, backend.versionsOf("media", "empty.txt").size)
    }

    @Test fun `B2 cancellation after publication still allows exact stage cleanup`() = runBlocking {
        val control = OperationControl()
        val real = backend.bucket("media")
        val remote = using(object : B2Bucket by real {
            override fun copy(from: B2Item, toKey: String) = real.copy(from, toKey).also { control.cancel() }
            override fun versions(key: String): List<B2Version> {
                if (OperationControl.current?.cancelled == true) throw CancellationException()
                return real.versions(key)
            }
        })
        val staged = remote.create(root, ".stage.partial", directory = false)
        remote.openWrite(staged.ref).use { it.write("new".toByteArray()) }
        val result = withContext(control) { remote.commit(staged.ref, root, "final.txt", replace = null) }
        assertEquals("final.txt", result.name)
        assertTrue(backend.versionsOf("media", ".stage.partial").isEmpty())
    }

    @Test fun `B2 commit never purges a different upload under the staging name`() = runBlocking {
        val real = backend.bucket("media")
        val remote = using(object : B2Bucket by real {
            override fun copy(from: B2Item, toKey: String) = real.copy(from, toKey).also {
                backend.put("media", from.key, "another upload")
            }
        })
        val staged = remote.create(root, ".stage.partial", directory = false)
        remote.openWrite(staged.ref).use { it.write("new".toByteArray()) }
        val retained = mutableListOf<NodeRef>()
        remote.commit(staged.ref, root, "final.txt", replace = null) { ref, _ -> retained += ref }
        assertEquals("new", backend.text("media", "final.txt"))
        assertEquals("another upload", backend.text("media", ".stage.partial"))
        assertEquals(listOf(staged.ref), retained)
    }

    @Test fun `replacing through commit keeps what it covered as an older version`() = runBlocking {
        backend.put("media", "final.txt", "original")
        val seen = provider.stat(at("final.txt"))
        val staged = provider.create(root, ".stage.partial", directory = false)
        provider.openWrite(staged.ref).use { it.write("new".toByteArray()) }

        provider.commit(staged.ref, root, "final.txt", replace = seen)

        assertEquals("new", backend.text("media", "final.txt"))
        assertEquals(2, backend.versionsOf("media", "final.txt").size)
        assertTrue("The staged name is Luna's own and leaves nothing", backend.versionsOf("media", ".stage.partial").isEmpty())
    }

    @Test fun `writing over a file keeps its old content beneath the new`() = runBlocking {
        backend.put("media", "a.txt", "old")

        provider.openWrite(at("a.txt")).use { it.write("new".toByteArray()) }

        assertEquals("new", backend.text("media", "a.txt"))
        assertEquals(2, backend.versionsOf("media", "a.txt").size)
    }

    @Test fun `a rename that keeps versions hides the old name instead of emptying it`() = runBlocking {
        backend.put("media", "a.txt", "old"); backend.put("media", "a.txt", "new")

        withContext(KeepVersions()) { provider.rename(at("a.txt"), "b.txt") }

        assertEquals("new", backend.text("media", "b.txt"))
        assertEquals(listOf(true, false, false), backend.versionsOf("media", "a.txt").map { it.hidden })
        assertEquals(listOf("b.txt"), names(root))
    }

    @Test fun `cancelled upload cannot publish when the caller closes the stream`() = runBlocking {
        val control = OperationControl(ProviderRegistry(listOf(provider)))
        val created = provider.create(root, "unfinished", directory = false)
        val out = withContext(control) { provider.openWrite(created.ref) }
        out.write("partial".encodeToByteArray())
        control.cancel()
        try { out.close(); fail("Expected cancellation") } catch (_: CancellationException) { }
        assertEquals("", backend.text("media", "unfinished"))
        assertTrue(temporary.root.resolve("uploads").listFiles()!!.isEmpty())
    }

    @Test fun `a stream longer than one part goes up as a large file, in order`() = runBlocking {
        backend.auth = B2Auth("account", minimumPartSize = 4)
        val created = provider.create(root, "big.bin", directory = false)

        provider.openWrite(created.ref).use { out -> "0123456789".toByteArray().forEach { out.write(it.toInt()) } }

        assertEquals(listOf(1 to 4, 2 to 4, 3 to 2), backend.uploadedParts)
        assertEquals("0123456789", backend.text("media", "big.bin"))
    }

    @Test fun `a blocked upload cannot spool parts or interfere with protected vault exports`() = runBlocking {
        val staging = temporary.newFolder()
        var attempts = 0
        val guarded = B2StorageProvider({ listOf(account) }, { it.copy(applicationKey = "s") },
            connector, B2ListingCache(temporary.newFolder()), staging, beforeCopy = {
                attempts++
                throw StorageException(StorageError.UNSUPPORTED, "Blocked")
            })
        val created = guarded.create(root, "output.bin", directory = false)
        refused(StorageError.UNSUPPORTED) { guarded.openWrite(created.ref) }
        assertTrue(staging.listFiles()!!.isEmpty())
        withContext(StorageRun(sourcesContainVaultData = true)) {
            guarded.openWrite(created.ref).use { it.write("approved export".toByteArray()) }
        }
        assertEquals(1, attempts)
        assertEquals("approved export", backend.text("media", "output.bin"))
        assertTrue(staging.listFiles()!!.isEmpty())
    }

    @Test fun `a vault upload never spools readable content and all parts reach the bucket`() = runBlocking {
        val part = "a private vault upload part ".repeat(8)
        backend.auth = B2Auth("account", minimumPartSize = part.length.toLong())
        val created = provider.create(root, "export.bin", directory = false)
        withContext(StorageRun(sourcesContainVaultData = true)) {
            provider.openWrite(created.ref).use { out ->
                repeat(2) {
                    out.write(part.toByteArray())
                    out.flush()
                    val held = temporary.root.resolve("uploads").listFiles()!!.single()
                    assertFalse(held.readText(Charsets.ISO_8859_1).contains("private vault"))
                }
            }
        }
        assertEquals(part.repeat(2), backend.text("media", "export.bin"))
        assertTrue(temporary.root.resolve("uploads").listFiles()!!.isEmpty())
    }

    @Test fun `a stream of exactly one part stays a plain upload`() = runBlocking {
        backend.auth = B2Auth("account", minimumPartSize = 4)
        val created = provider.create(root, "four.bin", directory = false)

        provider.openWrite(created.ref).use { it.write("abcd".toByteArray()) }

        assertTrue(backend.uploadedParts.isEmpty())
        assertEquals("abcd", backend.text("media", "four.bin"))
    }

    @Test fun `a large upload that fails is cancelled so its parts stop being stored`() = runBlocking {
        backend.auth = B2Auth("account", minimumPartSize = 4)
        backend.failPartsFrom = 2
        val created = provider.create(root, "big.bin", directory = false)

        val failure = runCatching { provider.openWrite(created.ref).use { it.write("0123456789".toByteArray()) } }.exceptionOrNull()

        assertTrue("The failure must reach the writer: $failure", failure is StorageException)
        assertEquals(1, backend.cancelledLargeFiles.size)
        assertEquals("The name keeps what it held before", "", backend.text("media", "big.bin"))
    }

    @Test fun `a key confined to a prefix sees only the way down to it`() = runBlocking {
        backend.auth = B2Auth("account", namePrefix = "shared/team/")
        backend.put("media", "shared/team/plan.txt", "p")
        backend.put("media", "shared/other/secret.txt", "s")
        backend.put("media", "private.txt", "x")

        assertEquals(listOf("shared"), names(root))
        assertEquals(listOf("team"), names(at("shared")))
        assertEquals(listOf("plan.txt"), names(at("shared/team")))
        assertTrue("B2 refuses a question about a name above the prefix, so none may be asked",
            provider.child(root, "shared")!!.directory)
        assertNull(provider.child(root, "private.txt"))
    }

    @Test fun `a locked vault is an authentication failure, and roots still list`() = runBlocking {
        unlocked = false
        assertEquals(listOf("Cloud"), provider.roots().map { it.title })
        assertTrue("The account root needs no network", provider.stat(root).directory)
        refused(StorageError.AUTH) { provider.list(root).toList() }
        assertTrue(connector.keysSeen.isEmpty())
    }

    @Test fun `a spent authorization is dropped, and the next request authorizes again`() = runBlocking {
        backend.put("media", "a.txt", "x")
        names(root)
        backend.failNext = B2Failure(StorageError.AUTH, "expired_auth_token")

        refused(StorageError.AUTH) { provider.stat(at("a.txt")) }
        assertEquals("a.txt", provider.stat(at("a.txt")).name)
        assertEquals(2, connector.keysSeen.size)
    }

    @Test fun `an account-wide account lists its buckets, and refuses to make one`() = runBlocking {
        account = account.copy(bucket = "")
        val top = NodeRef("b2", "cloud::")

        assertEquals(listOf("media"), provider.list(top).toList().flatten().map(Entry::name))
        refused(StorageError.UNSUPPORTED) { provider.create(top, "new-bucket", directory = true) }
        assertNull(provider.child(top, "absent"))
    }

    @Test fun `a download that breaks fails the way a stream does`() = runBlocking {
        backend.put("media", "a.bin", "0123456789")
        val real = backend.bucket("media")
        val breaking = object : B2Bucket by real {
            override fun open(item: B2Item, from: Long): InputStream = object : InputStream() {
                override fun read(): Int = throw B2Failure(StorageError.IO, "The connection to B2 was lost")
            }
        }
        val provider = B2StorageProvider({ listOf(account) }, { it.copy(applicationKey = "s") },
            B2Connector { object : B2Session by connector.connect(it) { override fun bucket(name: String) = breaking } },
            B2ListingCache(temporary.newFolder("l3")), temporary.newFolder("u3"))

        val failure = try { provider.openRead(at("a.bin")).use { it.readBytes() }; null } catch (error: Exception) { error }

        assertTrue("Readers catch IOException, so that is what must arrive: $failure", failure is IOException)
    }

    @Test fun `a ranged read comes from the version that was opened, even after an overwrite`() = runBlocking {
        backend.put("media", "clip.bin", "0123456789")
        val channel = provider.openChannel(at("clip.bin"))
        backend.put("media", "clip.bin", "XXXXXXXXXX")

        val buffer = java.nio.ByteBuffer.allocate(4)
        channel.use { it.position(3); it.read(buffer) }

        assertEquals("3456", String(buffer.array()))
    }
}
