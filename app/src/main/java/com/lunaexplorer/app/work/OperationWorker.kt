package com.lunaexplorer.app.work

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.debug.DebugLog
import com.lunaexplorer.app.model.OperationProgress
import com.lunaexplorer.app.storage.LunaDocumentsProvider
import com.lunaexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

private fun StorageFailureDetail.reportText(): String = when (this) {
    is StorageFailureDetail.Http -> "${method.name} HTTP $status"
    StorageFailureDetail.MissingStrongETag -> "Strong ETag unavailable"
}

private fun ProcedureStep.reportTitle() = label.ifEmpty {
    if (deleteEmptyFolders) "delete empty folders"
    else (copyChanges?.let { "Copy changes" } ?: tagAction?.change?.label ?: control?.name ?: type.name)
        .lowercase().replace('_', ' ')
}

class OperationWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    private val notifications by lazy { OperationNotifications(applicationContext) }
    private val graph get() = (applicationContext as LunaApplication).graph
    override suspend fun doWork(): Result = graph.queue.execution.withLock {
        graph.queue.recoverInterrupted()
        if (!graph.database.hasQueued()) return@withLock Result.success()
        graph.prepareForWork()
        // A helper still starting would send an operation on Android/data to Android itself, which refuses it.
        graph.shizuku.settled()
        try {
            setForeground(foreground("Preparing file operations"))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            // Nothing has been mutated yet, so the requests stay queued for the retry.
            graph.database.deferQueued("Waiting for Android to allow background execution: ${error.message ?: error.javaClass.simpleName}")
            return@withLock Result.retry()
        }
        while (currentCoroutineContext().isActive) {
            val request = graph.database.claimNext() ?: break
            val vault = request.involvesVault
            val tracker = OperationProgressTracker(request)
            var completedMutation = false
            var annotationUpdateFailed = false
            var stepType: OperationType? = null
            var stepDestination: NodeRef? = null
            var procedureResult: ProcedureExecutionResult? = null
            val changed = mutableSetOf<NodeRef>()
            try {
                supervisorScope {
                    val job = async(start = CoroutineStart.LAZY) {
                        if (graph.database.isCancelled(request.id)) throw CancellationException("Cancelled by user")
                        if (request.documentRootId != null) LunaDocumentsProvider.verifyQueuedWrite(graph, request)
                        var lastCancelCheck = 0L
                        val emit: suspend (OperationEvent) -> Unit = { event ->
                            // Cleanup journal writes must still run after cancellation.
                            if (event is OperationEvent.Progress) {
                                val now = System.nanoTime()
                                if (lastCancelCheck == 0L || now - lastCancelCheck >= 100_000_000L) {
                                    lastCancelCheck = now
                                    if (graph.database.isCancelled(event.requestId)) throw CancellationException("Cancelled by user")
                                }
                            }
                            tracker.record(event)
                            record(event, vault, request.overwriteSource)
                            if (event is OperationEvent.SourceChanged) {
                                completedMutation = true
                                try {
                                    graph.annotations.sourceChanged(event)
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) {
                                    currentCoroutineContext().ensureActive()
                                    annotationUpdateFailed = true
                                }
                            }
                            if (event is OperationEvent.ItemFinished && (event.outcome.status == ItemStatus.SUCCESS || event.outcome.destination != null)) {
                                val type = stepType ?: request.type
                                val source = event.outcome.source.takeIf { type in setOf(OperationType.MOVE, OperationType.DELETE, OperationType.RENAME) || request.deleteAfterArchive }
                                for (ref in listOfNotNull(source, event.outcome.destination, stepDestination ?: request.destination)) {
                                    if (ref.provider !in graph.virtualSourceProviders) continue
                                    changed.add(ref)
                                    if (!graph.virtualIndex.requiresExplicitRefresh(ref)) {
                                        try { graph.providers.provider(ref).parentOf(ref)?.let(changed::add) }
                                        catch (cancelled: CancellationException) { throw cancelled }
                                        catch (_: Exception) { currentCoroutineContext().ensureActive() }
                                    }
                                }
                            }
                            if (event is OperationEvent.ItemFinished && event.outcome.status == ItemStatus.SUCCESS) completedMutation = true
                            if (event is OperationEvent.ItemFinished && stepType in setOf(OperationType.MOVE, OperationType.DELETE, OperationType.RENAME)) {
                                graph.database.reconcileTrash(request.id, listOf(event.outcome))
                            }
                            if (event is OperationEvent.ItemFinished && request.deleteAfterArchive &&
                                event.outcome.status == ItemStatus.SUCCESS && event.outcome.source != null &&
                                event.outcome.destination == null) {
                                graph.database.reconcileTrash(request.id, listOf(event.outcome))
                            }
                        }
                        if (request.type == OperationType.PROCEDURE) {
                            ProcedureExecution(ProcedurePlanner(graph.providers, graph.annotations, graph.procedures), graph.engine).run(request,
                                onStep = { number, step ->
                                    if (graph.database.isCancelled(request.id)) throw CancellationException("Cancelled by user")
                                    tracker.step(number)
                                    stepType = step.type.takeIf { step.control == null }
                                    stepDestination = null
                                    val title = step.reportTitle()
                                    graph.database.journal(request.id,
                                        "Step $number/${request.steps.size}: $title", emptyList())
                                }, onEvent = emit, onOperation = { stepDestination = it.destination }, onStepFinished = { number, step, result ->
                                    val title = step.reportTitle()
                                    val detail = "Step $number/${request.steps.size}: $title — " +
                                        result.status.name.lowercase() +
                                        if (result.status == ProcedureStepStatus.SKIPPED) " (condition not met)"
                                        else " · ${result.outputCount} items"
                                    graph.database.journal(request.id, detail, emptyList(), detail)
                                }).also { procedureResult = it }.operation
                        } else if (vault) {
                            DebugLog.duringVaultOperation { graph.engine.run(request, graph.queue.secretFor(request.id), emit) }
                        } else graph.engine.run(request, graph.queue.secretFor(request.id), emit)
                    }
                    graph.queue.running[request.id] = job
                    val reporting = launch {
                        // Sample the latest state even if the next provider call blocks.
                        delay(150)
                        tracker.updates.collect { progress ->
                            try {
                                if (graph.database.progress(request.id, progress)) notifications.update(progress)
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) {
                                // A missed display update must not interrupt a journalled file operation.
                                currentCoroutineContext().ensureActive()
                            }
                            delay(400)
                        }
                    }
                    val result = try { job.await() } finally { reporting.cancelAndJoin() }
                    val conflicts = result.outcomes.filter { it.status == ItemStatus.CONFLICT }
                    val procedure = request.type == OperationType.PROCEDURE
                    graph.database.saveConflicts(request.id, if (procedure) emptyList() else conflicts, vault)
                    val status = when {
                        conflicts.isNotEmpty() && !procedure -> "CONFLICT"
                        annotationUpdateFailed -> "PARTIAL"
                        result.outcomes.all { it.status == ItemStatus.SUCCESS || it.status == ItemStatus.SKIPPED } -> "SUCCEEDED"
                        completedMutation || result.outcomes.any { it.status == ItemStatus.SUCCESS || it.destination != null } -> "PARTIAL"
                        else -> "FAILED"
                    }
                    val counts = result.outcomes.groupingBy { it.status }.eachCount().entries.joinToString(" · ") {
                        "${it.value} ${it.key.name.lowercase()}"
                    }
                    if (!procedure) graph.database.reconcileTrash(request.id,
                        if (request.type in setOf(OperationType.MOVE, OperationType.RENAME, OperationType.DELETE)) result.outcomes
                        else emptyList())
                    val detail = if (procedure) {
                        requireNotNull(procedureResult).summary() + if (counts.isEmpty()) "" else " · $counts"
                    } else if (vault) counts else conflicts.firstOrNull()?.message ?: counts
                    val report = if (annotationUpdateFailed) "$detail · Could not update some tags or comments" else detail
                    finish(request, status, report, tracker.updates.value)
                }
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    graph.database.reconcileTrash(request.id, emptyList())
                    val byUser = graph.database.isCancelled(request.id)
                    finish(request, if (byUser) "CANCELLED" else "INTERRUPTED",
                        if (request.overwriteSource) "Overwrite interrupted. Originals may be partially overwritten."
                        else if (byUser) "Cancelled. Completed changes remain; inspect the results."
                        else "Background execution stopped. Inspect results and staging data before retrying.", tracker.updates.value)
                }
                currentCoroutineContext().ensureActive()
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                graph.database.reconcileTrash(request.id, emptyList())
                val detail = if (vault) listOfNotNull("Vault operation failed", failure.storageFailureDetail?.reportText()).joinToString(" · ")
                    else failure.message ?: "Operation failed"
                finish(request, if (completedMutation) "PARTIAL" else "FAILED", detail, tracker.updates.value)
            } finally {
                graph.queue.running.remove(request.id)
                if (request.documentRootId != null) LunaDocumentsProvider.writeFinished(applicationContext, request)
                if (graph.database.queue.value.none { it.id == request.id && it.status == "CONFLICT" }) {
                    graph.queue.forgetSecret(request.id)
                }
                if (changed.isNotEmpty()) withContext(NonCancellable) {
                    try { graph.virtualIndex.markChanged(changed) } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { currentCoroutineContext().ensureActive() }
                    graph.virtualFolderChanges.trySend(changed.toSet())
                }
                if (request.sources.any { it.provider in setOf(
                    graph.incoming.id, graph.vaultIncomingInputs.id, graph.vaultSubtitleInputs.id, graph.vaultImageInputs.id, graph.vaultChecksumInputs.id,
                    graph.settingsExportInputs.id,
                ) }) {
                    withContext(NonCancellable) { graph.queue.discardFinishedInputs() }
                }
            }
        }
        Result.success()
    }
    private suspend fun finish(request: OperationRequest, status: String, detail: String, progress: OperationProgress) {
        graph.database.finish(request.id, status, detail, progress)
        if (request.type == OperationType.PROCEDURE) {
            val title = graph.database.procedureRuns.value.firstOrNull { it.id == request.id }?.title ?: "Procedure"
            ProcedureNotifications(applicationContext).post(request, title, status, detail)
        }
    }
    private suspend fun record(event: OperationEvent, vault: Boolean, overwriteSource: Boolean) {
        when (event) {
            is OperationEvent.Started, is OperationEvent.Progress -> Unit
            is OperationEvent.Journal -> if (vault) {
                val phase = event.phase.name.lowercase().replace('_', ' ')
                graph.database.journal(event.requestId, event.stagingName?.let { "$phase · $it" } ?: phase,
                    listOfNotNull(event.artifact?.takeIf { it.isVaultEntry }), source = event.source?.takeIf { it.isVaultEntry },
                    destination = event.destination?.takeIf { it.isVaultEntry })
            } else graph.database.journal(event.requestId,
                "${event.phase.name.lowercase().replace('_', ' ')}: ${event.message}", listOfNotNull(event.artifact),
                if (event.phase != JournalPhase.STAGING || event.artifact == null) event.message else null,
                source = event.source, destination = event.destination)
            is OperationEvent.ItemFinished -> if (vault) {
                val detail = if (overwriteSource && event.outcome.status != ItemStatus.SUCCESS &&
                    event.outcome.destination != null) "Verified copy published; source removal incomplete"
                    else event.outcome.status.name.lowercase()
                val errno = event.outcome.errno?.let { "${it.call.name.lowercase()} (errno ${it.number})" }
                graph.database.journal(event.requestId, listOfNotNull(detail, event.outcome.error?.name, errno, event.outcome.detail?.reportText()).joinToString(" · "),
                    event.outcome.artifacts.filter { it.isVaultEntry })
            } else graph.database.journal(event.requestId, event.outcome.message.orEmpty(), event.outcome.artifacts,
                "${event.outcome.status.name.lowercase()}: ${event.outcome.message ?: "Item completed"}" +
                    (event.outcome.error?.let { " ($it)" } ?: ""), source = event.outcome.source, destination = event.outcome.destination)
            is OperationEvent.Finished, is OperationEvent.SourceChanged -> Unit
        }
    }
    override suspend fun getForegroundInfo(): ForegroundInfo = foreground("File operations")
    private fun foreground(text: String): ForegroundInfo {
        val notice = notifications.build(OperationProgress(text))
        return if (Build.VERSION.SDK_INT >= 29)
            ForegroundInfo(OperationNotifications.ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(OperationNotifications.ID, notice)
    }
}
