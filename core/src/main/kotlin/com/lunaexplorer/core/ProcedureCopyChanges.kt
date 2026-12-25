package com.lunaexplorer.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable

@Serializable
data class ProcedureCopyChanges(
    val exclusions: List<String> = emptyList(),
    val verifyContents: Boolean = false,
) {
    internal fun validate() {
        require(exclusions.all { pattern ->
            pattern.split('/').all { it.isNotEmpty() && it != "." && it != ".." && '\u0000' !in it }
        }) { "Use relative exclusion paths" }
    }
}

data class CopyChangesScope(val procedureId: String, val stepId: String, val source: NodeRef, val destination: NodeRef)

interface CopyChangesHistory {
    suspend fun readCopies(scope: CopyChangesScope): Map<List<String>, ComparedCopy>
    suspend fun rememberCopies(scope: CopyChangesScope, copies: List<ComparedCopy>)
}

enum class CopyChangesAction(val label: String) {
    COPY("Copy"), UPDATE("Update"), CHECK("Check contents"), CONFLICT("Conflict"),
}

data class CopyChangesRow(val path: List<String>, val action: CopyChangesAction, val issue: String? = null)

data class CopyChangesPreview(
    val rows: List<CopyChangesRow>,
    val unchanged: Int,
    val destinationOnly: Int,
)

internal class CopyChangesPlan(
    val request: OperationRequest?,
    val conflicts: List<ItemOutcome>,
    val matches: List<ComparedCopy>,
    val preview: CopyChangesPreview,
    val destinationName: String,
)

internal class CopyChangesPlanner(private val registry: ProviderRegistry, private val history: CopyChangesHistory?) {
    private val comparison = FolderComparison(registry)

    suspend fun plan(step: ProcedureStep, scope: CopyChangesScope, previewOnly: Boolean): CopyChangesPlan {
        val backup = checkNotNull(step.copyChanges)
        val originalPath = registry.provider(scope.source).localComparisonPath(scope.source)
        val destinationPath = registry.provider(scope.destination).localComparisonPath(scope.destination)
        if (originalPath != null && destinationPath != null) {
            require(!originalPath.containsLocalPath(destinationPath) && !destinationPath.containsLocalPath(originalPath)) {
                "Choose folders that don’t contain one another"
            }
        }
        val patterns = backup.exclusions.map { it.split('/') }
        val compared = comparison.compare(scope.source, scope.destination, recursive = step.folderDepth.recursive) { path ->
            patterns.any { pattern ->
                if (pattern.size == 1) matchesProcedurePattern(pattern.single(), path.last())
                else pattern.size == path.size && pattern.zip(path).all { (part, name) -> matchesProcedurePattern(part, name) }
            }
        }
        require(compared.canCopyTo(FolderCopyDirection.LEFT_TO_RIGHT)) { "The destination folder is read-only" }
        val previous = history?.readCopies(scope).orEmpty()
        val selected = mutableListOf<FolderDifference>()
        val conflicts = mutableListOf<ItemOutcome>()
        val matches = mutableListOf<ComparedCopy>()
        val preview = mutableListOf<CopyChangesRow>()
        var unchanged = 0
        var destinationOnly = 0
        for (row in compared.rows) {
            currentCoroutineContext().ensureActive()
            if (!step.folderDepth.includes(topLevel = row.path.size == 1)) continue
            val original = row.left
            val destination = row.right
            fun conflict(reason: String) {
                preview += CopyChangesRow(row.path, CopyChangesAction.CONFLICT, reason)
                conflicts += ItemOutcome(original?.ref, status = ItemStatus.CONFLICT, error = StorageError.CONFLICT,
                    message = "${row.path.joinToString("/")}: $reason")
            }
            if (original == null) {
                destinationOnly++
            } else if (row.kind == FolderDifferenceKind.BLOCKED) {
                conflict("This path cannot be copied")
            } else if (destination == null) {
                selected += row
                preview += CopyChangesRow(row.path, CopyChangesAction.COPY)
            } else {
                val lastCopy = previous[row.path]
                val originalMatches = !backup.verifyContents && lastCopy?.source?.unchanged(original) == true
                // An earlier fast copy recorded the source digest but never read the destination back.
                val destinationMatches = !backup.verifyContents && lastCopy?.destination?.unchanged(destination) == true &&
                    (step.verify != true || lastCopy.verified)
                val differentSizes = original.size != null && destination.size != null && original.size != destination.size
                val conflictReason = if (lastCopy == null) "Existing destination differs" else "Destination changed since the backup"
                when {
                    originalMatches && destinationMatches -> unchanged++
                    lastCopy == null && differentSizes -> conflict(conflictReason)
                    previewOnly -> {
                        val action = if (destinationMatches && differentSizes) CopyChangesAction.UPDATE else CopyChangesAction.CHECK
                        preview += CopyChangesRow(row.path, action)
                    }
                    else -> {
                        val destinationHash = if (destinationMatches) checkNotNull(lastCopy).sha256 else comparison.hash(destination)
                        val originalHash = when {
                            originalMatches -> checkNotNull(lastCopy).sha256
                            // A size difference already proves a change. Check the version at copy time and
                            // compute the new digest in the transfer stream instead of reading the file twice.
                            differentSizes && !backup.verifyContents &&
                                (original.version != null || original.modified != null) -> null
                            else -> comparison.hash(original)
                        }
                        when {
                            originalHash != null && originalHash == destinationHash -> {
                                matches += ComparedCopy(row.path, ExpectedOperationSource(original),
                                    ExpectedOperationSource(destination), originalHash,
                                    verified = !destinationMatches || lastCopy?.verified == true)
                                unchanged++
                            }
                            lastCopy?.sha256 == destinationHash -> {
                                selected += row.copy(kind = FolderDifferenceKind.CHANGED,
                                    leftSha256 = originalHash, rightSha256 = destinationHash)
                                preview += CopyChangesRow(row.path, CopyChangesAction.UPDATE)
                            }
                            else -> conflict(conflictReason)
                        }
                    }
                }
            }
        }
        val request = if (!previewOnly && selected.isNotEmpty()) {
            compared.copy(rows = selected).copyRequest(FolderCopyDirection.LEFT_TO_RIGHT,
                selected.mapTo(mutableSetOf()) { it.path }, verify = step.verify)
        } else null
        return CopyChangesPlan(request, conflicts, matches, CopyChangesPreview(preview, unchanged, destinationOnly), compared.right.name)
    }

    private fun ExpectedOperationSource.unchanged(entry: Entry) =
        (version != null || size != null && modified != null) && matches(entry)
}
