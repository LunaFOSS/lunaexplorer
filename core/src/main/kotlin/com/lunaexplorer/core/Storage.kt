package com.lunaexplorer.core

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/** Opaque, provider-owned identity. Callers must never interpret [key] as a path. */
@Serializable
data class NodeRef(val provider: String, val key: String)

// A reference must retain its privacy rules even after its provider is unregistered.
const val VAULT_PROVIDER_PREFIX = "vault-"
val NodeRef.isVaultEntry: Boolean get() = provider.startsWith(VAULT_PROVIDER_PREFIX)

/**
 * [ATOMIC_REPLACE] and [REPLACE] are declared on the parent folder and describe how it can publish
 * a staged file over an existing child. Atomic replacement swaps in one filesystem step. Recoverable
 * replacement keeps the previous target under a backup name until the new content is published, and
 * restores it if publication fails.
 */
enum class Capability { READ, LIST, CREATE, WRITE, RENAME, DELETE, ATOMIC_REPLACE, REPLACE, HIDDEN }

data class Entry(
    val ref: NodeRef,
    val name: String,
    val directory: Boolean,
    val size: Long? = null,
    val modified: Long? = null,
    val mimeType: String = "application/octet-stream",
    val capabilities: Set<Capability> = emptySet(),
    val hidden: Boolean = name.startsWith("."),
    /** A followed link. Recursive operations must treat it as a leaf. */
    val link: Boolean = false,
    /**
     * Provider-specific change token (filesystem key, etag, server file id), or null. Kept out of
     * [NodeRef] so ref equality depends only on the address.
     */
    val version: String? = null,
)

enum class RootKind { INTERNAL, SD_CARD, USB, SYSTEM, APP, FOLDER, NETWORK }

data class StorageRoot(
    val ref: NodeRef,
    val title: String,
    val description: String = "",
    val kind: RootKind = RootKind.FOLDER,
    val totalBytes: Long? = null,
    val freeBytes: Long? = null,
    val readOnly: Boolean = false,
    /** The user can remove this root, e.g. by releasing a folder grant or removing an account. */
    val removable: Boolean = false,
    /** Addressable by path but left out of storage lists, e.g. the app-data directory. */
    val hidden: Boolean = false,
)

/**
 * [PERMISSION] concerns device access; [AUTH] concerns server authentication. [DISCONNECTED] covers
 * an unavailable volume or provider process; [OFFLINE], [TIMEOUT] and [RATE_LIMITED] are network
 * failures.
 */
enum class StorageError {
    PERMISSION, NOT_FOUND, DISCONNECTED, NO_SPACE, CONFLICT, UNSUPPORTED, INVALID_NAME, IO,
    AUTH, OFFLINE, TIMEOUT, RATE_LIMITED,
}

/** Provider-wide capabilities. Per-entry operations are described by [Capability]. */
enum class Feature {
    /** References to the same address compare equally across lookups and listings. */
    STABLE_KEYS,
    /** [StorageProvider.setModified] is honoured. */
    SET_TIMES,
    /** [StorageProvider.openChannel] returns a channel; bytes can be read from any offset. */
    RANGE_READ,
    /** Reads require network access and may need bandwidth limits. */
    NETWORK,
    /** Old versions of a name are kept, and an overwrite adds one. Removing a name removes them all unless the removal carries [KeepVersions]. */
    VERSIONED,
    /**
     * Folders are name prefixes: one exists only while something lies under it, and renaming or relocating
     * one copies everything beneath it, so a failure can leave that partly done. Each file still appears whole.
     */
    PREFIX_FOLDERS,
    // Replacement cannot exclude concurrent changes at the destination.
    UNGUARDED_REPLACE,
    /** A listing may omit CREATE on a writable folder. Check that specific folder with stat before writing. */
    DEFERRED_CREATE_CHECK,
}

/** Display-only listing. Operations must still use the provider's normal listing contract. */
interface BrowserListing {
    fun listForBrowser(parent: NodeRef): Flow<List<Entry>>
}

/** Implemented by providers whose references map to local filesystem paths. */
interface PathAddressable {
    /** A path the caller may open itself. Null when there is none, or when only the provider can open it. */
    fun pathOf(ref: NodeRef): String?
    /** The path to show for [ref], which this process may not be able to open. */
    fun shownPathOf(ref: NodeRef): String? = pathOf(ref)
    /** Reference for a path within this provider's roots, or null if no root contains it. */
    fun refFor(path: String): NodeRef?
}

/** Reads whose network payload, including provider read-ahead, is charged to a [ReadBudget]. */
interface BudgetedReads {
    suspend fun openRead(ref: NodeRef, budget: ReadBudget): InputStream
    suspend fun openChannel(ref: NodeRef, budget: ReadBudget): SeekableByteChannel? = null
}

interface OverwriteDeletion {
    suspend fun checkOverwrite(entry: Entry)
    suspend fun overwriteAndDelete(entry: Entry, expectedDigest: ByteArray?, active: () -> Boolean = { true })
}

interface LocalVaultBacking {
    val backingDirectory: java.io.File?
    val backingFile: java.io.File? get() = null
    val backingPath: java.io.File? get() = backingFile ?: backingDirectory
    val vaultSettingsId: String? get() = null
    val acceptsOperations: Boolean get() = backingPath != null
}

interface LocalPathComparison {
    fun localPathForComparison(ref: NodeRef): java.io.File?
}

fun ProviderRegistry.protectVaultBacking(ref: NodeRef, includesChildren: Boolean = false) {
    val volumes = vaultBackingPaths()
    if (volumes.isEmpty()) return
    val path = provider(ref).localComparisonPath(ref) ?: return
    for (volume in volumes) {
        val backing = volume.canonicalFile.toPath()
        if (backing.containsLocalPath(path) || (includesChildren && path.containsLocalPath(backing))) {
            throw StorageException(StorageError.UNSUPPORTED, "Close the vault before operating on its encrypted storage")
        }
    }
}

internal fun StorageProvider.localComparisonPath(ref: NodeRef): Path? = when (this) {
    is PathAddressable -> shownPathOf(ref)?.let { java.io.File(it) }
    is LocalPathComparison -> localPathForComparison(ref)
    else -> null
}?.canonicalFile?.toPath()

// Case-folded volumes and alternate mount points can keep different canonical names for the same directory.
internal fun Path.containsLocalPath(candidate: Path): Boolean {
    if (candidate.startsWith(this)) return true
    val key = try { Files.readAttributes(this, BasicFileAttributes::class.java).fileKey() } catch (_: IOException) { return false }
    var ancestor: Path? = candidate
    while (ancestor != null) {
        try {
            val other = Files.readAttributes(ancestor, BasicFileAttributes::class.java).fileKey()
            if (if (key != null && other != null) key == other else Files.isSameFile(this, ancestor)) return true
        } catch (_: IOException) {
            // A missing destination can still have an existing parent.
        }
        ancestor = ancestor.parent
    }
    return false
}

/** A provider that can give everything under a folder for less than a walk of its folders would cost. */
interface DeepListing {
    /**
     * Every entry under [root], at any depth, in batches. With [hidden] false, a hidden entry and
     * everything beneath a hidden folder are left out, as a walk that skips them would.
     */
    fun listDeep(root: NodeRef, hidden: Boolean): Flow<List<Entry>>
}

/** A provider that answers listings from a saved copy until told to forget it. */
interface CachedListings {
    /** Drops the saved listing of [folder], with those of everything under it when [below]; every saved listing when null. */
    suspend fun forget(folder: NodeRef?, below: Boolean = false)
    suspend fun cachedBytes(): Long
}

enum class StorageCall { OPEN, STAT, LIST, CREATE, RENAME, DELETE, READ, WRITE, CLOSE }

data class StorageErrno(val call: StorageCall, val number: Int)

enum class StorageHttpMethod { GET, HEAD, PUT, DELETE, PROPFIND, MKCOL, MOVE, LOCK, UNLOCK }

sealed interface StorageFailureDetail {
    data class Http(val method: StorageHttpMethod, val status: Int) : StorageFailureDetail
    data object MissingStrongETag : StorageFailureDetail
    data object UncertainVaultCommit : StorageFailureDetail
    class InvalidTagManifest(val line: Int? = null, val missing: Boolean = false, val tooLarge: Boolean = false) : StorageFailureDetail
    /** May be included in a vault report. Never attach item or server data. */
    enum class Delete : StorageFailureDetail {
        CHANGED, NOT_EMPTY, UNEXPECTED_CONTENT, UNEXPECTED_WRAPPER, BUSY, LOCK_CHANGED, REPLACED, LINK, INCOMPLETE
    }
}

/** The backing file is shared by all member reads and rewrites. Return null when unavailable. */
interface ContainerStorage : StorageProvider {
    fun sourceOf(ref: NodeRef): NodeRef?
}

/** Validate the listed item in the same provider session as its removal. */
interface CheckedDeletion : StorageProvider {
    suspend fun statForDeletion(ref: NodeRef): Entry = stat(ref)
    fun listForDeletion(parent: Entry): Flow<List<Entry>> = list(parent.ref, complete = true)
    suspend fun deleteChecked(entry: Entry)
    /** Cleanup may remove only the temporary data created by this request. */
    suspend fun deleteStaged(entry: Entry) = deleteChecked(entry)
    suspend fun withDeletionScope(action: suspend () -> Unit) = action()
}

// The generation must cover every descendant. Compare it again inside the same transaction as removal.
interface AtomicTreeDeletion : CheckedDeletion {
    suspend fun deletionGeneration(): Long
    suspend fun deleteTreesChecked(roots: List<Entry>, generation: Long)
}

fun Entry.requireSameForDeletion(current: Entry) {
    // Removing our own children can change a directory's timestamp and version.
    val reason = when {
        link != current.link -> StorageFailureDetail.Delete.LINK
        ref != current.ref || name != current.name || directory != current.directory -> StorageFailureDetail.Delete.REPLACED
        (!directory || link) && !ExpectedOperationSource(this).matches(current) -> StorageFailureDetail.Delete.CHANGED
        else -> null
    }
    if (reason != null) throw StorageException(StorageError.CONFLICT, "The item changed before deletion", detail = reason)
    if (Capability.DELETE !in current.capabilities) throw StorageException(StorageError.UNSUPPORTED, "Cannot delete this item")
}

class StorageException(
    val reason: StorageError,
    message: String,
    cause: Throwable? = null,
    val errno: StorageErrno? = null,
    val detail: StorageFailureDetail? = null,
) : IOException(message, cause)

val Throwable.storageFailureDetail: StorageFailureDetail?
    get() = generateSequence(this) { it.cause }.take(8).filterIsInstance<StorageException>().firstNotNullOfOrNull { it.detail }

// Journals backup addresses and their disposition, including before network mutations with uncertain outcomes.
typealias RetainedObjects = suspend (NodeRef, String) -> Unit

/**
 * Returned streams block and must be used on an IO dispatcher. Listings emit bounded batches, not
 * cumulative snapshots. Unknown size or time stays null. Mutations must fail explicitly; create and
 * rename must not replace an existing item.
 */
interface StorageProvider {
    val id: String
    /** Pure lookup. Unknown storage stays serial. Never expose the result in diagnostics or history. */
    fun concurrency(ref: NodeRef): StorageConcurrency? = null
    /** Called at queue admission only. May check local aliases but must never wait on a server. */
    fun schedulingLocation(ref: NodeRef, location: StorageConcurrency): StorageConcurrency? = location
    val features: Set<Feature> get() = emptySet()
    /** Whether two names collide in this provider, e.g. case-insensitively. */
    fun namesEqual(first: String, second: String): Boolean = first == second
    suspend fun roots(): List<StorageRoot> = emptyList()
    /** Removes a [StorageRoot.removable] root by releasing its grant or removing its account. */
    suspend fun forgetRoot(root: StorageRoot) {
        throw StorageException(StorageError.UNSUPPORTED, "This location cannot be removed")
    }
    /** Returns the stored value, which the filesystem may have rounded. Requires [Feature.SET_TIMES]. */
    suspend fun setModified(ref: NodeRef, epochMillis: Long): Long {
        throw StorageException(StorageError.UNSUPPORTED, "This storage provider does not allow the modification time to be changed")
    }
    suspend fun stat(ref: NodeRef): Entry
    /**
     * Children in bounded batches. Listed entries may report reduced capabilities to avoid extra
     * probes; [stat] is authoritative before a mutation.
     *
     * A default listing may be partial. With [complete] (deletion, name allocation) an incomplete
     * listing must fail instead.
     */
    fun list(parent: NodeRef, complete: Boolean = false): Flow<List<Entry>>
    /**
     * The child of [parent] named [name], or null. The default scans a complete listing; override
     * with a direct lookup where the backend has one.
     */
    suspend fun child(parent: NodeRef, name: String): Entry? =
        list(parent, complete = true).map { batch -> batch.firstOrNull { namesEqual(it.name, name) } }.firstOrNull { it != null }
    /** The folder holding [ref], or null at a root or where the backend cannot say. */
    suspend fun parentOf(ref: NodeRef): NodeRef? = null
    /** Non-fatal status messages, such as a pending folder or a partial listing. */
    val notices: Flow<String> get() = emptyFlow()
    suspend fun create(parent: NodeRef, name: String, directory: Boolean, mimeType: String = "application/octet-stream"): Entry
    suspend fun rename(ref: NodeRef, name: String): Entry
    /** Deletes exactly this item. Directories must be empty; never recursive. */
    suspend fun delete(ref: NodeRef)
    suspend fun openRead(ref: NodeRef): InputStream
    /** Random access with a known length, or null if only streaming is supported. */
    suspend fun openChannel(ref: NodeRef): SeekableByteChannel? = null
    /** For newly created staging or in-place items only. Must not truncate an existing user file. */
    suspend fun openWrite(ref: NodeRef): OutputStream
    /**
     * Moves an item into [parent] under [name] in one provider operation, without copying bytes.
     * Must not replace an existing target. Returns null if unsupported; the caller then falls back
     * to a staged copy followed by source deletion. Providers that relocate by copying
     * objects must honor [StorageRun.verify] before removing any originals.
     */
    suspend fun relocate(ref: NodeRef, parent: NodeRef, name: String): Entry? = null

    suspend fun availableBytes(parent: NodeRef): Long? = null
    /** True for self or a descendant. Must fail closed if ancestry cannot be established. */
    suspend fun isDescendant(candidate: NodeRef, ancestor: NodeRef): Boolean
    /**
     * Publishes a completed staging file. Replacement requires ATOMIC_REPLACE or REPLACE on
     * [parent] and must verify that the target still matches [replace]'s [Entry.version].
     *
     * Atomic providers swap the target in one step. Recoverable providers keep the old target as a
     * backup and restore it if publication fails; a backup that cannot be deleted afterwards is
     * reported through [onRetained].
     */
    suspend fun commit(
        staged: NodeRef,
        parent: NodeRef,
        name: String,
        replace: Entry? = null,
        onRetained: RetainedObjects? = null,
    ): Entry
}

/**
 * A provider with private file metadata can carry it into a staged copy. Called only
 * within one provider instance. The metadata never passes through the operation engine.
 * The same publication, abort and verification rules as [StorageProvider.openWrite] apply.
 */
interface CopyWithMetadata {
    suspend fun openCopy(source: Entry, staged: NodeRef): OutputStream
}

class TagImportOptions(
    val sharedTags: List<String> = emptyList(),
    val excludeHidden: Boolean = false,
    val listedOnly: Boolean = false,
    val strict: Boolean = false,
    val mode: CatalogTagMode = CatalogTagMode.ADD,
    val singleFile: Boolean = false,
)

data class TagImportReport(
    val files: Int,
    val matched: Int,
    val missing: Int,
    val unlisted: Int,
    val duplicatesRemoved: Long,
    val hidden: Int,
    val unsupported: Int,
)

// The provider validates the entire manifest and stages the files and tags in one snapshot.
interface TaggedTreeImport : AtomicTreeDeletion {
    class Stage(val root: Entry, val generation: Long, val files: Int)

    /** Validate a single catalog component. Only Keep both may shorten the stem to fit a suffix. */
    fun taggedImportName(stem: String, keepBothSuffix: String = ""): String

    suspend fun stageTaggedTree(source: String, manifest: String?, parent: NodeRef, stageName: String, finalName: String,
        options: TagImportOptions,
        progress: (OperationCounts, Long, Long) -> Unit,
        onHash: ((NodeRef, Long, ByteArray) -> Unit)?,
        onStaged: (Stage) -> Unit)

    suspend fun publishTaggedTree(stage: Stage, parent: NodeRef, name: String): Entry
}

/**
 * A provider that holds a run's writes until [flush], because any change rewrites the whole
 * container (an archive). Pending writes must already be visible through [StorageProvider.list] and
 * [StorageProvider.stat], so conflict checks, merges and verification see them.
 */
interface DeferredWrites {
    suspend fun flush(run: StorageRun)
    suspend fun discardPending(run: StorageRun)
}

/**
 * Coroutine context element identifying one run. A [DeferredWrites] provider reads it to keep each
 * run's pending writes separate. A write made outside any run is applied immediately.
 */
class StorageRun(val sourcesContainVaultData: Boolean = false, val verify: Boolean = false,
    internal val onArchiveUpdate: suspend (String) -> Unit = {}) :
    AbstractCoroutineContextElement(StorageRun) {
    companion object Key : CoroutineContext.Key<StorageRun>
}

/**
 * Coroutine context element asking a [Feature.VERSIONED] provider to hide what it removes, so the
 * stored versions survive. Without it a delete, or the source of a move, loses every version. The
 * engine sets it only around what the user asked to have removed, never around its own staging data.
 */
class KeepVersions : AbstractCoroutineContextElement(KeepVersions) {
    companion object Key : CoroutineContext.Key<KeepVersions>
}

class ProviderRegistry(providers: List<StorageProvider>) {
    private val registered = CopyOnWriteArrayList(providers)
    private val reservedBackings = mutableSetOf<File>()
    val all: List<StorageProvider> get() = registered.toList()
    internal fun find(ref: NodeRef) = registered.firstOrNull { it.id == ref.provider }
    fun hasFeature(ref: NodeRef, feature: Feature): Boolean = find(ref)?.features?.contains(feature) == true
    fun provider(ref: NodeRef): StorageProvider = find(ref)
        ?: throw StorageException(StorageError.DISCONNECTED, "Storage provider '${ref.provider}' is unavailable")

    fun register(provider: StorageProvider) {
        registered.removeAll { it.id == provider.id }
        registered.add(provider)
    }

    fun unregister(provider: StorageProvider) { registered.remove(provider) }

    internal fun vaultBackingPaths(): Set<File> = synchronized(reservedBackings) {
        registered.filterIsInstance<LocalVaultBacking>().mapNotNullTo(reservedBackings.toMutableSet()) { it.backingPath }
    }

    fun reserveVaultBacking(backing: File) = synchronized(reservedBackings) {
        val path = backing.canonicalFile.toPath()
        check(vaultBackingPaths().none {
            val other = it.canonicalFile.toPath()
            path.containsLocalPath(other) || other.containsLocalPath(path)
        }) { "This folder overlaps an open vault" }
        reservedBackings.add(backing)
        Unit
    }

    fun releaseVaultBacking(directory: File) = synchronized(reservedBackings) { reservedBackings.remove(directory) }
    /**
     * Collects roots concurrently, with a separate deadline for each provider. Results keep
     * registration order; a slow or failed provider contributes nothing.
     */
    suspend fun roots(budgetMillis: Long = 3_000): List<StorageRoot> = supervisorScope {
        all.map { provider ->
            async {
                withTimeoutOrNull(budgetMillis) {
                    try {
                        provider.roots()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        currentCoroutineContext().ensureActive()
                        emptyList()
                    }
                } ?: emptyList()
            }
        }.awaitAll().flatten()
    }
}

fun validateName(name: String) {
    if (name.isBlank() || name == "." || name == ".." || name.length > 255 ||
        name.any { it == '/' || it == '\\' || it == '\u0000' || it.code < 32 }) {
        throw StorageException(StorageError.INVALID_NAME, "Use a name of 1-255 characters without slashes or control characters")
    }
}
