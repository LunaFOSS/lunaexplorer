package com.lunaexplorer.core

import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

enum class StorageKind { LOCAL, NETWORK, VAULT, DOCUMENT, PRIVATE }

// Paths are provider-supplied segments. A null path reserves the entire endpoint across operations.
class StorageConcurrency(
    val endpoint: String,
    val kind: StorageKind,
    val path: List<String>?,
    val read: Boolean = false,
    val write: Boolean = false,
    val delete: Boolean = false,
    val server: String? = null,
    val namespace: String = endpoint,
    // An implicit target can be narrowed only if its displayed filename is known.
    val inferredName: String? = path?.lastOrNull(),
)

data class TransferLimits(
    val operations: Int = 3,
    val network: Int = 3,
    val local: Int = 2,
    val vault: Int = 2,
    val multipart: Boolean = true,
) {
    init {
        require(operations in 1..8 && network in 1..8 && local in 1..8 && vault in 1..8)
    }
}

interface AbortableOutput {
    fun abort()
}

// A normal close may publish remote data, even when the copy loop threw.
suspend inline fun <T> OutputStream.useForWrite(block: (OutputStream) -> T): T {
    val value = try {
        block(this).also {
            currentCoroutineContext().ensureActive()
            if (OperationControl.current?.cancelled == true) throw CancellationException("Operation cancelled")
        }
    } catch (error: Throwable) {
        try {
            if (this is AbortableOutput) abort() else close()
        } catch (secondary: Throwable) {
            if (secondary !== error) error.addSuppressed(secondary)
        }
        throw error
    }
    close()
    return value
}

// Acquire both ends together. A copy from A to B must never hold A waiting for a copy from B to A.
class TransferPool {
    private val active = mutableMapOf<String, Int>()
    private val pending = mutableListOf<Map<String, Int>>()
    private val changed = MutableStateFlow(0L)

    @Synchronized
    private fun attempt(slots: Map<String, Int>): AutoCloseable? {
        for (other in pending) {
            if (other === slots) break
            if (other.keys.any { it in slots }) return null
        }
        if (slots.any { (key, limit) -> (active[key] ?: 0) >= limit }) return null
        for (key in slots.keys) active[key] = (active[key] ?: 0) + 1
        val closed = AtomicBoolean()
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) synchronized(this) {
                for (key in slots.keys) {
                    val left = active.getValue(key) - 1
                    if (left == 0) active.remove(key) else active[key] = left
                }
                changed.value++
            }
        }
    }

    internal fun extra(slots: Map<String, Int>) = attempt(slots)

    internal suspend fun acquire(slots: Map<String, Int>, owner: OperationControl): AutoCloseable {
        currentCoroutineContext().ensureActive()
        val wake = owner.onCancel { synchronized(this) { changed.value++ } }
        synchronized(this) { pending.add(slots) }
        try {
            while (true) {
                val stamp = changed.value
                if (owner.cancelled) throw CancellationException("Operation cancelled")
                attempt(slots)?.let { return it }
                changed.first { it != stamp }
            }
        } finally {
            wake.close()
            synchronized(this) {
                pending.removeAt(pending.indexOfFirst { it === slots })
                changed.value++
            }
        }
    }
}

class OperationControl(
    private val registry: ProviderRegistry = ProviderRegistry(emptyList()),
    val limits: TransferLimits = TransferLimits(),
    private val pool: TransferPool = TransferPool(),
) : ThreadContextElement<OperationControl?>, AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OperationControl> {
        private val local = ThreadLocal<OperationControl>()
        private val closing = Dispatchers.IO.limitedParallelism(4)
        val current: OperationControl? get() = local.get()
    }

    override fun updateThreadContext(context: CoroutineContext): OperationControl? = current.also { local.set(this) }
    override fun restoreThreadContext(context: CoroutineContext, oldState: OperationControl?) {
        if (oldState == null) local.remove() else local.set(oldState)
    }

    private val callbacks = mutableSetOf<() -> Unit>()
    @Volatile var cancelled = false
        private set
    private val cleanups = mutableMapOf<OperationControl, Job>()
    @Volatile var cleanupStopped = false
        private set

    fun onCancel(action: () -> Unit): AutoCloseable {
        val registration = { action() }
        val invoke = synchronized(callbacks) {
            if (!cancelled) callbacks.add(registration)
            cancelled
        }
        if (invoke) action()
        return AutoCloseable { synchronized(callbacks) { callbacks.remove(registration) } }
    }

    // Closing a socket can block. Reserve capacity even when all normal I/O workers
    // are waiting on the very connections that need closing.
    fun onCancelIo(action: () -> Unit) = onCancel {
        closing.dispatch(kotlin.coroutines.EmptyCoroutineContext) {
            try { action() } catch (_: Exception) { /* Best effort after cancellation. */ }
        }
    }

    // The failure of one file cancels sibling jobs in that folder. Abort their
    // transports without revoking the rest of the request or its cleanup session.
    private var cleanupOwner: OperationControl? = null
    /** Only sibling transfers in the same request may share a provider's short-lived lock. */
    val group: Any get() = cleanupOwner ?: this
    suspend fun <T> file(block: suspend () -> T): T {
        val child = OperationControl(registry, limits, pool)
        child.cleanupOwner = cleanupOwner ?: this
        return onCancel(child::cancel).use {
            child.runCancellable {
                if (child.cancelled) throw CancellationException("Operation cancelled")
                block()
            }
        }
    }

    // Non-queued readers need the same prompt I/O cancellation as the queue, even
    // when the coroutine is inside a blocking read and cannot reach its next suspension.
    @OptIn(InternalCoroutinesApi::class)
    suspend fun <T> runCancellable(block: suspend (OperationControl) -> T): T = withContext(this) {
        val handle = currentCoroutineContext().job.invokeOnCompletion(onCancelling = true) {
            if (it != null) this@OperationControl.cancel()
        }
        try { block(this@OperationControl) } finally { handle.dispose() }
    }

    fun cancel() {
        val actions = synchronized(callbacks) {
            if (cancelled) return
            cancelled = true
            callbacks.toList().also { callbacks.clear() }
        }
        for (action in actions) try { action() } catch (_: Exception) { /* Cancel the remaining handles too. */ }
    }

    fun stopCleanup() {
        val active = synchronized(cleanups) {
            cleanupStopped = true
            cleanups.toMap()
        }
        for ((control, job) in active) {
            control.cancel()
            job.cancel()
        }
    }

    suspend fun cleanup(block: suspend () -> Unit): Boolean {
        cleanupOwner?.let { return it.cleanup(block) }
        val child = OperationControl(registry, limits, pool)
        val job = Job()
        synchronized(cleanups) {
            if (cleanupStopped) return false
            cleanups[child] = job
        }
        try {
            withContext(job + child) { block() }
            return true
        } catch (error: CancellationException) {
            if (!cleanupStopped) throw error
            return false
        } finally {
            synchronized(cleanups) { cleanups.remove(child) }
            job.complete()
        }
    }

    private fun describe(ref: NodeRef): StorageConcurrency? {
        var node = ref
        var provider = registry.find(node) ?: return null
        if (provider is ContainerStorage) {
            val visited = mutableSetOf<NodeRef>()
            while (provider is ContainerStorage) {
                if (!visited.add(node)) return null
                node = provider.sourceOf(node) ?: return null
                provider = registry.find(node) ?: return null
            }
            // Count the bytes against the backing provider. Archive readers and
            // deferred rewrites remain serial even on parallel storage.
            return provider.concurrency(node)?.let { StorageConcurrency(it.endpoint, it.kind, null, server = it.server) }
        }
        return provider.concurrency(node)
    }
    private fun MutableMap<String, Int>.include(storage: StorageConcurrency) {
        val capacity = when (storage.kind) {
            StorageKind.LOCAL -> limits.local
            StorageKind.VAULT -> limits.vault
            StorageKind.NETWORK -> limits.network
            StorageKind.DOCUMENT -> 1
            StorageKind.PRIVATE -> 8
        }
        put("${storage.kind}:${storage.endpoint}", capacity)
        storage.server?.let { put("NETWORK:$it", limits.network) }
    }

    fun readParallelism(source: NodeRef): Int {
        val provider = describe(source)?.takeIf { it.read } ?: return 1
        return mutableMapOf<String, Int>().apply { include(provider) }.values.min()
    }

    fun parallelism(source: NodeRef, destination: NodeRef? = null): Int {
        val origin = describe(source) ?: return 1
        val slots = mutableMapOf<String, Int>()
        if (destination != null) {
            val target = describe(destination) ?: return 1
            if (!origin.read || !target.write) return 1
            slots.include(target)
        } else if (!origin.delete) return 1
        slots.include(origin)
        return slots.values.min()
    }

    suspend fun <T> transfer(source: NodeRef, destination: NodeRef? = null, block: suspend () -> T): T =
        transfer(listOfNotNull(source, destination), block)

    internal suspend fun <T> transfer(refs: Collection<NodeRef>, block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        val owner = currentCoroutineContext()[OperationControl]?.takeIf { it.group === group } ?: this
        if (cancelled || owner.cancelled) throw CancellationException("Operation cancelled")
        val slots = mutableMapOf<String, Int>()
        for (ref in refs) describe(ref)?.let { slots.include(it) }
        if (slots.isEmpty()) return block()
        return pool.acquire(slots, owner).use {
            currentCoroutineContext().ensureActive()
            if (cancelled || owner.cancelled) throw CancellationException("Operation cancelled")
            block()
        }
    }

    fun tryExtra(ref: NodeRef): AutoCloseable? {
        if (cancelled) return null
        val storage = describe(ref) ?: return null
        return pool.extra(mutableMapOf<String, Int>().apply { include(storage) })
    }
}
