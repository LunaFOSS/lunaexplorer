package com.lunaexplorer.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

@Serializable
data class ProcedureLocation(
    @SerialName("ref") internal val anchor: NodeRef?,
    val children: List<String> = emptyList(),
    internal val boundFolder: Boolean = false,
) {
    val isCurrentFolder: Boolean get() = anchor == null
    val ref: NodeRef get() = requireNotNull(anchor) { "Choose a folder for this procedure" }

    companion object {
        fun currentFolder(children: List<String> = emptyList()) = ProcedureLocation(null, children)
    }
}

val List<ProcedureStep>.requiresCurrentFolder: Boolean get() = any { step ->
    step.destination?.isCurrentFolder == true || step.sources.any { it.location.isCurrentFolder }
}

fun List<ProcedureStep>.inFolder(folder: NodeRef): List<ProcedureStep> {
    require(!folder.isVaultEntry) { "Stored procedures cannot use vault folders" }
    validateProcedureSteps(this)
    fun ProcedureLocation.bind() = if (isCurrentFolder) copy(anchor = folder, boundFolder = true) else this
    return map { step ->
        step.copy(sources = step.sources.map { it.copy(location = it.location.bind()) }, destination = step.destination?.bind())
    }
}

private val procedurePlaceholder = Regex("\\{\\{(date|time|datetime)\\}\\}|\\{(date|time|datetime)\\}")

fun containsProcedurePlaceholder(value: String): Boolean = procedurePlaceholder.containsMatchIn(value)

fun escapeProcedurePlaceholders(value: String): String = procedurePlaceholder.replace(value) { "{${it.value}}" }

class ProcedureNames(time: LocalDateTime = LocalDateTime.now()) {
    internal val timeMillis = time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val values = mapOf(
        "date" to time.format(DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)),
        "time" to time.format(DateTimeFormatter.ofPattern("HH-mm-ss", Locale.ROOT)),
        "datetime" to time.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss", Locale.ROOT)),
    )

    fun expand(value: String): String = procedurePlaceholder.replace(value) { match ->
        match.groups[1]?.let { "{${it.value}}" } ?: values.getValue(match.groupValues[2])
    }
}

enum class ProcedureControl { STOP }
enum class ProcedureConditionTest { SUCCEEDED, FAILED, SKIPPED, HAS_OUTPUT, NO_OUTPUT }
enum class ProcedureConditionMatch { ALL, ANY }
enum class ProcedureFailurePolicy { STOP, CONTINUE }
enum class ProcedureStepStatus { SUCCEEDED, FAILED, SKIPPED }
enum class ProcedureTagChange(val label: String) { ADD("Add tag"), REMOVE("Remove tag") }
enum class ProcedureTagTarget { ORIGINALS, COPIES }

@Serializable
data class ProcedureTagAction(
    val change: ProcedureTagChange,
    val tag: String,
    val copyStepId: String? = null,
    val target: ProcedureTagTarget = ProcedureTagTarget.ORIGINALS,
)

interface ProcedureTags {
    suspend fun tagged(tag: String): Set<NodeRef>
    suspend fun snapshot(): Map<NodeRef, FileAnnotation> = error("File annotations are unavailable")
    suspend fun change(refs: List<NodeRef>, tag: String, add: Boolean)
}

internal data class ProcedureCopyReference(
    val ref: NodeRef,
    val expected: ExpectedOperationSource?,
    val ancestors: Set<NodeRef>,
    val step: Int,
)

internal fun changedProcedureCopy(): Nothing =
    throw StorageException(StorageError.CONFLICT, "A copied item changed before its tags could be updated")

@Serializable
data class ProcedureCondition(val stepId: String, val test: ProcedureConditionTest)

data class ProcedureStepResult(
    val stepId: String,
    val status: ProcedureStepStatus,
    val outputCount: Int = 0,
)

enum class ProcedureDepth(val label: String) {
    TOP_LEVEL("Top level only"), ALL_LEVELS("All levels"), SUBFOLDERS_ONLY("Subfolders only");

    val recursive get() = this != TOP_LEVEL

    internal fun includes(topLevel: Boolean) = when (this) {
        TOP_LEVEL -> topLevel
        ALL_LEVELS -> true
        SUBFOLDERS_ONLY -> !topLevel
    }
}

@Serializable
data class ProcedureSource(
    val location: ProcedureLocation,
    val pattern: String? = null,
    val recursive: Boolean = false,
    val kind: ProcedureEntryKind = ProcedureEntryKind.FILES,
    val tag: String? = null,
    val filters: ProcedureFilters = ProcedureFilters(),
    val subfoldersOnly: Boolean = false,
) {
    val matchDepth: ProcedureDepth get() = when {
        subfoldersOnly -> ProcedureDepth.SUBFOLDERS_ONLY
        recursive -> ProcedureDepth.ALL_LEVELS
        else -> ProcedureDepth.TOP_LEVEL
    }
}

@Serializable
data class ProcedureStep(
    val type: OperationType = OperationType.COPY,
    val sources: List<ProcedureSource> = emptyList(),
    val destination: ProcedureLocation? = null,
    val name: String? = null,
    val conflictPolicy: ConflictPolicy = ConflictPolicy.ASK,
    val archive: ArchiveSpec? = null,
    val keepVersions: Boolean = false,
    val id: String = UUID.randomUUID().toString(),
    val label: String = "",
    val control: ProcedureControl? = null,
    val createDestination: Boolean = false,
    val conditions: List<ProcedureCondition> = emptyList(),
    val conditionMatch: ProcedureConditionMatch = ProcedureConditionMatch.ALL,
    val onFailure: ProcedureFailurePolicy = ProcedureFailurePolicy.STOP,
    val ignoreMissingSources: Boolean = false,
    val tagAction: ProcedureTagAction? = null,
    val copyChanges: ProcedureCopyChanges? = null,
    val deleteEmptyFolders: Boolean = false,
    val folderDepth: ProcedureDepth = ProcedureDepth.ALL_LEVELS,
    val verify: Boolean? = null,
) {
    val isCopyAction get() = type == OperationType.COPY && control == null && tagAction == null

    internal fun withVerificationDefault(enabled: Boolean?) =
        if (verify == null && enabled != null) copy(verify = enabled) else this

    fun validate() {
        require(id.isNotEmpty()) { "A step ID is required" }
        require(folderDepth == ProcedureDepth.ALL_LEVELS || deleteEmptyFolders || copyChanges != null) {
            "Set the scope on each matching source"
        }
        require(destination?.anchor?.isVaultEntry != true && sources.none { it.location.anchor?.isVaultEntry == true }) {
            "Vault locations belong to an unlocked session and cannot be saved in a procedure"
        }
        sources.forEach { source ->
            require(source.pattern == null || source.pattern.isNotEmpty()) { "A pattern is required" }
            require(source.tag == null || source.tag.isNotBlank()) { "Enter a tag" }
            require(source.location.children.all(::validProcedureChild)) { "Invalid child name" }
            require(source.pattern != null || source.filters.rules.isEmpty()) { "Custom filters require Match names" }
            require(!source.subfoldersOnly || source.pattern != null && source.recursive) {
                "Subfolders only requires a recursive match"
            }
            source.filters.validate()
            if (!deleteEmptyFolders && source.pattern == null && source.location.children.isEmpty() &&
                (source.location.isCurrentFolder || source.location.boundFolder)) {
                require(type != OperationType.DELETE && type != OperationType.MOVE && type != OperationType.RENAME &&
                    type != OperationType.EXTRACT_ARCHIVE) {
                    "Choose a child path or match items inside the current folder"
                }
            }
        }
        require(destination?.children?.all(::validProcedureChild) != false) { "Invalid child name" }
        if (deleteEmptyFolders) {
            val source = sources.singleOrNull()
            require(source != null && source.pattern == null && source.tag == null) { "Choose one folder" }
            require(type == OperationType.DELETE && control == null && destination == null && name == null && archive == null &&
                !createDestination && !keepVersions && tagAction == null && copyChanges == null &&
                conflictPolicy == ConflictPolicy.ASK) { "Delete empty folders only accepts a source folder" }
            return
        }
        if (control == ProcedureControl.STOP) {
            require(sources.isEmpty() && destination == null && name == null && archive == null &&
                !createDestination && !keepVersions && !ignoreMissingSources && tagAction == null && copyChanges == null) {
                "Stop does not accept file options"
            }
            return
        }
        if (copyChanges != null) {
            val source = sources.singleOrNull()
            require(source != null && source.pattern == null && source.tag == null && !source.recursive && destination != null) {
                "Choose a source folder and a destination folder"
            }
            require(type == OperationType.COPY && tagAction == null && name == null && archive == null &&
                !createDestination && !keepVersions && !ignoreMissingSources && conflictPolicy == ConflictPolicy.ASK) {
                "Copy changes compares two existing folders"
            }
            copyChanges.validate()
            return
        }
        if (tagAction != null) {
            require(tagAction.tag.isNotBlank()) { "Enter a tag" }
            require(type == OperationType.COPY && destination == null && name == null && archive == null &&
                !createDestination && !keepVersions) { "Tag actions do not accept file operation options" }
            if (tagAction.copyStepId == null) {
                require(sources.isNotEmpty()) { "Select at least one source" }
            } else {
                require(sources.isEmpty() && !ignoreMissingSources) { "Select either sources or a Copy step" }
            }
            return
        }
        require(type != OperationType.PROCEDURE) { "Procedures cannot contain procedures" }
        require(!createDestination || type in setOf(OperationType.COPY, OperationType.MOVE,
            OperationType.CREATE_FOLDER, OperationType.CREATE_ARCHIVE, OperationType.EXTRACT_ARCHIVE)) {
            "This action does not use a destination folder"
        }
        if (type == OperationType.CREATE_FOLDER) {
            require(sources.isEmpty()) { "Create folder does not accept sources" }
        } else {
            require(sources.isNotEmpty()) { "Select at least one source" }
        }
        if (type in setOf(OperationType.COPY, OperationType.MOVE, OperationType.CREATE_FOLDER,
                OperationType.CREATE_ARCHIVE, OperationType.EXTRACT_ARCHIVE)) {
            requireNotNull(destination) { "A destination folder is required" }
        }
        if (type in setOf(OperationType.RENAME, OperationType.CREATE_FOLDER, OperationType.CREATE_ARCHIVE)) {
            requireNotNull(name) { "A name is required" }
        }
        name?.let(::validateName)
        if (type == OperationType.RENAME || type == OperationType.EXTRACT_ARCHIVE) {
            require(sources.size == 1) { "Select exactly one source" }
        }
        require(archive?.needsPassword != true && (archive == null || archive.encryption == ZipEncryption.NONE)) {
            "Stored procedures cannot use archive passwords"
        }
        if (type == OperationType.CREATE_ARCHIVE) {
            requireNotNull(archive) { "Archive options are required" }
            require(archive.format.creatable) { "This archive format cannot be created" }
        }
    }
}

private fun validProcedureChild(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name

internal fun validateProcedureRun(steps: List<ProcedureStep>) {
    require(!steps.requiresCurrentFolder) { "Choose a folder for this procedure" }
    validateProcedureSteps(steps)
}

fun validateProcedureSteps(steps: List<ProcedureStep>) {
    require(steps.isNotEmpty()) { "Add an action" }
    val previous = mutableMapOf<String, ProcedureStep>()
    for (step in steps) {
        step.validate()
        require(step.id !in previous) { "Step IDs must be unique" }
        require(step.conditions.all { it.stepId in previous }) { "Conditions must refer to an earlier step" }
        step.tagAction?.copyStepId?.let {
            require(previous[it]?.isCopyAction == true) { "Choose an earlier Copy step" }
        }
        previous[step.id] = step
    }
}

fun ProcedureStep.conditionsMet(results: List<ProcedureStepResult>): Boolean {
    if (conditions.isEmpty()) return true
    val byId = results.associateBy { it.stepId }
    fun matches(condition: ProcedureCondition): Boolean {
        val result = byId[condition.stepId] ?: return false
        return when (condition.test) {
            ProcedureConditionTest.SUCCEEDED -> result.status == ProcedureStepStatus.SUCCEEDED
            ProcedureConditionTest.FAILED -> result.status == ProcedureStepStatus.FAILED
            ProcedureConditionTest.SKIPPED -> result.status == ProcedureStepStatus.SKIPPED
            ProcedureConditionTest.HAS_OUTPUT -> result.status != ProcedureStepStatus.SKIPPED && result.outputCount > 0
            ProcedureConditionTest.NO_OUTPUT -> result.status != ProcedureStepStatus.SKIPPED && result.outputCount == 0
        }
    }
    return when (conditionMatch) {
        ProcedureConditionMatch.ALL -> conditions.all(::matches)
        ProcedureConditionMatch.ANY -> conditions.any(::matches)
    }
}

class ProcedurePlanner(
    private val registry: ProviderRegistry,
    private val tags: ProcedureTags? = null,
    private val copyHistory: CopyChangesHistory? = null,
) {
    private val copyChanges = CopyChangesPlanner(registry, copyHistory)

    suspend fun plan(
        step: ProcedureStep,
        names: ProcedureNames = ProcedureNames(),
        createFolder: (suspend (OperationRequest) -> OperationResult)? = null,
    ): List<OperationRequest> {
        currentCoroutineContext().ensureActive()
        step.validate()
        if (step.control == ProcedureControl.STOP || step.tagAction != null) return emptyList()
        if (step.deleteEmptyFolders) {
            val location = step.sources.single().location.expand(names)
            val root = sourceLocation(location, step.ignoreMissingSources, null) ?: return emptyList()
            val folders = emptyFolders(root, step.folderDepth, null)
            if (folders.isEmpty()) return emptyList()
            return listOf(OperationRequest(type = OperationType.DELETE, sources = folders.map { it.entry.ref },
                emptyFolderRoot = root.entry.ref, emptyFolderDepth = step.folderDepth))
        }
        if (step.copyChanges != null) {
            val scope = copyChangesScope(step, names, "")
            val backup = planCopyChanges(step, scope)
            backup.conflicts.firstOrNull()?.let { throw StorageException(StorageError.CONFLICT, it.message.orEmpty()) }
            return listOfNotNull(backup.request)
        }
        val sources = selectSources(step, names).map { it.entry.ref }
        if (step.type != OperationType.CREATE_FOLDER && sources.isEmpty()) return emptyList()
        val destination = step.destination?.let { location ->
            resolveDestination(location.expand(names), step.createDestination, createFolder).ref
        } ?: if (step.type == OperationType.RENAME) {
            registry.provider(sources.single()).parentOf(sources.single())
        } else null
        return listOf(OperationRequest(
            type = step.type,
            sources = sources,
            destination = destination,
            name = step.name?.let(names::expand),
            conflictPolicy = step.conflictPolicy,
            archive = step.archive,
            keepVersions = step.keepVersions,
            verify = step.verify,
        ))
    }

    internal suspend fun copyChangesScope(step: ProcedureStep, names: ProcedureNames, procedureId: String): CopyChangesScope {
        suspend fun folder(place: ProcedureLocation): NodeRef {
            val found = inspectProcedureLocation(registry, place.expand(names))
            found.missing.firstOrNull()?.let { throw StorageException(StorageError.NOT_FOUND, "Item not found: $it") }
            require(!found.throughLink && found.entry.directory) { "Choose a folder without links" }
            return found.entry.ref
        }
        return CopyChangesScope(procedureId, step.id, folder(step.sources.single().location),
            folder(checkNotNull(step.destination)))
    }

    internal suspend fun planCopyChanges(step: ProcedureStep, scope: CopyChangesScope, previewOnly: Boolean = false) =
        copyChanges.plan(step, scope, previewOnly)

    internal suspend fun rememberCopies(scope: CopyChangesScope, records: List<ComparedCopy>) {
        if (records.isNotEmpty()) copyHistory?.rememberCopies(scope, records)
    }

    internal suspend fun selectSources(
        step: ProcedureStep,
        names: ProcedureNames,
        onLocation: ((ProcedureLocation) -> Unit)? = null,
    ): List<ProcedureMatch> {
        if (step.deleteEmptyFolders) {
            val location = step.sources.single().location.expand(names)
            val root = sourceLocation(location, step.ignoreMissingSources, onLocation) ?: return emptyList()
            return emptyFolders(root, step.folderDepth, location.children)
        }
        val selected = linkedMapOf<NodeRef, ProcedureMatch>()
        val tagMatches = mutableMapOf<String, Set<NodeRef>>()
        val annotations = if (step.sources.any { it.filters.needsAnnotations }) tagStore().snapshot() else emptyMap()
        val target = step.destination
        val exclude = if (target != null && (step.type == OperationType.MOVE || step.type == OperationType.COPY) &&
            step.sources.any { it.pattern != null && (it.location.boundFolder || target.boundFolder) }) {
            val found = inspectProcedureLocation(registry, target.expand(names))
            found.entry.ref.takeIf { found.missing.isEmpty() }
        } else null
        for (source in step.sources) {
            currentCoroutineContext().ensureActive()
            val expanded = source.copy(location = source.location.expand(names), pattern = source.pattern?.let(names::expand))
            val tagged = source.tag?.let { tag -> tagMatches.getOrPut(tag) { tagStore().tagged(tag) } }
            for (match in select(expanded, step.ignoreMissingSources, tagged, step.tagAction != null, onLocation,
                exclude, names, annotations)) {
                selected[match.entry.ref] = match
            }
        }
        if (selected.isNotEmpty() && (step.type == OperationType.RENAME || step.type == OperationType.EXTRACT_ARCHIVE)) {
            require(selected.size == 1) { "Select exactly one item" }
        }
        return if (step.tagAction == null && step.type in setOf(OperationType.COPY, OperationType.MOVE,
                OperationType.DELETE, OperationType.CREATE_ARCHIVE)) {
            withoutDescendants(selected.values.toList())
        } else selected.values.toList()
    }

    internal suspend fun copyReferences(items: List<ItemOutcome>, target: ProcedureTagTarget, step: Int): List<ProcedureCopyReference> {
        val refs = items.mapNotNull { if (target == ProcedureTagTarget.ORIGINALS) it.source else it.destination }.distinct()
        val parents = mutableMapOf<NodeRef, NodeRef?>()
        return refs.map { ref ->
            currentCoroutineContext().ensureActive()
            try {
                val provider = registry.provider(ref)
                val expected = ExpectedOperationSource(provider.stat(ref))
                val ancestors = mutableSetOf<NodeRef>()
                var child = ref
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val parent = if (child in parents) parents[child] else provider.parentOf(child).also { parents[child] = it }
                    if (parent == null || !ancestors.add(parent)) break
                    child = parent
                }
                ProcedureCopyReference(ref, expected, ancestors, step)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                ProcedureCopyReference(ref, null, emptySet(), step)
            }
        }
    }

    internal suspend fun changeTag(step: ProcedureStep, names: ProcedureNames, copies: List<ProcedureCopyReference>): List<ItemOutcome> {
        val action = checkNotNull(step.tagAction)
        val refs = if (action.copyStepId == null) {
            selectSources(step, names).map { it.entry.ref }
        } else {
            copies.map { copy ->
                currentCoroutineContext().ensureActive()
                val expected = copy.expected ?: changedProcedureCopy()
                val current = registry.provider(copy.ref).stat(copy.ref)
                if (!expected.matches(current)) changedProcedureCopy()
                current.ref
            }.distinct()
        }
        if (refs.isEmpty()) return emptyList()
        tagStore().change(refs, action.tag, action.change == ProcedureTagChange.ADD)
        return refs.map { ItemOutcome(it, status = ItemStatus.SUCCESS, message = action.change.label) }
    }

    private fun tagStore(): ProcedureTags = checkNotNull(tags) { "File tags are unavailable" }

    private suspend fun resolveDestination(
        location: ProcedureLocation,
        create: Boolean,
        createFolder: (suspend (OperationRequest) -> OperationResult)?,
    ): Entry {
        val found = inspectProcedureLocation(registry, location)
        var entry = found.entry
        var throughLink = found.throughLink
        requireFolder(entry)
        for ((index, name) in found.missing.withIndex()) {
            currentCoroutineContext().ensureActive()
            val provider = registry.provider(entry.ref)
            var child = if (index == 0) null else provider.child(entry.ref, name)
            if (child == null) {
                if (!create) throw StorageException(StorageError.NOT_FOUND, "Item not found: $name")
                if (throughLink) throw StorageException(StorageError.UNSUPPORTED, "Cannot create folders through a folder link")
                val prepare = requireNotNull(createFolder) { "Creating a destination requires the operation queue" }
                val result = prepare(OperationRequest(type = OperationType.CREATE_FOLDER,
                    destination = entry.ref, name = name, conflictPolicy = ConflictPolicy.MERGE))
                currentCoroutineContext().ensureActive()
                if (!result.successful) {
                    val failure = result.outcomes.firstOrNull { it.status != ItemStatus.SUCCESS }
                    throw StorageException(failure?.error ?: StorageError.IO,
                        failure?.message ?: "Could not create destination folder")
                }
                child = provider.child(entry.ref, name)
                    ?: throw StorageException(StorageError.NOT_FOUND, "Created folder not found: $name")
            }
            requireFolder(child)
            if (location.boundFolder) require(!child.link) { "Cannot follow links from the current folder" }
            entry = child
            throughLink = throughLink || entry.link
        }
        return entry
    }

    private suspend fun sourceLocation(
        source: ProcedureLocation,
        ignoreMissing: Boolean,
        onLocation: ((ProcedureLocation) -> Unit)?,
    ): ProcedureLocationLookup? {
        var location = source
        return try {
            val found = inspectProcedureLocation(registry, location)
            location = found.location
            found.missing.firstOrNull()?.let { throw StorageException(StorageError.NOT_FOUND, "Item not found: $it") }
            found
        } catch (failure: StorageException) {
            currentCoroutineContext().ensureActive()
            if (ignoreMissing && failure.reason == StorageError.NOT_FOUND) return null
            throw failure
        } finally {
            onLocation?.invoke(location)
        }
    }

    private suspend fun emptyFolders(
        root: ProcedureLocationLookup,
        depth: ProcedureDepth,
        previewPath: List<String>?,
    ): List<ProcedureMatch> {
        val provider = registry.provider(root.entry.ref)
        requireFolder(root.entry)
        if (root.throughLink || provider.namesEqual(root.entry.name, RecycleBin.FOLDER) ||
            Feature.PREFIX_FOLDERS in provider.features) {
            throw StorageException(StorageError.UNSUPPORTED, "Cannot clean up this folder")
        }
        class Folder(val entry: Entry, val parent: Folder?) {
            var retained = false
        }
        val folders = mutableListOf(Folder(root.entry, null))
        val visited = mutableSetOf(root.entry.ref)
        var index = 0
        while (index < folders.size) {
            currentCoroutineContext().ensureActive()
            val folder = folders[index++]
            if (!depth.recursive && folder.parent != null) {
                folder.retained = provider.list(folder.entry.ref, complete = true).firstOrNull { it.isNotEmpty() } != null
                continue
            }
            provider.list(folder.entry.ref, complete = true).collect { batch ->
                for (child in batch) {
                    currentCoroutineContext().ensureActive()
                    if (!child.directory || child.link || provider.namesEqual(child.name, RecycleBin.FOLDER)) {
                        folder.retained = true
                    } else {
                        if (!visited.add(child.ref)) throw StorageException(StorageError.IO, "Folder cycle detected")
                        folders += Folder(child, folder)
                    }
                }
            }
        }
        // A parent becomes empty only if every child folder will be removed first.
        val selected = mutableListOf<ProcedureMatch>()
        for (folder in folders.asReversed()) {
            currentCoroutineContext().ensureActive()
            val parent = folder.parent ?: continue
            if (folder.retained || !depth.includes(topLevel = parent.parent == null)) parent.retained = true else {
                val path = if (previewPath == null) emptyList() else previewPath.ifEmpty { listOf(root.entry.name) } +
                    generateSequence(parent) { it.parent }.takeWhile { it.parent != null }.map { it.entry.name }.toList().asReversed()
                selected += ProcedureMatch(folder.entry, path)
            }
        }
        return selected
    }

    private suspend fun select(
        source: ProcedureSource,
        ignoreMissing: Boolean,
        tagged: Set<NodeRef>?,
        includeInsideMatches: Boolean,
        onLocation: ((ProcedureLocation) -> Unit)?,
        exclude: NodeRef?,
        names: ProcedureNames,
        annotations: Map<NodeRef, FileAnnotation>,
    ): List<ProcedureMatch> {
        val root = sourceLocation(source.location, ignoreMissing, onLocation)?.entry ?: return emptyList()
        val pattern = source.pattern
        if (pattern == null) {
            if (tagged != null && root.ref !in tagged) return emptyList()
            return listOf(ProcedureMatch(root, if (onLocation == null) emptyList() else source.location.children.dropLast(1)))
        }
        requireFolder(root)
        if (root.link) throw StorageException(StorageError.UNSUPPORTED, "Cannot match files through a folder link")
        if (tagged?.isEmpty() == true) return emptyList()
        val pending = ArrayDeque<Pair<NodeRef, List<String>>>()
        val visited = mutableSetOf<NodeRef>()
        val selected = mutableListOf<ProcedureMatch>()
        val match = source.filters.takeIf { it.rules.isNotEmpty() }?.matcher(names)
        val needsPath = source.filters.needsPath
        val depth = source.matchDepth
        val base = if (onLocation == null) emptyList() else source.location.children.ifEmpty { listOf(root.name) }
        pending.addLast(root.ref to emptyList())
        while (pending.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (folder, parents) = pending.removeFirst()
            if (!visited.add(folder)) throw StorageException(StorageError.IO, "Folder cycle detected")
            val provider = registry.provider(folder)
            val matchHere = folder != exclude && depth.includes(topLevel = folder == root.ref)
            provider.list(folder, complete = true).collect { batch ->
                for (entry in batch) {
                    currentCoroutineContext().ensureActive()
                    if (entry.ref == exclude) continue
                    if (source.location.boundFolder && entry.directory && provider.namesEqual(entry.name, RecycleBin.FOLDER)) continue
                    val selectedEntry = matchHere && source.kind.matches(entry) &&
                        matchesProcedurePattern(pattern, entry.name) && (tagged == null || entry.ref in tagged) &&
                        (match == null || match(entry, if (needsPath) (parents + entry.name).joinToString("/") else "", annotations[entry.ref]))
                    if (selectedEntry) {
                        selected += ProcedureMatch(entry, if (onLocation == null) emptyList() else base + parents)
                    }
                    if ((!selectedEntry || includeInsideMatches) && depth.recursive && entry.directory && !entry.link) {
                        pending.addLast(entry.ref to if (onLocation != null || needsPath) parents + entry.name else emptyList())
                    }
                }
            }
        }
        return selected
    }

    private suspend fun withoutDescendants(selected: List<ProcedureMatch>): List<ProcedureMatch> {
        val folders = selected.map { it.entry }.filter { it.directory && !it.link }
        return selected.filter { (entry) ->
            currentCoroutineContext().ensureActive()
            folders.none { folder ->
                entry.ref != folder.ref && entry.ref.provider == folder.ref.provider &&
                    registry.provider(entry.ref).isDescendant(entry.ref, folder.ref)
            }
        }
    }

    private fun requireFolder(entry: Entry) {
        if (!entry.directory) throw StorageException(StorageError.UNSUPPORTED, "Not a folder")
    }

}

internal fun matchesProcedurePattern(pattern: String, name: String, ignoreCase: Boolean = false): Boolean {
    var patternAt = 0
    var nameAt = 0
    var starAt = -1
    var starEnd = 0
    while (nameAt < name.length) {
        when {
            patternAt < pattern.length && pattern[patternAt] == '*' -> {
                starAt = patternAt++
                starEnd = nameAt
            }
            patternAt < pattern.length && (pattern[patternAt] == '?' || pattern[patternAt].equals(name[nameAt], ignoreCase)) -> {
                patternAt++
                nameAt++
            }
            starAt >= 0 -> {
                patternAt = starAt + 1
                nameAt = ++starEnd
            }
            else -> return false
        }
    }
    while (patternAt < pattern.length && pattern[patternAt] == '*') patternAt++
    return patternAt == pattern.length
}

data class ProcedureMatch(val entry: Entry, val parentNames: List<String>)

internal fun ProcedureLocation.expand(names: ProcedureNames): ProcedureLocation =
    copy(children = children.map(names::expand))

internal data class ProcedureLocationLookup(val entry: Entry, val missing: List<String>, val throughLink: Boolean) {
    val location get() = ProcedureLocation(entry.ref, missing)
}

internal suspend fun inspectProcedureLocation(registry: ProviderRegistry, location: ProcedureLocation): ProcedureLocationLookup {
    var entry = registry.provider(location.ref).stat(location.ref)
    if (location.boundFolder) require(entry.directory && !entry.link) { "Choose a folder without links" }
    var throughLink = entry.link
    for ((index, name) in location.children.withIndex()) {
        currentCoroutineContext().ensureActive()
        if (!entry.directory) throw StorageException(StorageError.UNSUPPORTED, "Not a folder")
        val child = registry.provider(entry.ref).child(entry.ref, name)
            ?: return ProcedureLocationLookup(entry, location.children.drop(index), throughLink)
        if (location.boundFolder) require(!child.link) { "Cannot follow links from the current folder" }
        entry = child
        throughLink = throughLink || entry.link
    }
    return ProcedureLocationLookup(entry, emptyList(), throughLink)
}
