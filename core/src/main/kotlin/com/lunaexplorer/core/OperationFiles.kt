package com.lunaexplorer.core

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select

internal suspend fun ensureOperationActive() = currentCoroutineContext().checkOperationActive()

internal fun CoroutineContext.checkOperationActive() {
    ensureActive()
    if (this[OperationControl]?.cancelled == true) throw CancellationException("Operation cancelled")
}

// A read-only source of immutable historical versions. Restoring one is independent of backup history.
interface VersionedInputs

interface ServerSideCopy {
    // False is safe only before any remote mutation. A failed or uncertain copy must throw.
    suspend fun copyToStage(source: Entry, staged: Entry): Boolean
}

// Keep only a bounded set of active files. A folder or a conflicting name waits for earlier work.
internal class OperationFiles(private val scope: CoroutineScope) {
    private class Pending(val name: String, val task: Deferred<Unit>)
    private val pending = mutableListOf<Pending>()

    suspend fun submit(limit: Int, name: String, target: StorageProvider, action: suspend () -> Unit) {
        if (limit <= 1) {
            finish()
            action()
            return
        }
        while (pending.size >= limit) {
            val done = select {
                for (file in pending) file.task.onAwait { file }
            }
            pending.remove(done)
        }
        // A server's case sensitivity is not always discoverable from the protocol.
        pending.firstOrNull { it.name.equals(name, ignoreCase = true) || target.namesEqual(it.name, name) }?.let {
            it.task.await()
            pending.remove(it)
        }
        ensureOperationActive()
        pending.add(Pending(name, scope.asyncSibling {
            currentCoroutineContext()[OperationControl]?.file { action() } ?: action()
        }))
    }

    suspend fun finish() {
        if (pending.isNotEmpty()) pending.map { it.task }.awaitAll()
        pending.clear()
        ensureOperationActive()
    }
}
