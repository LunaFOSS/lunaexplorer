package com.lunaexplorer.app.work

import android.annotation.SuppressLint
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.os.Bundle
import androidx.annotation.RequiresApi
import com.lunaexplorer.app.AppGraph
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.OperationProgress
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.OperationControl
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.OperationScheduling
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.ProviderRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal fun OperationRequest.userTransferCandidate(providers: ProviderRegistry): Boolean {
    if (type != OperationType.COPY && type != OperationType.MOVE || documentRootId != null) return false
    val target = destination ?: return false
    if (sources.none { it.provider != target.provider }) return false
    if (!providers.hasFeature(target, Feature.NETWORK) && sources.none { providers.hasFeature(it, Feature.NETWORK) }) return false
    if (expectedSources.size != sources.size) return true
    var remaining = 32L * 1024 * 1024
    for (source in expectedSources) {
        val size = source.size ?: return true
        if (source.directory || size < 0 || size >= remaining) return true
        remaining -= size
    }
    return false
}

// Job IDs in the luna-transfers namespace cannot collide with WorkManager.
@SuppressLint("SpecifyJobSchedulerIdRange")
@RequiresApi(34)
class TransferJobService : JobService() {
    private var task: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val id = params.transientExtras.getString(REQUEST) ?: return false
        if (task != null || params.network == null ||
            params.network != getSystemService(ConnectivityManager::class.java).activeNetwork) return false
        val notices = try {
            OperationNotifications(this).also {
                setNotification(params, NOTICE, it.build(OperationProgress("Preparing file operations")), JOB_END_NOTIFICATION_POLICY_REMOVE)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: RuntimeException) {
            return false
        }
        val graph = (application as LunaApplication).graph
        task = CoroutineScope(Dispatchers.Main).launch {
            val progress = launch {
                graph.database.queue.map { rows ->
                    val row = rows.find { it.id == id && it.status == "RUNNING" }
                    if (row?.cancelling == true) OperationProgress("Cancelling") else row?.progress
                }.distinctUntilChanged().collect { update ->
                    if (update != null) try {
                        setNotification(params, NOTICE, notices.build(update), JOB_END_NOTIFICATION_POLICY_REMOVE)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: RuntimeException) { ensureActive() }
                }
            }
            try {
                withContext(Dispatchers.IO) { runUserTransfer(applicationContext, graph, id) }
            } catch (cancelled: CancellationException) {
                ensureActive()
            } catch (_: Exception) {
                // The fallback worker may claim only untouched requests. Never log a provider exception here.
                ensureActive()
            } finally {
                progress.cancel()
                if (isActive) {
                    task = null
                    jobFinished(params, false)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        task?.cancel()
        task = null
        return false
    }

    override fun onDestroy() {
        task?.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTICE = 106
        private const val REQUEST = "request"
        private const val JOB = 1

        @Synchronized
        internal fun schedule(context: Context, id: String): Boolean {
            try {
                if (java.util.UUID.fromString(id).toString() != id) return false
                val scheduler = context.getSystemService(JobScheduler::class.java).forNamespace("luna-transfers")
                if (!scheduler.canRunUserInitiatedJobs() || scheduler.getPendingJob(JOB) != null ||
                    context.getSystemService(ConnectivityManager::class.java).activeNetwork == null) return false
                // No paths, provider IDs, transfer sizes or credentials leave Luna.
                val job = JobInfo.Builder(JOB, ComponentName(context, TransferJobService::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setUserInitiated(true)
                    .setTransientExtras(Bundle().apply { putString(REQUEST, id) })
                    .build()
                return scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: RuntimeException) { return false }
        }
    }
}

internal suspend fun runUserTransfer(context: Context, graph: AppGraph, id: String) {
    val queue = graph.queue
    if (!queue.execution.tryLock()) return
    val request: OperationRequest
    val control: OperationControl
    try {
        if (queue.userTransfer.value != null) return
        queue.recoverInterrupted()
        graph.prepareForWork()
        graph.shizuku.settled()
        val head = graph.database.queuedRequests().firstOrNull() ?: return
        if (head.id != id || !head.userTransferCandidate(graph.providers)) return
        val reservation = OperationScheduling(graph.providers).reservation(head)
        control = OperationControl(graph.providers, graph.database.transferLimits(), queue.transfers)
        currentCoroutineContext().ensureActive()
        request = withContext(NonCancellable) { graph.database.claimNext(id) } ?: return
        queue.userTransfer.value = OperationQueue.Transfer(id, reservation)
    } finally { queue.execution.unlock() }
    try {
        OperationRunner(context, graph).execute(request, control)
    } finally {
        queue.userTransfer.value = null
        withContext(NonCancellable) {
            if (graph.database.hasQueued()) queue.schedule()
        }
    }
}
