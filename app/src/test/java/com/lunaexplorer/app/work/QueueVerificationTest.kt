package com.lunaexplorer.app.work

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.Worker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.WorkManagerImpl
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.lunaexplorer.app.data.LunaDatabase
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.StoredProcedure
import com.lunaexplorer.core.ConflictPolicy
import com.lunaexplorer.core.ItemOutcome
import com.lunaexplorer.core.ItemStatus
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.ProcedureLocation
import com.lunaexplorer.core.ProcedureSource
import com.lunaexplorer.core.ProcedureStep
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class QueueVerificationTest {
    private val name = "queue-verification-${UUID.randomUUID()}.db"
    private val source = NodeRef("test", "source")
    private val destination = NodeRef("test", "destination")
    private lateinit var context: Context
    private lateinit var database: LunaDatabase
    private lateinit var queue: OperationQueue

    @Before fun prepare() {
        context = ApplicationProvider.getApplicationContext()
        // Exercise real enqueue and retry transactions, but leave the rows for the test to claim.
        val executor = SynchronousExecutor()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder()
            .setExecutor(executor).setTaskExecutor(executor)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): Worker =
                    object : Worker(appContext, workerParameters) {
                        override fun doWork(): Result = Result.success()
                    }
            }).build())
        reopen()
    }

    private fun reopen() {
        if (::database.isInitialized) database.close()
        database = LunaDatabase(context, name)
        queue = OperationQueue(context, database)
    }

    @After fun release() {
        database.close()
        context.deleteDatabase(name)
        val manager = WorkManagerImpl.getInstance(context)
        manager.cancelAllWork().result.get(5, TimeUnit.SECONDS)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.nanoTime() < deadline) { "WorkManager did not stop" }
        } while (manager.processor.hasWork())
        WorkManagerTestInitHelper.closeWorkDatabase()
    }

    private suspend fun setDefault(enabled: Boolean) {
        database.saveSession(BrowserState(preferences = Preferences(verifyTransfers = enabled)))
    }

    private suspend fun enqueue(verify: Boolean? = null): String {
        val request = OperationRequest(type = OperationType.COPY, sources = listOf(source),
            destination = destination, verify = verify)
        queue.enqueue(request, "Copy file")
        return request.id
    }

    @Test fun `verification defaults off and each queued choice survives preference changes and reopening`() = runBlocking {
        val initial = enqueue()
        setDefault(true)
        val enabled = enqueue()
        reopen()
        val restored = enqueue()
        setDefault(false)
        val disabled = enqueue()
        reopen()
        assertEquals(listOf(false, true, true, false),
            listOf(initial, enabled, restored, disabled).map { database.request(it)?.verify })
    }

    @Test fun `request choices take priority over a save context which only overrides the default within its scope`() = runBlocking {
        for (default in listOf(false, true)) {
            setDefault(default)
            val inherited = withContext(TransferVerification(!default)) { enqueue() }
            val explicit = withContext(TransferVerification(!default)) { enqueue(verify = default) }
            val independent = enqueue(verify = !default)
            val outside = enqueue()
            reopen()
            assertEquals(!default, database.request(inherited)?.verify)
            assertEquals(default, database.request(explicit)?.verify)
            assertEquals(!default, database.request(independent)?.verify)
            assertEquals(default, database.request(outside)?.verify)
        }
    }

    @Test fun `scheduled procedures snapshot the saved default and preserve individual step overrides`() = runBlocking {
        val steps = listOf(null, true, false).map { choice ->
            ProcedureStep(sources = listOf(ProcedureSource(ProcedureLocation(source))),
                destination = ProcedureLocation(destination), verify = choice)
        }
        val procedure = StoredProcedure(name = "Backup", steps = steps)
        setDefault(true)
        reopen()
        assertTrue(queue.enqueueProcedure(procedure, due = 123L))
        setDefault(false)
        reopen()
        val claimed = requireNotNull(database.claimNext())
        assertEquals(true, claimed.verify)
        assertEquals(steps, claimed.steps)
    }

    @Test fun `conflict retries retain both opt-in and opt-out after reopening under a different default`() = runBlocking {
        for (choice in listOf(true, false)) {
            setDefault(choice)
            val id = enqueue()
            assertEquals(id, database.claimNext()?.id)
            database.saveConflicts(id, listOf(ItemOutcome(source, status = ItemStatus.CONFLICT, conflictName = "name")))
            database.finish(id, "CONFLICT", "Choose a name")
            setDefault(!choice)
            reopen()
            val retry = requireNotNull(queue.resolveConflict(id, ConflictPolicy.REPLACE, null))
            reopen()
            val claimed = requireNotNull(database.claimNext())
            assertEquals(retry, claimed.id)
            assertEquals(choice, claimed.verify)
            database.finish(retry, "SUCCEEDED", "Done")
        }
    }
}
