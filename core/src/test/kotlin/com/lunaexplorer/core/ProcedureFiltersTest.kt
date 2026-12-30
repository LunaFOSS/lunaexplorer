package com.lunaexplorer.core

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

class ProcedureFiltersTest {
    private val storage = MemoryStorageProvider("device")
    private val inbox = storage.folder(storage.root, "Inbox")
    private val registry = ProviderRegistry(listOf(storage))
    private val names = ProcedureNames(LocalDateTime.of(2026, 12, 13, 12, 0))
    private val annotations = mutableMapOf<NodeRef, FileAnnotation>()
    private var snapshots = 0
    private val tags = object : ProcedureTags {
        override suspend fun snapshot(): Map<NodeRef, FileAnnotation> {
            snapshots++
            return annotations.toMap()
        }
        override suspend fun tagged(tag: String) = annotations.filterValues { tag in it.tags }.keys
        override suspend fun change(refs: List<NodeRef>, tag: String, add: Boolean) = fail("Selection modified tags")
    }

    private fun step(vararg rules: ProcedureRule, mode: ProcedureFilterMode = ProcedureFilterMode.ALL,
        matchCase: Boolean = false, kind: ProcedureEntryKind = ProcedureEntryKind.FILES, pattern: String? = "*"): ProcedureStep {
        val source = ProcedureSource(ProcedureLocation.currentFolder(listOf("Inbox")), pattern, recursive = true,
            kind = kind, filters = ProcedureFilters(mode, rules.toList(), matchCase))
        return listOf(ProcedureStep(OperationType.DELETE, listOf(source))).inFolder(storage.root).single()
    }

    private suspend fun checkSelection(step: ProcedureStep, vararg expected: NodeRef) {
        val preview = ProcedurePreview(registry, tags).inspect(listOf(step), names).single()
        assertNull(preview.problem)
        assertEquals(expected.toSet(), preview.sources.map { it.entry.ref }.toSet())
        val planned = ProcedurePlanner(registry, tags).plan(step, names)
        assertEquals(expected.toSet(), planned.flatMap { it.sources }.toSet())
    }

    @Test fun `new tag filters use exact search identity and saved text comparisons keep their case rules`() = runBlocking {
        val upper = storage.file(inbox, "a", "")
        val lower = storage.file(inbox, "b", "")
        val other = storage.file(inbox, "c", "")
        annotations[upper] = FileAnnotation(setOf("Work", "Keep"))
        annotations[lower] = FileAnnotation(setOf("keep"))
        annotations[other] = FileAnnotation(setOf("Keeping"))
        val exact = ProcedureRule(ProcedureField.TAG, ProcedureField.TAG.operators.first(), "Keep")
        val search = SearchFilter(tag = "Keep")
        val matching = annotations.keys.filter { search.matches(storage.stat(it), annotations[it]) }
        checkSelection(step(exact), *matching.toTypedArray())
        checkSelection(step(exact, mode = ProcedureFilterMode.NONE), lower, other)
        fun add(tag: String) = ProcedureStep(sources = listOf(ProcedureSource(ProcedureLocation(other))),
            tagAction = ProcedureTagAction(ProcedureTagChange.ADD, tag))
        val preview = ProcedurePreview(registry, tags).inspect(listOf(add("keep"), add("Keep"), step(exact)), names)
        assertEquals(listOf(2), preview.last().affectedBy)

        val saved = Json.decodeFromString<ProcedureRule>("""{"field":"TAG","operator":"EQUALS","value":"Keep"}""")
        checkSelection(step(saved), upper, lower)
        checkSelection(step(saved, matchCase = true), upper)
        checkSelection(step(saved, mode = ProcedureFilterMode.NONE), other)
    }

    @Test fun `relative paths start at the selected child and custom patterns share the run date`() = runBlocking {
        val album = storage.folder(inbox, "Albums")
        val trip = storage.folder(album, "Trip")
        val photo = storage.file(trip, "2026-12-13-01.JPG", "a")
        val other = storage.file(trip, "2026-12-13-02.jpeg", "b")
        storage.file(album, "2026-12-13-03.jpg", "c")
        storage.file(trip, "2026-12-12-01.jpg", "d")
        storage.file(trip, "2026-12-13-04.jpg.tmp", "e")
        val path = ProcedureRule(ProcedureField.RELATIVE_PATH, ProcedureOperator.STARTS_WITH, "Albums/Trip/")
        val stamp = ProcedureRule(ProcedureField.NAME, ProcedureOperator.PATTERN, "{date}-??.*")
        val extension = ProcedureRule(ProcedureField.EXTENSION, ProcedureOperator.REGEX, "^jpe?g$")

        checkSelection(step(path, stamp, extension), photo, other)
        checkSelection(step(path, stamp, extension, matchCase = true), other)
        checkSelection(step(path.copy(value = "albums/trip/"), stamp, extension, matchCase = true))
        assertEquals(0, snapshots)
    }

    @Test fun `any and none combine hidden and file type rules inside the source pattern and item kind`() = runBlocking {
        val video = storage.file(inbox, ".clip.MKV", "movie")
        val audio = storage.file(inbox, "clip.mp3", "song")
        val photo = storage.file(inbox, "clip.jpg", "image")
        storage.file(inbox, ".clip.txt", "text")
        storage.file(inbox, "other.mp3", "unrelated")
        val hidden = ProcedureRule(ProcedureField.HIDDEN, ProcedureOperator.EQUALS, "Yes")
        val music = ProcedureRule(ProcedureField.FILE_TYPE, ProcedureOperator.EQUALS, ProcedureEntryKind.AUDIO.label)
        fun clips(mode: ProcedureFilterMode) =
            step(hidden, music, mode = mode, kind = ProcedureEntryKind.MEDIA, pattern = "*clip.*")

        checkSelection(clips(ProcedureFilterMode.ANY), video, audio)
        checkSelection(clips(ProcedureFilterMode.NONE), photo)
        checkSelection(clips(ProcedureFilterMode.ALL))
    }

    @Test fun `size and age compare metadata at inclusive boundaries and skip unavailable values`() = runBlocking {
        val fresh = storage.file(inbox, "new", "abc")
        val old = storage.file(inbox, "old", "abcde")
        storage.file(inbox, "small", "ab")
        storage.file(inbox, "large", "abcdef")
        val unknown = storage.file(inbox, "unknown", "abc")
        val cutoff = names.timeMillis - 86_400_000L
        registry.register(object : StorageProvider by storage {
            override fun list(parent: NodeRef, complete: Boolean) = storage.list(parent, complete).map { batch ->
                batch.map { entry ->
                    when (entry.ref) {
                        old -> entry.copy(modified = cutoff - 1)
                        unknown -> entry.copy(size = null, modified = null)
                        else -> entry.copy(modified = cutoff)
                    }
                }
            }
        })
        val min = ProcedureRule(ProcedureField.SIZE, ProcedureOperator.AT_LEAST, "3")
        val max = ProcedureRule(ProcedureField.SIZE, ProcedureOperator.AT_MOST, "5")
        val recent = ProcedureRule(ProcedureField.MODIFIED, ProcedureOperator.WITHIN_DAYS, "1")
        checkSelection(step(min, max), fresh, old)
        checkSelection(step(min, max, recent), fresh)
        checkSelection(step(recent.copy(operator = ProcedureOperator.OLDER_THAN_DAYS)), old)
    }

    @Test fun `tag and comment predicates share one snapshot per selection and keep literal spaces`() = runBlocking {
        val receipt = storage.file(inbox, "receipt.png", "first")
        val invoice = storage.file(inbox, "invoice.pdf", "second")
        val bare = storage.file(inbox, "bare.txt", "third")
        annotations[receipt] = FileAnnotation(setOf("Work", "To Review"), " pending ")
        annotations[invoice] = FileAnnotation(setOf("To Review"), "pending")
        annotations[bare] = FileAnnotation(comment = " pending ")
        val tag = ProcedureRule(ProcedureField.TAG, ProcedureOperator.ENDS_WITH, "review")
        val comment = ProcedureRule(ProcedureField.COMMENT, ProcedureOperator.EQUALS, " pending ")
        val selection = step(tag, comment)
        val source = selection.sources.single()
        checkSelection(selection.copy(sources = listOf(source.copy(pattern = "*.png"), source.copy(pattern = "*.pdf"))), receipt)
        assertEquals(2, snapshots)
        checkSelection(step(tag, comment, matchCase = true))
        annotations[bare] = FileAnnotation(setOf("review"), " pending ")
        checkSelection(selection, receipt, bare)
    }

    @Test fun `MIME rules use the provider type and preserve a separate tag requirement`() = runBlocking {
        val image = storage.file(inbox, "untitled", "a")
        val document = storage.file(inbox, "scan.jpg", "b")
        storage.file(inbox, "unmarked", "c")
        for (ref in listOf(image, document)) annotations[ref] = FileAnnotation(setOf("Publish"))
        registry.register(object : StorageProvider by storage {
            override fun list(parent: NodeRef, complete: Boolean) = storage.list(parent, complete).map { batch ->
                batch.map { it.copy(mimeType = if (it.ref == document) "application/pdf" else "image/avif") }
            }
        })
        val images = step(ProcedureRule(ProcedureField.MIME_TYPE, ProcedureOperator.STARTS_WITH, "image/"))
        checkSelection(images.copy(sources = listOf(images.sources.single().copy(tag = "Publish"))), image)
    }

    @Test fun `preview flags a custom tag selection that can change after an earlier add tag step`() = runBlocking {
        val file = storage.file(inbox, "candidate.txt", "text")
        val add = ProcedureStep(sources = listOf(ProcedureSource(ProcedureLocation(file))),
            tagAction = ProcedureTagAction(ProcedureTagChange.ADD, "Review today"))
        val filtered = step(ProcedureRule(ProcedureField.TAG, ProcedureOperator.STARTS_WITH, "review"))
        val row = ProcedurePreview(registry, tags).inspect(listOf(add, filtered), names).last()
        assertNull(row.problem)
        assertTrue(row.sources.isEmpty())
        assertEquals(listOf(1), row.affectedBy)
    }

    @Test fun `unavailable annotations cannot expand a negative tag filter to every file`() {
        storage.file(inbox, "safe.txt", "text")
        val excluded = step(ProcedureRule(ProcedureField.TAG, ProcedureOperator.EQUALS, "Keep"), mode = ProcedureFilterMode.NONE)
        assertThrows(IllegalStateException::class.java) { runBlocking { ProcedurePlanner(registry).plan(excluded) } }
        val row = runBlocking { ProcedurePreview(registry).inspect(listOf(excluded)).single() }
        assertNotNull(row.problem)
        assertTrue(row.sources.isEmpty())
    }

    @Test fun `invalid rules and filters hidden on direct items are rejected before browsing`() {
        for (rule in listOf(
            ProcedureRule(ProcedureField.NAME, ProcedureOperator.CONTAINS, ""),
            ProcedureRule(ProcedureField.NAME, ProcedureOperator.REGEX, "["),
            ProcedureRule(ProcedureField.SIZE, ProcedureOperator.CONTAINS, "123"),
            ProcedureRule(ProcedureField.SIZE, ProcedureOperator.AT_LEAST, "-1"),
            ProcedureRule(ProcedureField.MODIFIED, ProcedureOperator.WITHIN_DAYS, Long.MAX_VALUE.toString()),
            ProcedureRule(ProcedureField.HIDDEN, ProcedureOperator.EQUALS, "perhaps"),
            ProcedureRule(ProcedureField.FILE_TYPE, ProcedureOperator.EQUALS, "invalid"),
        )) assertThrows(IllegalArgumentException::class.java) { step(rule) }
        assertThrows(IllegalArgumentException::class.java) { step(ProcedureRule(value = "item"), pattern = null) }
        assertEquals(0, storage.listings)
    }
}
