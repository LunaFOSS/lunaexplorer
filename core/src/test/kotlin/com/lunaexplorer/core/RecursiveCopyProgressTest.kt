package com.lunaexplorer.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecursiveCopyProgressTest {
    private val source = MemoryStorageProvider("source")
    private val target = MemoryStorageProvider("target")
    private val engine = OperationEngine(ProviderRegistry(listOf(source, target)))

    @Test fun `recursive copy counts files without pre-scanning or changing batch and byte progress`() = runBlocking {
        val album = source.folder(source.root, "album")
        source.file(album, "one", "abc")
        val nested = source.folder(album, "nested")
        source.file(nested, "two", "")
        source.folder(nested, "empty")
        source.file(album, "three", "de")
        val standalone = source.file(source.root, "alone", "a")
        val more = source.folder(source.root, "more")
        source.file(more, "four", "x")
        val events = mutableListOf<OperationEvent.Progress>()
        val result = engine.run(OperationRequest(type = OperationType.COPY, sources = listOf(album, standalone, more),
            destination = target.root, verify = true)) {
            if (it is OperationEvent.Progress) {
                if (events.isEmpty()) assertEquals(1, source.listings)
                events += it
            }
        }
        assertTrue(result.outcomes.toString(), result.successful)
        val first = events.filter { it.source == album && it.phase != ProgressPhase.CHECKING_ORIGINAL }
        assertEquals(OperationCounts(0, 6), events.first { it.phase == ProgressPhase.CHECKING_ORIGINAL }.counts)
        assertTrue(first.all { it.completedItems == 0 && it.totalItems == 3 })
        assertEquals((0..3).map { OperationCounts(it, files = true) }, first.map { it.counts }.distinct())
        assertEquals(listOf(0, 1, 2), first.filter { it.phase == ProgressPhase.VERIFYING && it.phaseBytes == 0L }
            .map { it.counts?.completed })
        assertEquals(5L, first.last().bytesCopied)
        assertEquals(5L, first.last().phaseTotal)
        assertNull(first.last().totalBytes)
        val single = events.last { it.source == standalone }
        assertNull(single.counts)
        assertEquals(1, single.completedItems)
        assertEquals(1L, single.totalBytes)
        assertEquals(OperationCounts(0, files = true), events.first { it.source == more }.counts)
        assertEquals(OperationCounts(1, files = true), events.last { it.phase == ProgressPhase.VERIFYING }.counts)
        assertEquals(2, events.last().completedItems)
    }

    @Test fun `a merging move shares the running copy count across nested sessions`() = runBlocking {
        val folder = source.folder(source.root, "folder")
        source.file(folder, "one", "a")
        val nested = source.folder(folder, "nested")
        source.file(nested, "two", "bb")
        source.file(source.folder(nested, "new"), "three", "ccc")
        target.folder(target.folder(target.root, "folder"), "nested")
        val copies = mutableListOf<OperationEvent.Progress>()
        val result = engine.run(OperationRequest(type = OperationType.MOVE, sources = listOf(folder),
            destination = target.root, conflictPolicy = ConflictPolicy.MERGE)) {
            if (it is OperationEvent.Progress && it.phase == ProgressPhase.COPYING) copies += it
        }
        assertTrue(result.outcomes.toString(), result.successful)
        assertFalse(source.exists(folder))
        assertTrue(copies.all { it.source == folder && it.completedItems == 0 && it.totalItems == 1 })
        assertEquals((0..3).map { OperationCounts(it, files = true) }, copies.map { it.counts }.distinct())
        assertEquals(6L, copies.last().bytesCopied)
    }

    @Test fun `a failed verification in a merge does not increment the next file's count`() = runBlocking {
        val folder = source.folder(source.root, "folder")
        val bad = source.file(folder, "bad", "bad")
        source.file(folder, "good", "good")
        target.folder(target.root, "folder")
        target.corruptStageReads = true
        val events = mutableListOf<OperationEvent.Progress>()
        val result = engine.run(OperationRequest(type = OperationType.COPY, sources = listOf(folder),
            destination = target.root, verify = true, conflictPolicy = ConflictPolicy.MERGE)) {
            if (it is OperationEvent.ItemFinished && it.outcome.source == bad) target.corruptStageReads = false
            if (it is OperationEvent.Progress && it.currentName == "good") events += it
        }
        assertFalse(result.successful)
        assertEquals(OperationCounts(0, files = true), events.first().counts)
        assertEquals(OperationCounts(1, files = true), events.last().counts)
    }
}
