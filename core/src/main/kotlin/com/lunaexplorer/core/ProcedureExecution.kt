package com.lunaexplorer.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.LocalDateTime

data class ProcedureExecutionResult(
    val operation: OperationResult,
    val steps: List<ProcedureStepResult>,
    val stoppedAt: Int? = null,
    val stoppedByControl: Boolean = false,
) {
    val outcomes get() = operation.outcomes
    val requestId get() = operation.requestId
    val successful get() = steps.none { it.status == ProcedureStepStatus.FAILED } &&
        outcomes.all { it.status == ItemStatus.SUCCESS || it.status == ItemStatus.SKIPPED }

    fun summary(): String = buildList {
        stoppedAt?.let { add(if (stoppedByControl) "Stopped by step $it" else "Stopped at step $it") }
        val completed = steps.count { it.status == ProcedureStepStatus.SUCCEEDED }
        val skipped = steps.count { it.status == ProcedureStepStatus.SKIPPED }
        val failed = steps.count { it.status == ProcedureStepStatus.FAILED }
        add("$completed steps completed")
        if (skipped > 0) add("$skipped skipped")
        if (failed > 0) add("$failed failed")
        outcomes.lastOrNull { it.status != ItemStatus.SUCCESS && it.status != ItemStatus.SKIPPED }
            ?.message?.let(::add)
    }.joinToString(" · ")
}

class ProcedureExecution(
    private val planner: ProcedurePlanner,
    private val engine: OperationEngine,
    private val now: () -> LocalDateTime = LocalDateTime::now,
) {
    suspend fun run(
        request: OperationRequest,
        onStep: suspend (Int, ProcedureStep) -> Unit,
        onEvent: suspend (OperationEvent) -> Unit,
        onOperation: suspend (OperationRequest) -> Unit = {},
        onStepFinished: suspend (Int, ProcedureStep, ProcedureStepResult) -> Unit = { _, _, _ -> },
    ): ProcedureExecutionResult = withContext(Dispatchers.IO) {
        validateProcedureRun(request.steps)
        val names = ProcedureNames(now())
        val outcomes = mutableListOf<ItemOutcome>()
        val steps = mutableListOf<ProcedureStepResult>()
        val referencedCopies = request.steps.mapNotNull { it.tagAction }.filter { it.copyStepId != null }
            .groupBy({ it.copyStepId }, { it.target }).mapValues { (_, targets) -> targets.toSet() }
        val copies = mutableMapOf<Pair<String, ProcedureTagTarget>, List<ProcedureCopyReference>>()
        val changedSources = mutableMapOf<NodeRef, Int>()
        val changedTrees = mutableMapOf<NodeRef, Int>()
        val publications = mutableMapOf<NodeRef, Int>()
        var stoppedAt: Int? = null
        var stoppedByControl = false
        for ((index, step) in request.steps.withIndex()) {
            currentCoroutineContext().ensureActive()
            val number = index + 1
            if (!step.conditionsMet(steps)) {
                val skipped = ProcedureStepResult(step.id, ProcedureStepStatus.SKIPPED, 0)
                steps += skipped
                onStepFinished(number, step, skipped)
                continue
            }
            onStep(number, step)
            if (step.control == ProcedureControl.STOP) {
                val stopped = ProcedureStepResult(step.id, ProcedureStepStatus.SUCCEEDED, 0)
                steps += stopped
                onStepFinished(number, step, stopped)
                stoppedAt = number
                stoppedByControl = true
                break
            }
            var failed = false
            var outputCount = 0
            try {
                val tagAction = step.tagAction
                if (tagAction != null) {
                    val selection = tagAction.copyStepId?.let { copies[it to tagAction.target] }.orEmpty()
                    if (selection.any { item ->
                            (changedSources[item.ref] ?: 0) > item.step ||
                                (item.expected?.directory == false && (publications[item.ref] ?: 0) > item.step) ||
                                item.ancestors.any { (changedTrees[it] ?: 0) > item.step }
                        }) changedProcedureCopy()
                    val tagged = planner.changeTag(step, names, selection)
                    outcomes += tagged
                    outputCount = tagged.size
                    for (item in tagged) onEvent(OperationEvent.ItemFinished(request.id, item))
                } else {
                    val emit: suspend (OperationEvent) -> Unit = { event ->
                        onEvent(event)
                        if (copies.isNotEmpty()) when (event) {
                            is OperationEvent.SourceChanged -> {
                                if (event.source != event.destination || event.relativePath.isNotEmpty()) changedSources[event.source] = number
                                if (event.subtree) changedTrees[event.source] = number
                            }
                            is OperationEvent.Journal -> event.artifact?.takeIf { event.phase == JournalPhase.PUBLISHED }
                                ?.let { publications[it] = number }
                            else -> Unit
                        }
                    }
                    val planned = step.withVerificationDefault(request.verify)
                    val backupScope = if (step.copyChanges != null) {
                        planner.copyChangesScope(step, names, request.procedureId ?: request.id)
                    } else null
                    val backup = backupScope?.let { planner.planCopyChanges(planned, it) }
                    val actions = if (backup != null) {
                        listOfNotNull(backup.request)
                    } else {
                        planner.plan(planned, names) { preparation ->
                            onOperation(preparation)
                            val result = engine.run(preparation.copy(id = request.id), onEvent = emit)
                            outcomes += result.outcomes
                            if (!result.successful) throw StepFailed()
                            result
                        }
                    }
                    val backupRecords = backup?.matches?.toMutableList()
                    for (action in actions) {
                        currentCoroutineContext().ensureActive()
                        onOperation(action)
                        val result = engine.run(action.copy(id = request.id), onEvent = emit)
                        outcomes += result.outcomes
                        val completed = result.outcomes.filter { it.status == ItemStatus.SUCCESS }
                        outputCount += completed.size
                        backupRecords?.addAll(completed.mapNotNull { it.comparedCopy })
                        for (target in referencedCopies[step.id].orEmpty()) {
                            copies[step.id to target] = planner.copyReferences(completed, target, number)
                        }
                        if (result.outcomes.any { it.status != ItemStatus.SUCCESS && it.status != ItemStatus.SKIPPED }) {
                            failed = true
                            break
                        }
                    }
                    if (backupScope != null && backup != null) {
                        planner.rememberCopies(backupScope, checkNotNull(backupRecords))
                        outcomes += backup.conflicts
                        for (conflict in backup.conflicts) onEvent(OperationEvent.ItemFinished(request.id, conflict))
                        if (backup.conflicts.isNotEmpty()) failed = true
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: StepFailed) {
                currentCoroutineContext().ensureActive()
                failed = true
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                val failure = ItemOutcome(null, status = ItemStatus.FAILED,
                    message = "Step $number: ${error.message ?: "Operation failed"}",
                    error = (error as? StorageException)?.reason)
                outcomes += failure
                onEvent(OperationEvent.ItemFinished(request.id, failure))
                failed = true
            }
            val result = ProcedureStepResult(step.id,
                if (failed) ProcedureStepStatus.FAILED else ProcedureStepStatus.SUCCEEDED, outputCount)
            steps += result
            onStepFinished(number, step, result)
            if (failed && step.onFailure == ProcedureFailurePolicy.STOP) {
                stoppedAt = number
                break
            }
        }
        ProcedureExecutionResult(OperationResult(request.id, outcomes), steps, stoppedAt, stoppedByControl)
    }

    private class StepFailed : Exception()
}
