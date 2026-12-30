package com.lunaexplorer.app.storage.lockbox

import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.storage.LocalRoot
import com.lunaexplorer.app.storage.LocalStorageProvider
import com.lunaexplorer.app.storage.PathProbe
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.work.OperationJournal
import com.lunaexplorer.core.*
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LockboxManifestTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var local: LocalStorageProvider
    private lateinit var folder: File
    private lateinit var manifest: File
    private lateinit var vault: LockboxStorageProvider
    private lateinit var root: NodeRef
    private lateinit var engine: OperationEngine
    private val objects = mutableMapOf<String, ByteArray>()
    private var writes = 0
    private var afterUpload: (() -> Unit)? = null

    @Before fun prepare() = runBlocking {
        assumeTrue(System.getProperty("os.name") == "Linux")
        folder = temp.newFolder("Collection")
        manifest = temp.newFile("private-tags.jsonl")
        local = LocalStorageProvider(listOf(LocalRoot("input", "Files", temp.root)), probe = PathProbe.OF_FILESYSTEM)
        mount(create = true)
    }

    private suspend fun mount(create: Boolean) {
        if (!create) vault.lockAll()
        val store = object : MemoryLockboxStore(objects = objects) {
            override fun create(name: String, bytes: ByteArray) {
                super.create(name, bytes)
                afterUpload?.invoke()
            }
            override fun publish(expected: ByteArray?, bytes: ByteArray): ByteArray {
                writes++
                return super.publish(expected, bytes)
            }
        }
        val bookmark = Destination.RemoteVault("test", VaultKind.LOCKBOX_WEBDAV, "https://example.org/dav/box/")
        vault = LockboxStorageProvider.open(store, "test password 123".encodeToByteArray(), create, "Vault", bookmark, temp.root)
        root = vault.roots().single().ref
        engine = OperationEngine(ProviderRegistry(listOf(local, vault)))
    }

    @After fun finish() = runBlocking {
        if (::vault.isInitialized) vault.lockAll()
    }

    private suspend fun request(verify: Boolean = false, destination: NodeRef = root,
        options: TagImportOptions = TagImportOptions(strict = true)): OperationRequest {
        val original = local.stat(requireNotNull(local.refFor(folder.absolutePath)))
        val tags = local.stat(requireNotNull(local.refFor(manifest.absolutePath)))
        return OperationRequest(type = OperationType.COPY, sources = listOf(original.ref), destination = destination,
            expectedSources = listOf(ExpectedOperationSource(original)), tagManifest = ExpectedOperationSource(tags), tagImportOptions = options,
            vaultConfirmed = true, verify = verify)
    }

    @Test fun `one encrypted batch matches exact source paths before publishing and survives a reopen`() = runBlocking {
        val destination = vault.create(root, "album", true)
        folder.resolve("empty").mkdir()
        folder.resolve("冬").mkdir()
        val data = ByteArray(1024 * 1024 + 37) { it.toByte() }
        folder.resolve("冬/cat.jpg").writeBytes(data)
        folder.resolve("cat.jpg").writeText("private contents")
        folder.resolve(".hidden").createNewFile()
        manifest.writeText(listOf(
            """{"path":".hidden","tags":[]}""",
            """{"tags":["animal:cat","winter","空_(series)"," blue sky ","-draft",":)"],"path":"冬/cat.jpg"}""",
            """{"path":"cat.jpg","tags":["portrait"]}""",
        ).joinToString("\r\n"))
        val events = mutableListOf<OperationEvent>()
        val before = writes
        val result = engine.run(request(verify = true, destination.ref)) { events += it }
        assertTrue(result.outcomes.toString(), result.successful)
        assertEquals(before + 2, writes)
        assertTrue(events.filterIsInstance<OperationEvent.Progress>().any {
            it.phase == ProgressPhase.COPYING && it.counts == OperationCounts(3, 3, files = true) &&
                it.bytesCopied == data.size + "private contents".length.toLong()
        })
        assertTrue(events.filterIsInstance<OperationEvent.Journal>().any { it.phase == JournalPhase.VERIFIED })
        assertTrue(objects.values.none {
            val text = it.decodeToString()
            "private contents" in text || "animal:cat" in text || "cat.jpg" in text || "blue sky" in text
        })
        assertEquals(setOf(folder, manifest), temp.root.listFiles()!!.toSet())
        assertEquals("private contents", folder.resolve("cat.jpg").readText())
        mount(create = false)
        val (name, cat) = vault.searchTags("animal:cat winter").single()
        val literals = """tag="空_(series)" tag=" blue sky " tag="-draft" tag=":)""""
        assertEquals(name, vault.searchTags(literals).single().first)
        assertEquals(1, vault.browse(literals).tagCounts[" blue sky "])
        assertTrue(vault.searchTags("""tag="blue sky"""").isEmpty())
        assertEquals("album/Collection/冬/cat.jpg", name)
        assertArrayEquals(data, vault.openRead(cat.ref).use { it.readBytes() })
        assertEquals("album/Collection/cat.jpg", vault.searchTags("portrait").single().first)
        val collection = vault.child(vault.child(root, "album")!!.ref, "Collection")!!
        assertTrue(vault.tags(vault.child(collection.ref, ".hidden")!!.ref).isEmpty())
        assertNull(vault.child(collection.ref, "empty"))
    }

    @Test fun `a large manifest shares repeated labels and preserves each file's tags after reopen`() = runBlocking {
        // 524,288 assignments must fit without allocating a separate string for every occurrence.
        val shared = (0 until 511).joinToString(",") { "\"character:猫_($it)\"" }
        manifest.bufferedWriter().use { output ->
            for (i in 1023 downTo 0) {
                folder.resolve("$i.jpg").createNewFile()
                val group = i % 2
                output.appendLine("""{"path":"$i.jpg","tags":[$shared,"group:$group"]}""")
            }
        }
        val before = writes
        val result = engine.run(request())
        assertTrue(result.outcomes.toString(), result.successful)
        assertEquals(before + 2, writes)
        assertEquals(setOf(folder, manifest), temp.root.listFiles()!!.toSet())

        mount(create = false)
        val counts = vault.catalog().tagCounts
        assertEquals(513, counts.size)
        assertEquals(1024, counts["character:猫_(510)"])
        assertEquals(512, counts["group:0"])
        val matches = vault.searchTags("""tag="character:猫_(0)" group:1""")
        assertEquals((1..1023 step 2).map { "Collection/$it.jpg" }.toSet(), matches.map { it.first }.toSet())
    }

    @Test fun `tagged imports use catalog names without relaxing ordinary copy or allowing traversal`() = runBlocking {
        folder.resolve("file").writeText("contents")
        manifest.writeText("""{"path":"file","tags":["winter"]}""")
        val name = "\\" + "冬".repeat(341)
        val job = request().copy(name = name)
        val before = writes
        for (invalid in listOf("", ".", "..", "a/b", "../file", "Head.LLB", "a\u0000b", "a\u0080b", "a\uD800", name + "x")) {
            assertFalse(engine.run(job.copy(name = invalid)).successful)
        }
        assertFalse(engine.run(job.copy(tagManifest = null, tagImportOptions = null)).successful)
        assertEquals(before, writes)
        assertEquals(1, vault.previewTaggedTree(folder.path, manifest.path, root, name, TagImportOptions()).files)
        assertTrue(engine.run(job).successful)
        assertTrue(engine.run(job.copy(conflictPolicy = ConflictPolicy.KEEP_BOTH)).successful)
        mount(create = false)
        val copy = "\\" + "冬".repeat(339) + " (1)"
        assertEquals(setOf("$name/file", "$copy/file"), vault.searchTags("winter").map { it.first }.toSet())
    }

    @Test fun `import preview mirrors the selected coverage and never writes to storage`() = runBlocking {
        folder.resolve("listed").writeText("first")
        folder.resolve("unlisted").writeText("second")
        folder.resolve(".hidden").writeText("secret")
        manifest.writeText("""{"listed":["cat","cat"],"missing":["unmatched"]}""")
        manifest = manifest.renameWithExtension("json")
        val saved = writes
        val before = objects.keys.toSet()
        val all = vault.previewTaggedTree(folder.path, manifest.path, root, folder.name, TagImportOptions())
        assertEquals(3, all.files)
        assertEquals(1, all.matched)
        assertEquals(1, all.missing)
        assertEquals(2, all.unlisted)
        assertEquals(1L, all.duplicatesRemoved)
        val onlyListed = TagImportOptions(excludeHidden = true, listedOnly = true)
        val preview = vault.previewTaggedTree(folder.path, manifest.path, root, folder.name, onlyListed)
        assertEquals(1, preview.files)
        assertEquals(1, preview.hidden)
        assertEquals(1, preview.unlisted)
        assertEquals(saved, writes)
        assertEquals(before, objects.keys)
        assertTrue(engine.run(request(options = onlyListed)).successful)
        assertEquals("Collection/listed", vault.searchTags("cat").single().first)
        assertEquals(1, vault.catalog().fileCount)
    }

    private fun File.renameWithExtension(ext: String): File =
        resolveSibling("$nameWithoutExtension.$ext").also { check(renameTo(it)) }

    @Test fun `shared tags on folder and single file survive verification and reopening`() = runBlocking {
        val photo = folder.resolve("one.jpg").apply { writeText("picture") }
        folder.resolve(".hidden").writeText("hidden")
        val label = "猫".repeat(600)
        val shared = listOf(" winter ", label)
        for (source in listOf(folder, photo)) {
            val file = source.isFile
            val selected = local.stat(requireNotNull(local.refFor(source.path)))
            val options = TagImportOptions(sharedTags = shared, excludeHidden = !file, singleFile = file)
            val preview = vault.previewTaggedTree(source.path, null, root, source.name, options)
            assertEquals(1, preview.files)
            val job = OperationRequest(type = OperationType.COPY, sources = listOf(selected.ref), destination = root,
                expectedSources = listOf(ExpectedOperationSource(selected)), tagImportOptions = options,
                verify = true, vaultConfirmed = true)
            val result = engine.run(job)
            assertTrue(result.outcomes.toString(), result.successful)
        }
        mount(create = false)
        val files = vault.searchTags("""tag=" winter """")
        assertEquals(setOf("one.jpg", "Collection/one.jpg"), files.map { it.first }.toSet())
        assertEquals(2, vault.catalog().fileCount)
        for ((_, entry) in files) {
            assertEquals(shared.toSet(), vault.tags(entry.ref).toSet())
            assertEquals("picture", vault.openRead(entry.ref).bufferedReader().use { it.readText() })
        }
    }

    @Test fun `all manifest formats edit only listed files with a nonmutating preview and protected export`() = runBlocking {
        folder.resolve("a.jpg").writeText("private")
        folder.resolve("other.jpg").writeText("private")
        manifest.writeText("""{"path":"other.jpg","tags":["untouched"]}""")
        assertTrue(engine.run(request(options = TagImportOptions())).successful)
        val collection = requireNotNull(vault.child(root, "Collection")).ref
        val sample = vault.child(collection, "a.jpg")!!.ref
        val forms = listOf(
            "jsonl" to """{"path":"a.jpg","tags":["jsonl"]}""",
            "json" to """[{"path":"a.jpg","tags":["json"]}]""",
            "csv" to "path,tags\na.jpg,\"csv\"",
            "tsv" to "path\ttags\na.jpg\ttsv",
            "txt" to "a.jpg\ttag=\"txt\"",
        )
        for ((extension, data) in forms) {
            val file = temp.newFile("import.$extension").apply { writeText("\uFEFF$data") }
            val before = writes
            val options = TagImportOptions(strict = true)
            val preview = vault.importTags(file.path, collection, options, dryRun = true)
            assertEquals(1, preview.files)
            assertEquals(before, writes)
            val result = vault.importTags(file.path, collection, options, dryRun = false)
            assertEquals(preview, result)
            assertEquals(before + 1, writes)
            assertTrue(extension in vault.tags(sample))
        }
        val edit = temp.newFile("edit.json")
        edit.writeText("""{"a.jpg":["csv","txt"]}""")
        vault.importTags(edit.path, collection, TagImportOptions(mode = CatalogTagMode.REMOVE), dryRun = false)
        assertEquals(setOf("jsonl", "json", "tsv"), vault.tags(sample).toSet())
        edit.writeText("""{"a.jpg":[]}""")
        vault.importTags(edit.path, collection, TagImportOptions(mode = CatalogTagMode.REPLACE), dryRun = false)
        assertTrue(vault.tags(sample).isEmpty())
        assertEquals("Collection/other.jpg", vault.searchTags("untouched").single().first)
        vault.create(root, "marker", true)
        val exported = temp.root.resolve("export.jsonl")
        assertEquals(2, vault.exportTags(exported.path))
        val text = exported.readText()
        assertTrue("Collection/a.jpg" in text && "untouched" in text)
        assertFalse("marker" in text || ".luna-directory-" in text)
        assertTrue(runCatching { vault.exportTags(exported.path) }.isFailure)
        assertEquals(text, exported.readText())
        val preview = vault.importTags(exported.path, root, TagImportOptions(strict = true), dryRun = true)
        assertEquals(2, preview.matched)
        assertEquals(0, preview.files)
    }

    @Test fun `bad manifests reject the entire batch before any upload and reports omit private details`() = runBlocking {
        folder.resolve("photo.jpg").writeText("private")
        folder.resolve(".hidden").createNewFile()
        val first = """{"path":"photo.jpg","tags":["private-tag"]}"""
        val before = objects.keys.toSet()
        val saves = writes
        for (line in listOf(null, first, "", """{"path":"../photo.jpg","tags":[]}""",
            """{"path":"missing","tags":[]}""",
            """{"path":".hidden","tags":["bad\ntag"]}""", """{"path":".hidden","tags":[],"extra":"private"}""")) {
            manifest.writeText(if (line == null) first else "$first\n$line\n")
            val job = request()
            val details = mutableListOf<String>()
            val journal = OperationJournal(job) { _, records -> details += records.map { it.detail } }
            val result = engine.run(job) { journal.record(it) }
            journal.flush()
            val failure = result.outcomes.single()
            assertEquals(ItemStatus.FAILED, failure.status)
            val detail = failure.detail as StorageFailureDetail.InvalidTagManifest
            if (line.isNullOrEmpty() || "missing" in line) assertTrue(detail.missing) else assertEquals(2, detail.line)
            assertTrue(details.none { "private" in it || "photo.jpg" in it || "Collection" in it || ".hidden" in it })
            assertTrue(details.any { if (detail.missing) "missing" in it else "line 2" in it })
            assertEquals(before, objects.keys)
            assertEquals(saves, writes)
        }
        assertTrue(vault.list(root).toList().flatten().isEmpty())
    }

    @Test fun `a manifest inside the source or with another link cannot become a vault file`() = runBlocking {
        val initial = writes
        manifest = folder.resolve("inside.jsonl").apply { createNewFile() }
        assertFalse(engine.run(request()).successful)
        manifest = temp.newFile("outside.jsonl")
        Files.createLink(temp.root.resolve("alias").toPath(), manifest.toPath())
        assertFalse(engine.run(request()).successful)
        assertEquals(initial, writes)
    }

    @Test fun `a reserved marker cannot hide an imported empty file`() = runBlocking {
        val token = UUID.randomUUID().toString()
        val name = ".luna-directory-$token"
        folder.resolve(name).createNewFile()
        manifest.writeText("""{"path":"$name","tags":["luna-directory:$token"]}""")
        val initial = writes
        assertFalse(engine.run(request()).successful)
        assertEquals(initial, writes)
    }

    @Test fun `conflicts never fall back to a tagless merge and changed manifests cannot be retried`() = runBlocking {
        folder.resolve("note").writeText("text")
        manifest.writeText("""{"path":"note","tags":["original"]}""")
        val job = request()
        assertTrue(engine.run(job).successful)
        val conflict = engine.run(request()).outcomes.single()
        assertEquals(ItemStatus.CONFLICT, conflict.status)
        assertFalse(conflict.canMerge)
        val keepBoth = request().copy(conflictPolicy = ConflictPolicy.KEEP_BOTH)
        assertTrue(engine.run(keepBoth).successful)
        assertEquals(setOf("Collection/note", "Collection (1)/note"), vault.searchTags("original").map { it.first }.toSet())
        val before = writes
        manifest.writeText("""{"path":"note","tags":["replacement"]}""")
        assertFalse(engine.run(keepBoth.copy(id = UUID.randomUUID().toString())).successful)
        assertEquals(before, writes)
    }

    @Test fun `a changed manifest after staging removes only that staged batch`() = runBlocking {
        folder.resolve("file").writeText("data")
        manifest.writeText("""{"path":"file","tags":["tag"]}""")
        val before = writes
        val result = engine.run(request(verify = true)) { event ->
            if (event is OperationEvent.Journal && event.phase == JournalPhase.STAGING && event.artifact != null) {
                manifest.appendText(" ")
            }
        }
        assertFalse(result.successful)
        assertEquals(before + 2, writes)
        assertTrue(vault.list(root).toList().flatten().isEmpty())
        assertEquals("data", folder.resolve("file").readText())
    }

    @Test fun `a file added under a nested folder during upload invalidates the batch`() = runBlocking {
        val nested = folder.resolve("nested").apply { mkdir() }
        nested.resolve("note").writeText("text")
        manifest.writeText("""{"path":"nested/note","tags":[]}""")
        val before = writes
        afterUpload = { nested.resolve(".new").createNewFile() }
        assertFalse(engine.run(request()).successful)
        assertTrue(nested.resolve(".new").exists())
        assertEquals(before, writes)
        mount(create = false)
        assertTrue(vault.list(root).toList().flatten().isEmpty())
    }

    @Test fun `an empty manifest with only empty folders creates nothing`() = runBlocking {
        folder.resolve("empty").mkdir()
        val before = writes
        assertEquals(ItemStatus.SKIPPED, engine.run(request()).outcomes.single().status)
        assertEquals(before, writes)
        assertTrue(vault.list(root).toList().flatten().isEmpty())
    }

    @Test fun `concurrent edits to a staged collection block publication without destroying those edits`() = runBlocking {
        folder.resolve("note").writeText("text")
        manifest.writeText("""{"path":"note","tags":["old"]}""")
        val result = engine.run(request()) { event ->
            if (event is OperationEvent.Journal && event.phase == JournalPhase.STAGING) {
                event.artifact?.let { stage -> vault.setTags(vault.child(stage, "note")!!.ref, listOf("new")) }
            }
        }
        assertFalse(result.successful)
        assertNull(vault.child(root, folder.name))
        assertEquals(1, vault.searchTags("new").size)
        assertEquals("text", folder.resolve("note").readText())
    }

    @Test fun `cancelling during upload stops the batch before publishing the catalog`() = runBlocking {
        folder.resolve("note").writeBytes(ByteArray(2 * 1024 * 1024))
        manifest.writeText("""{"path":"note","tags":["secret"]}""")
        val before = writes
        val control = OperationControl(ProviderRegistry(listOf(local, vault)))
        afterUpload = { control.cancel() }
        try {
            control.runCancellable { engine.run(request()) }
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertTrue(control.cancelled)
        }
        assertEquals(before, writes)
        mount(create = false)
        assertTrue(vault.list(root).toList().flatten().isEmpty())
    }
}
