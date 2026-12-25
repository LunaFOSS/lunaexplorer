package com.lunaexplorer.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RecursiveDeletionTest {
    private val data = MemoryStorageProvider("device")
    private val folder = data.folder(data.root, "folder")
    private val file = data.file(folder, "notes", "before")
    private val request = OperationRequest(type = OperationType.DELETE, sources = listOf(folder))

    private fun engine(provider: StorageProvider = data) = OperationEngine(ProviderRegistry(listOf(provider)))

    @Test fun providerReturningAnotherDocumentIdCannotRedirectDeletion() = runBlocking {
        val other = data.file(folder, "other", "other")
        val provider = object : StorageProvider by data, CheckedDeletion {
            override suspend fun statForDeletion(ref: NodeRef) = data.stat(if (ref == file) other else ref)
            override suspend fun deleteChecked(entry: Entry) = data.delete(entry.ref)
        }
        val result = engine(provider).run(request.copy(sources = listOf(file)))
        assertEquals(StorageError.CONFLICT, result.outcomes.last().error)
        assertTrue(data.exists(other))
        assertTrue(data.exists(file))
    }

    @Test fun sameSizeEditWithinOneTimestampTickIsKeptWhenMovingAnUnversionedVaultFile() = runBlocking {
        val vault = MemoryStorageProvider("${VAULT_PROVIDER_PREFIX}test")
        val source = vault.file(vault.root, "file", "before")
        val weak = object : StorageProvider by vault {
            override suspend fun stat(ref: NodeRef) = vault.stat(ref).copy(version = null, modified = 1000L)
        }
        val result = OperationEngine(ProviderRegistry(listOf(weak, data))).run(
            OperationRequest(type = OperationType.MOVE, sources = listOf(source), destination = data.root,
                vaultConfirmed = true, verify = false)
        ) { event ->
            if (event is OperationEvent.Journal && event.phase == JournalPhase.PUBLISHED) vault.setText(source, "edited")
        }
        assertFalse(result.successful)
        assertEquals("edited", vault.text(source))
        assertEquals("before", data.text(requireNotNull(data.childRef(data.root, "file"))))
    }

    @Test fun reusesThePreflightListingAndStillConfirmsEmptiness() = runBlocking {
        assertTrue(engine().run(request) {}.successful)
        assertEquals(2, data.listings)
        assertFalse(data.exists(folder))
    }

    @Test fun progressCountsNewlyDiscoveredChildrenAndWaitsForFolderRemoval() = runBlocking {
        repeat(4) { data.file(folder, "extra$it", "data") }
        data.listCap[folder] = 2
        val confirmed = mutableListOf<OperationCounts>()
        val phases = mutableListOf<OperationEvent.Progress>()
        val result = engine().run(request) {
            when (it) {
                is OperationEvent.Progress -> phases += it
                is OperationEvent.SourceChanged -> {
                    assertFalse(data.exists(it.source))
                    confirmed += requireNotNull(it.counts)
                }
                else -> Unit
            }
        }
        assertTrue(result.successful)
        assertEquals(ProgressPhase.SCANNING, phases.first().phase)
        assertNull(phases.first().counts?.total)
        assertEquals(OperationCounts(3), phases.last { it.phase == ProgressPhase.SCANNING }.counts)
        assertEquals(OperationCounts(0, 3), phases.first { it.phase == ProgressPhase.DELETING }.counts)
        assertEquals((1..6).toList(), confirmed.map { it.completed })
        assertEquals(listOf(3, 3, 5, 5, 6, 6), confirmed.map { it.total })
        assertEquals(4, data.listings)
    }

    @Test fun partialDeletionDoesNotCountFailedOrUnattemptedItems() = runBlocking {
        val blocked = data.file(folder, "blocked", "data")
        data.deleteFailures.add(blocked)
        val confirmed = mutableListOf<OperationCounts>()
        val result = engine().run(request) {
            if (it is OperationEvent.SourceChanged) confirmed += requireNotNull(it.counts)
        }
        assertFalse(result.successful)
        assertEquals(listOf(OperationCounts(1, 3)), confirmed)
        assertTrue(data.exists(blocked))
        assertTrue(data.exists(folder))
    }

    @Test fun removalAfterPublishingUsesTheExistingManifestAndReportsChecks() = runBlocking {
        for (type in listOf(OperationType.MOVE, OperationType.CREATE_ARCHIVE)) {
            val tree = data.folder(data.root, type.name)
            data.file(tree, "one", "first")
            data.file(tree, "two", "second")
            val target = MemoryStorageProvider("destination")
            val phases = mutableListOf<OperationEvent.Progress>()
            val confirmed = mutableListOf<OperationCounts>()
            val operation = OperationRequest(type = type, sources = listOf(tree), destination = target.root,
                name = "out.zip", archive = ArchiveSpec().takeIf { type == OperationType.CREATE_ARCHIVE },
                deleteAfterArchive = type == OperationType.CREATE_ARCHIVE)
            val result = OperationEngine(ProviderRegistry(listOf(data, target))).run(operation) {
                if (it is OperationEvent.Progress) phases += it
                if (it is OperationEvent.SourceChanged) confirmed += requireNotNull(it.counts)
            }
            assertTrue(result.outcomes.toString(), result.successful)
            assertTrue(phases.any { it.phase == ProgressPhase.CHECKING_ORIGINAL && it.counts?.total == 3 })
            if (type == OperationType.MOVE) {
                assertTrue(phases.any { it.phase == ProgressPhase.SCANNING && it.counts == OperationCounts(3) })
                assertTrue(phases.any { it.phase == ProgressPhase.CHECKING_DESTINATION && it.counts?.total == 3 })
            }
            assertTrue(phases.any { it.phase == ProgressPhase.DELETING && it.counts == OperationCounts(0, 3) })
            assertEquals((1..3).map { OperationCounts(it, 3) }, confirmed)
        }
    }

    @Test fun replacingADirectoryBeforeDescentStopsTheOperation() = runBlocking {
        var replaced = false
        val provider = object : StorageProvider by data {
            override suspend fun stat(ref: NodeRef) = data.stat(ref).let {
                if (replaced && ref == folder) it.copy(version = "replacement") else it
            }
        }
        val result = engine(provider).run(request) { event ->
            if (event is OperationEvent.Journal && event.phase == JournalPhase.DELETING_SOURCE) replaced = true
        }
        assertEquals(StorageError.CONFLICT, result.outcomes.last().error)
        assertEquals(StorageFailureDetail.Delete.CHANGED, result.outcomes.last().detail)
        assertTrue(data.exists(file))
    }

    @Test fun cancellationAfterIntentCannotDeleteTheFile() = runBlocking {
        try {
            engine().run(request) { event ->
                if (event is OperationEvent.Journal && event.source == file) throw CancellationException()
            }
            fail("Cancellation must propagate")
        } catch (_: CancellationException) { /* Expected. */ }
        assertTrue(data.exists(file))
    }

    @Test fun changedAfterChildJournalIsKept() = runBlocking {
        val result = engine().run(request) { event ->
            if (event is OperationEvent.Journal && event.phase == JournalPhase.DELETING_SOURCE && event.source == file) {
                data.setText(file, "edited")
            }
        }
        assertEquals(StorageError.CONFLICT, result.outcomes.last().error)
        assertTrue(data.exists(file))
    }

    @Test fun movesAndArchivingRecheckTheSourceAtProviderRemoval() = runBlocking {
        for (type in listOf(OperationType.MOVE, OperationType.CREATE_ARCHIVE)) {
            val source = data.file(folder, type.name, "before")
            val provider = object : StorageProvider by data, CheckedDeletion {
                // Simulate a remote edit between opening the delete session and the actual removal.
                override suspend fun delete(ref: NodeRef) {
                    if (ref == source) data.setText(ref, "changed during removal")
                    data.delete(ref)
                }

                override suspend fun deleteChecked(entry: Entry) {
                    if (entry.ref == source) data.setText(entry.ref, "changed during removal")
                    entry.requireSameForDeletion(data.stat(entry.ref))
                    data.delete(entry.ref)
                }
            }
            val target = MemoryStorageProvider("destination")
            val operation = OperationRequest(type = type, sources = listOf(source), destination = target.root,
                name = "saved.zip", archive = ArchiveSpec().takeIf { type == OperationType.CREATE_ARCHIVE },
                deleteAfterArchive = type == OperationType.CREATE_ARCHIVE)
            val error = try {
                OperationEngine(ProviderRegistry(listOf(provider, target))).run(operation).outcomes.last().error
            } catch (failure: StorageException) {
                // Deferred archive removal reports failure after the archive has been published.
                failure.reason
            }
            assertEquals(StorageError.CONFLICT, error)
            assertNotNull(target.childRef(target.root, "saved.zip"))
            assertTrue(data.exists(source))
        }
    }

    @Test fun aFolderRenamedDuringTheMoveIsKept() = runBlocking {
        val target = MemoryStorageProvider("destination")
        val result = OperationEngine(ProviderRegistry(listOf(data, target))).run(
            OperationRequest(type = OperationType.MOVE, sources = listOf(folder), destination = target.root)
        ) { event ->
            if (event is OperationEvent.SourceChanged && event.source == file) data.rename(folder, "keep")
        }
        assertFalse(result.successful)
        assertEquals(folder, data.childRef(data.root, "keep"))
    }

    @Test fun changingAChildIntoAFolderCannotExpandTheApprovedTree() = runBlocking {
        var swapped = false
        val provider = object : StorageProvider by data {
            override suspend fun stat(ref: NodeRef) = data.stat(ref).let {
                if (swapped && ref == file) it.copy(directory = true, link = true) else it
            }
        }
        val result = engine(provider).run(request) { event ->
            if (event is OperationEvent.Journal && event.phase == JournalPhase.DELETING_SOURCE) swapped = true
        }
        assertEquals(StorageError.CONFLICT, result.outcomes.last().error)
        assertTrue(data.exists(file))
    }
}
