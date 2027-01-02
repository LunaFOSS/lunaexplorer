package com.lunaexplorer.app.work

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lunaexplorer.app.data.LunaDatabase
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationControl
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.OperationType
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class QueueReconnectTest {
    @Test fun cancellingAnActiveTransferDoesNotWaitForReportIo() = whileReporting(false)
    @Test fun lockingAVaultCancelsOnlyItsTransfersBeforeReportIoCompletes() = whileReporting(true)

    private fun whileReporting(lockVault: Boolean) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "cancel-${UUID.randomUUID()}.db"
        val database = LunaDatabase(context, name)
        val release = CountDownLatch(1)
        try {
            val provider = if (lockVault) "vault-test" else "test"
            val request = OperationRequest(type = OperationType.DELETE, sources = listOf(NodeRef(provider, "source")))
            database.enqueue(request, "Delete")
            database.claimNext()
            val queue = OperationQueue(context, database)
            val transfer = Job()
            val control = OperationControl()
            queue.running[request.id] = OperationQueue.Running(transfer, control, setOf(provider))
            val unrelated = Job()
            queue.running["unrelated"] = OperationQueue.Running(unrelated, OperationControl(), setOf("vault-unrelated"))
            val writing = CompletableDeferred<Unit>()
            val writer = object : java.io.Writer() {
                override fun close() = Unit
                override fun flush() = Unit
                override fun write(buffer: CharArray, start: Int, count: Int) {
                    writing.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
            val report = launch { database.exportReport(request.id, writer) }
            withTimeout(5000) { writing.await() }
            val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                if (lockVault) queue.closeVault(provider) else queue.cancel(request.id)
            }
            val signalled = transfer.isCancelled
            release.countDown()
            joinAll(report, cancellation)
            assertTrue(database.isCancelled(request.id))
            assertTrue("Transfer still active during report write", signalled)
            assertEquals(lockVault, control.cleanupStopped)
            assertTrue(unrelated.isActive)
            unrelated.cancel()
        } finally { release.countDown(); database.close(); context.deleteDatabase(name) }
    }

    @Test fun unreadableJobsCannotBlockOrClaimAnotherQueuedRequest() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "queued-${UUID.randomUUID()}.db"
        val database = LunaDatabase(context, name)
        try {
            val valid = OperationRequest(type = OperationType.DELETE, sources = listOf(NodeRef("test", "source")))
            val unreadable = valid.copy(id = "unreadable")
            val mismatch = valid.copy(id = "mismatch")
            for (request in listOf(unreadable, mismatch, valid)) database.enqueue(request, "Delete")
            database.writableDatabase.execSQL("UPDATE operations SET payload='unreadable' WHERE id=?", arrayOf(unreadable.id))
            database.writableDatabase.execSQL("UPDATE operations SET payload=(SELECT payload FROM operations WHERE id=?) WHERE id=?",
                arrayOf(valid.id, mismatch.id))
            assertEquals(valid.sources.toSet(), database.pendingSources())
            assertEquals(listOf(valid), database.queuedRequests())
            assertEquals(valid, database.claimNext(valid.id))
            assertEquals(2, database.queue.value.count { it.status == "INTERRUPTED" })
            assertFalse(database.hasQueued())
        } finally { database.close(); context.deleteDatabase(name) }
    }

    @Test fun transferRecoveryPreservesOnlyTheLiveClaim() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "recovery-${UUID.randomUUID()}.db"
        val database = LunaDatabase(context, name)
        try {
            val transfer = OperationRequest(type = OperationType.COPY, sources = listOf(NodeRef("test", "source")))
            val abandoned = transfer.copy(id = "abandoned", type = OperationType.DELETE, overwriteSource = true)
            for (request in listOf(transfer, abandoned)) {
                database.enqueue(request, "Copy")
                assertNotNull(database.claimNext(request.id))
            }
            assertEquals(listOf(abandoned.id), database.recoverInterrupted(transfer.id).map { it.id })
            val rows = database.queue.value.associateBy { it.id }
            assertEquals("RUNNING", rows.getValue(transfer.id).status)
            assertEquals("INTERRUPTED", rows.getValue(abandoned.id).status)
            assertTrue(rows.getValue(abandoned.id).detail.contains("overwrite", ignoreCase = true))
            assertEquals(listOf(transfer.id), database.recoverInterrupted().map { it.id })
            assertNull(database.claimNext(transfer.id))
        } finally { database.close(); context.deleteDatabase(name) }
    }

    @Test fun reopeningActivityPreservesLiveWorkButRecoversAbandonedWork() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "reconnect-${UUID.randomUUID()}.db"
        val database = LunaDatabase(context, name)
        try {
            val request = OperationRequest(type = OperationType.DELETE, sources = listOf(NodeRef("test", "source")))
            database.enqueue(request, "Delete test item")
            database.claimNext()
            val queue = OperationQueue(context, database)
            queue.execution.lock() // A currently executing worker owns this lock.
            try {
                queue.reconnect()
                assertEquals("RUNNING", database.queue.value.single().status)
            } finally { queue.execution.unlock() }
            // No worker owns execution anymore; no queued job exists to trigger WorkManager.
            queue.reconnect()
            assertEquals("INTERRUPTED", database.queue.value.single().status)
            assertNull(database.claimNext())
        } finally { database.close(); context.deleteDatabase(name) }
    }
}
