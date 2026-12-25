package com.lunaexplorer.core

import java.security.MessageDigest
import kotlinx.serialization.Serializable
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext

enum class OperationType { COPY, MOVE, DELETE, RENAME, CREATE_FOLDER, CREATE_ARCHIVE, EXTRACT_ARCHIVE, PROCEDURE }
enum class ConflictPolicy { ASK, REPLACE, SKIP, KEEP_BOTH, MERGE }
enum class ItemStatus { SUCCESS, SKIPPED, CONFLICT, FAILED, CANCELLED }

@Serializable
data class ExpectedReplacement(val ref: NodeRef, val modified: Long?, val version: String?, val bytes: Long, val sha256: String) {
    fun matches(entry: Entry): Boolean = !entry.directory && !entry.link && entry.ref == ref && entry.modified == modified &&
        entry.version == version && (entry.size == null || entry.size == bytes)
}

@Serializable
data class ExpectedOperationSource(
    val ref: NodeRef,
    val directory: Boolean,
    val size: Long?,
    val modified: Long?,
    val version: String?,
    val link: Boolean = false,
) {
    constructor(entry: Entry) : this(entry.ref, entry.directory, entry.size, entry.modified, entry.version, entry.link)

    fun matches(entry: Entry): Boolean = entry.ref == ref && entry.directory == directory && entry.link == link &&
        (size == null || entry.size == size) && (modified == null || entry.modified == modified) &&
        (version == null || entry.version == version)
}

@Serializable
data class FolderCopyTarget(
    val source: NodeRef,
    val path: List<String>,
    val existing: ExpectedOperationSource? = null,
    val sourceSha256: String? = null,
    val targetSha256: String? = null,
)

@Serializable
data class OperationRequest(
    val id: String = UUID.randomUUID().toString(),
    val type: OperationType,
    val sources: List<NodeRef> = emptyList(),
    val destination: NodeRef? = null,
    val name: String? = null,
    val conflictPolicy: ConflictPolicy = ConflictPolicy.ASK,
    val archive: ArchiveSpec? = null,
    /** On a [Feature.VERSIONED] provider, hide what the user asked removed (a delete, a move's or rename's source) instead of removing every version. */
    val keepVersions: Boolean = false,
    val steps: List<ProcedureStep> = emptyList(),
    val procedureId: String? = null,
    val notifyOnSuccess: Boolean = false,
    val notifyOnFailure: Boolean = false,
    val deleteAfterArchive: Boolean = false,
    val archiveKeepBoth: Boolean = false,
    val overwriteSource: Boolean = false,
    val vaultConfirmed: Boolean = false,
    val retryVaults: Set<String> = emptySet(),
    val expectedReplacement: ExpectedReplacement? = null,
    val expectedSources: List<ExpectedOperationSource> = emptyList(),
    val folderCopyTargets: List<FolderCopyTarget> = emptyList(),
    val emptyFolderRoot: NodeRef? = null,
    val emptyFolderDepth: ProcedureDepth = ProcedureDepth.ALL_LEVELS,
    val documentRootId: String? = null,
)

val OperationRequest.involvesVault: Boolean
    get() = retryVaults.isNotEmpty() || destination?.isVaultEntry == true || sources.any { it.isVaultEntry } ||
        expectedSources.any { it.ref.isVaultEntry }

val OperationRequest.vaultProviders: Set<String>
    get() = retryVaults + (sources + listOfNotNull(destination) + expectedSources.map { it.ref })
        .filter { it.isVaultEntry }.map { it.provider }

val OperationRequest.crossesVault: Boolean
    get() = destination?.let { target ->
        sources.any { source -> source.provider != target.provider && (source.isVaultEntry || target.isVaultEntry) }
    } == true

val OperationRequest.deletesVaultItems: Boolean
    get() = (type == OperationType.DELETE || deleteAfterArchive) && sources.any { it.isVaultEntry }

data class ItemOutcome(
    val source: NodeRef?,
    val destination: NodeRef? = null,
    val status: ItemStatus,
    val message: String? = null,
    val error: StorageError? = null,
    val artifacts: List<NodeRef> = emptyList(),
    /** Set only on a CONFLICT outcome: whether the colliding source is a directory. */
    val sourceDirectory: Boolean = false,
    val conflictName: String? = null,
    val errno: StorageErrno? = null,
    val detail: StorageFailureDetail? = null,
    val comparedCopy: ComparedCopy? = null,
    val canMerge: Boolean = true,
)

@Serializable
data class ComparedCopy(
    val path: List<String>,
    val source: ExpectedOperationSource,
    val destination: ExpectedOperationSource,
    val sha256: String,
)

data class OperationResult(val requestId: String, val outcomes: List<ItemOutcome>) {
    val successful: Boolean get() = outcomes.isNotEmpty() && outcomes.all { it.status == ItemStatus.SUCCESS }
}

enum class JournalPhase { STAGING, IN_PLACE, VERIFIED, COMMITTING, PUBLISHED, DELETING_SOURCE, CLEANUP, RETAINED_ARTIFACT }
enum class ProgressPhase { COPYING, VERIFYING, DELETING, OVERWRITING, MOVING, RENAMING, CREATING, COMPRESSING, EXTRACTING, UPDATING_ARCHIVE }

/** A [Journal] event must be durably recorded before the callback returns; the engine acts only after it does. */
sealed interface OperationEvent {
    val requestId: String
    data class Started(override val requestId: String, val totalItems: Int) : OperationEvent
    data class Progress(
        override val requestId: String,
        val source: NodeRef?,
        val currentName: String,
        val bytesCopied: Long,
        val totalBytes: Long?,
        val completedItems: Int,
        val totalItems: Int,
        val phase: ProgressPhase = ProgressPhase.COPYING,
        val phaseBytes: Long = bytesCopied,
        val phaseTotal: Long? = totalBytes,
    ) : OperationEvent
    data class Journal(
        override val requestId: String,
        val phase: JournalPhase,
        val source: NodeRef?,
        val artifact: NodeRef? = null,
        val destination: NodeRef? = null,
        val message: String = "",
        val stagingName: String? = null,
    ) : OperationEvent
    data class SourceChanged(
        override val requestId: String,
        val source: NodeRef,
        val destination: NodeRef? = null,
        val relativePath: List<String> = emptyList(),
        val subtree: Boolean = false,
    ) : OperationEvent
    data class ItemFinished(override val requestId: String, val outcome: ItemOutcome) : OperationEvent
    data class Finished(val result: OperationResult) : OperationEvent {
        override val requestId: String get() = result.requestId
    }
}

/** Cap on re-listing a folder during delete, so a folder that keeps being written to cannot loop forever. */
private const val DELETE_LIST_PASSES = 64

// Publish only verified copies; a move deletes its source after publication.
class OperationEngine(
    private val registry: ProviderRegistry,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val archives: ArchiveEngine = ArchiveEngine(registry, dispatcher),
) {
    suspend fun run(
        request: OperationRequest,
        /** Archive password; deliberately not part of the serializable [request]. */
        password: String = "",
        onEvent: suspend (OperationEvent) -> Unit = {},
    ): OperationResult = withContext(dispatcher) {
        if ((request.crossesVault || request.deletesVaultItems) && !request.vaultConfirmed) {
            throw StorageException(StorageError.PERMISSION, "Vault operation requires confirmation")
        }
        if (request.overwriteSource && request.type != OperationType.DELETE &&
            !(request.type == OperationType.EXTRACT_ARCHIVE && request.deleteAfterArchive && request.sources.none { it.isVaultEntry }) &&
            !(request.type == OperationType.MOVE && request.destination?.isVaultEntry == true &&
                request.sources.none { it.isVaultEntry })) {
            throw StorageException(StorageError.UNSUPPORTED, "Overwrite requires source deletion")
        }
        protectOpenVaults(request)
        val sources = when (request.type) {
            OperationType.PROCEDURE -> throw IllegalArgumentException("Procedures must run through the operation queue")
            OperationType.CREATE_FOLDER -> listOf(null)
            // All sources go into one archive, so the run has a single item.
            OperationType.CREATE_ARCHIVE -> {
                if (request.sources.isEmpty()) throw IllegalArgumentException("Select at least one item")
                listOf(null)
            }
            else -> request.sources.distinct()
        }
        if (sources.isEmpty()) throw IllegalArgumentException("Select at least one item")
        if (request.type == OperationType.RENAME && sources.size != 1) {
            throw IllegalArgumentException("Rename accepts exactly one item")
        }
        if (request.type == OperationType.EXTRACT_ARCHIVE && sources.size != 1) {
            throw IllegalArgumentException("Extract accepts exactly one archive")
        }
        require(request.expectedReplacement == null || request.type in setOf(OperationType.COPY, OperationType.MOVE) && sources.size == 1 &&
            request.conflictPolicy == ConflictPolicy.REPLACE && request.name != null) { "A guarded replacement requires one file" }
        require(request.emptyFolderRoot != null || request.emptyFolderDepth == ProcedureDepth.ALL_LEVELS) {
            "Missing empty folder root"
        }
        request.emptyFolderRoot?.let { root ->
            require(request.type == OperationType.DELETE && !request.overwriteSource && !request.keepVersions &&
                request.sources.all { it.provider == root.provider && it != root }) { "Invalid empty folder selection" }
        }
        val expectedSources = request.expectedSources.associateBy { it.ref }
        val folderCopyTargets = request.folderCopyTargets.associateBy { it.source }
        if (folderCopyTargets.isNotEmpty()) {
            require(request.type == OperationType.COPY && request.destination != null && request.name == null &&
                request.expectedReplacement == null && request.folderCopyTargets.size == sources.size &&
                sources.all { it in folderCopyTargets && it in expectedSources }) { "Invalid compared file selection" }
            require(request.folderCopyTargets.distinctBy { it.path }.size == sources.size)
            request.folderCopyTargets.forEach { target ->
                require(target.path.isNotEmpty() && target.path.size <= 257)
                target.path.forEach(::validateName)
            }
        }
        onEvent(OperationEvent.Started(request.id, sources.size))
        // DeferredWrites providers read this context element to group the run's writes until flush.
        val run = StorageRun(sourcesContainVaultData = request.sources.any { it.isVaultEntry }) { name ->
            onEvent(OperationEvent.Progress(request.id, null, name, 0L, null, 0, 0, ProgressPhase.UPDATING_ARCHIVE))
        }
        // Source deletions for moves into a DeferredWrites provider; they run only after the flush.
        val removeAfterFlush = mutableListOf<suspend () -> Unit>()
        var applied = false
        val outcomes = mutableListOf<ItemOutcome>()
        val lastProgressAt = LongArray(ProgressPhase.entries.size)
        // (folder, isDirectory) pairs found unable to rename what they create; later items skip the staging probe.
        val inPlaceDestinations = mutableSetOf<Pair<NodeRef, Boolean>>()
        try {
            withContext(run) {
                for (source in sources) {
                    currentCoroutineContext().ensureActive()
                    val progress = ItemProgress(source, outcomes.size, sources.size, lastProgressAt)
                    val session = Session(request, source, progress, onEvent,
                        inPlaceDestinations = inPlaceDestinations, password = password,
                        removeAfterFlush = removeAfterFlush, expectedSources = expectedSources)
                    val outcome = try {
                        when (request.type) {
                            OperationType.COPY, OperationType.MOVE -> requireNotNull(source).let { session.transfer(it, folderCopyTargets[it]) }
                            OperationType.DELETE -> session.delete(requireNotNull(source))
                            OperationType.RENAME -> session.rename(requireNotNull(source))
                            OperationType.CREATE_FOLDER -> session.createFolder()
                            OperationType.CREATE_ARCHIVE -> session.createArchive()
                            OperationType.EXTRACT_ARCHIVE -> session.extractArchive(requireNotNull(source))
                            OperationType.PROCEDURE -> throw IllegalArgumentException("Procedures must run through the operation queue")
                        }
                    } catch (cancelled: CancellationException) {
                        withContext(NonCancellable) {
                            val artifacts = session.cleanup()
                            onEvent(OperationEvent.ItemFinished(request.id, ItemOutcome(source, session.published,
                                ItemStatus.CANCELLED, "Cancelled. Completed changes are retained; review any published destination.",
                                artifacts = artifacts)))
                        }
                        throw cancelled
                    } catch (failure: Exception) {
                        val artifacts = withContext(NonCancellable) { session.cleanup() }
                        val reason = classify(failure)
                        val conflict = failure as? NameConflictException
                        ItemOutcome(source, session.published, if (conflict != null) ItemStatus.CONFLICT else ItemStatus.FAILED,
                            failure.message ?: "Storage operation failed", reason, artifacts,
                            sourceDirectory = conflict?.directory == true, conflictName = conflict?.name,
                            canMerge = conflict?.canMerge != false,
                            errno = (failure as? StorageException)?.errno, detail = failure.storageFailureDetail)
                    }
                    outcomes += outcome
                    onEvent(OperationEvent.ItemFinished(request.id, outcome))
                }
            }
            // Deferred writes are applied once per run. A flush failure must propagate: items have
            // already reported success on the strength of it.
            registry.all.filterIsInstance<DeferredWrites>().forEach { it.flush(run) }
            // Sources of deferred moves go only after the flush, so a failed flush cannot lose the file.
            removeAfterFlush.forEach { it() }
            applied = true
            OperationResult(request.id, outcomes.toList()).also { onEvent(OperationEvent.Finished(it)) }
        } finally {
            // On failure or cancellation, drop the run's unapplied deferred writes.
            if (!applied) withContext(NonCancellable) {
                registry.all.filterIsInstance<DeferredWrites>().forEach { runCatching { it.discardPending(run) } }
            }
        }
    }

    private fun protectOpenVaults(request: OperationRequest) {
        request.destination?.let { registry.protectVaultBacking(it) }
        val coversChildren = request.type !in setOf(OperationType.COPY, OperationType.CREATE_ARCHIVE) ||
            request.deleteAfterArchive || request.destination?.isVaultEntry == true
        request.sources.forEach { registry.protectVaultBacking(it, includesChildren = coversChildren) }
    }

    // A merge opens a session per child, but its byte count belongs to the selected folder.
    private class ItemProgress(val source: NodeRef?, val completed: Int, val total: Int, val lastAt: LongArray) {
        var copied = 0L
        var size: Long? = null
    }

    private inner class Session(
        val request: OperationRequest,
        val source: NodeRef?,
        val itemProgress: ItemProgress,
        val emit: suspend (OperationEvent) -> Unit,
        val depth: Int = 0,
        /** Destination listing shared by a merge's children, instead of one lookup per child. */
        val destinationChildren: List<Entry>? = null,
        val inPlaceDestinations: MutableSet<Pair<NodeRef, Boolean>> = mutableSetOf(),
        val removeAfterFlush: MutableList<suspend () -> Unit> = mutableListOf(),
        val password: String = "",
        private val expectedSources: Map<NodeRef, ExpectedOperationSource>,
    ) {
        private var staged: NodeRef? = null
        /** The archive engine's staging file. It deletes it itself; tracked only to report a leftover. */
        private var archiveStaging: NodeRef? = null
        private var verifyArchiveOutput: (suspend () -> Unit)? = null
        /** Set when [staged] was created directly under its final name because the destination cannot rename. */
        private var inPlaceName: String? = null
        var published: NodeRef? = null
            private set
        private val manifest = mutableListOf<Snapshot>()
        private val visited = mutableSetOf<NodeRef>()
        private val retainedByCommit = linkedSetOf<NodeRef>()
        private val nestedArtifacts = mutableListOf<NodeRef>()

        private suspend fun journal(phase: JournalPhase, artifact: NodeRef? = staged, message: String = "", stagingName: String? = null) {
            emit(OperationEvent.Journal(request.id, phase, source, artifact, request.destination, message, stagingName))
        }

        /** Runs a removal the user asked for. Staging data and probes are removed outside it, so they never linger hidden. */
        private suspend fun <T> removing(block: suspend () -> T): T =
            if (request.keepVersions) withContext(KeepVersions()) { block() } else block()

        private suspend fun selectedSource(provider: StorageProvider, ref: NodeRef): Entry = provider.stat(ref).also {
            expectedSources[ref]?.requireMatch(it)
        }

        private suspend fun recheckSelectedSource(provider: StorageProvider, ref: NodeRef) {
            expectedSources[ref]?.requireMatch(provider.stat(ref))
        }

        suspend fun transfer(ref: NodeRef, folderCopy: FolderCopyTarget? = null): ItemOutcome {
            val origin = registry.provider(ref)
            val original = selectedSource(origin, ref)
            val root = request.destination ?: throw IllegalArgumentException("A destination folder is required")
            if (folderCopy != null && (original.directory || original.link || original.name != folderCopy.path.last())) {
                throw StorageException(StorageError.CONFLICT, "The source changed. Compare the folders again.")
            }
            val parent = if (folderCopy == null) root else resolveFolderCopyParent(root, folderCopy, create = true)
            val target = registry.provider(parent)
            val targetFolder = target.stat(parent)
            requireDirectory(targetFolder)
            requireCapability(targetFolder, Capability.CREATE)
            if (original.directory && parent.provider == ref.provider && origin.isDescendant(parent, ref)) {
                throw StorageException(StorageError.UNSUPPORTED, "A folder cannot be copied or moved into itself")
            }
            val wantedName = folderCopy?.path?.last() ?: request.name ?: original.name
            validateName(wantedName)
            val existing = if (destinationChildren != null) {
                destinationChildren.firstOrNull { target.namesEqual(it.name, wantedName) }
            } else {
                target.child(parent, wantedName)
            }
            val expected = request.expectedReplacement
            if (folderCopy != null) checkFolderCopyTarget(folderCopy, existing)
            if (expected != null) {
                if (original.directory) throw StorageException(StorageError.UNSUPPORTED, "Folders cannot replace a file")
                requireExpectedReplacement(existing, expected)
            }
            if (existing != null && existing.directory && original.directory && mergesDirectories()) {
                // Check source deletability before a merge move can leave the tree partially moved.
                if (request.type == OperationType.MOVE) requireDeletableTree(origin, original, mutableSetOf(), overwrite = request.overwriteSource)
                return mergeInto(origin, original, target, existing.ref)
            }
            val finalName = if (folderCopy != null) wantedName
                else resolveName(target, parent, wantedName, existing, original.directory) ?: return skipped(ref)
            val replace = if (existing != null && finalName == wantedName) existing else null
            if (replace?.ref == ref) throw StorageException(StorageError.UNSUPPORTED, "The source and destination are the same item")
            if (replace != null) requireSafeReplacement(targetFolder, replace, original.directory)

            // Try a provider-side relocation first. relocate() must not replace, so only without a target.
            if (request.type == OperationType.MOVE && replace == null && parent.provider == ref.provider) {
                progress(original.name, ProgressPhase.MOVING, force = depth == 0)
                recheckSelectedSource(origin, ref)
                val relocated = try {
                    removing { origin.relocate(ref, parent, finalName) }
                } catch (failed: StorageException) {
                    // Only an unsupported operation establishes that no mutation took place.
                    if (failed.reason != StorageError.UNSUPPORTED || Feature.PREFIX_FOLDERS in origin.features) throw failed else null
                }
                if (relocated != null) {
                    published = relocated.ref
                    journal(JournalPhase.PUBLISHED, relocated.ref, "Moved $finalName within its storage")
                    emit(OperationEvent.SourceChanged(request.id, ref, relocated.ref,
                        subtree = original.directory && !original.link))
                    return ItemOutcome(ref, relocated.ref, ItemStatus.SUCCESS, "Moved ${original.name}")
                }
            }

            // A copying move must be able to delete the whole source tree afterwards; check before copying.
            if (request.type == OperationType.MOVE) requireDeletableTree(origin, original, mutableSetOf(), overwrite = request.overwriteSource)
            if (depth == 0 && !original.directory) itemProgress.size = original.size
            if (!original.directory) checkSpace(target, parent, original.size)
            val created = createDestination(target, parent, targetFolder, original, finalName, replace)
            val before = itemProgress.copied
            copyTree(origin, original, target, created, 0)
            val verified = itemProgress.copied - before
            progress(original.name, ProgressPhase.VERIFYING, verified, verified, force = true)
            validateSourceTree(origin, verifyContent = false)
            folderCopy?.sourceSha256?.let { compared ->
                if (manifest.single().hash?.digest?.toHexString() != compared) {
                    throw StorageException(StorageError.CONFLICT, "The source changed. Compare the folders again.")
                }
            }
            journal(JournalPhase.VERIFIED, message = "All copied bytes were reread and SHA-256 verified")
            currentCoroutineContext().ensureActive()
            val committed = if (inPlaceName != null) {
                if (folderCopy != null) {
                    if (resolveFolderCopyParent(root, folderCopy, create = false) != parent) failChangedComparisonTarget()
                    val visible = target.child(parent, finalName)
                    if (visible?.ref != created.ref || visible.directory || visible.link || visible.name != finalName) {
                        failChangedComparisonTarget()
                    }
                }
                target.stat(created.ref)
            } else {
                journal(JournalPhase.COMMITTING, message = "Publishing as $finalName")
                registry.protectVaultBacking(parent)
                replace?.let { registry.protectVaultBacking(it.ref) }
                val verifiedReplace = when {
                    folderCopy != null -> {
                        if (resolveFolderCopyParent(root, folderCopy, create = false) != parent) failChangedComparisonTarget()
                        val current = checkFolderCopyTarget(folderCopy, target.child(parent, finalName))
                        val compared = folderCopy.targetSha256
                        if (compared == null) current else {
                            if (current == null || hash(target, current.ref, current.name, current.size).digest.toHexString() != compared) failChangedComparisonTarget()
                            checkFolderCopyTarget(folderCopy, target.child(parent, finalName))
                        }
                    }
                    expected != null -> {
                        val previous = requireExpectedReplacement(target.child(parent, finalName), expected)
                        val digest = hash(target, previous.ref, previous.name, expected.bytes, limit = expected.bytes)
                        if (digest.size != expected.bytes || digest.digest.toHexString() != expected.sha256) failChangedReplacement()
                        requireExpectedReplacement(target.child(parent, finalName), expected)
                    }
                    else -> replace
                }
                try {
                    target.commit(created.ref, parent, finalName, verifiedReplace) { retained, message ->
                        retainedByCommit += retained
                        journal(JournalPhase.RETAINED_ARTIFACT, retained, message)
                    }
                } catch (failure: Exception) {
                    if (request.involvesVault) {
                        // A stable staging reference may now point at the published file.
                        staged = null
                        retainedByCommit += created.ref
                    }
                    throw failure
                }
            }
            published = committed.ref
            // Published: cleanup must not delete it if a later step fails.
            staged = null
            journal(JournalPhase.PUBLISHED, committed.ref,
                if (inPlaceName != null) "$finalName is complete, having been written in place"
                else "Published $finalName")
            if (request.type == OperationType.MOVE) {
                // Detect edits and newly added children before starting irreversible source cleanup.
                validateSourceTree(origin, verifyContent = true)
                journal(JournalPhase.DELETING_SOURCE, committed.ref, "Verified destination exists; removing source tree")
                // A DeferredWrites destination is not written until the run flushes; deleting the
                // source now would lose the file if that flush failed.
                if (target is DeferredWrites) removeAfterFlush += { removing { deleteMovedTree(origin) } }
                else removing { deleteMovedTree(origin) }
            }
            return ItemOutcome(ref, committed.ref, ItemStatus.SUCCESS,
                "${if (request.type == OperationType.MOVE) "Moved" else "Copied"} ${original.name}",
                artifacts = retainedByCommit.toList(), comparedCopy = folderCopy?.let {
                    ComparedCopy(it.path, ExpectedOperationSource(original), ExpectedOperationSource(committed),
                        requireNotNull(manifest.single().hash).digest.toHexString())
                })
        }

        private suspend fun resolveFolderCopyParent(root: NodeRef, copy: FolderCopyTarget, create: Boolean): NodeRef {
            val target = registry.provider(root)
            var folder = target.stat(root)
            if (!folder.directory || folder.link) failChangedComparisonTarget()
            for (name in copy.path.dropLast(1)) {
                currentCoroutineContext().ensureActive()
                val child = target.child(folder.ref, name)
                folder = if (child != null) {
                    if (!child.directory || child.link || child.name != name) failChangedComparisonTarget()
                    child
                } else {
                    if (!create || copy.existing != null) failChangedComparisonTarget()
                    val authoritative = target.stat(folder.ref)
                    requireDirectory(authoritative)
                    if (authoritative.link) failChangedComparisonTarget()
                    requireCapability(authoritative, Capability.CREATE)
                    registry.protectVaultBacking(folder.ref)
                    journal(JournalPhase.COMMITTING, null, "Creating folder $name")
                    val made = target.create(folder.ref, name, directory = true)
                    journal(JournalPhase.PUBLISHED, made.ref, "Created folder $name")
                    emit(OperationEvent.ItemFinished(request.id, ItemOutcome(null, made.ref, ItemStatus.SUCCESS, "Created folder $name")))
                    made
                }
            }
            registry.protectVaultBacking(folder.ref)
            return folder.ref
        }

        private fun checkFolderCopyTarget(copy: FolderCopyTarget, entry: Entry?): Entry? {
            val expected = copy.existing
            if (expected == null) {
                if (entry != null) failChangedComparisonTarget()
            } else if (entry == null || entry.name != copy.path.last() || entry.directory || entry.link || !expected.matches(entry)) {
                failChangedComparisonTarget()
            }
            return entry
        }

        // Probe the created item's rename support; MTP folders can create children that cannot be renamed.
        private suspend fun createDestination(target: StorageProvider, parent: NodeRef, targetFolder: Entry,
            original: Entry, finalName: String, replace: Entry?): Entry {
            val known = parent to original.directory
            // A prefix folder cannot be staged: publishing it would copy every object a second time, and each arrives whole anyway.
            if (original.directory && Feature.PREFIX_FOLDERS in target.features) inPlaceDestinations += known
            if (known !in inPlaceDestinations) {
                val extension = if (original.directory || request.involvesVault) "" else original.name.substringAfterLast('.', "")
                    .takeIf { it.isNotEmpty() && it.length <= 32 }?.let { ".$it" }.orEmpty()
                val stageName = ".luna-${request.id.take(12)}-${UUID.randomUUID()}.partial$extension"
                // Journal the name before create so an interruption between create and stat is traceable.
                journal(JournalPhase.STAGING, null, "Creating $stageName in ${targetFolder.name}", stagingName = stageName)
                val stage = target.create(parent, stageName, original.directory, original.mimeType)
                staged = stage.ref
                if (Capability.RENAME in stage.capabilities) {
                    journal(JournalPhase.STAGING, stage.ref, "Staging ${original.name}")
                    return stage
                }
                journal(JournalPhase.CLEANUP, stage.ref,
                    "${targetFolder.name} cannot rename what it creates, so nothing can be staged in it")
                // Delete the empty probe. [staged] is still set, so cleanup reports it if this fails.
                target.delete(stage.ref)
                staged = null
                inPlaceDestinations += known
            }
            // Without rename, replacing would mean deleting the existing file first.
            if (replace != null) throw StorageException(StorageError.UNSUPPORTED,
                "${targetFolder.name} cannot overwrite ${replace.name}; choose keep both or skip")
            journal(JournalPhase.IN_PLACE, null,
                "Creating $finalName in ${targetFolder.name}; it cannot be staged, so it is incomplete until verified")
            val created = target.create(parent, finalName, original.directory, original.mimeType)
            staged = created.ref
            inPlaceName = finalName
            journal(JournalPhase.IN_PLACE, created.ref, "Writing ${original.name} straight into $finalName")
            return created
        }

        private fun mergesDirectories() =
            request.conflictPolicy == ConflictPolicy.MERGE || request.conflictPolicy == ConflictPolicy.REPLACE

        // Merge children independently; remove the source folder only after every child moved.
        private suspend fun mergeInto(origin: StorageProvider, original: Entry, target: StorageProvider, destinationRef: NodeRef): ItemOutcome {
            if (depth > 128) throw StorageException(StorageError.UNSUPPORTED, "Folder tree is too deeply nested to merge")
            requireCapability(original, Capability.LIST)
            protectOpenVaults(request.copy(destination = destinationRef))
            val destination = target.stat(destinationRef)
            if (destination.link) throw StorageException(StorageError.UNSUPPORTED, "Cannot merge into a symbolic link")
            requireDirectory(destination)
            requireCapability(destination, Capability.CREATE)
            // Ref equality is not enough: the same directory can be reached under two roots or through a link.
            if (destination.ref == original.ref ||
                (origin === target && origin.isDescendant(destination.ref, original.ref))) {
                throw StorageException(StorageError.UNSUPPORTED, "A folder cannot be merged into itself")
            }
            journal(JournalPhase.STAGING, null, "Merging ${original.name} into the existing folder ${destination.name}")
            val children = mutableListOf<Entry>()
            recheckSelectedSource(origin, original.ref)
            origin.list(original.ref, complete = true).collect { children.addAll(it) }
            val present = mutableListOf<Entry>()
            target.list(destination.ref, complete = true).collect { present.addAll(it) }
            var succeeded = 0
            var skippedChildren = 0
            val failures = mutableListOf<String>()
            for (child in children) {
                currentCoroutineContext().ensureActive()
                val nested = Session(
                    request.copy(destination = destination.ref, name = null, conflictPolicy = ConflictPolicy.MERGE),
                    child.ref, itemProgress, emit, depth + 1, present, inPlaceDestinations,
                    removeAfterFlush = removeAfterFlush, expectedSources = expectedSources,
                )
                val outcome = try {
                    nested.transfer(child.ref)
                } catch (cancelled: CancellationException) {
                    nestedArtifacts += withContext(NonCancellable) { nested.cleanup() }
                    throw cancelled
                } catch (failure: Exception) {
                    val artifacts = withContext(NonCancellable) { nested.cleanup() }
                    nestedArtifacts += artifacts
                    ItemOutcome(child.ref, nested.published, ItemStatus.FAILED,
                        failure.message ?: "Merge failed", classify(failure), artifacts, errno = (failure as? StorageException)?.errno,
                        detail = failure.storageFailureDetail)
                }
                emit(OperationEvent.ItemFinished(request.id, outcome))
                when (outcome.status) {
                    ItemStatus.SUCCESS -> succeeded++
                    ItemStatus.SKIPPED -> skippedChildren++
                    else -> failures += "${child.name}: ${outcome.message.orEmpty()}"
                }
            }
            published = destination.ref
            if (failures.isNotEmpty()) {
                throw StorageException(StorageError.IO,
                    "Merged $succeeded of ${children.size} items into ${destination.name}; ${failures.first()}")
            }
            if (request.type == OperationType.MOVE && skippedChildren == 0) {
                var remaining = false
                origin.list(original.ref, complete = true).collect { if (it.isNotEmpty()) remaining = true }
                if (remaining) {
                    throw StorageException(StorageError.CONFLICT,
                        "${original.name} gained items while it was being merged and was kept; " +
                            "everything moved is in ${destination.name}")
                }
                val emptied = if (original.ref in expectedSources && Feature.PREFIX_FOLDERS !in origin.features) {
                    ExpectedOperationSource(origin.stat(original.ref))
                } else null
                journal(JournalPhase.DELETING_SOURCE, destination.ref, "Removing the emptied source folder ${original.name}")
                checkVaultDestination(destination.ref)
                registry.protectVaultBacking(original.ref, includesChildren = true)
                emptied?.requireMatch(origin.stat(original.ref))
                removing { origin.delete(original.ref) }
                emit(OperationEvent.SourceChanged(request.id, original.ref, destination.ref))
            }
            return ItemOutcome(original.ref, destination.ref, ItemStatus.SUCCESS,
                "Merged $succeeded item(s) into ${destination.name}" +
                    if (skippedChildren > 0) "; $skippedChildren kept in the source folder" else "")
        }

        private suspend fun copyTree(origin: StorageProvider, item: Entry, target: StorageProvider, created: Entry,
            depth: Int, sourceParent: NodeRef? = null) {
            currentCoroutineContext().ensureActive()
            if (depth > 256 || !visited.add(item.ref)) {
                throw StorageException(StorageError.UNSUPPORTED, "Cyclic or excessively deep folder tree")
            }
            recheckSelectedSource(origin, item.ref)
            if (item.directory) {
                requireCapability(item, Capability.LIST)
                requireCapability(created, Capability.CREATE)
                val snapshot = Snapshot(item, null, mutableListOf(), sourceParent)
                manifest += snapshot
                origin.list(item.ref, complete = true).collect { batch ->
                    for (child in batch) {
                        currentCoroutineContext().ensureActive()
                        validateName(child.name)
                        snapshot.children!!.add(child.ref)
                        if (!child.directory) checkSpace(target, created.ref, child.size)
                        val newChild = target.create(created.ref, child.name, child.directory, child.mimeType)
                        copyTree(origin, child, target, newChild, depth + 1, item.ref)
                    }
                }
            } else {
                requireCapability(item, Capability.READ)
                requireCapability(created, Capability.WRITE)
                requireCapability(created, Capability.READ)
                val digest = MessageDigest.getInstance("SHA-256")
                var count = 0L
                progress(item.name, ProgressPhase.COPYING, count, item.size, force = true)
                origin.openRead(item.ref).use { input ->
                    target.openWrite(created.ref).use { output ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            count += read
                            itemProgress.copied += read
                            progress(item.name, ProgressPhase.COPYING, count, item.size)
                        }
                        output.flush()
                    }
                }
                if (item.size != null && count != item.size) {
                    throw StorageException(StorageError.IO, "${item.name} changed size while being copied")
                }
                val writtenDigest = digest.digest()
                val checked = hash(target, created.ref, item.name, count)
                if (checked.size != count || !checked.digest.contentEquals(writtenDigest)) {
                    throw StorageException(StorageError.IO, "Verification failed for ${item.name}; source retained")
                }
                manifest += Snapshot(item, Hash(count, writtenDigest), null, sourceParent)
            }
        }

        private suspend fun validateSourceTree(provider: StorageProvider? = null, verifyContent: Boolean) {
            for (snapshot in manifest) {
                currentCoroutineContext().ensureActive()
                val origin = provider ?: registry.provider(snapshot.entry.ref)
                val current = origin.stat(snapshot.entry.ref)
                expectedSources[snapshot.entry.ref]?.requireMatch(current)
                val timestampChanged = current.modified != snapshot.entry.modified
                if (current.directory != snapshot.entry.directory || current.name != snapshot.entry.name ||
                    current.size != snapshot.entry.size || (current.directory && timestampChanged)) {
                    throw StorageException(StorageError.IO, "${snapshot.entry.name} changed during the operation; source retained")
                }
                if (current.directory) {
                    val children = mutableSetOf<NodeRef>()
                    origin.list(current.ref, complete = true).collect { batch -> children.addAll(batch.map { it.ref }) }
                    if (children != snapshot.children!!.toSet()) {
                        throw StorageException(StorageError.IO, "${current.name} contents changed; source retained")
                    }
                } else if (verifyContent || timestampChanged) {
                    // A first read can refresh cached timestamps without changing file content.
                    val currentHash = hash(origin, current.ref, current.name, snapshot.hash?.size)
                    if (currentHash.size != snapshot.hash!!.size || !currentHash.digest.contentEquals(snapshot.hash.digest)) {
                        throw StorageException(StorageError.IO, "${current.name} changed after copying; source retained")
                    }
                    if (timestampChanged) {
                        val checked = origin.stat(current.ref)
                        if (checked.directory != current.directory || checked.name != current.name ||
                            checked.size != current.size || checked.modified != current.modified) {
                            throw StorageException(StorageError.IO, "${current.name} changed during the operation; source retained")
                        }
                    }
                }
            }
        }

        private suspend fun checkVaultDestination(ref: NodeRef?): LocalVaultBacking? {
            if (ref == null || !ref.isVaultEntry) return null
            val target = registry.provider(ref)
            target.stat(ref)
            return target as? LocalVaultBacking
        }

        private suspend fun publishedTree(): Map<NodeRef, NodeRef> {
            val root = published ?: return emptyMap()
            if (request.type != OperationType.MOVE || !request.involvesVault) return emptyMap()
            val target = registry.provider(root)
            val copied = mutableMapOf<NodeRef, NodeRef>()
            for (snapshot in manifest) {
                val parent = snapshot.sourceParent
                val found = if (parent == null) target.stat(root) else
                    target.child(copied.getValue(parent), snapshot.entry.name)
                        ?: throw StorageException(StorageError.CONFLICT, "A published item disappeared; source retained")
                if (found.directory != snapshot.entry.directory || found.link) {
                    throw StorageException(StorageError.CONFLICT, "A published item changed; source retained")
                }
                copied[snapshot.entry.ref] = found.ref
            }
            return copied
        }

        private suspend fun deleteMovedTree(provider: StorageProvider? = null) {
            val destinations = publishedTree()
            val originals = if (request.deleteAfterArchive) emptyMap() else manifest.associateBy { it.entry.ref }
            suspend fun sourceChanged(snapshot: Snapshot) {
                val destination = if (request.deleteAfterArchive) null else published
                val path = if (destination == null) emptyList() else generateSequence(snapshot) { step ->
                    step.sourceParent?.let(originals::getValue)
                }.takeWhile { it.sourceParent != null }.map { it.entry.name }.toList().asReversed()
                emit(OperationEvent.SourceChanged(request.id, snapshot.entry.ref, destination, path))
            }
            // The manifest lists parents before children; reversed, each directory is empty when deleted.
            for (snapshot in manifest.asReversed()) {
                currentCoroutineContext().ensureActive()
                val origin = provider ?: registry.provider(snapshot.entry.ref)
                val current = try { origin.stat(snapshot.entry.ref) } catch (gone: StorageException) {
                    // A prefix folder goes with its last child, which was just removed.
                    if (snapshot.entry.directory && gone.reason == StorageError.NOT_FOUND) {
                        sourceChanged(snapshot)
                        continue
                    }
                    throw gone
                }
                // Reporting removal can suspend. Recheck both copies after it returns.
                emit(OperationEvent.Journal(request.id, JournalPhase.DELETING_SOURCE, current.ref, published,
                    request.destination, "Removing verified source ${current.name}"))
                progressRemoval(current)
                if (!current.directory) {
                    val latest = hash(origin, current.ref)
                    if (latest.size != snapshot.hash!!.size || !latest.digest.contentEquals(snapshot.hash.digest)) {
                        throw StorageException(StorageError.IO, "${current.name} changed before deletion; both copies retained")
                    }
                }
                val destination = destinations[current.ref]
                if (destination != null && snapshot.hash != null) {
                    val verified = hash(registry.provider(destination), destination)
                    if (verified.size != snapshot.hash.size || !verified.digest.contentEquals(snapshot.hash.digest)) {
                        throw StorageException(StorageError.CONFLICT, "The published copy changed; source retained")
                    }
                }
                registry.protectVaultBacking(current.ref, includesChildren = current.directory)
                val vault = checkVaultDestination(destination ?: published)
                if (!current.directory) recheckSelectedSource(origin, current.ref)
                if (request.overwriteSource && !current.directory) {
                    (origin as OverwriteDeletion).overwriteAndDelete(current, snapshot.hash!!.digest) {
                        vault?.acceptsOperations != false
                    }
                } else origin.delete(current.ref)
                sourceChanged(snapshot)
                if (current.ref != source || request.deleteAfterArchive) emit(OperationEvent.ItemFinished(request.id,
                    ItemOutcome(current.ref, if (request.deleteAfterArchive) null else published, ItemStatus.SUCCESS,
                        if (request.deleteAfterArchive) "Removed archived source ${current.name}"
                        else "Removed source ${current.name} after verified move")))
            }
        }

        private suspend fun progressRemoval(entry: Entry) {
            val phase = if (request.overwriteSource && !entry.directory) ProgressPhase.OVERWRITING else ProgressPhase.DELETING
            progress(entry.name, phase, force = entry.ref == itemProgress.source)
        }

        suspend fun delete(ref: NodeRef): ItemOutcome {
            val provider = registry.provider(ref)
            val entry = selectedSource(provider, ref)
            request.emptyFolderRoot?.let { return deleteEmptyFolder(provider, entry, it) }
            // Check capabilities for the whole tree before deleting anything.
            requireDeletableTree(provider, entry, mutableSetOf(), overwrite = request.overwriteSource)
            journal(JournalPhase.DELETING_SOURCE, ref, "Explicit recursive deletion requested")
            removing { deleteTree(provider, ref, 0, reportChildren = true) }
            val action = if (request.overwriteSource) "Overwrote files and deleted" else "Deleted"
            return ItemOutcome(ref, status = ItemStatus.SUCCESS, message = "$action ${entry.name}")
        }

        private suspend fun deleteEmptyFolder(provider: StorageProvider, entry: Entry, root: NodeRef): ItemOutcome {
            val ref = entry.ref
            requireDirectory(entry)
            requireCapability(entry, Capability.DELETE)
            if (entry.link || Feature.PREFIX_FOLDERS in provider.features || provider.namesEqual(entry.name, RecycleBin.FOLDER)) {
                throw StorageException(StorageError.UNSUPPORTED, "Cannot remove this folder")
            }
            journal(JournalPhase.DELETING_SOURCE, ref, "Deleting empty folder ${entry.name}")
            progressRemoval(entry)
            registry.protectVaultBacking(ref, includesChildren = true)
            if (!provider.isDescendant(ref, root)) {
                throw StorageException(StorageError.CONFLICT, "The folder moved outside the selected folder")
            }
            if (request.emptyFolderDepth != ProcedureDepth.ALL_LEVELS) {
                val parent = provider.parentOf(ref)
                if (parent == null || !request.emptyFolderDepth.includes(topLevel = parent == root)) {
                    throw StorageException(StorageError.CONFLICT, "The folder is outside the selected scope")
                }
            }
            // A complete, fresh listing after the journal is required even for a previously empty folder.
            if (provider.list(ref, complete = true).firstOrNull { it.isNotEmpty() } != null) {
                return ItemOutcome(ref, status = ItemStatus.SKIPPED, message = "Kept nonempty folder ${entry.name}")
            }
            ExpectedOperationSource(entry).requireMatch(provider.stat(ref))
            currentCoroutineContext().ensureActive()
            provider.delete(ref)
            emit(OperationEvent.SourceChanged(request.id, ref))
            return ItemOutcome(ref, status = ItemStatus.SUCCESS, message = "Deleted empty folder ${entry.name}")
        }

        private suspend fun deleteTree(provider: StorageProvider, ref: NodeRef, depth: Int, reportChildren: Boolean) {
            currentCoroutineContext().ensureActive()
            if (depth > 256) throw StorageException(StorageError.UNSUPPORTED, "Folder tree is too deep")
            val entry = if (reportChildren) selectedSource(provider, ref) else provider.stat(ref)
            requireCapability(entry, Capability.DELETE)
            // Do not recursively delete a link's target.
            if (entry.directory && !entry.link) {
                requireCapability(entry, Capability.LIST)
                // Re-list until empty: a listing may be partial, and children can arrive during deletion.
                var passes = 0
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val children = mutableListOf<Entry>()
                    provider.list(ref, complete = true).collect { children.addAll(it) }
                    if (children.isEmpty()) break
                    if (++passes > DELETE_LIST_PASSES) throw StorageException(StorageError.IO,
                        "${entry.name} still lists items after $DELETE_LIST_PASSES passes; " +
                            "it may be being written to, or it cannot be listed completely")
                    for (child in children) {
                        try {
                            deleteTree(provider, child.ref, depth + 1, reportChildren)
                            if (reportChildren) emit(OperationEvent.ItemFinished(request.id,
                                ItemOutcome(child.ref, status = ItemStatus.SUCCESS, message =
                                    if (request.overwriteSource && !child.directory) "Overwrote and deleted ${child.name}" else "Deleted ${child.name}")))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            if (reportChildren) emit(OperationEvent.ItemFinished(request.id,
                                ItemOutcome(child.ref, status = ItemStatus.FAILED, message = failure.message,
                                    error = classify(failure), errno = (failure as? StorageException)?.errno, detail = failure.storageFailureDetail)))
                            throw failure
                        }
                    }
                }
            }
            if (reportChildren) registry.protectVaultBacking(ref, includesChildren = entry.directory)
            val expectedAtRemoval = if (reportChildren) expectedSources[ref]?.let {
                when {
                    !entry.directory || entry.link -> it
                    Feature.PREFIX_FOLDERS in provider.features -> null
                    else -> ExpectedOperationSource(provider.stat(ref))
                }
            } else null
            if (reportChildren) {
                emit(OperationEvent.Journal(request.id, JournalPhase.DELETING_SOURCE,
                    ref, destination = request.destination, message = "Deleting ${entry.name}"))
                progressRemoval(entry)
            }
            expectedAtRemoval?.requireMatch(provider.stat(ref))
            if (reportChildren && request.overwriteSource && !entry.directory) {
                val eraser = provider as? OverwriteDeletion ?: throw StorageException(StorageError.UNSUPPORTED,
                    "This storage cannot overwrite files before deleting them")
                eraser.overwriteAndDelete(entry, null)
            } else provider.delete(ref)
            if (reportChildren) emit(OperationEvent.SourceChanged(request.id, ref))
        }

        suspend fun rename(ref: NodeRef): ItemOutcome {
            val provider = registry.provider(ref)
            val item = selectedSource(provider, ref)
            requireCapability(item, Capability.RENAME)
            val name = request.name ?: throw IllegalArgumentException("A new name is required")
            validateName(name)
            if (name == item.name) return ItemOutcome(ref, ref, ItemStatus.SUCCESS, "Name already is $name")
            // Refs are opaque, so conflict handling is only possible when the caller supplies the parent.
            val parent = request.destination
            if (parent != null) {
                if (parent.provider != ref.provider) throw StorageException(StorageError.UNSUPPORTED, "Rename must stay in the same storage provider")
                if (provider.child(parent, item.name)?.ref != ref) throw StorageException(StorageError.UNSUPPORTED, "Rename requires the item's current parent")
                val existing = provider.child(parent, name)?.takeUnless { it.ref == ref }
                val resolved = resolveName(provider, parent, name, existing, item.directory) ?: return skipped(ref)
                if (existing != null && resolved == name) {
                    // Replace through the verified move path; never delete the existing target first.
                    return Session(request.copy(type = OperationType.MOVE), source, itemProgress, emit,
                        removeAfterFlush = removeAfterFlush, expectedSources = expectedSources)
                        .let { replacement ->
                            try { replacement.transfer(ref).copy(message = "Renamed ${item.name} to $name") }
                            finally {
                                staged = replacement.staged
                                published = replacement.published
                                retainedByCommit += replacement.retainedByCommit
                                nestedArtifacts += replacement.nestedArtifacts
                            }
                        }
                }
                progress(item.name, ProgressPhase.RENAMING)
                journal(JournalPhase.COMMITTING, ref, "Renaming ${item.name} to $resolved")
                recheckSelectedSource(provider, ref)
                val renamed = removing { provider.rename(ref, resolved) }
                published = renamed.ref
                journal(JournalPhase.PUBLISHED, renamed.ref, "Renamed to $resolved")
                emit(OperationEvent.SourceChanged(request.id, ref, renamed.ref, subtree = item.directory && !item.link))
                return ItemOutcome(ref, renamed.ref, ItemStatus.SUCCESS, "Renamed ${item.name} to $resolved")
            }
            progress(item.name, ProgressPhase.RENAMING)
            journal(JournalPhase.COMMITTING, ref, "Renaming ${item.name} to $name")
            recheckSelectedSource(provider, ref)
            val renamed = removing { provider.rename(ref, name) }
            published = renamed.ref
            journal(JournalPhase.PUBLISHED, renamed.ref, "Renamed to $name")
            emit(OperationEvent.SourceChanged(request.id, ref, renamed.ref, subtree = item.directory && !item.link))
            return ItemOutcome(ref, renamed.ref, ItemStatus.SUCCESS, "Renamed ${item.name} to $name")
        }

        suspend fun createFolder(): ItemOutcome {
            val parent = request.destination ?: throw IllegalArgumentException("A parent folder is required")
            val provider = registry.provider(parent)
            val folder = provider.stat(parent)
            requireDirectory(folder)
            requireCapability(folder, Capability.CREATE)
            val name = request.name ?: throw IllegalArgumentException("A folder name is required")
            validateName(name)
            val existing = provider.child(parent, name)
            if (existing != null && existing.directory && mergesDirectories()) {
                published = existing.ref
                return ItemOutcome(null, existing.ref, ItemStatus.SUCCESS, "Folder $name already exists")
            }
            val resolved = resolveName(provider, parent, name, existing, directory = true) ?: return skipped(null)
            if (existing != null && resolved == name) {
                throw StorageException(StorageError.UNSUPPORTED, "An item named $resolved already exists here")
            }
            progress(resolved, ProgressPhase.CREATING)
            journal(JournalPhase.COMMITTING, null, "Creating folder $resolved")
            val created = provider.create(parent, resolved, true)
            published = created.ref
            journal(JournalPhase.PUBLISHED, created.ref, "Created folder $resolved")
            return ItemOutcome(null, created.ref, ItemStatus.SUCCESS, "Created folder $resolved")
        }

        suspend fun createArchive(): ItemOutcome {
            val spec = request.archive ?: throw IllegalArgumentException("Archive options are required")
            val parent = request.destination ?: throw IllegalArgumentException("A destination folder is required")
            val name = request.name ?: throw IllegalArgumentException("An archive name is required")
            // Never fall back to writing an unencrypted archive when the password is missing.
            if (spec.needsPassword && password.isEmpty()) {
                throw StorageException(StorageError.AUTH, "The password is no longer held. Create the archive again.")
            }
            val target = registry.provider(parent)
            val folder = target.stat(parent)
            requireDirectory(folder)
            requireCapability(folder, Capability.CREATE)
            // The archive engine commits without replace; check here for a clearer conflict error.
            if (target.child(parent, name) != null) {
                throw StorageException(StorageError.CONFLICT, "An item named $name already exists here")
            }
            if (request.deleteAfterArchive) {
                for (ref in request.sources.distinct()) {
                    val origin = registry.provider(ref)
                    val item = selectedSource(origin, ref)
                    if (item.directory && parent.provider == ref.provider && origin.isDescendant(parent, ref)) {
                        throw StorageException(StorageError.UNSUPPORTED, "An archive cannot be created inside a source folder being deleted")
                    }
                    snapshotArchiveSource(item)
                }
            }
            val archivedSnapshots = manifest.associateBy { it.entry.ref }
            val archivedSources = mutableSetOf<NodeRef>()
            val onSource: (suspend (Entry, ByteArray?) -> Unit)? = if (!request.deleteAfterArchive && expectedSources.isEmpty()) null else { entry, digest ->
                checkArchiveSource(entry)
                if (request.deleteAfterArchive) {
                    val expected = archivedSnapshots[entry.ref]
                    if (expected == null || expected.entry.name != entry.name || expected.entry.directory != entry.directory ||
                        (expected.hash != null && (digest == null || !expected.hash.digest.contentEquals(digest)))) {
                        throw StorageException(StorageError.IO, "${entry.name} changed while archiving; source retained")
                    }
                    archivedSources += entry.ref
                }
            }
            for (ref in request.sources) if (ref in expectedSources) recheckSelectedSource(registry.provider(ref), ref)
            archives.create(request.sources, parent, name, spec.options(password), verify = request.deleteAfterArchive || request.involvesVault,
                onSource = onSource, onVerification = { verifyArchiveOutput = it }, onStage = ::archiveStage,
                checkSource = if (expectedSources.isEmpty()) null else ::checkArchiveSource)
                .collect { step -> archive(step) }
            if (request.deleteAfterArchive && archivedSources != archivedSnapshots.keys) {
                throw StorageException(StorageError.IO, "Some sources were not archived; source retained")
            }
            removeArchiveSources()
            return ItemOutcome(null, published, ItemStatus.SUCCESS, "Created $name")
        }

        suspend fun extractArchive(ref: NodeRef): ItemOutcome {
            val parent = request.destination ?: throw IllegalArgumentException("A destination folder is required")
            if (request.archive?.needsPassword == true && password.isEmpty()) {
                throw StorageException(StorageError.AUTH, "The password is no longer held. Extract again.")
            }
            val target = registry.provider(parent)
            val folder = target.stat(parent)
            requireDirectory(folder)
            requireCapability(folder, Capability.CREATE)
            val item = selectedSource(registry.provider(ref), ref)
            val keepBoth = request.archiveKeepBoth || request.conflictPolicy == ConflictPolicy.KEEP_BOTH
            val into = request.name?.also(::validateName)
            val existing = if (into == null || keepBoth) null else target.child(parent, into)
            if (existing != null) {
                if (request.conflictPolicy == ConflictPolicy.SKIP) return skipped(ref)
                if (request.conflictPolicy == ConflictPolicy.ASK) {
                    if (!existing.directory || existing.link) throw NameConflictException(
                        "The name $into is in use. Choose keep both, rename or skip.", true, into, canMerge = false)
                    throw NameConflictException("A folder named $into already exists. Merge replaces matching files.", true, into)
                }
                val current = target.stat(existing.ref)
                if (existing.link || current.link || current.name != into) {
                    throw StorageException(StorageError.CONFLICT, "The extraction folder changed")
                }
                requireDirectory(current)
                requireCapability(current, Capability.CREATE)
                registry.protectVaultBacking(current.ref)
            }
            if (request.deleteAfterArchive) snapshotArchiveSource(item)
            try {
                archives.extract(ref, existing?.ref ?: parent, into.takeIf { existing == null }, password,
                    verify = request.deleteAfterArchive || request.involvesVault,
                    onVerification = { verifyArchiveOutput = it }, sourceDigest = manifest.singleOrNull()?.hash?.digest,
                    keepBoth = keepBoth, onStage = ::archiveStage, overwriteStage = request.overwriteSource,
                    checkSource = if (expectedSources.isEmpty()) null else ::checkArchiveSource,
                    checkZipFolders = into == null && !keepBoth && !mergesDirectories(),
                    onRetained = { retained, message ->
                        retainedByCommit += retained
                        journal(JournalPhase.RETAINED_ARTIFACT, retained, message)
                    }).collect { step -> archive(step) }
            } catch (collision: ZipFolderCollision) {
                if (request.conflictPolicy == ConflictPolicy.SKIP) return skipped(ref)
                throw NameConflictException("A folder named ${collision.folder} already exists. Merge replaces matching files in all folders.",
                    true, name = null)
            }
            removeArchiveSources()
            return ItemOutcome(ref, published, ItemStatus.SUCCESS, "Extracted ${item.name}", artifacts = retainedByCommit.toList())
        }

        private suspend fun checkArchiveSource(entry: Entry) {
            expectedSources[entry.ref]?.requireMatch(entry)
            if (entry.ref in expectedSources) recheckSelectedSource(registry.provider(entry.ref), entry.ref)
        }

        private suspend fun snapshotArchiveSource(entry: Entry, depth: Int = 0) {
            currentCoroutineContext().ensureActive()
            if (depth > 128 || !visited.add(entry.ref)) {
                throw StorageException(StorageError.UNSUPPORTED, "Cyclic or overlapping archive sources")
            }
            requireCapability(entry, Capability.DELETE)
            if (entry.link) throw StorageException(StorageError.UNSUPPORTED, "Symbolic links cannot be archived and deleted")
            val provider = registry.provider(entry.ref)
            if (request.overwriteSource) {
                if (entry.directory) throw StorageException(StorageError.UNSUPPORTED, "Choose an archive file")
                requireOverwrite(provider, entry)
            }
            if (entry.directory) {
                requireCapability(entry, Capability.LIST)
                val children = mutableListOf<Entry>()
                provider.list(entry.ref, complete = true).collect { children.addAll(it) }
                manifest += Snapshot(entry, null, children.mapTo(mutableListOf()) { it.ref })
                for (child in children) snapshotArchiveSource(child, depth + 1)
            } else {
                manifest += Snapshot(entry, hash(provider, entry.ref, entry.name, entry.size), null)
            }
        }

        private fun removeArchiveSources() {
            if (!request.deleteAfterArchive) return
            // Even ordinary destinations may have pending writes through another provider.
            removeAfterFlush += {
                validateSourceTree(verifyContent = true)
                requireNotNull(verifyArchiveOutput).invoke()
                removing { deleteMovedTree() }
            }
        }

        private suspend fun archiveStage(name: String, ref: NodeRef?) {
            archiveStaging = ref
            journal(JournalPhase.STAGING, ref, "Archive staging $name", stagingName = name)
        }

        private suspend fun archive(step: ArchiveProgress) {
            step.target?.let { ref ->
                if (request.type == OperationType.CREATE_ARCHIVE) {
                    archiveStaging = ref
                    journal(JournalPhase.STAGING, ref, "Writing ${request.name}")
                } else {
                    // Members are extracted directly into this folder; record it before they are written.
                    published = ref
                    journal(JournalPhase.IN_PLACE, ref, "Extracting into ${request.name ?: "this folder"}")
                }
            }
            val reachedSize = step.bytesDone > itemProgress.copied && step.bytesDone == step.bytesTotal
            itemProgress.copied = step.bytesDone
            itemProgress.size = step.bytesTotal
            if (step.verifying) {
                progress(step.currentName, ProgressPhase.VERIFYING, force = true)
            } else if (step.complete) {
                published = step.produced ?: published
                journal(JournalPhase.PUBLISHED, published, "Finished ${step.currentName}")
            } else if (step.currentName.isNotEmpty()) {
                val phase = if (request.type == OperationType.CREATE_ARCHIVE) ProgressPhase.COMPRESSING else ProgressPhase.EXTRACTING
                val lastMember = step.entriesTotal > 0 && step.entriesDone == step.entriesTotal
                progress(step.currentName, phase, step.bytesDone, step.bytesTotal, step.entriesDone, step.entriesTotal,
                    force = lastMember || reachedSize)
            }
        }

        /** Callers must wrap this in NonCancellable so the provider calls can run after cancellation. */
        suspend fun cleanup(): List<NodeRef> {
            // The archive engine deletes its own staging file; report it only if it still exists.
            val leftover = archiveStaging?.takeIf { ref ->
                runCatching { registry.provider(ref).stat(ref) }.isSuccess
            }
            val retained = nestedArtifacts + retainedByCommit + listOfNotNull(leftover)
            val artifact = staged ?: return retained
            return try {
                journal(JournalPhase.CLEANUP, artifact,
                    inPlaceName?.let { "Removing the incomplete $it" } ?: "Removing incomplete staging data")
                deleteTree(registry.provider(artifact), artifact, 0, reportChildren = false)
                staged = null
                retained
            } catch (failure: Exception) {
                try { journal(JournalPhase.RETAINED_ARTIFACT, artifact, inPlaceName?.let {
                    "Incomplete $it retained under its real name and must be deleted or replaced: ${failure.message}"
                } ?: "Incomplete staging data retained: ${failure.message}") }
                catch (_: Exception) { /* Journaling failed; the returned artifact is still the recovery record. */ }
                retained + artifact
            }
        }

        private suspend fun progress(name: String, phase: ProgressPhase, bytes: Long = 0L, size: Long? = null,
            completed: Int = itemProgress.completed, total: Int = itemProgress.total, force: Boolean = false) {
            val now = System.nanoTime()
            val last = itemProgress.lastAt[phase.ordinal]
            if (!force && last != 0L && now - last < 100_000_000L) return
            itemProgress.lastAt[phase.ordinal] = now
            emit(OperationEvent.Progress(request.id, itemProgress.source, name, itemProgress.copied, itemProgress.size,
                completed, total, phase, bytes, size))
        }

        private suspend fun hash(provider: StorageProvider, ref: NodeRef, name: String? = null, size: Long? = null,
            limit: Long = Long.MAX_VALUE): Hash {
            val digest = MessageDigest.getInstance("SHA-256")
            var count = 0L
            if (name != null) progress(name, ProgressPhase.VERIFYING, count, size, force = true)
            provider.openRead(ref).use { input ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    if (read > limit - count) failChangedReplacement()
                    digest.update(buffer, 0, read)
                    count += read
                    if (name != null && (size == null || count < size)) progress(name, ProgressPhase.VERIFYING, count, size)
                }
            }
            return Hash(count, digest.digest())
        }

        private suspend fun resolveName(provider: StorageProvider, parent: NodeRef, name: String, existing: Entry?, directory: Boolean): String? {
            if (existing == null) return name
            if (directory && request.conflictPolicy == ConflictPolicy.ASK && (!existing.directory || existing.link)) {
                throw NameConflictException("The name $name is in use. Choose keep both, rename or skip.", true, name, canMerge = false)
            }
            return when (request.conflictPolicy) {
                ConflictPolicy.ASK -> throw NameConflictException(
                    if (directory) "A folder named $name already exists. Choose merge, keep both, rename or skip."
                    else "A file named $name already exists. Choose overwrite, keep both, rename or skip.",
                    directory, name)
                ConflictPolicy.SKIP -> null
                ConflictPolicy.REPLACE, ConflictPolicy.MERGE -> name
                ConflictPolicy.KEEP_BOTH -> {
                    val names = mutableSetOf<String>()
                    provider.list(parent, complete = true).collect { batch -> names.addAll(batch.map { it.name }) }
                    val dot = if (directory) -1 else name.lastIndexOf('.').takeIf { it > 0 } ?: -1
                    val stem = if (dot > 0) name.substring(0, dot) else name
                    val suffix = if (dot > 0) name.substring(dot) else ""
                    var number = 1
                    var candidate: String
                    do {
                        currentCoroutineContext().ensureActive()
                        val addition = " ($number)$suffix"
                        candidate = stem.take((255 - addition.length).coerceAtLeast(1)) + addition
                        number++
                    } while (names.any { provider.namesEqual(it, candidate) })
                    validateName(candidate)
                    candidate
                }
            }
        }
    }

    private class Hash(val size: Long, val digest: ByteArray)
    private data class Snapshot(val entry: Entry, val hash: Hash?, val children: MutableList<NodeRef>?, val sourceParent: NodeRef? = null)
    /** A name collision, which a retry with another [ConflictPolicy] can resolve; other CONFLICT errors cannot. */
    private class NameConflictException(message: String, val directory: Boolean, val name: String?,
        val canMerge: Boolean = true) : Exception(message)

    private fun ExpectedOperationSource.requireMatch(entry: Entry) {
        if (!matches(entry)) throw StorageException(StorageError.CONFLICT, "The selected item changed. Refresh and select it again.")
    }

    private fun requireExpectedReplacement(entry: Entry?, expected: ExpectedReplacement): Entry {
        if (entry == null || !expected.matches(entry)) failChangedReplacement()
        return entry
    }

    private fun failChangedReplacement(): Nothing = throw StorageException(StorageError.CONFLICT,
        "The original file changed while it was open. Save a copy or reopen it.")

    private fun failChangedComparisonTarget(): Nothing =
        throw StorageException(StorageError.CONFLICT, "The destination changed. Compare the folders again.")

    private suspend fun requireDeletableTree(provider: StorageProvider, entry: Entry, seen: MutableSet<NodeRef>, depth: Int = 0, overwrite: Boolean = false) {
        currentCoroutineContext().ensureActive()
        if (depth > 256 || !seen.add(entry.ref)) throw StorageException(StorageError.UNSUPPORTED, "Cyclic or excessively deep folder tree")
        requireCapability(entry, Capability.DELETE)
        if (overwrite) requireOverwrite(provider, entry)
        if (entry.directory && !entry.link) {
            requireCapability(entry, Capability.LIST)
            provider.list(entry.ref, complete = true).collect { children ->
                for (child in children) requireDeletableTree(provider, child, seen, depth + 1, overwrite)
            }
        }
    }

    private suspend fun requireOverwrite(provider: StorageProvider, entry: Entry) {
        val eraser = provider as? OverwriteDeletion ?: throw StorageException(StorageError.UNSUPPORTED,
            "This storage cannot overwrite files before deleting them")
        if (!entry.directory || entry.link) eraser.checkOverwrite(entry)
    }

    private suspend fun checkSpace(provider: StorageProvider, parent: NodeRef, required: Long?) {
        val available = provider.availableBytes(parent)
        if (required != null && available != null && required > available) {
            throw StorageException(StorageError.NO_SPACE, "Insufficient space: need $required bytes; $available available")
        }
    }

    private fun requireDirectory(entry: Entry) {
        if (!entry.directory) throw StorageException(StorageError.UNSUPPORTED, "${entry.name} is not a folder")
        requireCapability(entry, Capability.LIST)
    }

    private fun requireCapability(entry: Entry, capability: Capability) {
        if (capability !in entry.capabilities) throw StorageException(StorageError.UNSUPPORTED,
            "${entry.name} does not support ${capability.name.lowercase().replace('_', ' ')}")
    }

    private fun skipped(ref: NodeRef?) = ItemOutcome(ref, status = ItemStatus.SKIPPED, message = "Skipped existing name")

    /** Stream reads and writes can throw raw exceptions that never passed through a provider's error mapping. */
    private fun classify(failure: Exception): StorageError {
        for (cause in generateSequence<Throwable>(failure) { it.cause }.take(8)) {
            if (cause is NameConflictException) return StorageError.CONFLICT
            if (cause is StorageException) return cause.reason
            if (cause is SecurityException || cause is java.nio.file.AccessDeniedException) return StorageError.PERMISSION
            if (cause is java.io.FileNotFoundException || cause is java.nio.file.NoSuchFileException) return StorageError.NOT_FOUND
            if (cause is java.net.SocketTimeoutException) return StorageError.TIMEOUT
            if (cause is java.net.UnknownHostException || cause is java.net.ConnectException || cause is java.net.NoRouteToHostException) return StorageError.OFFLINE
            val message = cause.message.orEmpty()
            if (message.contains("ENOSPC", true) || message.contains("no space", true) || message.contains("disk full", true)) return StorageError.NO_SPACE
            if (message.contains("EACCES", true) || message.contains("permission denied", true)) return StorageError.PERMISSION
            if (message.contains("ENODEV", true) || message.contains("ENXIO", true)) return StorageError.DISCONNECTED
        }
        return StorageError.IO
    }
}

internal fun requireSafeReplacement(parent: Entry, existing: Entry, sourceDirectory: Boolean) {
    if (sourceDirectory != existing.directory) throw StorageException(StorageError.UNSUPPORTED,
        "A file and a folder cannot overwrite each other; choose keep both or skip")
    if (sourceDirectory) throw StorageException(StorageError.UNSUPPORTED,
        "Folders are merged rather than replaced; choose merge, keep both, or skip")
    if (Capability.ATOMIC_REPLACE in parent.capabilities) return
    if (Capability.REPLACE !in parent.capabilities) {
        throw StorageException(StorageError.UNSUPPORTED, "This storage cannot overwrite files safely; choose keep both or skip")
    }
    // Recoverable replace renames the old target aside and deletes it afterwards; check both before copying.
    if (Capability.RENAME !in existing.capabilities) {
        throw StorageException(StorageError.UNSUPPORTED,
            "This storage cannot move ${existing.name} aside, so it cannot be overwritten; choose keep both or skip")
    }
    if (Capability.DELETE !in existing.capabilities) {
        throw StorageException(StorageError.UNSUPPORTED,
            "This storage cannot remove the previous ${existing.name}; choose keep both or skip")
    }
}
