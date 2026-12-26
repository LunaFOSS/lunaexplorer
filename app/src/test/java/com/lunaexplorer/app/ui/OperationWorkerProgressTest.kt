package com.lunaexplorer.app.ui

import androidx.compose.ui.test.*
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.core.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class OperationWorkerProgressTest : RobolectricBrowserUiTest() {
    @Test fun cancellingASlowCopyShowsSeparateInterruptibleCleanupAndKeepsTheOriginal() {
        awaitListing()
        val graph = fixture.graph
        val storage = MemoryStorageProvider("slow-storage")
        val source = storage.file(storage.root, "sample", "contents")
        val destination = storage.folder(storage.root, "copies")
        val copying = CompletableDeferred<Unit>()
        val cleaning = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val provider = object : StorageProvider by storage {
            override suspend fun openWrite(ref: NodeRef): java.io.OutputStream {
                copying.complete(Unit)
                resume.await()
                return storage.openWrite(ref)
            }
            override suspend fun delete(ref: NodeRef) {
                cleaning.complete(Unit)
                resume.await()
                storage.delete(ref)
            }
        }
        val request = OperationRequest(type = OperationType.COPY, sources = listOf(source), destination = destination)
        fun row() = graph.database.queue.value.find { it.id == request.id }
        graph.providers.register(provider)
        try {
            runBlocking { graph.queue.enqueue(request, "Copy") }
            awaitCondition("Transfer started", 15_000) { copying.isCompleted }
            runBlocking { graph.queue.cancel(request.id) }
            awaitCondition("Cleanup progress after cancel", 15_000) {
                cleaning.isCompleted && row()?.cleaning == true && row()?.progress?.counts == OperationCounts(0, 1)
            }
            graph.queue.stopCleanup(request.id)
            awaitCondition("Cleanup stopped", 15_000) { row()?.status == "CANCELLED" }
            assertEquals("sample", runBlocking { storage.stat(source).name })
            assertNull(runBlocking { storage.child(destination, "sample") })
        } finally {
            resume.complete(Unit)
            graph.providers.unregister(provider)
        }
    }

    @Test fun unrelatedWorkStartsWhileConflictingWorkWaitsAndCancelOnlyStopsItsOwnRequest() {
        awaitListing()
        val graph = fixture.graph
        val storage = MemoryStorageProvider("scheduled")
        val slow = storage.folder(storage.root, "slow")
        val item = storage.file(slow, "file", "data")
        val other = storage.file(storage.root, "other", "data")
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val provider = object : StorageProvider by storage {
            override fun concurrency(ref: NodeRef) = StorageConcurrency("server", StorageKind.NETWORK,
                when (ref) {
                    slow -> listOf("slow")
                    item -> listOf("slow", "file")
                    else -> listOf("other")
                })
            override suspend fun delete(ref: NodeRef) {
                if (ref == item) {
                    started.complete(Unit)
                    resume.await()
                }
                storage.delete(ref)
            }
        }
        val first = OperationRequest(type = OperationType.DELETE, sources = listOf(slow))
        val waiting = first.copy(id = "waiting", sources = listOf(item))
        val fast = first.copy(id = "fast", sources = listOf(other))
        fun status(request: OperationRequest) = graph.database.queue.value.find { it.id == request.id }?.status
        graph.providers.register(provider)
        try {
            runBlocking { graph.queue.enqueue(first, "First") }
            awaitCondition("First operation waiting on storage", 15_000) { started.isCompleted }
            runBlocking {
                graph.queue.enqueue(waiting, "Waiting")
                graph.queue.enqueue(fast, "Independent")
            }
            awaitCondition("Independent operation can finish", 15_000) { status(fast) == "SUCCEEDED" }
            assertEquals("QUEUED", status(waiting))
            runBlocking { graph.queue.cancel(first.id) }
            awaitCondition("Cancelled first request", 15_000) { status(first) == "CANCELLED" }
            resume.complete(Unit)
            awaitCondition("Waiting operation resumes", 15_000) { status(waiting) == "SUCCEEDED" }
        } finally {
            resume.complete(Unit)
            graph.providers.unregister(provider)
        }
    }

    @Test fun showsRecursiveVaultDeleteCountsInTheStripAndQueueWithoutFilenames() {
        awaitListing()
        val graph = fixture.graph
        val storage = MemoryStorageProvider("${VAULT_PROVIDER_PREFIX}progress")
        val folder = storage.folder(storage.root, "private-parent")
        val nested = storage.folder(folder, "private-child")
        storage.file(nested, "private-first", "one")
        storage.file(nested, "private-second", "two")
        val blocked = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val provider = object : StorageProvider by storage {
            override suspend fun delete(ref: NodeRef) {
                if (storage.deleted.size == 1) {
                    blocked.complete(Unit)
                    resume.await()
                }
                storage.delete(ref)
            }
        }
        val request = OperationRequest(type = OperationType.DELETE, sources = listOf(folder), vaultConfirmed = true)
        fun item() = graph.database.queue.value.singleOrNull { it.id == request.id }
        val strip = hasClickAction() and hasText("Operations")
        val counts = hasText("1/4", substring = true)
        val percent = hasText("25%")
        graph.providers.register(provider)
        try {
            runBlocking { graph.queue.enqueue(request, "Delete private-parent") }
            awaitCondition("One of four vault items deleted", 15_000) {
                val progress = item()?.progress
                blocked.isCompleted && progress?.counts == OperationCounts(1, 4) && progress.percent == 25 &&
                    compose.onAllNodes(strip and counts and percent).fetchSemanticsNodes().isNotEmpty()
            }
            val running = requireNotNull(item())
            assertFalse(listOf(running.title, running.detail, running.currentName, requireNotNull(running.progress).name)
                .any { "private-" in it })
            compose.onNode(strip and counts and percent).assertIsDisplayed().performClick()
            val inDialog = hasAnyAncestor(isDialog())
            awaitCondition("Vault deletion progress in Operations", 15_000) {
                compose.onAllNodes(counts and inDialog).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(percent and inDialog).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("private-", substring = true, useUnmergedTree = true).assertDoesNotExist()
            closeQueue()
            resume.complete(Unit)
            awaitCondition("Vault deletion finished and strip hidden", 15_000) {
                item()?.isHistoryEntry == true && compose.onAllNodes(strip and hasText(running.title)).fetchSemanticsNodes().isEmpty()
            }
            val finished = requireNotNull(item())
            assertEquals("SUCCEEDED", finished.status)
            assertEquals(4, storage.deleted.size)
            assertNull(finished.progress)
        } finally {
            resume.complete(Unit)
            graph.providers.unregister(provider)
        }
    }

    @Test fun publishesVerificationWhileWaitingForStorageAndKeepsOnlyCopiedBytesInHistory() {
        awaitListing()
        val graph = fixture.graph
        val storage = MemoryStorageProvider("progress")
        val source = storage.file(storage.root, "sample.txt", "sample")
        val destination = storage.folder(storage.root, "copies")
        val verifying = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val provider = object : StorageProvider by storage {
            override suspend fun openRead(ref: NodeRef): InputStream {
                if (ref != source) {
                    verifying.complete(Unit)
                    resume.await()
                }
                return storage.openRead(ref)
            }
        }
        val request = OperationRequest(type = OperationType.COPY, sources = listOf(source), destination = destination, verify = true)
        fun item() = graph.database.queue.value.singleOrNull { it.id == request.id }
        graph.providers.register(provider)
        try {
            runBlocking { graph.queue.enqueue(request, "Copy sample") }
            awaitCondition("Verification progress while waiting to read the copy", 15_000) {
                val progress = item()?.progress
                verifying.isCompleted && progress?.transferred == 6L && progress.bytes == 0L
            }
            val progress = requireNotNull(item()?.progress)
            assertEquals("sample.txt", progress.name)
            assertEquals(6L, progress.totalBytes)
            resume.complete(Unit)
            awaitCondition("Copy in history", 15_000) { item()?.isHistoryEntry == true }
            val finished = requireNotNull(item())
            assertEquals("SUCCEEDED", finished.status)
            assertEquals(6L, finished.bytes)
            assertNull(finished.progress)
        } finally {
            resume.complete(Unit)
            graph.providers.unregister(provider)
        }
    }
}
