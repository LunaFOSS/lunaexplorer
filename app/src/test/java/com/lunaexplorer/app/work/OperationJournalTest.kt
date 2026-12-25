package com.lunaexplorer.app.work

import com.lunaexplorer.app.data.JournalRecord
import com.lunaexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OperationJournalTest {
    private val root = NodeRef("local", "folder")
    private val first = NodeRef("local", "folder/file1")
    private val second = NodeRef("local", "folder/file2")
    private val request = OperationRequest(type = OperationType.DELETE, sources = listOf(root))
    private val commits = mutableListOf<List<JournalRecord>>()
    private val journal = OperationJournal(request) { id, records ->
        currentCoroutineContext().ensureActive()
        assertEquals(request.id, id)
        commits += records
    }

    private fun deleting(ref: NodeRef) =
        OperationEvent.Journal(request.id, JournalPhase.DELETING_SOURCE, ref, message = "Deleting ${ref.key}")

    private fun finished(ref: NodeRef, status: ItemStatus = ItemStatus.SUCCESS) =
        OperationEvent.ItemFinished(request.id, ItemOutcome(ref, status = status, message = "Result for ${ref.key}"))

    @Test fun `a child result commits with the next durable deletion intent in event order`() = runBlocking {
        journal.record(deleting(first))
        assertEquals(first, commits.single().single().source)
        journal.record(finished(first))
        journal.record(deleting(second))
        assertEquals(2, commits.size)
        assertEquals(listOf(first, second), commits.last().map { it.source })
        assertTrue(commits.last().first().result.orEmpty().startsWith("success"))
        journal.record(finished(second, ItemStatus.FAILED))
        assertTrue(commits.last().single().result.orEmpty().startsWith("failed"))
        journal.record(finished(root, ItemStatus.FAILED))
        journal.flush()
        assertEquals(listOf(first, first, second, second, root), commits.flatten().map { it.source })
    }

    @Test fun `cancellation flushes the last completed child exactly once`() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val job = launch {
            try {
                journal.record(deleting(first))
                journal.record(finished(first))
                ready.complete(Unit)
                awaitCancellation()
            } finally { journal.flush() }
        }
        ready.await()
        job.cancelAndJoin()
        journal.flush()
        assertEquals(2, commits.flatten().size)
        assertEquals(first, commits.last().single().source)
    }
}
