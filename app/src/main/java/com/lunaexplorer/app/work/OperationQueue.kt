package com.lunaexplorer.app.work

import android.content.Context
import android.os.Build
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkManager
import androidx.work.await
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.data.LunaDatabase
import com.lunaexplorer.app.model.StoredProcedure
import com.lunaexplorer.core.ConflictPolicy
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.OperationScheduling
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.requiresCurrentFolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class TransferVerification(val enabled: Boolean) : AbstractCoroutineContextElement(TransferVerification) {
    companion object Key : CoroutineContext.Key<TransferVerification>
}

class OperationQueue(private val context: Context, private val database: LunaDatabase,
    internal val discardFinishedInputs: suspend () -> Unit = {}) {
    internal val execution = Mutex()
    internal class Transfer(val id: String, val reservation: OperationScheduling.Reservation)
    internal val userTransfer = MutableStateFlow<Transfer?>(null)
    internal val transfers = com.lunaexplorer.core.TransferPool()
    internal class Running(private val job: Job, val control: com.lunaexplorer.core.OperationControl, val vaults: Set<String>) {
        @Volatile var cancelledByUser = false
            private set

        fun cancel() {
            cancelledByUser = true
            job.cancel(CancellationException("Cancelled by user"))
        }

        fun closeVault() {
            control.stopCleanup()
            job.cancel(CancellationException("Vault closed"))
        }
    }
    internal val running = ConcurrentHashMap<String, Running>()
    /** Archive passwords by request id. Memory only: the user can browse and copy the database. */
    private val secrets = ConcurrentHashMap<String, String>()
    internal suspend fun verifyByDefault(): Boolean = database.verifyTransfers()

    private suspend fun resolveVerification(request: OperationRequest): OperationRequest {
        if (request.verify != null || request.type == OperationType.DELETE || request.type == OperationType.CREATE_FOLDER) return request
        return request.copy(verify = currentCoroutineContext()[TransferVerification]?.enabled ?: verifyByDefault())
    }
    suspend fun reconnect() {
        // A transfer job releases this lock after reserving its paths.
        if (execution.tryLock()) {
            try { recoverInterrupted() } finally { execution.unlock() }
        }
        if (database.hasQueued()) schedule()
    }
    suspend fun enqueue(request: OperationRequest, title: String, secret: String = "", userInitiated: Boolean = false) {
        currentCoroutineContext().ensureActive()
        val resolved = resolveVerification(request)
        withContext(NonCancellable) {
            if (secret.isNotEmpty()) secrets[request.id] = secret
            try { database.enqueue(resolved, title) } catch (failure: Exception) {
                forgetSecret(request.id)
                throw failure
            }
            if (userInitiated && Build.VERSION.SDK_INT >= 34 && !execution.isLocked &&
                userTransfer.value == null && context is LunaApplication &&
                resolved.userTransferCandidate(context.graph.providers) && TransferJobService.schedule(context, resolved.id)) {
                // A delayed fallback outside the work chain cannot hold up unrelated requests.
                WorkManager.getInstance(context).enqueue(OneTimeWorkRequestBuilder<OperationWorker>()
                    .setInitialDelay(10, TimeUnit.SECONDS).addTag("luna-file-operations").build())
            } else schedule()
        }
    }
    suspend fun closeVault(providerId: String): Boolean {
        val active = running.values.filter { providerId in it.vaults }
        active.forEach { it.closeVault() }
        val interrupted = database.closeVault(providerId)
        for (row in database.queue.value) if (row.status == "INTERRUPTED") forgetSecret(row.id)
        for (id in interrupted) {
            forgetSecret(id)
            running[id]?.closeVault()
        }
        discardFinishedInputs()
        return active.isNotEmpty() || interrupted.isNotEmpty()
    }

    internal suspend fun resolveConflict(id: String, policy: ConflictPolicy, name: String?): String? {
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            val retryId = java.util.UUID.randomUUID().toString()
            // A running worker can claim the retry as soon as the database transaction commits.
            secrets[id]?.let { secrets[retryId] = it }
            var queued = false
            try {
                val retry = database.resolveConflict(id, policy, name, retryId) ?: return@withContext null
                queued = retry == retryId
                forgetSecret(id)
                if (queued) schedule()
                retry
            } finally {
                if (!queued) forgetSecret(retryId)
            }
        }
    }

    suspend fun enqueueProcedure(procedure: StoredProcedure, due: Long? = null): Boolean {
        procedure.validate()
        require(!procedure.steps.requiresCurrentFolder) { "Choose a folder for this procedure" }
        val request = OperationRequest(
            id = due?.let { "procedure:${procedure.id}:$it" } ?: java.util.UUID.randomUUID().toString(),
            type = OperationType.PROCEDURE, steps = procedure.steps, procedureId = procedure.id,
            verify = verifyByDefault(),
            notifyOnSuccess = procedure.notifyOnSuccess, notifyOnFailure = procedure.notifyOnFailure,
        )
        val added = database.enqueueProcedure(request, procedure.name, scheduled = due != null)
        if (added || database.hasQueued()) schedule().await()
        return added
    }
    internal suspend fun recoverInterrupted() {
        database.recoverInterrupted(userTransfer.value?.id).forEach { request ->
            val run = database.procedureRuns.value.firstOrNull { it.id == request.id }
            if (run != null) ProcedureNotifications(context).post(request, run.title, run.status, run.detail)
        }
        discardFinishedInputs()
    }
    internal fun secretFor(id: String): String = secrets[id].orEmpty()
    internal fun forgetSecret(id: String) { secrets.remove(id) }
    fun schedule(): Operation =
        WorkManager.getInstance(context).enqueueUniqueWork("luna-file-operations", ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<OperationWorker>().addTag("luna-file-operations").build())
    fun stopCleanup(id: String) {
        running[id]?.control?.stopCleanup()
    }

    suspend fun cancel(id: String) {
        val active = running[id]
        active?.cancel()
        val waiting = database.procedureRuns.value.firstOrNull { it.id == id && it.status == "QUEUED" }
        forgetSecret(id)
        withContext(NonCancellable) {
            database.cancel(id)
            // The worker may have claimed a queued request while we waited for the database.
            running[id]?.takeUnless { it === active }?.cancel()
        }
        discardFinishedInputs()
        if (waiting != null) database.request(id)?.let { request ->
            ProcedureNotifications(context).post(request, waiting.title, "CANCELLED", "Cancelled by user")
        }
    }
}
