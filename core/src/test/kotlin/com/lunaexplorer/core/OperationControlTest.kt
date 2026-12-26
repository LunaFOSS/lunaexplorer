package com.lunaexplorer.core

import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class OperationControlTest {
    private val memory = MemoryStorageProvider("store")
    private val ref = memory.root
    private fun provider() = object : StorageProvider by memory {
        override fun concurrency(ref: NodeRef) =
            StorageConcurrency("server", StorageKind.NETWORK, null, read = true, write = true, delete = true)
    }
    private val registry = ProviderRegistry(listOf(provider()))
    private val pool = TransferPool()
    private fun control() = OperationControl(registry, TransferLimits(network = 2), pool)

    @Test fun cancellationRegistrationsAreIndependentEvenForTheSameCallback() {
        val control = control()
        var calls = 0
        val callback = { calls += 1 }
        control.onCancel(callback)
        control.onCancel(callback).close()
        control.cancel()
        assertEquals(1, calls)
    }

    @Test fun unknownStorageStillRespectsCancellationBeforeStartingWork() = runBlocking {
        val control = OperationControl()
        val job = launch(control, start = CoroutineStart.UNDISPATCHED) {
            cancel()
            control.transfer(ref) { fail("Cancelled work started") }
        }
        job.join()
        assertTrue(job.isCancelled)
    }

    @Test fun cancellationReleasesAWaiterEvenWhenItsDispatchContextShieldsMutations() = runBlocking {
        val occupied = control()
        val cancelled = control()
        occupied.transfer(ref) {
            checkNotNull(occupied.tryExtra(ref)).use {
                val waiter = async(cancelled, start = CoroutineStart.UNDISPATCHED) {
                    withContext(NonCancellable) {
                        try { cancelled.transfer(ref) { fail("cancelled transfer ran") }; false }
                        catch (_: CancellationException) { true }
                    }
                }
                cancelled.cancel()
                assertTrue(withTimeout(2000) { waiter.await() })
            }
        }
        assertNotNull(occupied.tryExtra(ref)?.also { it.close() })
    }

    @Test fun siblingTransportsHaveIndependentCancellationButShareAdmissionAndCleanup() = runBlocking {
        val parent = control()
        val cleaned = CompletableDeferred<Unit>()
        val task = async(parent) {
            parent.file {
                val worker = requireNotNull(OperationControl.current)
                assertSame(parent.group, worker.group)
                worker.cancel()
                assertFalse(parent.cancelled)
                worker.cleanup {
                    assertNotSame(parent.group, OperationControl.current?.group)
                    cleaned.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        cleaned.await()
        parent.stopCleanup()
        assertFalse(withTimeout(3000) { task.await() })
    }

    @Test fun sharedLimitAndCancellationReleaseSlots() = runBlocking {
        val first = control()
        val second = control()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val blocked = CompletableDeferred<Unit>()
        val active = launch(first) {
            first.transfer(ref, ref) {
                val other = checkNotNull(first.tryExtra(ref))
                try {
                    assertNull(second.tryExtra(ref))
                    started.complete(Unit)
                    release.await()
                } finally { other.close() }
            }
        }
        started.await()
        val waiter = launch(second, start = CoroutineStart.UNDISPATCHED) {
            second.transfer(ref) { blocked.complete(Unit) }
        }
        assertFalse(blocked.isCompleted)
        active.cancelAndJoin()
        withTimeout(3_000) { waiter.join() }
        assertTrue(blocked.isCompleted)
        assertEquals(1, OperationControl(ProviderRegistry(listOf(memory))).parallelism(ref))
    }

    @Test fun cancellingOneOperationDoesNotCancelOtherWorkOrCleanup() = runBlocking {
        val first = control()
        val second = control()
        val calls = AtomicInteger()
        first.onCancel { calls.incrementAndGet() }
        first.onCancel { fail("removed") }.close()
        second.onCancel { fail("wrong operation") }
        first.cancel()
        first.cancel()
        assertEquals(1, calls.get())
        val started = CompletableDeferred<Unit>()
        val result = async(first) {
            first.cleanup {
                val active = requireNotNull(OperationControl.current)
                assertFalse(active.cancelled)
                active.onCancel { calls.incrementAndGet() }
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        first.stopCleanup()
        assertFalse(withTimeout(3_000) { result.await() })
        assertEquals(2, calls.get())
        assertFalse(second.cancelled)
        assertFalse(first.cleanup { fail("cleanup must stay stopped") })
    }

    @Test fun aFailedWriteAbortsWithoutPublishingOnClose() = runBlocking {
        var aborted = false
        val stream = object : OutputStream(), AbortableOutput {
            override fun close() = fail("must not publish after failure")
            override fun write(b: Int) = Unit
            override fun abort() { aborted = true }
        }
        try { stream.useForWrite { throw CancellationException() } } catch (_: CancellationException) {}
        assertTrue(aborted)
    }
}
