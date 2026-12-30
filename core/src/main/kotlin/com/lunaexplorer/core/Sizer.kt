package com.lunaexplorer.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

private const val MAX_DEPTH = 256

/**
 * Size rows need the reference, kind, link flag, file size and folder LIST capability.
 * For a partial listing, emit the available rows and then throw to flag the folder as unreadable.
 */
interface SizeListing {
    fun listForSize(parent: NodeRef): Flow<List<Entry>>
}

/** Running totals; only the final emission has [complete] set. */
data class FolderTotals(
    val files: Long = 0,
    val folders: Long = 0,
    val bytes: Long = 0,
    val unknownSizes: Long = 0,
    val unreadable: Long = 0,
    val complete: Boolean = false,
)

/** Measures through metadata only. Unreadable subtrees contribute to [FolderTotals.unreadable]. */
class FolderSizer(
    private val registry: ProviderRegistry,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private class Listing(val item: Entry?, val children: List<Entry>?)

    private suspend fun load(ref: NodeRef, entry: Entry?): Listing = readWithSlot(ref) {
        var item = entry
        try {
            val provider = registry.provider(ref)
            if (item == null) item = provider.stat(ref)
            if (!item.directory || item.link || Capability.LIST !in item.capabilities) Listing(item, null)
            else {
                val children = mutableListOf<Entry>()
                provider.list(item.ref).collect { children.addAll(it) }
                Listing(item, children)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            Listing(item, null)
        }
    }

    fun measure(refs: List<NodeRef>, emitEveryNanos: Long = 120_000_000L): Flow<FolderTotals> = flow {
        var files = 0L
        var folders = 0L
        var bytes = 0L
        var unknown = 0L
        var unreadable = 0L

        fun countFile(item: Entry) {
            files++
            if (item.link) return
            if (item.size == null) unknown++ else bytes += item.size
        }

        var lastEmit = 0L
        suspend fun publish(complete: Boolean) {
            val now = System.nanoTime()
            if (complete || now - lastEmit >= emitEveryNanos) {
                lastEmit = now
                emit(FolderTotals(files, folders, bytes, unknown, unreadable, complete))
            }
        }
        val seen = HashSet<NodeRef>()
        suspend fun stream(provider: SizeListing, ref: NodeRef, entry: Entry?, depth: Int) = readWithSlot(ref) {
            val directories = ArrayList<Entry>()
            flow<List<Entry>> {
                val item = entry ?: registry.provider(ref).stat(ref)
                when {
                    !item.directory || item.link -> countFile(item)
                    Capability.LIST !in item.capabilities -> unreadable++
                    else -> emitAll(provider.listForSize(item.ref))
                }
            }.catch { failure ->
                if (failure !is Exception || failure is CancellationException) throw failure
                currentCoroutineContext().ensureActive()
                // Keep rows already measured if the provider failed partway through.
                unreadable++
            }.collect { batch ->
                val context = currentCoroutineContext()
                for (child in batch) {
                    context.ensureActive()
                    when {
                        depth >= MAX_DEPTH -> unreadable++
                        child.directory && !child.link -> directories.add(child)
                        !seen.add(child.ref) -> unreadable++
                        else -> countFile(child)
                    }
                }
                publish(false)
            }
            directories
        }

        val control = currentCoroutineContext()[OperationControl]
        // At most one sibling listing ahead across the entire walk, even for very deep folders.
        var prefetching = false

        suspend fun walk(entries: List<Entry>?, depth: Int): Unit = coroutineScope {
            val count = entries?.size ?: refs.size
            var next: Deferred<Listing>? = null
            for (index in 0 until count) {
                currentCoroutineContext().ensureActive()
                val entry = entries?.get(index)
                val ref = entry?.ref ?: refs[index]
                val queued = next
                if (queued != null) {
                    next = null
                    prefetching = false
                }
                if (depth > MAX_DEPTH || !seen.add(ref)) {
                    queued?.await()
                    unreadable++
                    continue
                }
                val leaf = entry != null && (!entry.directory || entry.link)
                // Streaming listings publish from this collector, never from a prefetch coroutine.
                val streaming = if (leaf || queued != null) null else registry.find(ref) as? SizeListing
                if (streaming != null) {
                    if (depth > 0) folders++
                    val directories = stream(streaming, ref, entry, depth)
                    publish(false)
                    if (directories.isNotEmpty()) walk(directories, depth + 1)
                    continue
                }
                if (!leaf && !prefetching && control != null && index + 1 < count) {
                    val sibling = entries?.get(index + 1)
                    val other = sibling?.ref ?: refs[index + 1]
                    if ((sibling == null || sibling.directory && !sibling.link) && other !in seen &&
                        registry.find(other) !is SizeListing &&
                        control.readParallelism(ref) > 1 && control.readParallelism(other) > 1) {
                        next = asyncSibling { control.file { load(other, sibling) } }
                        prefetching = true
                    }
                }
                val listing = when {
                    leaf -> null
                    queued != null -> queued.await()
                    prefetching && control != null -> control.file { load(ref, entry) }
                    else -> load(ref, entry)
                }
                val item = entry ?: listing?.item
                // A link counts as one item and is not followed.
                if (item != null && (!item.directory || item.link)) {
                    countFile(item)
                    publish(false)
                    continue
                }
                if (depth > 0) folders++
                if (listing?.children == null) {
                    unreadable++
                    continue
                }
                publish(false)
                walk(listing.children, depth + 1)
            }
        }

        walk(null, 0)
        publish(true)
    }.flowOn(dispatcher)
}
