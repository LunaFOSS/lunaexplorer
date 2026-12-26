package com.lunaexplorer.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

private const val MAX_DEPTH = 256

/** Running totals; only the final emission has [complete] set. */
data class FolderTotals(
    val files: Long = 0,
    val folders: Long = 0,
    val bytes: Long = 0,
    val unknownSizes: Long = 0,
    val unreadable: Long = 0,
    val complete: Boolean = false,
)

/** Measures through stat and list only. A subtree that cannot be read is counted in [FolderTotals.unreadable] and skipped. */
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
        var totals = FolderTotals()
        var lastEmit = 0L
        suspend fun publish(force: Boolean) {
            val now = System.nanoTime()
            if (force || now - lastEmit >= emitEveryNanos) {
                lastEmit = now
                emit(totals)
            }
        }
        val seen = HashSet<NodeRef>()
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
                    totals = totals.copy(unreadable = totals.unreadable + 1)
                    continue
                }
                val leaf = entry != null && (!entry.directory || entry.link)
                if (!leaf && !prefetching && control != null && index + 1 < count) {
                    val sibling = entries?.get(index + 1)
                    val other = sibling?.ref ?: refs[index + 1]
                    if ((sibling == null || sibling.directory && !sibling.link) && other !in seen &&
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
                    totals = totals.copy(
                        files = totals.files + 1,
                        bytes = totals.bytes + if (item.link) 0L else (item.size ?: 0L),
                        unknownSizes = totals.unknownSizes + if (item.size == null && !item.link) 1 else 0,
                    )
                    publish(false)
                    continue
                }
                if (depth > 0) totals = totals.copy(folders = totals.folders + 1)
                if (listing?.children == null) {
                    totals = totals.copy(unreadable = totals.unreadable + 1)
                    continue
                }
                publish(false)
                walk(listing.children, depth + 1)
            }
        }

        walk(null, 0)
        totals = totals.copy(complete = true)
        publish(true)
    }.flowOn(dispatcher)
}
