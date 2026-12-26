package com.lunaexplorer.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.withContext

enum class FolderDifferenceKind { LEFT_ONLY, RIGHT_ONLY, CHANGED, MATCH, UNVERIFIED, BLOCKED }
enum class FolderCopyDirection { LEFT_TO_RIGHT, RIGHT_TO_LEFT }

data class FolderDifference(
    val path: List<String>,
    val kind: FolderDifferenceKind,
    val left: Entry?,
    val right: Entry?,
    val leftSha256: String? = null,
    val rightSha256: String? = null,
) {
    fun canCopy(direction: FolderCopyDirection): Boolean = when (kind) {
        FolderDifferenceKind.LEFT_ONLY -> direction == FolderCopyDirection.LEFT_TO_RIGHT
        FolderDifferenceKind.RIGHT_ONLY -> direction == FolderCopyDirection.RIGHT_TO_LEFT
        FolderDifferenceKind.CHANGED -> {
            val toRight = direction == FolderCopyDirection.LEFT_TO_RIGHT
            val target = if (toRight) right else left
            val sha256 = if (toRight) rightSha256 else leftSha256
            target != null && (sha256 != null || target.version != null || target.size != null && target.modified != null)
        }
        else -> false
    }
}

data class FolderComparisonResult(val left: Entry, val right: Entry, val rows: List<FolderDifference>) {
    fun canCopyTo(direction: FolderCopyDirection): Boolean =
        Capability.CREATE in (if (direction == FolderCopyDirection.LEFT_TO_RIGHT) right else left).capabilities

    fun copyRequest(direction: FolderCopyDirection, paths: Set<List<String>>, verify: Boolean? = null): OperationRequest {
        require(canCopyTo(direction)) { "The destination folder is read-only" }
        val toRight = direction == FolderCopyDirection.LEFT_TO_RIGHT
        val selected = rows.filter { it.path in paths }
        require(paths.isNotEmpty() && selected.size == paths.size && selected.all { it.canCopy(direction) }) {
            "Select files that can be copied in this direction"
        }
        val sources = selected.map { requireNotNull(if (toRight) it.left else it.right) }
        return OperationRequest(
            type = OperationType.COPY,
            sources = sources.map { it.ref },
            destination = if (toRight) right.ref else left.ref,
            verify = verify,
            expectedSources = sources.map(::ExpectedOperationSource),
            folderCopyTargets = selected.zip(sources) { row, source ->
                FolderCopyTarget(
                    source.ref,
                    row.path,
                    (if (toRight) row.right else row.left)?.let(::ExpectedOperationSource),
                    if (toRight) row.leftSha256 else row.rightSha256,
                    if (toRight) row.rightSha256 else row.leftSha256,
                )
            },
        )
    }
}

class FolderComparison(
    private val registry: ProviderRegistry,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val digests = DigestEngine(registry, dispatcher)

    suspend fun compare(
        left: NodeRef,
        right: NodeRef,
        includeHidden: Boolean = true,
        verifyContents: Boolean = false,
        recursive: Boolean = true,
        excluded: (List<String>) -> Boolean = { false },
    ): FolderComparisonResult = withContext(dispatcher) {
        val leftProvider = registry.provider(left)
        val rightProvider = registry.provider(right)
        require(left != right) { "Choose two different folders" }
        if (leftProvider === rightProvider) {
            require(!leftProvider.isDescendant(left, right) && !leftProvider.isDescendant(right, left)) {
                "Choose folders that don’t contain one another"
            }
        }
        val filterLock = Any()
        val exclude: (List<String>) -> Boolean = { path -> synchronized(filterLock) { excluded(path) } }
        suspend fun side(provider: StorageProvider, ref: NodeRef): Pair<Entry, Map<List<String>, Entry>> {
            val root = readWithSlot(ref) { provider.stat(ref) }
            return root to readTree(provider, root, includeHidden, recursive, exclude)
        }
        val (leftSide, rightSide) = readBoth(left, right, { side(leftProvider, left) }, { side(rightProvider, right) })
        val (leftRoot, leftEntries) = leftSide
        val (rightRoot, rightEntries) = rightSide
        val paths = (leftEntries.keys + rightEntries.keys).sortedBy { it.joinToString("/") }
        val rows = paths.mapNotNull { path ->
            currentCoroutineContext().ensureActive()
            val l = leftEntries[path]
            val r = rightEntries[path]
            when {
                l?.link == true || r?.link == true -> FolderDifference(path, FolderDifferenceKind.BLOCKED, l, r)
                l?.directory != false && r?.directory != false -> null
                l?.directory == true || r?.directory == true ||
                    (1 until path.size).any { depth ->
                        val parent = path.subList(0, depth)
                        listOfNotNull(leftEntries[parent], rightEntries[parent]).any { !it.directory || it.link }
                    } -> FolderDifference(path, FolderDifferenceKind.BLOCKED, l, r)
                l != null && Capability.READ !in l.capabilities || r != null && Capability.READ !in r.capabilities ->
                    FolderDifference(path, FolderDifferenceKind.BLOCKED, l, r)
                l == null -> FolderDifference(path, FolderDifferenceKind.RIGHT_ONLY, null, r)
                r == null -> FolderDifference(path, FolderDifferenceKind.LEFT_ONLY, l, null)
                else -> compareFiles(path, l, r, verifyContents)
            }
        }
        FolderComparisonResult(leftRoot, rightRoot, rows)
    }

    private suspend fun readTree(
        provider: StorageProvider,
        root: Entry,
        includeHidden: Boolean,
        recursive: Boolean,
        excluded: (List<String>) -> Boolean,
    ): Map<List<String>, Entry> {
        require(root.directory && !root.link && Capability.LIST in root.capabilities) { "Choose a readable folder" }
        registry.protectVaultBacking(root.ref)
        val entries = mutableMapOf<List<String>, Entry>()
        val active = mutableSetOf<NodeRef>()
        suspend fun read(directory: NodeRef, parentPath: List<String>) {
            if (parentPath.size > 256 || !active.add(directory)) {
                throw StorageException(StorageError.UNSUPPORTED, "Cyclic or excessively deep folder tree")
            }
            val folders = mutableListOf<Pair<List<String>, NodeRef>>()
            readWithSlot(directory) {
                provider.list(directory, complete = true).collect { batch ->
                    for (child in batch) {
                        currentCoroutineContext().ensureActive()
                        if (!includeHidden && child.hidden) continue
                        val path = parentPath + child.name
                        if (excluded(path)) continue
                        if (entries.put(path, child) != null) {
                            throw StorageException(StorageError.UNSUPPORTED, "Duplicate name: ${path.joinToString("/")}")
                        }
                        if (recursive && child.directory && !child.link) folders += path to child.ref
                    }
                }
            }
            for ((path, folder) in folders) read(folder, path)
            active.remove(directory)
        }
        read(root.ref, emptyList())
        return entries
    }

    private suspend fun compareFiles(path: List<String>, left: Entry, right: Entry, verifyContents: Boolean): FolderDifference {
        val kind = when {
            verifyContents -> {
                val (leftHash, rightHash) = readBoth(left.ref, right.ref, { hash(left) }, { hash(right) })
                return FolderDifference(path, if (leftHash == rightHash) FolderDifferenceKind.MATCH else FolderDifferenceKind.CHANGED,
                    left, right, leftHash, rightHash)
            }
            left.size != null && right.size != null && left.size != right.size -> FolderDifferenceKind.CHANGED
            left.size == null || right.size == null || left.modified == null || right.modified == null -> FolderDifferenceKind.UNVERIFIED
            left.modified != right.modified -> FolderDifferenceKind.CHANGED
            else -> FolderDifferenceKind.MATCH
        }
        return FolderDifference(path, kind, left, right)
    }

    internal suspend fun hash(entry: Entry): String = readWithSlot(entry.ref) {
        registry.protectVaultBacking(entry.ref)
        val provider = registry.provider(entry.ref)
        val expected = ExpectedOperationSource(entry)
        val before = provider.stat(entry.ref)
        if (before.name != entry.name || !expected.matches(before)) changedDuringComparison(entry)
        val digest = digests.compute(entry.ref, listOf("SHA-256"), entry.size).last()
        val after = provider.stat(entry.ref)
        if (after.name != before.name || !ExpectedOperationSource(before).matches(after) ||
            (after.size != null && after.size != digest.bytesRead)) changedDuringComparison(entry)
        digest.results.single().value
    }

    private fun changedDuringComparison(entry: Entry): Nothing =
        throw StorageException(StorageError.CONFLICT, "${entry.name} changed during comparison")
}
