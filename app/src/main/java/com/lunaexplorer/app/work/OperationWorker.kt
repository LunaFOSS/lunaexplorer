package com.lunaexplorer.app.work

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.lunaexplorer.app.AppGraph
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.data.JournalRecord
import com.lunaexplorer.app.debug.DebugLog
import com.lunaexplorer.app.model.OperationProgress
import com.lunaexplorer.app.storage.LunaDocumentsProvider
import com.lunaexplorer.app.storage.TemporaryCopyBatch
import com.lunaexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock

private fun StorageFailureDetail.reportText(): String = when (this) {
    is StorageFailureDetail.Http -> "${method.name} HTTP $status"
    StorageFailureDetail.MissingStrongETag -> "Strong ETag unavailable"
    StorageFailureDetail.UncertainVaultCommit -> "Save unconfirmed. Lock and reopen the vault before retrying."
    is StorageFailureDetail.InvalidTagManifest -> when {
        tooLarge -> "Too many files or tags to plan one import. Split it into smaller folders and manifests."
        missing -> "Some files or manifest rows are missing a match."
        line != null -> "Check the path and tags on manifest line $line."
        else -> "Check the manifest format and keep it outside the source folder."
    }
    is StorageFailureDetail.Delete -> when (this) {
        StorageFailureDetail.Delete.CHANGED -> "Item changed"
        StorageFailureDetail.Delete.NOT_EMPTY -> "Folder not empty"
        StorageFailureDetail.Delete.UNEXPECTED_CONTENT -> "Unexpected folder contents"
        StorageFailureDetail.Delete.UNEXPECTED_WRAPPER -> "Unexpected vault metadata"
        StorageFailureDetail.Delete.BUSY -> "Item in use"
        StorageFailureDetail.Delete.LOCK_CHANGED -> "Folder lock changed"
        StorageFailureDetail.Delete.REPLACED -> "Item replaced"
        StorageFailureDetail.Delete.LINK -> "Link changed"
        StorageFailureDetail.Delete.INCOMPLETE -> "Incomplete listing"
    }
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
        drain(graph.database.transferLimits())
    }

    private suspend fun enterForeground(): Boolean {
        try {
            setForeground(foreground("Preparing file operations"))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            graph.database.deferQueued("Waiting for Android to allow background execution")
            return false
        }
        return true
    }

    // Transfer jobs can finish while draining, but cannot start while this worker holds execution.
    private suspend fun drain(limits: TransferLimits): Result = coroutineScope {
        var foreground = false
        val running = mutableMapOf<String, Pair<OperationScheduling.Reservation, Job>>()
        val wake = Channel<Unit>(Channel.CONFLATED)
        val reservations = launch { graph.queue.userTransfer.collect { wake.trySend(Unit) } }
        val observer = launch {
            graph.database.queue.map { rows -> rows.filter { it.status == "QUEUED" }.map { it.id } }
                .distinctUntilChanged().collect { wake.trySend(Unit) }
        }
        val notices = launch {
            graph.database.queue.map { rows ->
                rows.filter { it.status == "RUNNING" && it.id != graph.queue.userTransfer.value?.id }.map { row ->
                    when {
                        row.cancelling -> OperationProgress("Cancelling")
                        else -> row.progress ?: OperationProgress("Preparing")
                    }
                }
            }.distinctUntilChanged().collect { active ->
                if (active.isNotEmpty()) {
                    try { notifications.update(active) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { currentCoroutineContext().ensureActive() }
                }
                delay(400)
            }
        }
        try {
            while (isActive) {
                running.entries.removeAll { it.value.second.isCompleted }
                val pending = graph.database.queuedRequests()
                if (pending.isEmpty() && running.isEmpty()) break
                val transfer = graph.queue.userTransfer.value
                val plan = OperationScheduling(graph.providers)
                val slots = if (transfer == null) limits.operations else limits.operations - 1
                if (transfer != null) plan.reserve(transfer.reservation)
                running.values.forEach { plan.reserve(it.first) }
                val waiting = mutableMapOf<String, String>()
                for (candidate in pending) {
                    ensureActive()
                    if (running.size >= slots) {
                        waiting[candidate.id] = "Waiting for an available slot"
                        continue
                    }
                    val reservation = plan.reservation(candidate)
                    if (!plan.reserve(reservation)) {
                        waiting[candidate.id] = "Waiting for related file operations"
                    } else {
                        if (!foreground) {
                            if (!enterForeground()) return@coroutineScope Result.retry()
                            foreground = true
                        }
                        val claimed = graph.database.claimNext(candidate.id) ?: continue
                        val control = OperationControl(graph.providers, limits, graph.queue.transfers)
                        val job = launch { OperationRunner(applicationContext, graph).execute(claimed, control) }
                        running[claimed.id] = reservation to job
                        job.invokeOnCompletion { wake.trySend(Unit) }
                    }
                }
                graph.database.waiting(waiting)
                // The transfer job wakes queued work on exit. Don't spend dataSync time just waiting for it.
                if (running.isEmpty() && transfer != null) break
                if (running.isNotEmpty()) wake.receive()
            }
            Result.success()
        } finally {
            reservations.cancel()
            observer.cancel()
            notices.cancel()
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

internal class OperationRunner(private val applicationContext: Context, private val graph: AppGraph) {
    @OptIn(InternalCoroutinesApi::class)
    suspend fun execute(queued: OperationRequest, control: OperationControl) {
        // Transfers already queued before the preference existed retain their original checks.
        val request = if (queued.verify != null) queued else queued.copy(verify = when (queued.type) {
            OperationType.CREATE_ARCHIVE, OperationType.EXTRACT_ARCHIVE -> queued.deleteAfterArchive || queued.involvesVault
            OperationType.COPY, OperationType.MOVE, OperationType.RENAME, OperationType.PROCEDURE -> true
            else -> false
        })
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
                val copies = TemporaryCopyBatch()
                val job = async(control + copies, start = CoroutineStart.LAZY) {
                    if (graph.database.isCancelled(request.id)) throw CancellationException("Cancelled by user")
                    if (request.documentRootId != null) LunaDocumentsProvider.verifyQueuedWrite(graph, request, copies)
                    var lastCancelCheck = 0L
                    val journal = OperationJournal(request, graph.database::journal)
                    val emit: suspend (OperationEvent) -> Unit = { event ->
                        // Cleanup journal writes must still run after cancellation.
                        if (event is OperationEvent.Progress && event.phase != ProgressPhase.CLEANING_UP) {
                            val now = System.nanoTime()
                            if (lastCancelCheck == 0L || now - lastCancelCheck >= 100_000_000L) {
                                lastCancelCheck = now
                                if (graph.database.isCancelled(event.requestId)) throw CancellationException("Cancelled by user")
                            }
                        }
                        tracker.record(event)
                        journal.record(event)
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
                    } else try {
                        if (vault) DebugLog.duringVaultOperation { graph.engine.run(request, graph.queue.secretFor(request.id), emit) }
                        else graph.engine.run(request, graph.queue.secretFor(request.id), emit)
                    } finally { journal.flush() }
                }
                // A blocking provider call may prevent normal job completion until its transport is cancelled.
                job.invokeOnCompletion(onCancelling = true) { cause -> if (cause != null) control.cancel() }
                graph.queue.running[request.id] = OperationQueue.Running(job, control,
                    if (vault) request.vaultProviders else emptySet())
                val reporting = launch {
                    // Sample the latest state even if the next provider call blocks.
                    delay(150)
                    tracker.updates.collect { progress ->
                        try {
                            graph.database.progress(request.id, progress)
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
                } else if (request.taggedImport) {
                    val issue = result.outcomes.singleOrNull()?.detail as? StorageFailureDetail.InvalidTagManifest
                    listOfNotNull(counts, issue?.reportText()).joinToString(" · ")
                } else if (vault) counts else conflicts.firstOrNull()?.message ?: counts
                val report = if (annotationUpdateFailed) "$detail · Could not update some tags or comments" else detail
                finish(request, status, report, tracker.updates.value)
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                graph.database.reconcileTrash(request.id, emptyList())
                val byUser = graph.queue.running[request.id]?.cancelledByUser == true || graph.database.isCancelled(request.id)
                finish(request, if (byUser) "CANCELLED" else "INTERRUPTED",
                    if (request.overwriteSource) "Overwrite interrupted. Originals may be partially overwritten."
                    else if (control.cleanupStopped) "Cleanup stopped. Inspect temporary files and completed changes."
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

    private suspend fun finish(request: OperationRequest, status: String, detail: String, progress: OperationProgress) {
        graph.database.finish(request.id, status, detail, progress)
        if (request.type == OperationType.PROCEDURE) {
            val title = graph.database.procedureRuns.value.firstOrNull { it.id == request.id }?.title ?: "Procedure"
            ProcedureNotifications(applicationContext).post(request, title, status, detail)
        }
    }
}

internal class OperationJournal(
    private val request: OperationRequest,
    private val append: suspend (String, List<JournalRecord>) -> Unit,
) {
    private val vault = request.involvesVault
    private val deleteRoots = if (request.type == OperationType.DELETE) request.sources.toHashSet() else null
    private var completedChild: JournalRecord? = null
    private var deleted = 0
    private var childFailed = false
    private var atomicDeleteCount: Int? = null

    suspend fun record(event: OperationEvent) {
        val record = when (event) {
            is OperationEvent.Journal -> intent(event)
            is OperationEvent.ItemFinished -> {
                val outcome = event.outcome
                val source = outcome.source
                val child = deleteRoots != null && source != null && source !in deleteRoots
                val result = result(outcome, child) ?: return
                // Share a transaction with the next intent. Every intent is still durable before mutation.
                if (child && outcome.status == ItemStatus.SUCCESS && completedChild == null) {
                    completedChild = result
                    return
                }
                result
            }
            else -> return
        }
        if (completedChild == null) append(event.requestId, listOf(record))
        else {
            flush(record)
            currentCoroutineContext().ensureActive()
        }
    }

    suspend fun flush(next: JournalRecord? = null) {
        val previous = completedChild ?: return
        withContext(NonCancellable) {
            append(request.id, listOfNotNull(previous, next))
            completedChild = null
        }
    }

    private fun intent(event: OperationEvent.Journal): JournalRecord {
        val phase = event.phase.name.lowercase().replace('_', ' ')
        if (!vault) return JournalRecord("$phase: ${event.message}", listOfNotNull(event.artifact),
            if (event.phase != JournalPhase.STAGING || event.artifact == null) event.message else null,
            source = event.source, destination = event.destination)
        // Retain only generated temporary names for recovery. Provider references can contain paths.
        if (deleteRoots != null) atomicDeleteCount = event.atomicDeleteCount
        val generated = event.stagingName?.takeIf { event.phase == JournalPhase.STAGING && generatedStage.matches(it) }
        return JournalRecord(if (generated == null) phase else "$phase · $generated")
    }

    private fun result(outcome: ItemOutcome, child: Boolean): JournalRecord? {
        if (!vault) return JournalRecord(outcome.message.orEmpty(), outcome.artifacts,
            "${outcome.status.name.lowercase()}: ${outcome.message ?: "Item completed"}" +
                (outcome.error?.let { " ($it)" } ?: ""), source = outcome.source, destination = outcome.destination)
        if (deleteRoots != null) {
            atomicDeleteCount?.let { count ->
                if (count == 0) return null
                atomicDeleteCount = 0
                if (outcome.status == ItemStatus.SUCCESS) return JournalRecord("$count deleted")
            }
            // A child failure propagates through each ancestor up to the selected folder.
            if (child) {
                if (outcome.status == ItemStatus.SUCCESS) deleted++
                if (outcome.status == ItemStatus.FAILED) {
                    if (childFailed) return null
                    childFailed = true
                }
            } else {
                val stopped = childFailed && outcome.status == ItemStatus.FAILED
                val count = deleted
                childFailed = false
                deleted = 0
                if (stopped) return JournalRecord("Folder deletion stopped · $count deleted")
            }
        }
        val detail = if (request.overwriteSource && outcome.status != ItemStatus.SUCCESS &&
            outcome.destination != null) "Copy published; source removal incomplete"
            else outcome.status.name.lowercase()
        val errno = outcome.errno?.let { "${it.call.name.lowercase()} (errno ${it.number})" }
        return JournalRecord(listOfNotNull(detail, outcome.error?.name, errno, outcome.detail?.reportText()).joinToString(" · "))
    }

    private companion object {
        val generatedStage = Regex("""\.luna-(?:archive|[0-9a-f]{8}-[0-9a-f]{3})-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\.partial""")
    }
}
