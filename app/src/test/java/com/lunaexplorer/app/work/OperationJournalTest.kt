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

    @Test fun `uncertain vault commits advise reopening without including the provider error`() = runBlocking {
        val ref = NodeRef("vault-private", "private name")
        val recorder = OperationJournal(request.copy(sources = listOf(ref))) { _, records -> commits += records }
        recorder.record(OperationEvent.ItemFinished(request.id, ItemOutcome(ref, status = ItemStatus.FAILED,
            error = StorageError.IO, message = "private path", detail = StorageFailureDetail.UncertainVaultCommit)))
        val detail = commits.single().single().detail
        assertTrue("reopen" in detail)
        assertTrue("private" !in detail)
    }

    private fun finished(ref: NodeRef, status: ItemStatus = ItemStatus.SUCCESS) =
        OperationEvent.ItemFinished(request.id, ItemOutcome(ref, status = status, message = "Result for ${ref.key}"))

    @Test fun `one atomic vault deletion records one intent and one result without paths`() = runBlocking {
        val refs = List(100) { NodeRef("vault-private", "private-file-$it") }
        val recorder = OperationJournal(request.copy(sources = refs)) { _, records -> commits += records }
        recorder.record(OperationEvent.Journal(request.id, JournalPhase.DELETING_SOURCE, null, atomicDeleteCount = 125))
        assertEquals(1, commits.size)
        for (ref in refs) recorder.record(finished(ref))
        recorder.flush()
        assertEquals(listOf("deleting source", "125 deleted"), commits.flatten().map { it.detail })
        assertTrue(commits.flatten().none { "private" in it.toString() })
    }

    @Test fun `vault recovery can identify temporary stages without recording a file extension`() = runBlocking {
        val secret = NodeRef("vault-private", "private-name")
        val transfer = request.copy(type = OperationType.MOVE, destination = secret)
        val recorder = OperationJournal(transfer) { _, records -> commits += records }
        val stage = ".luna-${transfer.id.take(12)}-${java.util.UUID.randomUUID()}.partial"
        val event = OperationEvent.Journal(transfer.id, JournalPhase.STAGING, first, secret, secret, stagingName = stage)
        recorder.record(event)
        recorder.record(event.copy(stagingName = "$stage.private"))
        assertEquals(listOf("staging · $stage", "staging"), commits.flatten().map { it.detail })
    }

    @Test fun `vault transfer and cleanup journals retain phases without identifiers or provider details`() = runBlocking {
        val secret = NodeRef("vault-private", "private/folder")
        val plain = NodeRef("local", "private-source")
        val transfer = request.copy(type = OperationType.MOVE, sources = listOf(plain, secret), destination = secret)
        val recorder = OperationJournal(transfer) { _, records -> commits += records }
        for (phase in listOf(JournalPhase.STAGING, JournalPhase.PUBLISHED, JournalPhase.CLEANUP, JournalPhase.RETAINED_ARTIFACT)) {
            recorder.record(OperationEvent.Journal(transfer.id, phase, secret, secret, secret,
                message = "private filename", stagingName = "private-staging-name"))
        }
        recorder.record(OperationEvent.ItemFinished(transfer.id, ItemOutcome(plain, secret, ItemStatus.FAILED,
            "private provider failure", StorageError.IO, artifacts = listOf(plain, secret))))
        val records = commits.flatten()
        assertEquals(5, records.size)
        assertTrue(records.any { it.detail == "retained artifact" })
        assertTrue(records.any { "IO" in it.detail })
        assertTrue(records.none { "private" in it.toString() })
    }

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
