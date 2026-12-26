package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

class ParallelReadTest {
    private val left = MemoryStorageProvider("left")
    private val right = MemoryStorageProvider("right")

    private class Gate {
        private val paired = CompletableDeferred<Unit>()
        private val active = AtomicInteger()
        val maximum = AtomicInteger()
        suspend fun overlap() {
            val count = active.incrementAndGet()
            maximum.updateAndGet { maxOf(it, count) }
            if (count == 2) paired.complete(Unit)
            try { paired.await(); yield() } finally { active.decrementAndGet() }
        }
    }

    private val listings = Gate()
    private var reads = Gate()

    @Test fun cancelledReadStopsSiblingsEvenWhenResultsAreConsumedInOrder() = exercise { _, _ ->
        for (ordered in listOf(false, true)) {
            val started = CompletableDeferred<Unit>()
            val blocked: suspend () -> Unit = {
                started.complete(Unit)
                awaitCancellation()
            }
            val cancelled: suspend () -> Unit = {
                started.await()
                throw CancellationException("Provider closed")
            }
            val failure = runCatching {
                withTimeout(1500) {
                    if (ordered) coroutineScope {
                        val reads = OrderedReads<Unit>(this) { fail("Cancelled read delivered") }
                        reads.submit(left.root, blocked)
                        reads.submit(right.root, cancelled)
                        reads.finish()
                    } else readBoth(left.root, right.root, cancelled, blocked)
                }
            }.exceptionOrNull()
            assertTrue(failure.toString(), failure is CancellationException)
            assertEquals("Provider closed", failure?.message)
            assertFalse(requireNotNull(OperationControl.current).cancelled)
        }
    }

    private fun provider(data: MemoryStorageProvider, gateListings: Boolean = false) = object : StorageProvider by data {
        override fun concurrency(ref: NodeRef) = StorageConcurrency(id, StorageKind.LOCAL, null, read = true)
        override fun list(parent: NodeRef, complete: Boolean) = data.list(parent, complete).onStart {
            if (gateListings) listings.overlap()
        }
        override suspend fun openRead(ref: NodeRef) = data.openRead(ref).also {
            if (data.stat(ref).name != "list.sha256") reads.overlap()
        }
    }

    private fun exercise(gateListings: Boolean = false, block: suspend (ProviderRegistry, CoroutineDispatcher) -> Unit) = runBlocking {
        val registry = ProviderRegistry(listOf(provider(left, gateListings), provider(right, gateListings)))
        withTimeout(5_000) {
            withContext(OperationControl(registry)) {
                block(registry, currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher)
            }
        }
    }

    @Test fun `comparison overlaps the two folder walks and hashes and preserves path order`() = exercise(true) { registry, dispatcher ->
        for (name in listOf("b", "a")) {
            left.file(left.root, name, name)
            right.file(right.root, name, "a")
        }
        val result = FolderComparison(registry, dispatcher).compare(left.root, right.root, verifyContents = true)
        assertEquals(2, listings.maximum.get())
        assertEquals(2, reads.maximum.get())
        assertEquals(listOf("a", "b"), result.rows.map { it.path.single() })
        assertEquals(listOf(FolderDifferenceKind.MATCH, FolderDifferenceKind.CHANGED), result.rows.map { it.kind })
    }

    @Test fun `writing and checking manifests preserve input order with concurrent reads`() = exercise { registry, _ ->
        val names = List(9) { "item$it" }
        names.forEach { left.file(left.root, it, it) }
        val out = ByteArrayOutputStream()
        val checksums = Sha256Manifest(registry)
        checksums.write(left.root, null, out)
        assertEquals(2, reads.maximum.get())
        assertEquals(names, out.toString().trimEnd().lines().map { it.substringAfter("  ") })
        val manifest = left.file(left.root, "list.sha256", out.toString())
        reads = Gate()
        val results = checksums.verify(manifest, left.root)
        assertEquals(2, reads.maximum.get())
        assertEquals(names, results.map { it.path })
        assertTrue(results.all { it.status == ChecksumStatus.MATCH })
    }

    @Test fun `content search overlaps reads without exceeding the result cap or reordering matches`() = exercise { registry, _ ->
        repeat(8) { left.file(left.root, "file$it", "abc") }
        val events = SearchEngine(registry).search(left.root, SearchFilter(text = "a", maxResults = 3)).toList()
        assertEquals(2, reads.maximum.get())
        assertEquals(listOf("file0", "file1", "file2"), events.filterIsInstance<SearchEvent.Batch>().flatMap { it.entries }.map { it.name })
        assertEquals(SearchEvent.Complete(3, 3, true), events.last())
    }

    @Test fun `a comparison failure interrupts the other listing without cancelling unrelated reads`() = runBlocking {
        val open = CompletableDeferred<Unit>()
        val aborted = CompletableDeferred<Unit>()
        val blocked = object : StorageProvider by provider(left) {
            override fun list(parent: NodeRef, complete: Boolean): Flow<List<Entry>> = flow {
                requireNotNull(OperationControl.current).onCancel { aborted.complete(Unit) }.use {
                    open.complete(Unit)
                    withContext(NonCancellable) { withTimeout(2_000) { aborted.await() } }
                }
            }
        }
        val failed = object : StorageProvider by provider(right) {
            override fun list(parent: NodeRef, complete: Boolean): Flow<List<Entry>> = flow {
                open.await()
                throw StorageException(StorageError.IO, "Listing failed")
            }
        }
        val registry = ProviderRegistry(listOf(blocked, failed))
        val control = OperationControl(registry)
        val failure = runCatching {
            withTimeout(5_000) { withContext(control) { FolderComparison(registry).compare(left.root, right.root) } }
        }.exceptionOrNull()
        assertTrue(failure.toString(), failure is StorageException)
        assertTrue(aborted.isCompleted)
        assertFalse(control.cancelled)
    }

    @Test fun `folder sizing prefetches selected siblings with ordered progress`() = exercise(true) { registry, dispatcher ->
        val folders = List(5) { left.folder(left.root, "folder$it").also { parent -> left.file(parent, "file", "a") } }
        val totals = FolderSizer(registry, dispatcher).measure(folders, 0).toList()
        assertEquals(2, listings.maximum.get())
        assertEquals(FolderTotals(files = 5, bytes = 5, complete = true), totals.last())
        assertTrue(totals.zipWithNext().all { (first, second) -> first.files <= second.files })
    }
}
