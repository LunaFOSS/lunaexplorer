package com.lunaexplorer.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class StreamingFolderSizerTest {
    private val storage = MemoryStorageProvider("stream")
    private val root = storage.root

    private fun provider(rows: suspend FlowCollector<List<Entry>>.(NodeRef) -> Unit) =
        object : StorageProvider by storage, SizeListing {
            override fun concurrency(ref: NodeRef) = StorageConcurrency(id, StorageKind.LOCAL, null, read = true)
            override fun list(parent: NodeRef, complete: Boolean): Flow<List<Entry>> =
                throw AssertionError("Used the full browser listing")
            override fun listForSize(parent: NodeRef) = flow<List<Entry>> { rows(parent) }
        }

    private fun file(name: String, size: Long?) = Entry(NodeRef(storage.id, name), name, false, size)
    private fun folder(name: String) = Entry(NodeRef(storage.id, name), name, true, capabilities = setOf(Capability.LIST))

    @Test fun reportsTheFirstBatchWhileTheDirectoryIsStillBeingRead() = runBlocking {
        val counted = CompletableDeferred<Unit>()
        val local = provider {
            emit(List(128) { file("file$it", 7) })
            counted.await()
            for (start in 128 until 50_000 step 128) {
                emit(List(minOf(128, 50_000 - start)) { file("file" + (start + it), 7) })
            }
        }
        val registry = ProviderRegistry(listOf(local))
        val updates = mutableListOf<FolderTotals>()
        withTimeout(5_000) {
            OperationControl(registry).runCancellable {
                FolderSizer(registry).measure(listOf(root), 0).collect {
                    updates.add(it)
                    if (it.files == 128L && !it.complete) counted.complete(Unit)
                }
            }
        }
        assertEquals(FolderTotals(files = 50_000, bytes = 350_000, complete = true), updates.last())
        assertTrue(updates.dropLast(1).none { it.complete })
        assertTrue(updates.zipWithNext().all { (a, b) -> a.files <= b.files && a.bytes <= b.bytes })
        assertTrue(updates.size < 500)
    }

    @Test fun handlesPartialListingsCyclesOverlapsLinksAndDeniedFoldersWithOneReadSlot() = runBlocking {
        val known = file(".known", 3)
        val nested = folder("nested")
        val loose = storage.file(root, "loose", "ok")
        val visited = mutableListOf<NodeRef>()
        val local = provider { parent ->
            visited += parent
            assertNull(requireNotNull(OperationControl.current).tryExtra(parent))
            when (parent) {
                root -> {
                    emit(listOf(known, file("unknown", null), nested, folder("link").copy(link = true, size = 99)))
                    emit(listOf(known, folder("cycle").copy(ref = root), folder("denied").copy(capabilities = emptySet())))
                }
                nested.ref -> {
                    emit(listOf(file("partial", 7)))
                    throw StorageException(StorageError.IO, "Incomplete listing")
                }
                else -> throw AssertionError("Unexpected directory")
            }
        }
        val registry = ProviderRegistry(listOf(local))
        val totals = withTimeout(5_000) {
            OperationControl(registry, TransferLimits(local = 1)).runCancellable {
                FolderSizer(registry).measure(listOf(root, nested.ref, known.ref, loose)).last()
            }
        }
        assertEquals(listOf(root, nested.ref), visited)
        assertEquals(FolderTotals(files = 5, folders = 2, bytes = 12, unknownSizes = 1, unreadable = 6,
            complete = true), totals)
    }

    @Test fun mixedSelectionsNeverPrefetchAStreamingListingAsBrowserRows() = runBlocking {
        val data = MemoryStorageProvider("other")
        data.file(data.root, "file", "abc")
        val other = object : StorageProvider by data {
            override fun concurrency(ref: NodeRef) = StorageConcurrency(id, StorageKind.LOCAL, null, read = true)
        }
        val local = provider { emit(listOf(file("local", 5))) }
        val registry = ProviderRegistry(listOf(other, local))
        val totals = OperationControl(registry).runCancellable {
            FolderSizer(registry).measure(listOf(data.root, root), 0).last()
        }
        assertEquals(FolderTotals(files = 2, bytes = 8, complete = true), totals)
    }

    @Test fun cancelledStreamingListingsNeverReturnACompletedTotal() = runBlocking {
        val local = provider {
            emit(listOf(file("first", 2)))
            throw CancellationException("Stopped")
        }
        val updates = mutableListOf<FolderTotals>()
        try {
            FolderSizer(ProviderRegistry(listOf(local))).measure(listOf(root), 0).toList(updates)
            fail("Cancellation swallowed")
        } catch (cancelled: CancellationException) {
            assertEquals("Stopped", cancelled.message)
        }
        assertTrue(updates.none { it.complete })
    }

    @Test fun leavingAfterOneBatchClosesTheListingAndReleasesItsSlot() = runBlocking {
        val closed = CompletableDeferred<Unit>()
        val local = provider {
            try {
                emit(listOf(file("first", 2)))
                awaitCancellation()
            } finally {
                closed.complete(Unit)
            }
        }
        val registry = ProviderRegistry(listOf(local))
        withTimeout(5_000) {
            OperationControl(registry, TransferLimits(local = 1)).runCancellable { control ->
                val first = FolderSizer(registry).measure(listOf(root), 0).first()
                assertEquals(FolderTotals(files = 1, bytes = 2), first)
                closed.await()
                requireNotNull(control.tryExtra(root)).close()
            }
        }
    }

    @Test fun depthLimitSkipsFilesAndFoldersBeyondTheBoundary() = runBlocking {
        val local = provider { parent ->
            val depth = if (parent == root) 0 else parent.key.toInt()
            assertTrue(depth <= 256)
            emit(listOf(file("file$depth", 1), folder((depth + 1).toString())))
        }
        val totals = FolderSizer(ProviderRegistry(listOf(local))).measure(listOf(root)).last()
        assertEquals(FolderTotals(files = 256, folders = 256, bytes = 256, unreadable = 2, complete = true), totals)
    }
}
