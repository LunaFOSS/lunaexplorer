package com.lunaexplorer.app.storage

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.SortOrder
import com.lunaexplorer.app.model.VirtualFolder
import com.lunaexplorer.app.model.VirtualFolderRule
import com.lunaexplorer.app.model.VirtualFolderSource
import com.lunaexplorer.app.model.VirtualRuleField
import com.lunaexplorer.app.model.VirtualRuleMode
import com.lunaexplorer.app.model.VirtualRuleOperator
import com.lunaexplorer.app.model.entryOrdering
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.FileAnnotation
import com.lunaexplorer.core.MemoryStorageProvider
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.SearchFilter
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageProvider
import java.io.InputStream
import java.nio.channels.SeekableByteChannel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class VirtualFolderIndexTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun clearIndex() {
        context.deleteDatabase("virtual-folders.db")
    }

    @Test
    fun `virtual folders match browser ordering in both directions with folders first`() = runBlocking {
        val storage = CountingProvider("test")
        storage.files.folder(storage.root, "Archive")
        storage.files.file(storage.root, "file10.txt", "10")
        storage.files.file(storage.root, "file2.txt", "2")
        storage.files.file(storage.root, "apple.jpg", "abc")
        val source = VirtualFolderSource(storage.root, "Internal")
        val index = VirtualFolderIndex(context, ProviderRegistry(listOf(storage)))
        index.scan(source)
        val view = VirtualFolder(title = "All", roots = listOf(source.ref))
        val rows = index.query(listOf(source), view).matches.map { it.entry }
        assertEquals(4, rows.size)
        for (sort in SortOrder.entries) for (descending in listOf(false, true)) {
            val order = Preferences(sort = sort, descending = descending).entryOrdering()
            val expected = order.rows(rows, presorted = false, category = false).first.map { it.ref }
            val result = index.query(listOf(source), view.copy(sort = sort, descending = descending))
            assertEquals("$sort descending=$descending", expected, result.matches.map { it.entry.ref })
        }
    }

    @Test
    fun `nested rules preserve unknown metadata unless another rule decides the match`() = runBlocking {
        val storage = CountingProvider("test")
        val small = storage.files.file(storage.root, "first.txt", "abc")
        val large = storage.files.file(storage.root, "second.txt", "abcdef")
        val source = VirtualFolderSource(storage.root, "Internal")
        val index = VirtualFolderIndex(context, ProviderRegistry(listOf(storage)))
        index.scan(source)
        val width = VirtualFolderRule.Predicate(VirtualRuleField.WIDTH, VirtualRuleOperator.AT_LEAST, "1")
        val size = VirtualFolderRule.Predicate(VirtualRuleField.SIZE, VirtualRuleOperator.AT_MOST, "3")
        val name = VirtualFolderRule.Predicate(VirtualRuleField.NAME, VirtualRuleOperator.REGEX, "^FIRST")
        suspend fun results(group: VirtualFolderRule.Group): List<NodeRef> {
            val view = VirtualFolder(title = "Mixed", roots = listOf(source.ref), rule = group)
            return index.query(listOf(source), view).matches.map { it.entry.ref }
        }
        val any = VirtualFolderRule.Group(VirtualRuleMode.ANY, listOf(width, size))
        val all = VirtualFolderRule.Group(VirtualRuleMode.ALL, listOf(width, name))
        assertEquals(listOf(small), results(any))
        assertTrue(results(VirtualFolderRule.Group(VirtualRuleMode.NONE, listOf(any))).isEmpty())
        assertEquals(listOf(large), results(VirtualFolderRule.Group(VirtualRuleMode.NONE, listOf(all))))
    }

    @Test
    fun `tag rules and indexed searches see annotation edits without rescanning storage`() = runBlocking {
        val storage = CountingProvider("test")
        val file = storage.files.file(storage.root, "receipt.pdf", "")
        val folder = storage.files.folder(storage.root, "Receipts")
        val source = VirtualFolderSource(storage.root, "Internal")
        val index = VirtualFolderIndex(context, ProviderRegistry(listOf(storage)))
        val view = VirtualFolder(title = "To review", roots = listOf(source.ref), rule = VirtualFolderRule.Group(
            rules = listOf(VirtualFolderRule.Predicate(VirtualRuleField.TAG, VirtualRuleOperator.EQUALS, "To review")),
        ))

        index.scan(source)
        val listed = storage.listed.size
        val annotations = mapOf(
            file to FileAnnotation(setOf("To review"), "Reimburse for travel"),
            folder to FileAnnotation(setOf("to review"), "Reimburse for travel"),
        )
        assertEquals(listOf(file), index.query(listOf(source), view, annotations = annotations).matches.map { it.entry.ref })
        assertEquals(listOf(file), index.indexedSearch(listOf(source), source.ref,
            SearchFilter(tag = "To review", comment = "travel"), annotations)?.map { it.ref })
        assertTrue(index.query(listOf(source), view).matches.isEmpty())
        assertEquals(listed, storage.listed.size)
        assertEquals(0, storage.reads)
    }

    @Test
    fun `overlapping sources reuse indexed content and exclude entire folders`() = runBlocking {
        val storage = CountingProvider("test")
        val nested = storage.files.folder(storage.root, "Projects")
        val active = storage.files.file(nested, "active.txt", "The annual review is scheduled")
        val excluded = storage.files.folder(nested, "Archive")
        val hiddenYear = storage.files.folder(excluded, "2025")
        storage.files.file(hiddenYear, "old.txt", "Annual review from last year")
        val all = VirtualFolderSource(storage.root, "Internal", fullText = true)
        val project = VirtualFolderSource(nested, "Projects", fullText = true)
        val year = VirtualFolderSource(hiddenYear, "2025", fullText = true)
        val index = VirtualFolderIndex(context, ProviderRegistry(listOf(storage)))

        index.scan(all)
        index.scan(project)
        index.scan(year)
        assertEquals(2, storage.reads)
        val listings = storage.listed.size
        val result = index.query(listOf(all, project, year), VirtualFolder(
            title = "Reviews", roots = listOf(all.ref, project.ref, year.ref), exclusions = listOf(excluded),
            rule = VirtualFolderRule.Group(rules = listOf(contents("annual review"))),
        ))

        assertEquals(listOf(active), result.matches.map { it.entry.ref })
        assertEquals(nested, result.matches.single().parent)
        assertEquals("Internal/Projects", result.matches.single().location)
        assertTrue(result.matches.single().snippet.orEmpty().contains("annual review"))
        assertEquals(listings, storage.listed.size)
    }

    @Test
    fun `failure details identify files and folders and clear after successful retries`() = runBlocking {
        val storage = CountingProvider("music")
        val album = storage.files.folder(storage.root, "Album")
        val track = storage.files.file(album, "Track.mp3", "audio")
        val disconnected = storage.files.folder(storage.root, "Disconnected")
        storage.media += track
        storage.brokenMetadata += track
        storage.unavailable = disconnected
        val source = VirtualFolderSource(storage.root, "Music")
        val registry = ProviderRegistry(listOf(storage))
        VirtualFolderIndex(context, registry).scan(source)

        val reopened = VirtualFolderIndex(context, registry)
        val issues = reopened.failures(source.ref).associateBy { it.ref }
        assertEquals(setOf(track, disconnected), issues.keys)
        val media = requireNotNull(issues[track])
        assertEquals("Album/Track.mp3", media.path)
        assertEquals(VirtualIndexFailureStage.MEDIA_DETAILS, media.stage)
        assertTrue(media.reason.contains("0x80000000"))
        val folder = requireNotNull(issues[disconnected])
        assertEquals("Disconnected", folder.path)
        assertEquals(VirtualIndexFailureStage.LIST_FOLDER, folder.stage)
        assertFalse(folder.reason.contains("private-token"))
        assertEquals(2, reopened.statuses(listOf(source)).single().failures)

        storage.brokenMetadata.clear()
        reopened.refreshAffected(listOf(source), setOf(track))
        assertEquals(listOf(disconnected), reopened.failures(source.ref).map { it.ref })
        storage.files.delete(disconnected)
        reopened.scan(source, explicit = true)
        assertTrue(reopened.failures(source.ref).isEmpty())
        assertEquals(VirtualSourcePhase.READY, reopened.statuses(listOf(source)).single().phase)
    }

    @Test
    fun `an older index retains counts and retries folders with legacy failures`() = runBlocking {
        val storage = CountingProvider("legacy")
        val source = VirtualFolderSource(storage.root, "Music")
        val file = context.getDatabasePath(VIRTUAL_INDEX_DATABASE_NAME)
        file.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            VirtualIndexDatabase.create(db)
            db.execSQL("DROP TABLE scan_failure")
            db.version = 1
            val legacy = VirtualIndexDatabase(db)
            val scope = legacy.begin(source, VIRTUAL_MEDIA, preferAffected = false)
            db.execSQL("UPDATE directory SET pending=0,failures=1 WHERE scope=?", arrayOf(scope.id))
            legacy.finishScope(source.ref, scope)
        }

        val upgraded = VirtualFolderIndex(context, ProviderRegistry(listOf(storage)))
        val before = upgraded.statuses(listOf(source)).single()
        assertEquals(1, before.failures)
        assertTrue(before.stale)
        assertTrue(upgraded.failures(source.ref).isEmpty())
        upgraded.scan(source)
        val after = upgraded.statuses(listOf(source)).single()
        assertEquals(VirtualSourcePhase.READY, after.phase)
        assertEquals(0, after.failures)
    }

    @Test
    fun `an interrupted scan resumes and affected folders refresh without walking unrelated siblings`() = runBlocking {
        val storage = CountingProvider("test")
        val left = storage.files.folder(storage.root, "Left")
        val right = storage.files.folder(storage.root, "Right")
        val old = storage.files.file(left, "old.txt", "before")
        val source = VirtualFolderSource(storage.root, "Internal")
        val index = VirtualFolderIndex(context, ProviderRegistry(listOf(storage)))
        storage.interrupt = right
        launch { index.scan(source) }.join()
        assertEquals(VirtualSourcePhase.SCANNING, index.statuses(listOf(source)).single().phase)

        storage.interrupt = null
        index.scan(source)
        assertEquals(listOf(storage.root, left, right, right), storage.listed)
        assertEquals(VirtualSourcePhase.READY, index.statuses(listOf(source)).single().phase)

        storage.listed.clear()
        storage.files.delete(old)
        val replacement = storage.files.file(left, "new.txt", "after")
        index.refreshAffected(listOf(source), setOf(left))
        assertEquals(listOf(left), storage.listed)
        assertEquals(listOf(replacement), index.indexedSearch(listOf(source), storage.root, SearchFilter(query = ".txt"))?.map { it.ref })

        storage.unavailable = left
        index.scan(source)
        val result = index.query(listOf(source), VirtualFolder(title = "All", roots = listOf(source.ref)))
        assertEquals(VirtualSourcePhase.PARTIAL, result.sources.single().phase)
        assertTrue(result.matches.any { it.entry.ref == replacement })
    }

    @Test
    fun `headless updates durably mark the indexed parent for the next scan`() = runBlocking {
        val storage = CountingProvider("test")
        val nested = storage.files.folder(storage.root, "Projects")
        val original = storage.files.file(nested, "before.txt", "contents")
        val source = VirtualFolderSource(storage.root, "Internal", periodic = false)
        val folder = VirtualFolder(title = "All", roots = listOf(source.ref))
        val registry = ProviderRegistry(listOf(storage))
        val headless = VirtualFolderIndex(context, registry)
        headless.scan(source)
        storage.listed.clear()
        storage.files.rename(original, "after.txt")
        headless.markChanged(setOf(original))
        assertTrue(storage.listed.isEmpty())

        val reopened = VirtualFolderIndex(context, registry)
        val cached = reopened.query(listOf(source), folder)
        assertTrue(cached.sources.single().stale)
        assertTrue(cached.matches.any { it.entry.name == "before.txt" })
        reopened.scan(source)
        assertEquals(listOf(nested), storage.listed)
        val fresh = reopened.query(listOf(source), folder)
        assertTrue(fresh.sources.none { it.stale })
        assertTrue(fresh.matches.any { it.entry.name == "after.txt" })
    }

    @Test
    fun `visibility follows a provider-hidden ancestor without a leading dot`() = runBlocking {
        val storage = CountingProvider("test")
        val hiddenFolder = storage.files.folder(storage.root, "Secret").also { storage.hidden += it }
        val hidden = storage.files.file(hiddenFolder, "secret.txt", "contents")
        val visible = storage.files.file(storage.root, "public.txt", "contents")
        val source = VirtualFolderSource(storage.root, "Internal")
        val folder = VirtualFolder(title = "All", roots = listOf(source.ref))
        val index = VirtualFolderIndex(context, ProviderRegistry(listOf(storage)))
        index.scan(source)

        assertEquals(listOf(visible), index.query(listOf(source), folder).matches.map { it.entry.ref })
        assertTrue(index.query(listOf(source), folder, includeHidden = true).matches.any { it.entry.ref == hidden })
        val search = index.indexedSearch(listOf(source), source.ref, SearchFilter(query = ".txt"))
        assertEquals(listOf(visible), search?.map { it.ref })
    }

    @Test
    fun `reconfiguring contents indexing removes its searchable data and cleanup drops retired sources`() = runBlocking {
        val storage = CountingProvider("test")
        val active = storage.files.folder(storage.root, "Active")
        val retired = storage.files.folder(storage.root, "Retired")
        storage.files.file(active, "notes.txt", "annual review")
        storage.files.file(retired, "records.txt", "annual review")
        val before = VirtualFolderSource(active, "Active", fullText = true, periodic = false)
        val old = VirtualFolderSource(retired, "Retired", fullText = true, periodic = false)
        val registry = ProviderRegistry(listOf(storage))
        val index = VirtualFolderIndex(context, registry)
        index.scan(before)
        index.scan(old)
        val folder = VirtualFolder(title = "Matches", roots = listOf(active, retired),
            rule = VirtualFolderRule.Group(rules = listOf(contents("annual review"))))
        assertEquals(2, index.query(listOf(before, old), folder).matches.size)

        val restored = VirtualFolderIndex(context, registry)
        val disabled = before.copy(fullText = false)
        assertTrue(restored.needsReconfigure(disabled))
        restored.scan(disabled)
        restored.cleanupSources { setOf(active) }

        assertTrue(!restored.needsReconfigure(disabled))
        assertTrue(restored.needsReconfigure(before))
        assertTrue(restored.query(listOf(before, old), folder).matches.isEmpty())
        assertEquals(VirtualSourcePhase.NEW, restored.statuses(listOf(old)).single().phase)
    }

    @Test
    fun `the index skips its own database files when scanning Luna storage`() = runBlocking {
        val path = requireNotNull(context.getDatabasePath(VIRTUAL_INDEX_DATABASE_NAME).parentFile)
        val other = path.resolve("Other").apply { mkdirs() }
        other.resolve(VIRTUAL_INDEX_DATABASE_NAME).writeText("ordinary file")
        val local = LocalStorageProvider(listOf(LocalRoot("databases", "Databases", path)))
        val source = VirtualFolderSource(local.root("databases"), "Databases")
        val folder = VirtualFolder(title = "All", roots = listOf(source.ref))
        val index = VirtualFolderIndex(context, ProviderRegistry(listOf(local)))
        index.scan(source)

        val matches = index.query(listOf(source), folder, includeHidden = true).matches.filter { !it.entry.directory }
        assertEquals(listOf("Databases/Other"), matches.map { it.location })
        assertEquals(VIRTUAL_INDEX_DATABASE_NAME, matches.single().entry.name)
    }

    @Test
    fun `network indexing requires refresh and excludes unknown content from negative rules`() = runBlocking {
        val storage = CountingProvider("network", network = true)
        val ref = storage.files.file(storage.root, "readme.txt", "private")
        val source = VirtualFolderSource(storage.root, "Network", fullText = true, ocr = true)
        val index = VirtualFolderIndex(context, ProviderRegistry(listOf(storage)))

        index.scan(source)
        index.refreshAffected(listOf(source), setOf(storage.root))
        assertTrue(storage.listed.isEmpty())
        index.scan(source, explicit = true)
        val folder = VirtualFolder(title = "All", roots = listOf(source.ref))
        assertEquals(listOf(ref), index.query(listOf(source), folder).matches.map { it.entry.ref })
        val listings = storage.listed.toList()
        index.markChanged(setOf(ref))
        index.refreshAffected(listOf(source), setOf(storage.root))
        assertTrue(index.statuses(listOf(source)).single().stale)
        assertEquals(listings, storage.listed)
        index.scan(source, explicit = true)
        assertTrue(index.statuses(listOf(source)).none { it.stale })
        val negative = VirtualFolderRule.Group(VirtualRuleMode.NONE, listOf(contents("private")))
        assertTrue(index.query(listOf(source), folder.copy(rule = negative)).matches.isEmpty())
        assertEquals(0, storage.reads)
    }

    @Test
    fun `locked vault index disappears across mounts with the same provider identity`() = runBlocking {
        val storage = CountingProvider("vault-test")
        val file = storage.files.file(storage.root, "secret.txt", "recognizable text")
        storage.unavailable = storage.files.folder(storage.root, "Private folder")
        val source = VirtualFolderSource(storage.root, "Vault", fullText = true)
        val folder = VirtualFolder(title = "Vault", roots = listOf(source.ref))
        val registry = ProviderRegistry(listOf(storage))
        val index = VirtualFolderIndex(context, registry)
        index.scan(source)
        assertEquals(listOf(file), index.query(listOf(source), folder).matches.filter { !it.entry.directory }.map { it.entry.ref })
        assertEquals(storage.unavailable, index.failures(source.ref).single().ref)
        assertFalse(context.getDatabasePath(VIRTUAL_INDEX_DATABASE_NAME).exists())

        registry.unregister(storage)
        index.lockVault(storage.id)
        assertTrue(index.query(listOf(source), folder).matches.isEmpty())
        assertTrue(index.failures(source.ref).isEmpty())
        registry.register(storage)
        assertEquals(VirtualSourcePhase.NEW, index.statuses(listOf(source)).single().phase)
    }

    private fun contents(value: String) =
        VirtualFolderRule.Predicate(VirtualRuleField.CONTENT, VirtualRuleOperator.CONTAINS, value)

    private class CountingProvider private constructor(val files: MemoryStorageProvider, network: Boolean) :
        StorageProvider by files {
        constructor(id: String, network: Boolean = false) : this(MemoryStorageProvider(id), network)

        val root: NodeRef get() = files.root
        override val features = files.features + if (network) setOf(Feature.NETWORK) else emptySet()
        val listed = mutableListOf<NodeRef>()
        var reads = 0
        val hidden = mutableSetOf<NodeRef>()
        val media = mutableSetOf<NodeRef>()
        val brokenMetadata = mutableSetOf<NodeRef>()
        var interrupt: NodeRef? = null
        var unavailable: NodeRef? = null

        override fun list(parent: NodeRef, complete: Boolean): Flow<List<Entry>> = flow {
            listed += parent
            if (parent == unavailable) throw StorageException(StorageError.DISCONNECTED, "Volume removed private-token")
            if (parent == interrupt) {
                currentCoroutineContext().cancel()
                currentCoroutineContext().ensureActive()
            }
            files.list(parent, complete).collect { batch ->
                emit(batch.map { it.copy(hidden = it.hidden || it.ref in hidden,
                    mimeType = if (it.ref in media) "audio/mpeg" else it.mimeType) })
            }
        }

        override suspend fun openRead(ref: NodeRef): InputStream {
            reads++
            return files.openRead(ref)
        }

        override suspend fun openChannel(ref: NodeRef): SeekableByteChannel? {
            if (ref in brokenMetadata) throw RuntimeException("setDataSource failed: status = 0x80000000")
            return files.openChannel(ref)
        }
    }
}
