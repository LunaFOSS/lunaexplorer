package com.lunaexplorer.core

import java.security.MessageDigest
import kotlinx.serialization.Serializable
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class OperationType { COPY, MOVE, DELETE, RENAME, CREATE_FOLDER, CREATE_ARCHIVE, EXTRACT_ARCHIVE, PROCEDURE, CATALOG_EDIT, EXPORT_TREE }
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
    val sha256: String? = null,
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
    val documentUploadApprovalId: String? = null,
    val verify: Boolean? = null,
    @kotlinx.serialization.Transient val vaultExport: VaultTreeExport? = null,
    @kotlinx.serialization.Transient val catalogEdit: VaultCatalogEdit? = null,
    @kotlinx.serialization.Transient val tagManifest: ExpectedOperationSource? = null,
    @kotlinx.serialization.Transient val tagImportOptions: TagImportOptions? = null,
)

val OperationRequest.taggedImport: Boolean get() = tagManifest != null || tagImportOptions != null

val OperationRequest.involvesVault: Boolean
    get() = vaultExport != null || catalogEdit != null || taggedImport || retryVaults.isNotEmpty() || destination?.isVaultEntry == true || sources.any { it.isVaultEntry } ||
        expectedSources.any { it.ref.isVaultEntry }

val OperationRequest.vaultProviders: Set<String>
    get() = retryVaults + (sources + listOfNotNull(destination) + expectedSources.map { it.ref })
        .filter { it.isVaultEntry }.map { it.provider }

enum class VaultTransfer { INTO, OUT, BETWEEN }

/**
 * A generated save (for example a video clip) can have no input refs, or know
 * only the input vaults. An ordinary operation with no sources, such as a new
 * folder, does not transfer data.
 */
fun vaultTransfer(
    sources: List<NodeRef>,
    destination: NodeRef?,
    sourceVaults: Set<String> = emptySet(),
    generated: Boolean = false,
): VaultTransfer? {
    if (destination == null) return null
    val target = destination.provider.takeIf { destination.isVaultEntry }
    if (sourceVaults.any { it != target } || sources.any { it.isVaultEntry && it.provider != target }) {
        return if (target == null) VaultTransfer.OUT else VaultTransfer.BETWEEN
    }
    if (target == null) return null
    val external = sources.any { !it.isVaultEntry } || (generated && sources.isEmpty() && sourceVaults.isEmpty())
    return if (external) VaultTransfer.INTO else null
}

val OperationRequest.vaultTransfer: VaultTransfer? get() = vaultTransfer(sources, destination)

val OperationRequest.crossesVault: Boolean get() = vaultTransfer != null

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
    val verified: Boolean = true,
)

data class OperationResult(val requestId: String, val outcomes: List<ItemOutcome>) {
    val successful: Boolean get() = outcomes.isNotEmpty() && outcomes.all { it.status == ItemStatus.SUCCESS }
}

enum class JournalPhase { STAGING, IN_PLACE, VERIFIED, COMMITTING, PUBLISHED, DELETING_SOURCE, CLEANUP, RETAINED_ARTIFACT }
enum class ProgressPhase {
    COPYING, VERIFYING, CHECKING_ORIGINAL, CHECKING_DESTINATION, SCANNING, DELETING, OVERWRITING,
    MOVING, RENAMING, CREATING, COMPRESSING, EXTRACTING, UPDATING_ARCHIVE, CLEANING_UP,
}

// Work inside one selected source, separate from the original selection and current file bytes.
data class OperationCounts(val completed: Int, val total: Int? = null, val files: Boolean = false)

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
        val counts: OperationCounts? = null,
        val activeFiles: Int = 1,
    ) : OperationEvent
    data class Journal(
        override val requestId: String,
        val phase: JournalPhase,
        val source: NodeRef?,
        val artifact: NodeRef? = null,
        val destination: NodeRef? = null,
        val message: String = "",
        val stagingName: String? = null,
        val atomicDeleteCount: Int? = null,
    ) : OperationEvent
    data class SourceChanged(
        override val requestId: String,
        val source: NodeRef,
        val destination: NodeRef? = null,
        val relativePath: List<String> = emptyList(),
        val subtree: Boolean = false,
        val counts: OperationCounts? = null,
    ) : OperationEvent
    data class ItemFinished(override val requestId: String, val outcome: ItemOutcome) : OperationEvent
    data class Finished(val result: OperationResult) : OperationEvent {
        override val requestId: String get() = result.requestId
    }
}

/** Cap on re-listing a folder during delete, so a folder that keeps being written to cannot loop forever. */
private const val DELETE_LIST_PASSES = 64

/** Keep a bounded number of complete first passes. Larger trees fall back to fresh listings. */
private class DeletePlan(val folder: Boolean, val staged: Map<NodeRef, ExpectedOperationSource?>? = null) {
    private val children = mutableMapOf<NodeRef, List<Entry>>()
    private val uncached = mutableMapOf<NodeRef, Int>()
    private var remaining = 16_384
    var total = staged?.size ?: 1 // Include the selected folder, removed last.
    private var removed = 0
    val counts get() = if (folder) OperationCounts(removed, total) else null

    fun removed(): OperationCounts? {
        removed++
        return counts
    }

    fun reserve(count: Int): Boolean {
        if (count > remaining) return false
        remaining -= count
        return true
    }

    fun remember(ref: NodeRef, entries: List<Entry>?, count: Int) {
        if (count == 0) return
        if (entries == null) uncached[ref] = count else children[ref] = entries
    }

    fun relisted(ref: NodeRef, count: Int) {
        // A later pass can reveal additional children. An uncached first pass was already counted.
        total += count - (uncached.remove(ref) ?: 0)
    }

    fun take(ref: NodeRef) = children.remove(ref)
}

private suspend fun StorageProvider.deletionEntry(ref: NodeRef): Entry {
    val entry = if (this is CheckedDeletion) statForDeletion(ref) else stat(ref)
    if (entry.ref != ref) throw StorageException(StorageError.CONFLICT, "The provider returned a different item",
        detail = StorageFailureDetail.Delete.REPLACED)
    return entry
}

private fun StorageProvider.deletionList(entry: Entry) =
    if (this is CheckedDeletion) listForDeletion(entry) else list(entry.ref, complete = true)

// Never remove a source before publication, including any deferred destination writes.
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
        if (request.taggedImport) {
            val source = request.sources.singleOrNull()
            val file = request.tagManifest
            val options = request.tagImportOptions ?: TagImportOptions()
            require(request.type == OperationType.COPY && request.destination?.isVaultEntry == true &&
                source != null && !source.isVaultEntry && request.folderCopyTargets.isEmpty() &&
                request.expectedReplacement == null && request.expectedSources.singleOrNull()?.let {
                    it.ref == source && it.directory != options.singleFile && !it.link
                } == true && request.conflictPolicy !in setOf(ConflictPolicy.MERGE, ConflictPolicy.REPLACE) &&
                options.mode == CatalogTagMode.ADD && !(options.strict && options.listedOnly) && (!options.singleFile || !options.excludeHidden) &&
                if (file == null) !options.listedOnly && !options.strict
                else !options.singleFile && options.sharedTags.isEmpty() && source.provider == file.ref.provider &&
                    !file.link && !file.directory && file.ref != source) { "Invalid tagged import" }
            file?.let { registry.protectVaultBacking(it.ref) }
        }
        if (request.type == OperationType.EXPORT_TREE) {
            val export = requireNotNull(request.vaultExport)
            val source = request.sources.single()
            val target = requireNotNull(request.destination)
            val name = requireNotNull(request.name)
            validateName(name)
            require(request.vaultConfirmed && source.isVaultEntry && !target.isVaultEntry &&
                requireNotNull(request.expectedSources.single()).ref == source && export.parent.ref == target)
            val origin = registry.provider(source) as? VaultTreeExporter
                ?: throw StorageException(StorageError.UNSUPPORTED, "Vault does not support extraction")
            val destination = registry.provider(target)
            registry.protectVaultBacking(target)
            val folder = destination.stat(target)
            if (!export.parent.matches(folder) || !folder.directory || folder.link || Capability.CREATE !in folder.capabilities)
                throw StorageException(StorageError.CONFLICT, "Destination changed")
            val path = (destination as? PathAddressable)?.pathOf(target)
                ?: throw StorageException(StorageError.UNSUPPORTED, "Choose a local folder")
            val output = java.io.File(path, name)
            val ref = requireNotNull(destination.refFor(output.path))
            registry.protectVaultBacking(ref)
            onEvent(OperationEvent.Started(request.id, 1))
            coroutineScope {
                val updates = Channel<Long>(Channel.CONFLATED)
                launch {
                    for (bytes in updates) onEvent(OperationEvent.Progress(request.id, source, "", bytes, null, 0, 1,
                        phase = ProgressPhase.EXTRACTING))
                }
                try {
                    origin.extractTree(source, export.generation, output.path, request.verify == true) { updates.trySend(it) }
                } finally { updates.close() }
            }
            val outcome = ItemOutcome(source, ref, ItemStatus.SUCCESS)
            onEvent(OperationEvent.ItemFinished(request.id, outcome))
            return@withContext OperationResult(request.id, listOf(outcome)).also { onEvent(OperationEvent.Finished(it)) }
        }
        require(request.vaultExport == null)
        if (request.type == OperationType.CATALOG_EDIT) {
            val edit = requireNotNull(request.catalogEdit)
            val refs = request.sources
            val owner = refs.first()
            require(request.vaultConfirmed && owner.isVaultEntry && refs.all { it.provider == owner.provider } &&
                request.expectedSources.map { it.ref } == refs && refs.distinct().size == refs.size &&
                request.expectedSources.all { !it.directory && !it.link && it.version != null })
            val catalog = registry.provider(owner) as? EditableVaultCatalog
                ?: throw StorageException(StorageError.UNSUPPORTED, "Vault does not support catalog edits")
            onEvent(OperationEvent.Started(request.id, refs.size))
            edit.applyTo(catalog, request.expectedSources)
            val outcomes = refs.map { ItemOutcome(it, status = ItemStatus.SUCCESS) }
            return@withContext OperationResult(request.id, outcomes).also { onEvent(OperationEvent.Finished(it)) }
        }
        require(request.catalogEdit == null)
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
        if (request.type == OperationType.DELETE && !request.overwriteSource && !request.keepVersions &&
            request.emptyFolderRoot == null) {
            val roots = sources.requireNoNulls()
            val provider = registry.find(roots.first())
            if (provider is AtomicTreeDeletion && provider !is DeferredWrites && roots.all { it.provider == provider.id }) {
                return@withContext deleteSelection(provider, request, roots, expectedSources, onEvent)
            }
        }
        // DeferredWrites providers read this context element to group the run's writes until flush.
        val run = StorageRun(sourcesContainVaultData = request.sources.any { it.isVaultEntry }, verify = request.verify == true) { name ->
            onEvent(OperationEvent.Progress(request.id, null, name, 0L, null, 0, 0, ProgressPhase.UPDATING_ARCHIVE))
        }
        // Verification and source removal must see the finished archive, including deferred member edits.
        val afterFlush = mutableListOf<suspend () -> Unit>()
        var applied = false
        val batch = Batch(sources.size, onEvent)
        val outcomes = arrayOfNulls<ItemOutcome>(sources.size)
        // (folder, isDirectory) pairs found unable to rename what they create; later items skip the staging probe.
        val inPlaceDestinations = ConcurrentHashMap.newKeySet<Pair<NodeRef, Boolean>>()
        val control = currentCoroutineContext()[OperationControl]
        val deletionScope = sharedDeletionProvider(request, control)

        suspend fun process(index: Int, source: NodeRef?, selected: Entry?, failure: Exception? = null) {
            ensureOperationActive()
            val session = Session(request, source, ItemProgress(source, batch), batch::emit,
                inPlaceDestinations = inPlaceDestinations, password = password,
                afterFlush = afterFlush, expectedSources = expectedSources)
            val outcome = try {
                if (failure != null) throw failure
                when (request.type) {
                    OperationType.COPY, OperationType.MOVE -> requireNotNull(source).let { session.transfer(it, folderCopyTargets[it], selected) }
                    OperationType.DELETE -> session.delete(requireNotNull(source), selected, deletionScope)
                    OperationType.RENAME -> session.rename(requireNotNull(source))
                    OperationType.CREATE_FOLDER -> session.createFolder()
                    OperationType.CREATE_ARCHIVE -> session.createArchive()
                    OperationType.EXTRACT_ARCHIVE -> session.extractArchive(requireNotNull(source))
                    OperationType.EXPORT_TREE, OperationType.CATALOG_EDIT -> error("Vault batches run as one operation")
                    OperationType.PROCEDURE -> throw IllegalArgumentException("Procedures must run through the operation queue")
                }
            } catch (failure: Exception) {
                val artifacts = withContext(NonCancellable) { session.cleanup() }
                // An aborted provider call can surface as an I/O error instead of a cancellation.
                if (failure is CancellationException || !currentCoroutineContext().isActive || control?.cancelled == true) {
                    withContext(NonCancellable) {
                        batch.emit(OperationEvent.ItemFinished(request.id, ItemOutcome(source, session.published,
                            ItemStatus.CANCELLED, "Cancelled. Completed changes are retained; review any published destination.",
                            artifacts = artifacts)))
                    }
                    if (failure is CancellationException) throw failure
                    throw CancellationException("Operation cancelled", failure)
                }
                val reason = classify(failure)
                val conflict = failure as? NameConflictException
                ItemOutcome(source, session.published, if (conflict != null) ItemStatus.CONFLICT else ItemStatus.FAILED,
                    failure.message ?: "Storage operation failed", reason, artifacts,
                    sourceDirectory = conflict?.directory == true, conflictName = conflict?.name,
                    canMerge = conflict?.canMerge != false,
                    errno = (failure as? StorageException)?.errno, detail = failure.storageFailureDetail)
            }
            outcomes[index] = outcome
            batch.lock.withLock {
                batch.completed++
                onEvent(OperationEvent.ItemFinished(request.id, outcome))
            }
        }

        suspend fun execute() = coroutineScope {
            val files = OperationFiles(this)
            for ((index, source) in sources.withIndex()) {
                ensureOperationActive()
                val candidate = try {
                    if (source != null && control != null && sources.size > 1)
                        parallelFile(request, source, control, deletionScope) else null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    files.finish()
                    process(index, source, null, failure)
                    continue
                }
                if (candidate == null || candidate.entry.directory || candidate.entry.link) {
                    files.finish()
                    process(index, source, candidate?.entry)
                } else {
                    files.submit(candidate.width, candidate.entry.name, candidate.target) {
                        process(index, source, candidate.entry)
                    }
                }
            }
            files.finish()
        }

        try {
            withContext(run) {
                if (deletionScope == null) execute() else deletionScope.withDeletionScope { execute() }
            }
            // Deferred writes are applied once per run. A flush failure must propagate: items have
            // already reported success on the strength of it.
            registry.all.filterIsInstance<DeferredWrites>().forEach { it.flush(run) }
            // Sources of deferred moves go only after the flush, so a failed flush cannot lose the file.
            afterFlush.forEach { it() }
            applied = true
            OperationResult(request.id, outcomes.requireNoNulls().toList()).also { onEvent(OperationEvent.Finished(it)) }
        } finally {
            // On failure or cancellation, drop the run's unapplied deferred writes.
            if (!applied) withContext(NonCancellable) {
                registry.all.filterIsInstance<DeferredWrites>().forEach { runCatching { it.discardPending(run) } }
            }
        }
    }

    private suspend fun deleteSelection(
        provider: AtomicTreeDeletion, request: OperationRequest, roots: List<NodeRef>,
        expected: Map<NodeRef, ExpectedOperationSource>, emit: suspend (OperationEvent) -> Unit,
    ): OperationResult {
        val id = request.id
        val entries = ArrayList<Entry>(roots.size)
        val included = mutableSetOf<NodeRef>()
        suspend fun progress(phase: ProgressPhase, counts: OperationCounts) {
            emit(OperationEvent.Progress(id, null, "", 0L, null, 0, 1, phase, counts = counts))
        }
        val failure = try {
            ensureOperationActive()
            val generation = provider.deletionGeneration()
            progress(ProgressPhase.SCANNING, OperationCounts(0))
            var last = System.nanoTime()
            suspend fun scanned(count: Int) {
                ensureOperationActive()
                val now = System.nanoTime()
                if (now - last >= 150_000_000L) {
                    progress(ProgressPhase.SCANNING, OperationCounts(count))
                    last = now
                }
            }
            for (ref in roots) {
                ensureOperationActive()
                val entry = provider.deletionEntry(ref)
                expected[ref]?.requireDeleteMatch(entry)
                entries.add(entry)
                if (ref in included) continue
                if (!entry.directory) {
                    requireCapability(entry, Capability.DELETE)
                    included.add(ref)
                    scanned(included.size)
                    continue
                }
                val seen = mutableSetOf<NodeRef>()
                requireDeletableTree(provider, entry, seen, plan = DeletePlan(true)) {
                    scanned(included.size + seen.size)
                }
                included.addAll(seen)
                scanned(included.size)
            }
            emit(OperationEvent.Journal(id, JournalPhase.DELETING_SOURCE, null,
                message = "Deleting ${included.size} items in one transaction", atomicDeleteCount = included.size))
            progress(ProgressPhase.DELETING, OperationCounts(0, included.size))
            ensureOperationActive()
            val control = currentCoroutineContext()[OperationControl]
            if (control == null) provider.deleteTreesChecked(entries, generation)
            else control.transfer(roots.first()) { provider.deleteTreesChecked(entries, generation) }
            null
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { ensureOperationActive(); error }

        // One commit covers the full selection. Never fall back to individual deletes after an error.
        val reason = failure?.let(::classify)
        val outcomes = roots.map { ref ->
            if (failure == null) ItemOutcome(ref, status = ItemStatus.SUCCESS, message = "Deleted")
            else ItemOutcome(ref, status = ItemStatus.FAILED, error = reason, message = "Batch deletion failed",
                detail = failure.storageFailureDetail)
        }
        return withContext(NonCancellable) {
            for ((index, outcome) in outcomes.withIndex()) {
                if (failure == null) emit(OperationEvent.SourceChanged(id, roots[index], subtree = entries[index].directory,
                    counts = OperationCounts(included.size, included.size)))
                emit(OperationEvent.ItemFinished(id, outcome))
            }
            OperationResult(id, outcomes).also { emit(OperationEvent.Finished(it)) }
        }
    }

    private class Batch(val total: Int, val publish: suspend (OperationEvent) -> Unit) {
        val lock = Mutex()
        var completed = 0
        val active = AtomicInteger()
        val lastAt = LongArray(ProgressPhase.entries.size)
        suspend fun emit(event: OperationEvent) = lock.withLock { publish(event) }
    }

    private fun sharedDeletionProvider(request: OperationRequest, control: OperationControl?): CheckedDeletion? {
        if (control == null || request.type != OperationType.DELETE || request.sources.size <= 1 ||
            request.emptyFolderRoot != null || request.overwriteSource) return null
        val first = request.sources.first()
        val provider = registry.all.firstOrNull { it.id == first.provider } as? CheckedDeletion ?: return null
        val root = provider.concurrency(first) ?: return null
        if (!root.delete || provider is DeferredWrites) return null
        for (source in request.sources) {
            if (source.provider != provider.id) return null
            val storage = provider.concurrency(source) ?: return null
            if (!storage.delete || storage.endpoint != root.endpoint || storage.namespace != root.namespace) return null
        }
        return provider
    }

    private class Candidate(val entry: Entry, val target: StorageProvider, val width: Int)

    private suspend fun parallelFile(request: OperationRequest, source: NodeRef, control: OperationControl,
        deletion: CheckedDeletion?): Candidate? {
        if (deletion != null) {
            val width = control.parallelism(source)
            return if (width > 1) Candidate(deletion.deletionEntry(source), deletion, width) else null
        }
        val destination = request.destination ?: return null
        if (request.type != OperationType.COPY && request.type != OperationType.MOVE ||
            request.type == OperationType.MOVE && (source.provider == destination.provider || control.parallelism(source) <= 1) ||
            request.overwriteSource || request.name != null || request.folderCopyTargets.isNotEmpty() ||
            request.conflictPolicy != ConflictPolicy.ASK && request.conflictPolicy != ConflictPolicy.SKIP) return null
        val width = control.parallelism(source, destination)
        if (width <= 1) return null
        val target = registry.provider(destination)
        val origin = registry.provider(source)
        if (target is DeferredWrites || origin is DeferredWrites) return null
        return Candidate(origin.stat(source), target, width)
    }

    private fun protectOpenVaults(request: OperationRequest) {
        request.destination?.let { registry.protectVaultBacking(it) }
        val coversChildren = request.type !in setOf(OperationType.COPY, OperationType.CREATE_ARCHIVE) ||
            request.deleteAfterArchive || request.destination?.isVaultEntry == true
        request.sources.forEach { registry.protectVaultBacking(it, includesChildren = coversChildren) }
    }

    // A merge opens a session per child, but its byte count belongs to the selected folder.
    private class ItemProgress(val source: NodeRef?, val batch: Batch) {
        var copied = 0L
        var size: Long? = null
        var files: OperationCounts? = null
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
        val afterFlush: MutableList<suspend () -> Unit> = mutableListOf(),
        val password: String = "",
        private val expectedSources: Map<NodeRef, ExpectedOperationSource>,
    ) {
        private var staged: Entry? = null
        private var taggedStage: TaggedTreeImport.Stage? = null
        /** The last known state of a staged file outside the copy manifest, including an empty rename probe. */
        private var stageState: ExpectedOperationSource? = null
        /** A stage still owned by the archive writer, including when publication is uncertain. */
        private var archiveStaging: NodeRef? = null
        private var checkArchiveOutput: (suspend () -> Unit)? = null
        private val onPublishedCheck: ((suspend () -> Unit) -> Unit)? =
            if (request.deleteAfterArchive) ({ check -> checkArchiveOutput = check }) else null
        private val verify = request.verify == true
        private var verifyPublished = false
        private var committedEntry: Entry? = null
        /** Set when [staged] was created directly under its final name because the destination cannot rename. */
        private var inPlaceName: String? = null
        var published: NodeRef? = null
            private set
        private val manifest = mutableListOf<Snapshot>()
        private val visited = mutableSetOf<NodeRef>()
        private val retainedByCommit = linkedSetOf<NodeRef>()
        private val nestedArtifacts = mutableListOf<NodeRef>()

        private suspend fun journal(phase: JournalPhase, artifact: NodeRef? = staged?.ref, message: String = "", stagingName: String? = null) {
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

        private suspend fun <T> transferFile(ref: NodeRef, target: NodeRef?, action: suspend () -> T): T {
            val control = currentCoroutineContext()[OperationControl] ?: return action()
            return control.transfer(ref, target) {
                itemProgress.batch.active.incrementAndGet()
                try { action() } finally { itemProgress.batch.active.decrementAndGet() }
            }
        }

        suspend fun transfer(ref: NodeRef, folderCopy: FolderCopyTarget? = null, selected: Entry? = null): ItemOutcome {
            val origin = registry.provider(ref)
            val original = selected ?: selectedSource(origin, ref)
            if (selected != null) expectedSources[ref]?.requireMatch(original)
            if (original.ref != ref) throw StorageException(StorageError.CONFLICT, "The provider returned a different item")
            return if (original.directory || request.taggedImport) transfer(origin, original, folderCopy)
                else transferFile(ref, request.destination) { transfer(origin, original, folderCopy) }
        }

        private suspend fun transfer(origin: StorageProvider, original: Entry, folderCopy: FolderCopyTarget?): ItemOutcome {
            val ref = original.ref
            // Merge sessions share the selected folder's counter. Discover files as we copy.
            if (depth == 0 && original.directory) itemProgress.files = OperationCounts(0, files = true)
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
            if (request.taggedImport && target is TaggedTreeImport) target.taggedImportName(wantedName)
            else validateName(wantedName)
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
                if (request.type == OperationType.MOVE) scanForRemoval(origin, original)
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
                ensureOperationActive()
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
            if (request.type == OperationType.MOVE) scanForRemoval(origin, original)
            if (depth == 0 && !original.directory) itemProgress.size = original.size
            if (!original.directory) checkSpace(target, parent, original.size)
            val before = itemProgress.copied
            // A vault or a deferred archive edit can transform the staging object at publication. Check its final bytes
            // before removing the source, except when an existing file needs protection first.
            verifyPublished = verify && replace == null &&
                (target is DeferredWrites || request.type == OperationType.MOVE && request.involvesVault)
            val created = if (request.taggedImport) {
                stageTaggedTree(origin, original, request.tagManifest, target, parent, finalName) ?: return skipped(ref)
            } else {
                createDestination(target, parent, targetFolder, original, finalName, replace).also {
                    copyTree(origin, original, target, it, replacing = replace != null)
                }
            }
            val transferred = itemProgress.copied - before
            val checked = verify && !verifyPublished && (taggedStage != null || manifest.any { !it.entry.directory })
            progress(original.name, if (checked) ProgressPhase.VERIFYING else ProgressPhase.COPYING,
                transferred, transferred, force = true)
            if (taggedStage == null) validateSourceTree(origin)
            folderCopy?.sourceSha256?.let { compared ->
                if (manifest.single().hash?.digest?.toHexString() != compared) {
                    throw StorageException(StorageError.CONFLICT, "The source changed. Compare the folders again.")
                }
            }
            if (checked) journal(JournalPhase.VERIFIED, message = "Copied files matched SHA-256")
            ensureOperationActive()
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
                ensureOperationActive()
                try {
                    val tagged = taggedStage
                    if (tagged != null) (target as TaggedTreeImport).publishTaggedTree(tagged, parent, finalName)
                    else target.commit(created.ref, parent, finalName, verifiedReplace) { retained, message ->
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
                committedEntry = committed
                journal(JournalPhase.DELETING_SOURCE, committed.ref, "Destination published; checking before removal")
                // A DeferredWrites destination is not written until the run flushes; deleting the
                // source now would lose the file if that flush failed.
                if (target is DeferredWrites) afterFlush += { removing { deleteMovedTree(origin) } }
                else removing { deleteMovedTree(origin, holdsFileSlot = !original.directory) }
            } else if (verifyPublished) {
                committedEntry = committed
                afterFlush += {
                    val destinations = publishedTree()
                    for (snapshot in manifest) {
                        if (snapshot.entry.directory) continue
                        val saved = destinations.getValue(snapshot.entry.ref)
                        transferFile(snapshot.entry.ref, saved.ref) {
                            verifyFile(target, saved.ref, saved.name, requireNotNull(snapshot.hash))
                        }
                        journal(JournalPhase.VERIFIED, saved.ref, "Saved archive member matched SHA-256")
                    }
                }
            }
            return ItemOutcome(ref, committed.ref, ItemStatus.SUCCESS,
                "${if (request.type == OperationType.MOVE) "Moved" else "Copied"} ${original.name}",
                artifacts = retainedByCommit.toList(), comparedCopy = folderCopy?.takeUnless { origin is VersionedInputs }?.let {
                    ComparedCopy(it.path, ExpectedOperationSource(original), ExpectedOperationSource(committed),
                        requireNotNull(manifest.single().hash).digest.toHexString(), verified = verify)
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
                    ensureOperationActive()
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
                ensureOperationActive()
                val stage = target.create(parent, stageName, original.directory, original.mimeType)
                staged = stage
                if (!stage.directory) stageState = ExpectedOperationSource(stage)
                if (Capability.RENAME in stage.capabilities) {
                    journal(JournalPhase.STAGING, stage.ref, "Staging ${original.name}")
                    return stage
                }
                journal(JournalPhase.CLEANUP, stage.ref,
                    "${targetFolder.name} cannot rename what it creates, so nothing can be staged in it")
                // Delete the empty probe. [staged] is still set, so cleanup reports it if this fails.
                ensureOperationActive()
                registry.protectVaultBacking(stage.ref, includesChildren = stage.directory)
                if (target is CheckedDeletion) target.deleteStaged(stage)
                else {
                    stage.requireSameForDeletion(target.deletionEntry(stage.ref))
                    ensureOperationActive()
                    target.delete(stage.ref)
                }
                staged = null
                stageState = null
                inPlaceDestinations += known
            }
            // Without rename, replacing would mean deleting the existing file first.
            if (replace != null) throw StorageException(StorageError.UNSUPPORTED,
                "${targetFolder.name} cannot overwrite ${replace.name}; choose keep both or skip")
            journal(JournalPhase.IN_PLACE, null,
                "Creating $finalName in ${targetFolder.name}; it cannot be staged, so it is incomplete until the write finishes")
            ensureOperationActive()
            val created = target.create(parent, finalName, original.directory, original.mimeType)
            staged = created
            if (!created.directory) stageState = ExpectedOperationSource(created)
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
                ensureOperationActive()
                val nested = Session(
                    request.copy(destination = destination.ref, name = null, conflictPolicy = ConflictPolicy.MERGE),
                    child.ref, itemProgress, emit, depth + 1, present, inPlaceDestinations,
                    afterFlush = afterFlush, expectedSources = expectedSources,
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
                ensureOperationActive()
                removing {
                    if (origin is CheckedDeletion) origin.deleteChecked(original) else origin.delete(original.ref)
                }
                emit(OperationEvent.SourceChanged(request.id, original.ref, destination.ref))
            }
            return ItemOutcome(original.ref, destination.ref, ItemStatus.SUCCESS,
                "Merged $succeeded item(s) into ${destination.name}" +
                    if (skippedChildren > 0) "; $skippedChildren kept in the source folder" else "")
        }

        private suspend fun stageTaggedTree(origin: StorageProvider, original: Entry, file: ExpectedOperationSource?,
            target: StorageProvider, parent: NodeRef, finalName: String): Entry? = transferFile(original.ref, parent) {
            if (target !is TaggedTreeImport || origin !is PathAddressable || Feature.NETWORK in origin.features) {
                throw StorageException(StorageError.UNSUPPORTED, "Tagged import needs a local folder and a writable vault")
            }
            requireCapability(original, if (original.directory) Capability.LIST else Capability.READ)
            val sourcePath = origin.pathOf(original.ref)
                ?: throw StorageException(StorageError.UNSUPPORTED, "Choose a directly accessible local source")
            val manifestPath = file?.let {
                val selected = origin.stat(it.ref)
                it.requireMatch(selected)
                requireCapability(selected, Capability.READ)
                val path = origin.pathOf(it.ref)
                if (path == null ||
                    java.io.File(sourcePath).canonicalFile.toPath().containsLocalPath(java.io.File(path).canonicalFile.toPath())) {
                    throw StorageException(StorageError.UNSUPPORTED, "Choose a separate local tag manifest",
                        detail = StorageFailureDetail.InvalidTagManifest())
                }
                path
            }
            val stageName = ".luna-${request.id.take(12)}-${UUID.randomUUID()}.partial"
            journal(JournalPhase.STAGING, stagingName = stageName)
            progress("", ProgressPhase.SCANNING, force = true)
            val hashes = mutableMapOf<NodeRef, Hash>()
            try {
                coroutineScope {
                    // Native storage calls cannot suspend or wait for the UI while holding a vault lock.
                    val updates = Channel<Triple<OperationCounts, Long, Long>>(Channel.CONFLATED)
                    launch {
                        for ((counts, bytes, total) in updates) {
                            itemProgress.size = total
                            itemProgress.files = counts
                            progress("", ProgressPhase.COPYING, bytes, total, copied = bytes - itemProgress.copied,
                                force = counts.completed == counts.total)
                        }
                    }
                    try {
                        target.stageTaggedTree(sourcePath, manifestPath, parent, stageName, finalName,
                            options = request.tagImportOptions ?: TagImportOptions(),
                            progress = { counts, bytes, total -> updates.trySend(Triple(counts, bytes, total)) },
                            onHash = if (!verify) null else { ref, size, digest -> hashes[ref] = Hash(size, digest) },
                            onStaged = { receipt ->
                                staged = receipt.root
                                taggedStage = receipt
                            })
                    } finally { updates.close() }
                }
                val receipt = taggedStage ?: return@transferFile null
                journal(JournalPhase.STAGING, receipt.root.ref)
                if (verify) {
                    check(hashes.size == receipt.files)
                    for ((index, pair) in hashes.entries.withIndex()) {
                        itemProgress.files = OperationCounts(index, receipt.files, files = true)
                        verifyFile(target, pair.key, "", pair.value)
                    }
                    itemProgress.files = OperationCounts(receipt.files, receipt.files, files = true)
                }
                recheckSelectedSource(origin, original.ref)
                file?.requireMatch(origin.stat(file.ref))
                receipt.root
            } finally {
                hashes.values.forEach { it.digest.fill(0) }
            }
        }

        private suspend fun copyTree(origin: StorageProvider, root: Entry, target: StorageProvider, created: Entry,
            replacing: Boolean) = coroutineScope {
            val control = if (!root.directory || target is DeferredWrites || origin is DeferredWrites) null
                else currentCoroutineContext()[OperationControl]
            val files = OperationFiles(this)

            suspend fun copy(item: Entry, parent: Entry, sourceParent: NodeRef?, depth: Int) {
                ensureOperationActive()
                if (depth > 256 || !visited.add(item.ref)) {
                    throw StorageException(StorageError.UNSUPPORTED, "Cyclic or excessively deep folder tree")
                }
                // Reserve the manifest position before dispatch. Moves process this list in reverse order.
                val children = if (item.directory) mutableListOf<NodeRef>() else null
                val snapshot = Snapshot(item, null, children, sourceParent)
                manifest += snapshot
                if (!item.directory) {
                    if (sourceParent == null) copyFile(origin, snapshot, target, created, replacing)
                    else files.submit(if (item.link) 1 else control?.parallelism(item.ref, parent.ref) ?: 1, item.name, target) {
                        transferFile(item.ref, parent.ref) {
                            checkSpace(target, parent.ref, item.size)
                            ensureOperationActive()
                            val output = target.create(parent.ref, item.name, false, item.mimeType)
                            copyFile(origin, snapshot, target, output, replacing)
                        }
                    }
                    return
                }
                files.finish()
                val folder = if (sourceParent == null) created else target.create(parent.ref, item.name, true, item.mimeType)
                snapshot.stagedFile = folder.ref
                recheckSelectedSource(origin, item.ref)
                requireCapability(item, Capability.LIST)
                requireCapability(folder, Capability.CREATE)
                origin.list(item.ref, complete = true).collect { batch ->
                    for (child in batch) {
                        validateName(child.name)
                        children!!.add(child.ref)
                        copy(child, folder, item.ref, depth + 1)
                    }
                }
                files.finish()
            }

            copy(root, created, null, 0)
        }

        private suspend fun copyFile(origin: StorageProvider, snapshot: Snapshot, target: StorageProvider,
            created: Entry, replacing: Boolean) {
            val item = snapshot.entry
            snapshot.stagedFile = created.ref
            snapshot.saved = ExpectedOperationSource(created)
            recheckSelectedSource(origin, item.ref)
            requireCapability(item, Capability.READ)
            requireCapability(created, Capability.WRITE)
            if (verify) requireCapability(created, Capability.READ)
            val expected = expectedSources[item.ref]?.sha256
            val weakSource = request.type == OperationType.MOVE &&
                (item.size == null || item.version == null && (item.modified == null || item.ref.isVaultEntry))
            val prepared = expected?.takeIf { verify && !verifyPublished && request.type == OperationType.COPY }
            val recordBackup = request.folderCopyTargets.isNotEmpty() && origin !is VersionedInputs
            val digest = if (prepared == null && (verify || weakSource || request.overwriteSource || expected != null ||
                recordBackup)) MessageDigest.getInstance("SHA-256") else null
            var count = 0L
            progress(item.name, ProgressPhase.COPYING, count, item.size, force = true)
            ensureOperationActive()
            if (request.type == OperationType.COPY && !verify && digest == null && !request.involvesVault &&
                item.size != null && target is ServerSideCopy && target.copyToStage(item, created)) {
                count = item.size
                progress(item.name, ProgressPhase.COPYING, count, item.size, copied = count)
            } else {
                origin.openRead(item.ref).use { input ->
                    ensureOperationActive()
                    val stream = if (origin === target && target is CopyWithMetadata) target.openCopy(item, created.ref)
                        else target.openWrite(created.ref)
                    stream.useForWrite { output ->
                        // A partial stream can change size and timestamps in place. Versioned
                        // storage instead retains the placeholder until the upload publishes.
                        if (Feature.VERSIONED !in target.features) snapshot.saved = null
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            ensureOperationActive()
                            val read = input.read(buffer)
                            ensureOperationActive()
                            if (read < 0) break
                            if (read == 0) continue
                            output.write(buffer, 0, read)
                            digest?.update(buffer, 0, read)
                            count += read
                            progress(item.name, ProgressPhase.COPYING, count, item.size, copied = read.toLong())
                        }
                        if (item.size != null && count != item.size) {
                            throw StorageException(StorageError.IO, "${item.name} changed size while being copied")
                        }
                        output.flush()
                    }
                }
            }
            ensureOperationActive()
            // Keep the receipt before the verification pass. A different worker can fail
            // during that pass, and cleanup must not adopt a replacement found by listing.
            val saved = target.stat(created.ref)
            if (saved.ref != created.ref || saved.name != created.name || saved.directory || saved.link) {
                throw StorageException(StorageError.CONFLICT, "The staging file changed")
            }
            snapshot.saved = ExpectedOperationSource(saved)
            val written = if (prepared != null) Hash(count, prepared.hexToByteArray()) else digest?.let { Hash(count, it.digest()) }
            if (expected != null && prepared == null && written?.digest?.toHexString() != expected) {
                throw StorageException(StorageError.IO, "The queued input changed before saving")
            }
            if (verify && !verifyPublished) {
                verifyFile(target, created.ref, item.name, requireNotNull(written))
            } else {
                saved.checkSavedLength(target, count, destructive = !verify && (request.type == OperationType.MOVE || replacing))
            }
            snapshot.hash = written
            snapshot.bytes = count
            itemProgress.batch.lock.withLock {
                itemProgress.files?.let { itemProgress.files = it.copy(completed = it.completed + 1) }
            }
        }

        private suspend fun verifyFile(target: StorageProvider, ref: NodeRef, name: String, expected: Hash) {
            val checked = hash(target, ref, name, expected.size, limit = expected.size, phase = ProgressPhase.VERIFYING)
            if (checked.size != expected.size || !checked.digest.contentEquals(expected.digest)) {
                throw StorageException(StorageError.IO, "Verification failed for $name; source retained")
            }
        }

        private suspend fun validateSourceTree(provider: StorageProvider? = null, afterPublish: Boolean = false) {
            for ((index, snapshot) in manifest.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (manifest.size > 1) progress(snapshot.entry.name, ProgressPhase.CHECKING_ORIGINAL,
                    counts = OperationCounts(index, manifest.size), force = index == 0)
                val origin = provider ?: registry.provider(snapshot.entry.ref)
                val current = if (afterPublish) origin.deletionEntry(snapshot.entry.ref) else origin.stat(snapshot.entry.ref)
                expectedSources[snapshot.entry.ref]?.requireMatch(current)
                val timestampChanged = current.modified != snapshot.entry.modified || current.version != snapshot.entry.version
                if (current.directory != snapshot.entry.directory || current.name != snapshot.entry.name ||
                    current.link != snapshot.entry.link || current.size != snapshot.entry.size ||
                    (timestampChanged && (current.directory || afterPublish))) {
                    throw StorageException(StorageError.IO, "${snapshot.entry.name} changed during the operation; source retained")
                }
                if (current.directory) {
                    val children = mutableSetOf<NodeRef>()
                    val listing = if (afterPublish) origin.deletionList(current) else origin.list(current.ref, complete = true)
                    listing.collect { batch -> children.addAll(batch.map { it.ref }) }
                    if (children != snapshot.children!!.toSet()) {
                        throw StorageException(StorageError.IO, "${current.name} contents changed; source retained")
                    }
                } else if (timestampChanged) {
                    // A first read can refresh cached timestamps without changing file content.
                    val saved = snapshot.hash ?: requireNotNull(snapshot.stagedFile).let {
                        hash(registry.provider(it), it, limit = snapshot.bytes!!)
                    }
                    val currentHash = hash(origin, current.ref, limit = saved.size)
                    if (currentHash.size != saved.size || !currentHash.digest.contentEquals(saved.digest)) {
                        throw StorageException(StorageError.IO, "${current.name} changed after copying; source retained")
                    }
                    val checked = origin.stat(current.ref)
                    if (checked.name != current.name || !ExpectedOperationSource(current).matches(checked)) {
                        throw StorageException(StorageError.IO, "${current.name} changed during the operation; source retained")
                    }
                    snapshot.entry = current
                }
            }
        }

        private suspend fun checkVaultDestination(ref: NodeRef?): LocalVaultBacking? {
            if (ref == null || !ref.isVaultEntry) return null
            val target = registry.provider(ref)
            target.stat(ref)
            return target as? LocalVaultBacking
        }

        private suspend fun publishedTree(): Map<NodeRef, Entry> {
            val committed = committedEntry ?: return emptyMap()
            val target = registry.provider(committed.ref)
            // Deferred writes have no final timestamp or version until the archive has been rebuilt.
            val root = if (target is DeferredWrites) target.stat(committed.ref) else committed
            val copied = mutableMapOf<NodeRef, Entry>()
            val children = mutableMapOf<NodeRef, MutableMap<String, Entry>>()
            for ((index, snapshot) in manifest.withIndex()) {
                if (manifest.size > 1) progress(snapshot.entry.name, ProgressPhase.CHECKING_DESTINATION,
                    counts = OperationCounts(index, manifest.size), force = index == 0)
                val parent = snapshot.sourceParent
                val found = if (parent == null) root else {
                    // child() may fetch an entire directory. List each published folder only once.
                    val siblings = children.getOrPut(parent) {
                        val entries = mutableMapOf<String, Entry>()
                        target.list(copied.getValue(parent).ref, complete = true).collect { batch ->
                            for (entry in batch) {
                                if (entries.put(entry.name, entry) != null) {
                                    throw StorageException(StorageError.CONFLICT, "Ambiguous published name; source retained")
                                }
                            }
                        }
                        entries
                    }
                    siblings.remove(snapshot.entry.name)
                        ?: throw StorageException(StorageError.CONFLICT, "A published item disappeared; source retained")
                }
                // A folder rename can change a descendant's path but must not silently
                // substitute files. Local children keep their metadata across a rename.
                val receipt = snapshot.saved
                val changed = when {
                    receipt == null -> false
                    inPlaceName != null -> !receipt.matches(found)
                    parent == null || target is DeferredWrites -> false
                    receipt.ref == found.ref -> !receipt.matches(found)
                    target is PathAddressable -> !receipt.copy(ref = found.ref).matches(found)
                    else -> false
                }
                if (found.directory != snapshot.entry.directory || found.link || changed) {
                    throw StorageException(StorageError.CONFLICT, "A published item changed; source retained")
                }
                snapshot.bytes?.let { found.requireWrittenSize(it) }
                copied[snapshot.entry.ref] = found
            }
            return copied
        }

        private suspend fun deleteMovedTree(provider: StorageProvider? = null, holdsFileSlot: Boolean = false) {
            // An archive may have inputs on several providers. Never share a session across them.
            val single = provider ?: manifest.firstOrNull()?.entry?.ref?.takeIf { first ->
                manifest.all { it.entry.ref.provider == first.provider }
            }?.let(registry::provider)
            if (single is CheckedDeletion) single.withDeletionScope { removePublishedSources(single, holdsFileSlot) }
            else removePublishedSources(provider, holdsFileSlot)
        }

        private suspend fun removePublishedSources(provider: StorageProvider?, holdsFileSlot: Boolean) {
            // Check the complete tree before the first deletion. A lone file already
            // gets its final metadata check below, immediately before removal.
            if (manifest.size != 1 || manifest.single().entry.directory) validateSourceTree(provider, afterPublish = true)
            val destinations = publishedTree()
            val originals = if (request.deleteAfterArchive) emptyMap() else manifest.associateBy { it.entry.ref }
            var removed = 0
            fun counts() = if (manifest.size > 1) OperationCounts(removed, manifest.size) else null
            suspend fun sourceChanged(snapshot: Snapshot) {
                val destination = if (request.deleteAfterArchive) null else published
                val path = if (destination == null) emptyList() else generateSequence(snapshot) { step ->
                    step.sourceParent?.let(originals::getValue)
                }.takeWhile { it.sourceParent != null }.map { it.entry.name }.toList().asReversed()
                removed++
                emit(OperationEvent.SourceChanged(request.id, snapshot.entry.ref, destination, path, counts = counts()))
            }
            suspend fun remove(snapshot: Snapshot) {
                ensureOperationActive()
                val origin = provider ?: registry.provider(snapshot.entry.ref)
                val current = if (!snapshot.entry.directory) snapshot.entry else try { origin.deletionEntry(snapshot.entry.ref) } catch (gone: StorageException) {
                    // A prefix folder goes with its last child, which was just removed.
                    if (snapshot.entry.directory && gone.reason == StorageError.NOT_FOUND) {
                        sourceChanged(snapshot)
                        return
                    }
                    throw gone
                }
                // Reporting removal can suspend. Recheck both copies after it returns.
                emit(OperationEvent.Journal(request.id, JournalPhase.DELETING_SOURCE, current.ref, published,
                    request.destination, "Checking before removing ${current.name}"))
                val reportOverwrite = verifyPublished && request.overwriteSource && !current.directory
                if (!reportOverwrite) progressRemoval(current, counts())
                val destination = destinations[current.ref]
                if (destination != null && !current.directory && verifyPublished) {
                    val target = registry.provider(destination.ref)
                    verifyFile(target, destination.ref, current.name, requireNotNull(snapshot.hash))
                    journal(JournalPhase.VERIFIED, destination.ref, "Published file matched SHA-256")
                    if (reportOverwrite || manifest.size > 1) progressRemoval(current, counts(), force = true)
                }
                val signature = snapshot.hash
                // OverwriteDeletion checks the digest on its own open descriptor immediately before erasing.
                if (!current.directory && signature != null && !request.overwriteSource) {
                    val latest = hash(origin, current.ref, current.name, signature.size, limit = signature.size,
                        counts = counts())
                    if (latest.size != signature.size || !latest.digest.contentEquals(signature.digest)) {
                        throw StorageException(StorageError.IO, "${current.name} changed before deletion; both copies retained")
                    }
                }
                // The source reread can take minutes. Check the destination after it completes.
                // One extraction removes one archive. For creation, recheck the published
                // archive's metadata for each input, including an empty folder.
                ensureOperationActive()
                if (request.deleteAfterArchive) requireNotNull(checkArchiveOutput).invoke()
                if (destination != null && !current.directory) {
                    val saved = registry.provider(destination.ref).stat(destination.ref)
                    if (destination.name != saved.name || !ExpectedOperationSource(destination).matches(saved)) {
                        throw StorageException(StorageError.CONFLICT, "The published copy changed; source retained")
                    }
                }
                registry.protectVaultBacking(current.ref, includesChildren = current.directory)
                val vault = checkVaultDestination(destination?.ref ?: published)
                if (snapshot.entry.directory) {
                    snapshot.entry.requireSameForDeletion(current)
                } else if (origin !is CheckedDeletion || request.overwriteSource) {
                    val latest = origin.stat(current.ref)
                    if (snapshot.entry.name != latest.name || !ExpectedOperationSource(snapshot.entry).matches(latest)) {
                        throw StorageException(StorageError.CONFLICT, "The source changed before deletion; both copies retained")
                    }
                }
                ensureOperationActive()
                if (request.overwriteSource && !current.directory) {
                    (origin as OverwriteDeletion).overwriteAndDelete(current, snapshot.hash!!.digest) {
                        vault?.acceptsOperations != false
                    }
                } else if (origin is CheckedDeletion) origin.deleteChecked(current)
                else origin.delete(current.ref)
                sourceChanged(snapshot)
                if (current.ref != source || request.deleteAfterArchive) emit(OperationEvent.ItemFinished(request.id,
                    ItemOutcome(current.ref, if (request.deleteAfterArchive) null else published, ItemStatus.SUCCESS,
                        if (request.deleteAfterArchive) "Removed archived source ${current.name}"
                        else "Removed source ${current.name} after move")))
            }
            // Reversing the manifest empties each folder before deletion. A single-file move
            // already owns both transfer slots through publication and source removal.
            for (snapshot in manifest.asReversed()) {
                if (holdsFileSlot || snapshot.entry.directory) remove(snapshot)
                else transferFile(snapshot.entry.ref, destinations[snapshot.entry.ref]?.ref) { remove(snapshot) }
            }
        }

        private suspend fun progressRemoval(entry: Entry, counts: OperationCounts? = null, force: Boolean = false,
            plan: DeletePlan? = null) {
            val phase = if (request.overwriteSource && !entry.directory) ProgressPhase.OVERWRITING else ProgressPhase.DELETING
            progress(entry.name, phase, force = force || entry.ref == itemProgress.source || counts?.completed == 0,
                counts = counts, plan = plan)
        }

        suspend fun delete(ref: NodeRef, selected: Entry?, shared: CheckedDeletion?): ItemOutcome {
            val provider = registry.provider(ref)
            if (provider !is CheckedDeletion || provider === shared) return delete(provider, ref, selected)
            lateinit var result: ItemOutcome
            provider.withDeletionScope { result = delete(provider, ref) }
            return result
        }

        private suspend fun scanForRemoval(provider: StorageProvider, entry: Entry, plan: DeletePlan? = null) {
            var found = 1
            if (entry.directory && !entry.link) {
                progress(entry.name, ProgressPhase.SCANNING, counts = OperationCounts(found), force = true)
            }
            requireDeletableTree(provider, entry, mutableSetOf(), overwrite = request.overwriteSource, plan = plan) { count ->
                val firstBatch = found == 1
                found += count
                progress(entry.name, ProgressPhase.SCANNING, counts = OperationCounts(found), force = firstBatch)
            }
            plan?.total = found
        }

        private suspend fun delete(provider: StorageProvider, ref: NodeRef, selected: Entry? = null): ItemOutcome {
            val entry = selected ?: provider.deletionEntry(ref)
            expectedSources[ref]?.requireDeleteMatch(entry)
            request.emptyFolderRoot?.let { return deleteEmptyFolder(provider, entry, it) }
            // Check capabilities for the whole tree before deleting anything.
            val plan = DeletePlan(entry.directory && !entry.link)
            scanForRemoval(provider, entry, plan)
            if (plan.folder) progressRemoval(entry, plan.counts)
            journal(JournalPhase.DELETING_SOURCE, ref, "Explicit recursive deletion requested")
            removing { deleteTree(provider, ref, 0, plan, entry) }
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
            entry.requireSameForDeletion(provider.deletionEntry(ref))
            if (provider.deletionList(entry).firstOrNull { it.isNotEmpty() } != null) {
                return ItemOutcome(ref, status = ItemStatus.SKIPPED, message = "Kept nonempty folder ${entry.name}")
            }
            ExpectedOperationSource(entry).requireDeleteMatch(provider.deletionEntry(ref))
            ensureOperationActive()
            if (provider is CheckedDeletion) provider.deleteChecked(entry) else provider.delete(ref)
            emit(OperationEvent.SourceChanged(request.id, ref))
            return ItemOutcome(ref, status = ItemStatus.SUCCESS, message = "Deleted empty folder ${entry.name}")
        }

        private suspend fun deleteTree(provider: StorageProvider, ref: NodeRef, depth: Int,
            plan: DeletePlan, listed: Entry) {
            currentCoroutineContext().ensureActive()
            if (depth > 256) throw StorageException(StorageError.UNSUPPORTED, "Folder tree is too deep")
            val reportChildren = plan.staged == null
            val entry = if (listed.directory && !listed.link) {
                // Never follow a folder that turned into a link after preflight.
                provider.deletionEntry(ref).also {
                    listed.requireSameForDeletion(it)
                    // This directory's own children have not been removed yet.
                    ExpectedOperationSource(listed).requireDeleteMatch(it)
                }
            } else listed
            if (reportChildren) expectedSources[ref]?.requireDeleteMatch(entry)
            else plan.staged?.get(ref)?.requireDeleteMatch(entry)
            requireCapability(entry, Capability.DELETE)
            // Do not recursively delete a link's target.
            if (entry.directory && !entry.link) {
                requireCapability(entry, Capability.LIST)
                // Re-list until empty: a listing may be partial, and children can arrive during deletion.
                var passes = 0
                val removed = mutableSetOf<NodeRef>()
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val planned = plan.take(ref)
                    val children = planned ?: mutableListOf<Entry>().also { entries ->
                        provider.deletionList(entry).collect { currentCoroutineContext().ensureActive(); entries.addAll(it) }
                    }
                    if (planned == null && reportChildren) plan.relisted(ref, children.size)
                    if (children.isEmpty()) break
                    if (++passes > DELETE_LIST_PASSES) throw StorageException(StorageError.IO,
                        "${entry.name} still lists items after $DELETE_LIST_PASSES passes; " +
                            "it may be being written to, or it cannot be listed completely",
                        detail = StorageFailureDetail.Delete.INCOMPLETE)
                    deleteChildren(provider, ref, depth, plan, children, removed, planned == null)
                }
            }
            if (entry.directory) removeEntry(provider, entry, plan)
            else transferFile(ref, null) { removeEntry(provider, entry, plan) }
        }

        private suspend fun deleteChildren(provider: StorageProvider, parent: NodeRef, depth: Int, plan: DeletePlan,
            children: List<Entry>, seen: MutableSet<NodeRef>, relisted: Boolean) = coroutineScope {
            val files = OperationFiles(this)
            val report = plan.staged == null
            val control = if (provider !is CheckedDeletion || request.overwriteSource || provider is DeferredWrites) null
                else currentCoroutineContext()[OperationControl]
            // Stop dispatching on failure but let in-flight deletes report their actual outcomes.
            val failed = AtomicReference<Exception?>()
            for (child in children) {
                if (failed.get() != null) break
                if (child.ref.provider != provider.id || child.ref == parent || !seen.add(child.ref) ||
                    plan.staged?.contains(child.ref) == false) {
                    files.finish()
                    throw StorageException(StorageError.CONFLICT, "Folder contents changed during deletion",
                        detail = StorageFailureDetail.Delete.CHANGED)
                }
                val width = if (child.directory || child.link) 1 else control?.parallelism(child.ref) ?: 1
                files.submit(width, child.name, provider) {
                    if (failed.get() != null) return@submit
                    try {
                        if (report && relisted && request.overwriteSource) requireOverwrite(provider, child)
                        deleteTree(provider, child.ref, depth + 1, plan, child)
                        if (report) emit(OperationEvent.ItemFinished(request.id,
                            ItemOutcome(child.ref, status = ItemStatus.SUCCESS, message =
                                if (request.overwriteSource && !child.directory) "Overwrote and deleted ${child.name}" else "Deleted ${child.name}")))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        failed.compareAndSet(null, failure)
                        if (report) emit(OperationEvent.ItemFinished(request.id,
                            ItemOutcome(child.ref, status = ItemStatus.FAILED, message = failure.message,
                                error = classify(failure), errno = (failure as? StorageException)?.errno, detail = failure.storageFailureDetail)))
                    }
                }
            }
            files.finish()
            failed.get()?.let { throw it }
            Unit
        }

        private suspend fun removeEntry(provider: StorageProvider, entry: Entry, plan: DeletePlan) {
            val ref = entry.ref
            val reportChildren = plan.staged == null
            val prefix = entry.directory && Feature.PREFIX_FOLDERS in provider.features
            // Rebase a selected folder after our own mutations. Checked providers already
            // compare leaf metadata with the original entry immediately before deletion.
            val expectedAtRemoval = if (reportChildren && ref in expectedSources &&
                entry.directory && !entry.link && !prefix) ExpectedOperationSource(provider.deletionEntry(ref)) else null
            if (reportChildren) {
                emit(OperationEvent.Journal(request.id, JournalPhase.DELETING_SOURCE,
                    ref, destination = request.destination, message = "Deleting ${entry.name}"))
                progressRemoval(entry, plan = plan)
                currentCoroutineContext().ensureActive()
            }
            registry.protectVaultBacking(ref, includesChildren = entry.directory)
            val overwrite = reportChildren && request.overwriteSource && !entry.directory
            if (!prefix && (provider !is CheckedDeletion || overwrite || expectedAtRemoval != null)) {
                val current = provider.deletionEntry(ref)
                entry.requireSameForDeletion(current)
                expectedAtRemoval?.requireDeleteMatch(current)
            }
            ensureOperationActive()
            when {
                overwrite -> {
                    val eraser = provider as? OverwriteDeletion ?: throw StorageException(StorageError.UNSUPPORTED,
                        "This storage cannot overwrite files before deleting them")
                    eraser.overwriteAndDelete(entry, null)
                }
                provider is CheckedDeletion && !reportChildren -> provider.deleteStaged(entry)
                provider is CheckedDeletion -> provider.deleteChecked(entry)
                else -> provider.delete(ref)
            }
            val batch = itemProgress.batch
            batch.lock.withLock {
                val counts = plan.removed()
                if (reportChildren) batch.publish(OperationEvent.SourceChanged(request.id, ref, counts = counts))
                else if (currentCoroutineContext()[OperationControl] != null) batch.publish(OperationEvent.Progress(
                    request.id, itemProgress.source, "", itemProgress.copied, itemProgress.size, batch.completed,
                    batch.total, ProgressPhase.CLEANING_UP, phaseBytes = 0, phaseTotal = null, counts = counts))
            }
        }

        suspend fun rename(ref: NodeRef): ItemOutcome {
            val provider = registry.provider(ref)
            val item = selectedSource(provider, ref)
            requireCapability(item, Capability.RENAME)
            val name = request.name ?: throw IllegalArgumentException("A new name is required")
            suspend fun renameTo(value: String): Entry = removing {
                if (item.directory) provider.rename(ref, value)
                else transferFile(ref, null) { provider.rename(ref, value) }
            }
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
                    // Replace through the staged move path; never delete the existing target first.
                    return Session(request.copy(type = OperationType.MOVE), source, itemProgress, emit,
                        afterFlush = afterFlush, expectedSources = expectedSources)
                        .let { replacement ->
                            try { replacement.transfer(ref).copy(message = "Renamed ${item.name} to $name") }
                            finally {
                                staged = replacement.staged
                                stageState = replacement.stageState
                                if (staged != null) manifest += replacement.manifest
                                published = replacement.published
                                retainedByCommit += replacement.retainedByCommit
                                nestedArtifacts += replacement.nestedArtifacts
                            }
                        }
                }
                progress(item.name, ProgressPhase.RENAMING)
                journal(JournalPhase.COMMITTING, ref, "Renaming ${item.name} to $resolved")
                recheckSelectedSource(provider, ref)
                ensureOperationActive()
                val renamed = renameTo(resolved)
                published = renamed.ref
                journal(JournalPhase.PUBLISHED, renamed.ref, "Renamed to $resolved")
                emit(OperationEvent.SourceChanged(request.id, ref, renamed.ref, subtree = item.directory && !item.link))
                return ItemOutcome(ref, renamed.ref, ItemStatus.SUCCESS, "Renamed ${item.name} to $resolved")
            }
            progress(item.name, ProgressPhase.RENAMING)
            journal(JournalPhase.COMMITTING, ref, "Renaming ${item.name} to $name")
            recheckSelectedSource(provider, ref)
            ensureOperationActive()
            val renamed = renameTo(name)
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
            ensureOperationActive()
            val created = provider.create(parent, resolved, true)
            published = created.ref
            journal(JournalPhase.PUBLISHED, created.ref, "Created folder $resolved")
            return ItemOutcome(null, created.ref, ItemStatus.SUCCESS, "Created folder $resolved")
        }

        // Acquire all endpoints in one step. Release them before source removal or
        // failed-stage cleanup, which may themselves need a permit for each file.
        private suspend fun streamArchive(block: suspend () -> Unit) {
            val control = currentCoroutineContext()[OperationControl]
            if (control == null) block()
            else control.transfer(request.sources + requireNotNull(request.destination), block)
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
            val onSource: ((Entry, Long, ByteArray?) -> Unit)? = if (!request.deleteAfterArchive) null else { entry, bytes, digest ->
                val expected = archivedSnapshots[entry.ref]
                if (expected == null || expected.entry.name != entry.name || !ExpectedOperationSource(expected.entry).matches(entry) ||
                    !archivedSources.add(entry.ref)) {
                    throw StorageException(StorageError.IO, "${entry.name} changed while archiving; source retained")
                }
                if (!entry.directory) expected.hash = Hash(bytes, requireNotNull(digest))
            }
            for (ref in request.sources) if (ref in expectedSources) recheckSelectedSource(registry.provider(ref), ref)
            streamArchive {
                archives.create(request.sources, parent, name, spec.options(password), verify = verify,
                    onSource = onSource, onPublishedCheck = onPublishedCheck, onStage = ::archiveStage, onDiscard = ::discardArchiveStage,
                    checkSource = if (expectedSources.isEmpty()) null else ::checkArchiveSource)
                    .collect { step -> archive(step) }
            }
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
            val onStagedSource: ((Long, ByteArray) -> Unit)? = if (!request.deleteAfterArchive) null else { bytes, digest ->
                manifest.single().hash = Hash(bytes, digest)
            }
            try {
                streamArchive {
                    archives.extract(ref, existing?.ref ?: parent, into.takeIf { existing == null }, password,
                        verify = verify, onPublishedCheck = onPublishedCheck, onStagedSource = onStagedSource,
                        keepBoth = keepBoth, onStage = ::archiveStage, onDiscard = ::discardArchiveStage, overwriteStage = request.overwriteSource,
                        checkSource = if (expectedSources.isEmpty()) null else ::checkArchiveSource,
                        checkZipFolders = into == null && !keepBoth && !mergesDirectories(),
                        onRetained = { retained, message ->
                            retainedByCommit += retained
                            journal(JournalPhase.RETAINED_ARTIFACT, retained, message)
                        }).collect { step -> archive(step) }
                }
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
                // Capture the deletion guard as the archiver consumes the file.
                manifest += Snapshot(entry, null, null)
            }
        }

        private fun removeArchiveSources() {
            if (!request.deleteAfterArchive) return
            // Even ordinary destinations may have pending writes through another provider.
            afterFlush += { removing { deleteMovedTree() } }
        }

        private suspend fun archiveStage(name: String, ref: NodeRef?) {
            archiveStaging = ref
            journal(JournalPhase.STAGING, ref, "Archive staging $name", stagingName = name)
        }

        private fun discardArchiveStage(entry: Entry, expected: ExpectedOperationSource?) {
            archiveStaging = null
            staged = entry
            stageState = expected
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
                archiveStaging = null
                published = step.produced ?: published
                if (verify) journal(JournalPhase.VERIFIED, published, "Archive output checked with SHA-256")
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
            val retained = nestedArtifacts + retainedByCommit + listOfNotNull(archiveStaging)
            val stage = staged ?: return retained
            val artifact = stage.ref
            return try {
                journal(JournalPhase.CLEANUP, artifact,
                    inPlaceName?.let { "Removing the incomplete $it" } ?: "Removing incomplete staging data")
                val control = currentCoroutineContext()[OperationControl]
                val remove: suspend () -> Unit = {
                    // A path-keyed provider may reuse a reference after a replacement.
                    // Compare against our completed writes, not just the cleanup listing.
                    val owned = mutableMapOf(artifact to stageState)
                    for (snapshot in manifest) snapshot.stagedFile?.let { owned[it] = snapshot.saved }
                    val plan = DeletePlan(folder = true, staged = owned)
                    if (control != null) progress("", ProgressPhase.CLEANING_UP, counts = plan.counts, force = true)
                    val provider = registry.provider(artifact)
                    suspend fun purge() {
                        val actual = provider.deletionEntry(artifact)
                        // Stable references can survive a rename even when the commit reply was lost.
                        if (actual.name != stage.name || actual.directory != stage.directory || actual.link) {
                            throw StorageException(StorageError.CONFLICT, "The staging item changed")
                        }
                        deleteTree(provider, artifact, 0, plan, actual)
                    }
                    val tagged = taggedStage
                    if (tagged != null) (provider as TaggedTreeImport).deleteTreesChecked(listOf(tagged.root), tagged.generation)
                    else if (provider is CheckedDeletion) provider.withDeletionScope { purge() } else purge()
                }
                if (control == null) remove()
                else if (!control.cleanup(remove)) {
                    journal(JournalPhase.RETAINED_ARTIFACT, artifact, "Cleanup stopped. Temporary data retained.")
                    return retained + artifact
                }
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
            completed: Int? = null, total: Int = itemProgress.batch.total, force: Boolean = false,
            counts: OperationCounts? = null, copied: Long = 0L, plan: DeletePlan? = null) {
            val batch = itemProgress.batch
            batch.lock.withLock {
                itemProgress.copied += copied
                val now = System.nanoTime()
                val last = batch.lastAt[phase.ordinal]
                if (!force && plan?.counts?.completed != 0 && last != 0L && now - last < 100_000_000L) return
                batch.lastAt[phase.ordinal] = now
                val files = if (phase == ProgressPhase.COPYING || phase == ProgressPhase.VERIFYING) itemProgress.files else null
                batch.publish(OperationEvent.Progress(request.id, itemProgress.source, name, itemProgress.copied,
                    itemProgress.size, completed ?: batch.completed.coerceAtMost(batch.total - 1), total, phase,
                    bytes, size, plan?.counts ?: counts ?: files, activeFiles = batch.active.get().coerceAtLeast(1)))
            }
        }

        private suspend fun hash(provider: StorageProvider, ref: NodeRef, name: String? = null, size: Long? = null,
            limit: Long = Long.MAX_VALUE, phase: ProgressPhase = ProgressPhase.CHECKING_ORIGINAL,
            counts: OperationCounts? = null): Hash {
            val digest = MessageDigest.getInstance("SHA-256")
            var count = 0L
            if (name != null) progress(name, phase, count, size, force = true, counts = counts)
            provider.openRead(ref).use { input ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    ensureOperationActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    if (read > limit - count) throw StorageException(StorageError.CONFLICT, "The file grew while being checked")
                    digest.update(buffer, 0, read)
                    count += read
                    if (name != null && (size == null || count < size)) progress(name, phase, count, size, counts = counts)
                }
            }
            return Hash(count, digest.digest())
        }

        private suspend fun resolveName(provider: StorageProvider, parent: NodeRef, name: String, existing: Entry?, directory: Boolean): String? {
            if (existing == null) return name
            if (request.conflictPolicy == ConflictPolicy.ASK &&
                (request.taggedImport || directory && (!existing.directory || existing.link))) {
                throw NameConflictException("The name $name is in use. Choose keep both, rename or skip.", directory, name, canMerge = false)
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
                    val importer = if (request.taggedImport) provider as? TaggedTreeImport else null
                    var number = 1
                    var candidate: String
                    do {
                        currentCoroutineContext().ensureActive()
                        val addition = " ($number)$suffix"
                        candidate = importer?.taggedImportName(stem, addition)
                            ?: (stem.take((255 - addition.length).coerceAtLeast(1)) + addition)
                        number++
                    } while (names.any { provider.namesEqual(it, candidate) })
                    if (importer == null) validateName(candidate)
                    candidate
                }
            }
        }
    }

    private class Hash(val size: Long, val digest: ByteArray)
    private data class Snapshot(var entry: Entry, var hash: Hash?, val children: MutableList<NodeRef>?,
        val sourceParent: NodeRef? = null, var bytes: Long? = hash?.size, var stagedFile: NodeRef? = null,
        var saved: ExpectedOperationSource? = null)
    /** A name collision, which a retry with another [ConflictPolicy] can resolve; other CONFLICT errors cannot. */
    private class NameConflictException(message: String, val directory: Boolean, val name: String?,
        val canMerge: Boolean = true) : Exception(message)

    private fun ExpectedOperationSource.requireMatch(entry: Entry) {
        if (!matches(entry)) throw StorageException(StorageError.CONFLICT, "The selected item changed. Refresh and select it again.")
    }

    private fun ExpectedOperationSource.requireDeleteMatch(entry: Entry) {
        if (!matches(entry)) throw StorageException(StorageError.CONFLICT, "The item changed before deletion",
            detail = StorageFailureDetail.Delete.CHANGED)
    }

    private fun requireExpectedReplacement(entry: Entry?, expected: ExpectedReplacement): Entry {
        if (entry == null || !expected.matches(entry)) failChangedReplacement()
        return entry
    }

    private fun failChangedReplacement(): Nothing = throw StorageException(StorageError.CONFLICT,
        "The original file changed while it was open. Save a copy or reopen it.")

    private fun failChangedComparisonTarget(): Nothing =
        throw StorageException(StorageError.CONFLICT, "The destination changed. Compare the folders again.")

    private suspend fun requireDeletableTree(provider: StorageProvider, entry: Entry, seen: MutableSet<NodeRef>,
        depth: Int = 0, overwrite: Boolean = false, plan: DeletePlan? = null, onBatch: suspend (Int) -> Unit) {
        currentCoroutineContext().ensureActive()
        if (depth > 256 || !seen.add(entry.ref)) throw StorageException(StorageError.UNSUPPORTED, "Cyclic or excessively deep folder tree")
        if (plan != null) registry.protectVaultBacking(entry.ref, includesChildren = entry.directory)
        requireCapability(entry, Capability.DELETE)
        if (overwrite) requireOverwrite(provider, entry)
        if (entry.directory && !entry.link) {
            requireCapability(entry, Capability.LIST)
            var saved = plan?.let { mutableListOf<Entry>() }
            var count = 0
            val listing = if (plan != null) provider.deletionList(entry) else provider.list(entry.ref, complete = true)
            listing.collect { children ->
                count += children.size
                if (children.isNotEmpty()) onBatch(children.size)
                if (saved != null && plan != null && !plan.reserve(children.size)) saved = null
                saved?.addAll(children)
                for (child in children) requireDeletableTree(provider, child, seen, depth + 1, overwrite, plan, onBatch)
            }
            plan?.remember(entry.ref, saved, count)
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

internal fun Entry.requireWrittenSize(bytes: Long) {
    if (directory || link || size != null && size != bytes) {
        throw StorageException(StorageError.IO, "File has an unexpected size or type")
    }
}

/** A provider with no length metadata must still prove a destructive write was complete. */
internal suspend fun Entry.checkSavedLength(provider: StorageProvider, bytes: Long, destructive: Boolean) {
    requireWrittenSize(bytes)
    if (size != null || !destructive) return
    var remaining = bytes
    provider.openRead(ref).use { input ->
        val buffer = ByteArray(128 * 1024)
        while (remaining >= 0) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) throw StorageException(StorageError.IO, "Could not determine saved file size")
            remaining -= count
        }
    }
    if (remaining != 0L) throw StorageException(StorageError.IO, "Saved file has an unexpected size")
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
