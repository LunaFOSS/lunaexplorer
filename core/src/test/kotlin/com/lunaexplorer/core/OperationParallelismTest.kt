package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class OperationParallelismTest {
    private val input = MemoryStorageProvider("source")
    private val output = MemoryStorageProvider("target")

    @Test fun `archive creation holds the source and destination slots through streaming`() = runBlocking {
        val file = input.file(input.root, "first", "contents")
        val target = object : Endpoint(output) {
            override suspend fun openWrite(ref: NodeRef): java.io.OutputStream {
                val control = requireNotNull(OperationControl.current)
                for (node in listOf(file, ref)) {
                    checkNotNull(control.tryExtra(node)).use { assertNull(control.tryExtra(node)) }
                }
                return super.openWrite(ref)
            }
        }
        exercise(target = target) { engine, _ ->
            val result = engine.run(OperationRequest(type = OperationType.CREATE_ARCHIVE, sources = listOf(file),
                destination = output.root, name = "out.zip", archive = ArchiveSpec()))
            assertTrue(result.outcomes.toString(), result.successful)
        }
    }

    private open class Endpoint(val data: MemoryStorageProvider) : StorageProvider by data, CheckedDeletion {
        override fun concurrency(ref: NodeRef) = StorageConcurrency(id, StorageKind.LOCAL, null,
            read = true, write = true, delete = true)

        override suspend fun deleteChecked(entry: Entry) {
            entry.requireSameForDeletion(data.stat(entry.ref))
            data.delete(entry.ref)
        }
    }

    // The memory store is single threaded. Suspend real read/write/delete calls to observe overlap.
    private suspend fun exercise(source: StorageProvider = Endpoint(input), target: StorageProvider = Endpoint(output),
        block: suspend (OperationEngine, OperationControl) -> Unit) {
        val registry = ProviderRegistry(listOf(source, target))
        val engine = OperationEngine(registry, currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher)
        val control = OperationControl(registry, TransferLimits(), TransferPool())
        withTimeout(5_000) { withContext(control) { block(engine, control) } }
    }

    private class Gate {
        val paired = CompletableDeferred<Unit>()
        private var active = 0
        var maximum = 0
        suspend fun overlap() {
            active++
            maximum = maxOf(maximum, active)
            if (active == 2) paired.complete(Unit)
            try { paired.await(); yield() } finally { active-- }
        }
    }

    @Test fun `selected files overlap within the limit and keep selection order and journal isolation`() = runBlocking {
        val files = List(9) { input.file(input.root, "file$it", "abcd") }
        val gate = Gate()
        val target = object : Endpoint(output) {
            override suspend fun openWrite(ref: NodeRef) = super.openWrite(ref).also { gate.overlap() }
        }
        exercise(target = target) { engine, _ ->
            var inCallback = false
            var completed = 0
            val result = engine.run(OperationRequest(type = OperationType.COPY, sources = files, destination = output.root)) {
                assertFalse(inCallback)
                inCallback = true
                yield()
                if (it is OperationEvent.ItemFinished) completed++
                if (it is OperationEvent.Progress) assertEquals(completed, it.completedItems)
                inCallback = false
            }
            assertTrue(result.outcomes.toString(), result.successful)
            assertEquals(files, result.outcomes.map { it.source })
            assertEquals(files.size, completed)
            assertEquals(2, gate.maximum)
            assertFalse(output.hasStages())
        }
    }

    @Test fun `parallel child transfers wait for verification and preserve aggregate bytes before a folder move`() = runBlocking {
        val directory = input.folder(input.root, "folder")
        val nested = input.folder(directory, "nested")
        repeat(8) { input.file(nested, "file$it", "hello") }
        val gate = Gate()
        var verified = 0
        val target = object : Endpoint(output) {
            override suspend fun openWrite(ref: NodeRef) = super.openWrite(ref).also { gate.overlap() }
            override suspend fun openRead(ref: NodeRef) = super.openRead(ref).also { verified++ }
        }
        input.beforeDelete = { assertEquals(8, verified) }
        exercise(target = target) { engine, _ ->
            var bytes = 0L
            val result = engine.run(OperationRequest(type = OperationType.MOVE, sources = listOf(directory),
                destination = output.root, verify = true)) {
                if (it is OperationEvent.Progress) {
                    assertTrue(it.bytesCopied >= bytes)
                    bytes = it.bytesCopied
                }
            }
            assertTrue(result.outcomes.toString(), result.successful)
            assertEquals(40L, bytes)
            assertEquals(2, gate.maximum)
            assertFalse(input.exists(directory))
            assertNotNull(output.childRef(output.root, "folder"))
        }
    }

    @Test fun `case insensitive collisions respect the first item in the selection`() = runBlocking {
        output.caseInsensitive = true
        val a = input.file(input.root, "Photo", "first")
        val b = input.file(input.root, "photo", "second")
        val source = object : Endpoint(input) {
            override suspend fun openRead(ref: NodeRef) = super.openRead(ref).also { if (ref == a) yield() }
        }
        exercise(source = source) { engine, _ ->
            val result = engine.run(OperationRequest(type = OperationType.COPY, sources = listOf(a, b), destination = output.root))
            assertEquals(listOf(ItemStatus.SUCCESS, ItemStatus.CONFLICT), result.outcomes.map { it.status })
            assertEquals("first", output.text(requireNotNull(output.childRef(output.root, "photo"))))
        }
    }

    @Test fun `a destination without a write opt in keeps both top level and nested writes sequential`() = runBlocking {
        val folder = input.folder(input.root, "folder")
        val files = List(4) { input.file(input.root, "item$it", "a") }
        repeat(5) { input.file(folder, "item$it", "a") }
        var active = 0
        var writes = 0
        val target = object : Endpoint(output) {
            override fun concurrency(ref: NodeRef) = StorageConcurrency(id, StorageKind.LOCAL, null, read = true)
            override suspend fun openWrite(ref: NodeRef) = super.openWrite(ref).also {
                assertEquals(1, ++active)
                writes++
                yield()
                active--
            }
        }
        exercise(target = target) { engine, _ ->
            val result = engine.run(OperationRequest(type = OperationType.COPY, sources = files + folder, destination = output.root))
            assertTrue(result.successful)
            assertEquals(9, writes)
        }
    }

    @Test fun `deleting checked siblings overlaps and removes the parent last`() = runBlocking {
        val folder = input.folder(input.root, "folder")
        repeat(6) { input.file(folder, "child$it", "data") }
        val gate = Gate()
        val source = object : Endpoint(input) {
            override suspend fun deleteChecked(entry: Entry) {
                if (entry.directory) assertEquals(6, input.deleted.size)
                else gate.overlap()
                super.deleteChecked(entry)
            }
        }
        exercise(source) { engine, _ ->
            val counts = mutableListOf<Int>()
            val result = engine.run(OperationRequest(type = OperationType.DELETE, sources = listOf(folder))) {
                if (it is OperationEvent.SourceChanged) counts += requireNotNull(it.counts).completed
            }
            assertTrue(result.successful)
            assertEquals(2, gate.maximum)
            assertEquals((1..7).toList(), counts)
            assertEquals(folder, input.deleted.last())
        }
    }

    @Test fun `a provider cancellation interrupts a sibling that is blocking the next matching name`() = runBlocking {
        val opened = CompletableDeferred<Unit>()
        val interrupted = CompletableDeferred<Unit>()
        try {
            withTimeout(2_000) {
                coroutineScope {
                    val files = OperationFiles(this)
                    files.submit(3, "first", output) {
                        opened.complete(Unit)
                        try { awaitCancellation() } finally { interrupted.complete(Unit) }
                    }
                    files.submit(3, "second", output) {
                        opened.await()
                        throw CancellationException("Provider cancelled")
                    }
                    files.submit(3, "FIRST", output) { fail("Started another write to the same file") }
                    files.finish()
                }
            }
            fail("Expected provider cancellation")
        } catch (cancelled: CancellationException) {
            assertEquals("Provider cancelled", cancelled.message)
        }
        assertTrue(interrupted.isCompleted)
    }

    @Test fun `selected files share one checked deletion scope`() = runBlocking {
        val files = List(6) { input.file(input.root, "child$it", "abc") }
        val gate = Gate()
        var scopes = 0
        val source = object : Endpoint(input) {
            override suspend fun withDeletionScope(action: suspend () -> Unit) {
                scopes++
                action()
            }
            override suspend fun deleteChecked(entry: Entry) {
                gate.overlap()
                super.deleteChecked(entry)
            }
        }
        exercise(source) { engine, _ ->
            val result = engine.run(OperationRequest(type = OperationType.DELETE, sources = files))
            assertTrue(result.successful)
            assertEquals(1, scopes)
            assertEquals(2, gate.maximum)
            assertEquals(files.toSet(), input.deleted.toSet())
        }
    }

    @Test fun `stop cleanup interrupts the pending delete and journals retained staging data`() = runBlocking {
        val file = input.file(input.root, "original", "abc")
        val deleting = CompletableDeferred<Unit>()
        val target = object : Endpoint(output) {
            override suspend fun deleteChecked(entry: Entry) {
                deleting.complete(Unit)
                awaitCancellation()
            }
        }
        exercise(target = target) { engine, control ->
            coroutineScope {
                var leftover: NodeRef? = null
                val job = launch {
                    engine.run(OperationRequest(type = OperationType.MOVE, sources = listOf(file), destination = output.root)) {
                        if (it is OperationEvent.Progress && it.phase == ProgressPhase.COPYING) throw CancellationException()
                        if (it is OperationEvent.Journal && it.phase == JournalPhase.RETAINED_ARTIFACT) leftover = it.artifact
                    }
                }
                try { deleting.await() } finally { control.stopCleanup() }
                job.join()
                assertTrue(job.isCancelled)
                assertTrue(output.exists(requireNotNull(leftover)))
                assertTrue(input.exists(file))
            }
        }
    }

    @Test fun `cleanup leaves unexpected additions alone`() = runBlocking {
        val folder = input.folder(input.root, "folder")
        input.file(folder, "one", "data")
        exercise { engine, _ ->
            var external: NodeRef? = null
            val result = engine.run(OperationRequest(type = OperationType.COPY, sources = listOf(folder), destination = output.root)) {
                if (it is OperationEvent.Progress && it.phase == ProgressPhase.COPYING) throw java.io.IOException("read error")
                if (it is OperationEvent.Journal && it.phase == JournalPhase.CLEANUP) {
                    external = output.file(requireNotNull(it.artifact), "extra", "keep")
                }
            }
            assertEquals(ItemStatus.FAILED, result.outcomes.single().status)
            assertEquals(1, result.outcomes.single().artifacts.size)
            assertEquals("keep", output.text(requireNotNull(external)))
        }
    }

    @Test fun `a changed child of a published folder keeps every original when verification is off`() = runBlocking {
        val folder = input.folder(input.root, "folder")
        val a = input.file(folder, "a", "first")
        val b = input.file(folder, "b", "other")
        output.afterCommit = {
            val destination = requireNotNull(output.childRef(output.root, "folder"))
            output.setText(requireNotNull(output.childRef(destination, "a")), "newer")
        }
        exercise { engine, _ ->
            val result = engine.run(OperationRequest(type = OperationType.MOVE, sources = listOf(folder),
                destination = output.root, verify = false))
            assertEquals(ItemStatus.FAILED, result.outcomes.single().status)
            assertEquals("first", input.text(a))
            assertEquals("other", input.text(b))
        }
    }

    @Test fun `verified child replaced during cleanup is preserved even at the same size and address`() = runBlocking {
        val folder = input.folder(input.root, "folder")
        val nested = input.folder(folder, "nested")
        val file = input.file(nested, "a", "first")
        input.file(nested, "b", "other")
        output.commitFailure = StorageError.IO
        var changed: NodeRef? = null
        exercise { engine, _ ->
            val result = engine.run(OperationRequest(type = OperationType.MOVE, sources = listOf(folder),
                destination = output.root, verify = true)) {
                if (it is OperationEvent.Journal && it.phase == JournalPhase.CLEANUP) {
                    val child = requireNotNull(output.childRef(requireNotNull(it.artifact), "nested"))
                    changed = requireNotNull(output.childRef(child, "a")).also { target -> output.setText(target, "newer") }
                }
            }
            assertEquals(ItemStatus.FAILED, result.outcomes.single().status)
            assertTrue(result.outcomes.single().artifacts.isNotEmpty())
            assertEquals("newer", output.text(requireNotNull(changed)))
            assertEquals("first", input.text(file))
        }
    }

    @Test fun `cleanup never removes a replacement for a completed archive stage`() = runBlocking {
        val file = input.file(input.root, "selected", "first")
        output.commitFailure = StorageError.IO
        exercise { engine, _ ->
            var changed: NodeRef? = null
            val result = engine.run(OperationRequest(type = OperationType.CREATE_ARCHIVE, sources = listOf(file),
                destination = output.root, name = "out.zip", archive = ArchiveSpec(), verify = false)) {
                if (it is OperationEvent.Journal && it.phase == JournalPhase.CLEANUP) {
                    changed = requireNotNull(it.artifact).also { target -> output.setText(target, "replacement") }
                }
            }
            assertEquals(ItemStatus.FAILED, result.outcomes.single().status)
            assertEquals("replacement", output.text(requireNotNull(changed)))
            assertEquals("first", input.text(file))
        }
    }

    @Test fun `a replaced empty staging probe is retained on storage without rename`() = runBlocking {
        val file = input.file(input.root, "input", "data")
        output.canRename = false
        exercise { engine, _ ->
            var replacement: NodeRef? = null
            val result = engine.run(OperationRequest(type = OperationType.COPY, sources = listOf(file),
                destination = output.root)) {
                if (replacement == null && it is OperationEvent.Journal && it.phase == JournalPhase.CLEANUP) {
                    replacement = requireNotNull(it.artifact).also { probe -> output.setText(probe, "keep") }
                }
            }
            assertEquals(ItemStatus.FAILED, result.outcomes.single().status)
            assertEquals("keep", output.text(requireNotNull(replacement)))
        }
    }

    @Test fun `data from a read returning after cancellation does not reach the writer`() = runBlocking {
        val contents = "x".repeat(128 * 1024)
        val file = input.file(input.root, "input", contents)
        val source = object : Endpoint(input) {
            override suspend fun openRead(ref: NodeRef) = object : java.io.ByteArrayInputStream(contents.encodeToByteArray()) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    requireNotNull(OperationControl.current).cancel()
                    return super.read(b, off, len)
                }
            }
        }
        var writes = 0
        val target = object : Endpoint(output) {
            override suspend fun openWrite(ref: NodeRef) = object : ByteArrayOutputStream() {
                override fun write(b: ByteArray, off: Int, len: Int) { writes++ }
            }
        }
        val move = OperationRequest(type = OperationType.MOVE, sources = listOf(file), destination = output.root)
        val zip = move.copy(type = OperationType.CREATE_ARCHIVE, name = "bundle.zip", archive = ArchiveSpec(level = 0))
        for (request in listOf(move, zip)) exercise(source, target) { engine, _ ->
            val failure = runCatching { engine.run(request) }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(0, writes)
            assertTrue(input.exists(file))
            assertFalse(output.hasStages())
        }
    }

    @Test fun `a lost publication reply never causes a stable reference to delete the published output`() = runBlocking {
        val file = input.file(input.root, "original", "content")
        output.afterCommit = { throw CancellationException() }
        exercise { engine, _ ->
            for (type in listOf(OperationType.COPY, OperationType.CREATE_ARCHIVE)) {
                val name = if (type == OperationType.COPY) "copy" else "bundle.zip"
                val failure = runCatching {
                    engine.run(OperationRequest(type = type, sources = listOf(file), name = name,
                        destination = output.root, archive = if (type == OperationType.CREATE_ARCHIVE) ArchiveSpec() else null))
                }.exceptionOrNull()
                assertTrue(failure is CancellationException)
                assertNotNull(output.childRef(output.root, name))
                assertTrue(input.exists(file))
            }
        }
    }

    @Test fun `provider cancellation before commit retains the original and discards staging`() = runBlocking {
        val file = input.file(input.root, "original", "content")
        exercise { engine, control ->
            val failure = runCatching {
                engine.run(OperationRequest(type = OperationType.MOVE, sources = listOf(file), destination = output.root)) {
                    if (it is OperationEvent.Journal && it.phase == JournalPhase.COMMITTING) control.cancel()
                }
            }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertTrue(input.exists(file))
            assertFalse(output.hasStages())
            assertNull(output.childRef(output.root, "original"))
        }
    }

    @Test fun `provider cancellation in the journal stops a pending rename and folder creation`() = runBlocking {
        val source = input.file(input.root, "original", "abc")
        val requests = listOf(
            OperationRequest(type = OperationType.RENAME, sources = listOf(source), destination = input.root, name = "renamed"),
            OperationRequest(type = OperationType.CREATE_FOLDER, sources = emptyList(), destination = input.root, name = "new"),
        )
        for (request in requests) exercise { engine, control ->
            val failure = runCatching {
                engine.run(request) {
                    if (it is OperationEvent.Journal && it.phase == JournalPhase.COMMITTING) control.cancel()
                }
            }.exceptionOrNull()
            assertTrue(failure.toString(), failure is CancellationException)
            assertEquals(source, input.childRef(input.root, "original"))
            assertNull(input.childRef(input.root, requireNotNull(request.name)))
        }
    }

    @Test fun `failure in a staged tree interrupts sibling transport before cleanup`() = runBlocking {
        val folder = input.folder(input.root, "folder")
        input.file(folder, "slow", "a")
        input.file(folder, "error", "b")
        val opened = CompletableDeferred<Unit>()
        val interrupted = CompletableDeferred<Unit>()
        val target = object : Endpoint(output) {
            override suspend fun openWrite(ref: NodeRef): java.io.OutputStream {
                if (output.stat(ref).name == "error") {
                    opened.await()
                    throw java.io.IOException("Failed upload")
                }
                requireNotNull(OperationControl.current).onCancel { interrupted.complete(Unit) }.use {
                    opened.complete(Unit)
                    withContext(NonCancellable) { withTimeout(2_000) { interrupted.await() } }
                }
                throw CancellationException()
            }
            override suspend fun deleteChecked(entry: Entry) {
                assertTrue(interrupted.isCompleted)
                super.deleteChecked(entry)
            }
        }
        exercise(target = target) { engine, control ->
            val result = engine.run(OperationRequest(type = OperationType.MOVE, sources = listOf(folder), destination = output.root))
            assertEquals(ItemStatus.FAILED, result.outcomes.single().status)
            assertFalse(control.cancelled)
            assertFalse(output.hasStages())
            assertTrue(input.exists(folder))
        }
    }

    @Test fun `cancelled archive writes abort without closing and clean up in a fresh scope`() = runBlocking {
        val file = input.file(input.root, "original", "content")
        val formats = listOf(ArchiveFormat.ZIP, ArchiveFormat.TAR_GZ, ArchiveFormat.GZIP)
        var closed = 0
        var aborted = 0
        var cleaned = 0
        val target = object : Endpoint(output) {
            override suspend fun openWrite(ref: NodeRef) = object : ByteArrayOutputStream(), AbortableOutput {
                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                    requireNotNull(OperationControl.current).cancel()
                    throw java.io.IOException("Provider aborted")
                }
                override fun abort() { aborted++ }
                override fun close() { closed++ }
            }
            override suspend fun deleteChecked(entry: Entry) {
                assertFalse(requireNotNull(OperationControl.current).cancelled)
                cleaned++
                super.deleteChecked(entry)
            }
        }
        for (format in formats) exercise(target = target) { engine, _ ->
            val counts = mutableListOf<OperationCounts>()
            val failure = runCatching {
                engine.run(OperationRequest(type = OperationType.CREATE_ARCHIVE, sources = listOf(file),
                    destination = output.root, name = "bundle.${format.extension}", archive = ArchiveSpec(format))) {
                    if (it is OperationEvent.Progress && it.phase == ProgressPhase.CLEANING_UP) counts += requireNotNull(it.counts)
                }
            }.exceptionOrNull()
            assertTrue(failure.toString(), failure is CancellationException)
            assertFalse(output.hasStages())
            assertEquals(OperationCounts(1, 1), counts.last())
        }
        assertEquals(0, closed)
        assertEquals(formats.size, aborted)
        assertEquals(formats.size, cleaned)
    }

    @Test fun `cancelling a staged folder aborts the open output and reports checked cleanup`() = runBlocking {
        val folder = input.folder(input.root, "folder")
        input.file(folder, "one", "data")
        var aborted = false
        var finalized = false
        var checked = 0
        val target = object : Endpoint(output) {
            override suspend fun openWrite(ref: NodeRef) = object : ByteArrayOutputStream(), AbortableOutput {
                override fun write(buffer: ByteArray, offset: Int, length: Int) { throw CancellationException() }
                override fun abort() { aborted = true }
                override fun close() { finalized = true }
            }
            override suspend fun deleteChecked(entry: Entry) {
                checked++
                super.deleteChecked(entry)
            }
        }
        exercise(target = target) { engine, _ ->
            val counts = mutableListOf<OperationCounts>()
            try {
                engine.run(OperationRequest(type = OperationType.COPY, sources = listOf(folder), destination = output.root)) {
                    if (it is OperationEvent.Progress && it.phase == ProgressPhase.CLEANING_UP) counts += requireNotNull(it.counts)
                    assertFalse(it is OperationEvent.SourceChanged)
                }
                fail("Cancellation must propagate")
            } catch (_: CancellationException) { currentCoroutineContext().ensureActive() }
            assertTrue(aborted)
            assertFalse(finalized)
            assertEquals(2, checked)
            assertEquals(OperationCounts(0, 2), counts.first())
            assertEquals(OperationCounts(2, 2), counts.last())
            assertTrue(input.exists(folder))
            assertFalse(output.hasStages())
        }
    }
}
