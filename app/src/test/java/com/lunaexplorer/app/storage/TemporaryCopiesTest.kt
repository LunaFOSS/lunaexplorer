package com.lunaexplorer.app.storage

import com.lunaexplorer.app.model.TemporaryCopyMode
import com.lunaexplorer.core.StorageException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class TemporaryCopiesTest {
    private val policy = TemporaryCopies { TemporaryCopyMode.ASK }

    @Test fun `advertised document writes refresh only when availability changes`() = runBlocking {
        var changes = 0
        val copies = TemporaryCopies({ changes++ }) { TemporaryCopyMode.ASK }
        assertFalse(copies.canRequestDocumentCopy())
        val first = Any()
        val second = Any()
        copies.attach(first)
        copies.attach(second)
        copies.detach(first)
        assertEquals(1, changes)
        assertTrue(copies.canRequestDocumentCopy())
        copies.detach(second)
        assertEquals(2, changes)
        copies.update(TemporaryCopyMode.BLOCK)
        copies.attach(first)
        assertEquals(2, changes)
        copies.update(TemporaryCopyMode.ALLOW)
        copies.detach(first)
        assertEquals(3, changes)
    }

    @Test fun `unattended copies fail closed and direct access needs no prompt`() = runBlocking {
        denied { policy.requireCopy("Open document") }
        policy.update(TemporaryCopyMode.ALLOW)
        policy.requireCopy("Open document")
        policy.update(TemporaryCopyMode.BLOCK)
        denied { policy.requireCopy("Open document") }
        assertNull(policy.prompt.value)
    }

    @Test fun `approval belongs to the current operation and purpose only`() = runBlocking {
        val owner = Any()
        policy.attach(owner)
        withTimeout(5000) {
            val job = async(TemporaryCopyBatch()) {
                repeat(2) { policy.requireCopy("Upload") }
                denied { policy.requireCopy("Extract") }
            }
            val first = policy.prompt.filterNotNull().first()
            policy.respond(first, true)
            val second = policy.prompt.filterNotNull().first { it !== first }
            assertEquals("Extract", second.purpose)
            policy.respond(first, true)
            policy.respond(second, false)
            job.await()
            val later = async(start = CoroutineStart.UNDISPATCHED) { denied { policy.requireCopy("Upload") } }
            assertNotNull(policy.prompt.value)
            policy.detach(owner)
            later.await()
        }
    }

    @Test fun `closing a viewer or changing policy dismisses the pending question`() = runBlocking {
        policy.attach(Any())
        val pending = async(start = CoroutineStart.UNDISPATCHED) { policy.requireCopy("Open") }
        val old = requireNotNull(policy.prompt.value)
        pending.cancelAndJoin()
        assertNull(policy.prompt.value)
        val next = async(start = CoroutineStart.UNDISPATCHED) { denied { policy.requireCopy("Open") } }
        policy.respond(old, true)
        policy.update(TemporaryCopyMode.BLOCK)
        next.await()
        assertNull(policy.prompt.value)
    }

    private suspend fun denied(request: suspend () -> Unit) {
        try {
            request()
            fail("Expected a refusal")
        } catch (_: StorageException) { }
    }
}
