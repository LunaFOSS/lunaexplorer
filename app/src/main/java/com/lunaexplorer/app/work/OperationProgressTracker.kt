package com.lunaexplorer.app.work

import com.lunaexplorer.app.model.OperationProgress
import com.lunaexplorer.core.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class OperationProgressTracker(
    request: OperationRequest,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val vault = request.involvesVault
    private val state = MutableStateFlow(OperationProgress("Preparing", steps = request.steps.size))
    val updates = state.asStateFlow()
    private var source: NodeRef? = null
    private val copied = mutableMapOf<NodeRef?, Long>()
    private var sampleTime = 0L
    private var sampleBytes = 0L
    private var samplePhase: ProgressPhase? = null
    private var sampleName = ""
    private var parallelSample = false
    private var removalStarted: Long? = null

    fun step(number: Int) {
        state.value = OperationProgress("Preparing", transferred = state.value.transferred,
            step = number, steps = state.value.steps)
        samplePhase = null
        removalStarted = null
    }

    fun record(event: OperationEvent) {
        val current = state.value
        when (event) {
            is OperationEvent.Started -> {
                copied.clear()
                source = null
                samplePhase = null
                removalStarted = null
                state.value = OperationProgress("Preparing", transferred = current.transferred,
                    totalItems = event.totalItems, step = current.step, steps = current.steps)
            }
            is OperationEvent.Progress -> update(event, current)
            is OperationEvent.SourceChanged -> {
                val counts = event.counts ?: return
                // Only confirmed removals advance the bar, including the final folder itself.
                val rate = removalRate(counts, now())
                if (counts.completed == counts.total) removalStarted = null
                state.value = current.copy(phase = "Deleting", counts = counts, itemsPerSecond = rate, cleanup = false,
                    bytes = null, totalBytes = null, bytesPerSecond = null)
            }
            is OperationEvent.ItemFinished -> if (event.outcome.source == source) removalStarted = null
            is OperationEvent.Journal -> {
                val phase = when (event.phase) {
                    JournalPhase.COMMITTING -> {
                        if (samplePhase == ProgressPhase.RENAMING || samplePhase == ProgressPhase.CREATING) return
                        "Publishing"
                    }
                    JournalPhase.PUBLISHED -> "Finishing"
                    JournalPhase.DELETING_SOURCE -> "Deleting"
                    JournalPhase.CLEANUP -> "Cleaning up"
                    else -> return
                }
                samplePhase = null
                val removing = event.phase == JournalPhase.DELETING_SOURCE && removalStarted != null
                state.value = current.copy(phase = phase, bytes = null, totalBytes = null, bytesPerSecond = null,
                    counts = if (removing) current.counts else null, cleanup = false, activeFiles = 1,
                    itemsPerSecond = if (removing) current.itemsPerSecond else null)
            }
            else -> Unit
        }
    }

    private fun removalRate(counts: OperationCounts, time: Long): Double? {
        val elapsed = removalStarted?.let { time - it } ?: 0L
        return if (elapsed >= 1_000 && counts.completed >= 3 && counts.completed < (counts.total ?: 0))
            counts.completed * 1000.0 / elapsed else null
    }

    private fun update(event: OperationEvent.Progress, current: OperationProgress) {
        val archive = event.phase == ProgressPhase.COMPRESSING || event.phase == ProgressPhase.EXTRACTING
        val changedSource = source != event.source
        source = event.source
        // Verification can revisit earlier sources after a deferred write.
        val previousBytes = copied[event.source] ?: 0L
        val added = (event.bytesCopied - previousBytes).coerceAtLeast(0)
        if (added > 0) copied[event.source] = event.bytesCopied
        val time = now()
        val cleanup = event.phase == ProgressPhase.CLEANING_UP
        val removing = cleanup || event.phase == ProgressPhase.DELETING || event.phase == ProgressPhase.OVERWRITING
        if (event.phase == ProgressPhase.SCANNING || changedSource || cleanup != current.cleanup) removalStarted = null
        if (removing && event.counts?.completed == 0 && removalStarted == null) removalStarted = time
        val bytes = event.phaseBytes
        val transferred = current.transferred + added.coerceAtMost(Long.MAX_VALUE - current.transferred)
        // Interleaving file events would reset a single-file speed sample on every switch.
        val parallel = event.activeFiles > 1 && event.phase == ProgressPhase.COPYING
        val observed = if (parallel) transferred else bytes
        var rate = current.bytesPerSecond
        if (parallel != parallelSample || samplePhase != event.phase || observed < sampleBytes ||
            !parallel && (changedSource || !archive && sampleName != event.currentName)) {
            parallelSample = parallel
            samplePhase = event.phase
            sampleName = event.currentName
            sampleTime = time
            sampleBytes = observed
            rate = null
        } else if (time - sampleTime >= 600) {
            val measured = (observed - sampleBytes) * 1000.0 / (time - sampleTime)
            rate = (rate?.let { it * .6 + measured * .4 } ?: measured).toLong().takeIf { it > 0 && measured > 0 }
            sampleTime = time
            sampleBytes = observed
        }
        val label = when (event.phase) {
            ProgressPhase.COPYING -> "Copying"
            ProgressPhase.VERIFYING -> "Verifying"
            ProgressPhase.CHECKING_ORIGINAL -> "Checking original"
            ProgressPhase.CHECKING_DESTINATION -> "Checking destination"
            ProgressPhase.SCANNING -> "Scanning"
            ProgressPhase.DELETING -> "Deleting"
            ProgressPhase.CLEANING_UP -> "Cleaning up"
            ProgressPhase.OVERWRITING -> "Overwriting"
            ProgressPhase.MOVING -> "Moving"
            ProgressPhase.RENAMING -> "Renaming"
            ProgressPhase.CREATING -> "Creating folder"
            ProgressPhase.COMPRESSING -> "Compressing"
            ProgressPhase.EXTRACTING -> "Extracting"
            ProgressPhase.UPDATING_ARCHIVE -> "Updating archive"
        }
        state.value = OperationProgress(
            phase = label, name = if (vault) "Vault operation" else event.currentName,
            bytes = bytes, totalBytes = event.phaseTotal, bytesPerSecond = rate,
            transferred = transferred, aggregateVolume = vault,
            completedItems = event.completedItems, totalItems = event.totalItems, archive = archive,
            counts = event.counts, itemsPerSecond = if (cleanup) event.counts?.let { removalRate(it, time) }
                else current.itemsPerSecond.takeIf { removing && !changedSource && !current.cleanup },
            cleanup = event.phase == ProgressPhase.CLEANING_UP, activeFiles = event.activeFiles,
            step = current.step, steps = current.steps,
        )
    }
}
