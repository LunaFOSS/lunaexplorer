package com.lunaexplorer.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

// A cancelled async child would otherwise leave siblings running until its result is awaited.
internal fun <T> CoroutineScope.asyncSibling(read: suspend () -> T): Deferred<T> = async {
    try { read() } catch (cancelled: CancellationException) {
        if (this@asyncSibling.isActive) this@asyncSibling.cancel(cancelled)
        throw cancelled
    }
}

internal suspend fun <T> readWithSlot(ref: NodeRef, read: suspend () -> T): T {
    val control = currentCoroutineContext()[OperationControl] ?: return read()
    return control.transfer(ref, block = read)
}

// Each side acquires its own slots for individual reads. Neither holds a slot while waiting for the other.
internal suspend fun <T> readBoth(left: NodeRef, right: NodeRef, readLeft: suspend () -> T, readRight: suspend () -> T): Pair<T, T> {
    val control = currentCoroutineContext()[OperationControl]
    if (control == null || control.readParallelism(left) <= 1 || control.readParallelism(right) <= 1) {
        return readLeft() to readRight()
    }
    return coroutineScope {
        val first = asyncSibling { control.file(readLeft) }
        val second = control.file(readRight)
        first.await() to second
    }
}

// Keep at most one window of results, including completed reads waiting for a slow earlier file.
// Results are consumed by the caller so output streams, flows and error ordering stay single-threaded.
internal class OrderedReads<T>(private val scope: CoroutineScope, private val accept: suspend (T) -> Unit) {
    private val pending = ArrayDeque<Deferred<T>>()
    val queued: Int get() = pending.size

    suspend fun submit(ref: NodeRef, read: suspend () -> T) {
        currentCoroutineContext().ensureActive()
        val control = currentCoroutineContext()[OperationControl]
        val width = control?.readParallelism(ref) ?: 1
        if (width <= 1) {
            finish()
            accept(readWithSlot(ref, read))
        } else {
            while (pending.size >= width) accept(pending.removeFirst().await())
            pending.addLast(scope.asyncSibling { requireNotNull(control).file { readWithSlot(ref, read) } })
        }
    }

    suspend fun finish() {
        while (pending.isNotEmpty()) accept(pending.removeFirst().await())
    }
}
