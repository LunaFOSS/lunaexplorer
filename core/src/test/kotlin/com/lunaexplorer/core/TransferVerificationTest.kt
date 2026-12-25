package com.lunaexplorer.core

import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TransferVerificationTest {
    private val data = MemoryStorageProvider("files")
    private val original = data.file(data.root, "notes", "12345")
    private val destination = data.folder(data.root, "new")
    private val copy = OperationRequest(type = OperationType.COPY, sources = listOf(original), destination = destination)
    private var sourceReads = 0
    private var outputReads = 0
    private val readRefs = mutableListOf<NodeRef>()
    private val provider = object : StorageProvider by data {
        override suspend fun openRead(ref: NodeRef): InputStream {
            readRefs += ref
            if (ref == original) sourceReads++ else outputReads++
            return data.openRead(ref)
        }
    }
    private val engine = OperationEngine(ProviderRegistry(listOf(provider)))

    @Test fun `archive readback follows the switch independently of source deletion`() = runBlocking {
        for (delete in listOf(false, true)) {
            for (verify in listOf(true, false)) {
                val name = "archive-$delete-$verify.zip"
                val file = data.file(data.root, "input-$delete-$verify", "hello")
                readRefs.clear()
                val create = copy.copy(type = OperationType.CREATE_ARCHIVE, sources = listOf(file), name = name,
                    archive = ArchiveSpec(), verify = verify, deleteAfterArchive = delete)
                val events = mutableListOf<OperationEvent.Progress>()
                val made = engine.run(create) { if (it is OperationEvent.Progress) events += it }
                assertTrue(made.successful)
                assertEquals(!delete, data.exists(file))
                assertEquals(if (delete) 2 else 1, readRefs.count { it == file })
                assertEquals(if (verify) 1 else 0, readRefs.count { it != file })
                assertEquals(verify, events.any { it.phase == ProgressPhase.VERIFYING })
                val archive = requireNotNull(made.outcomes.single().destination)
                val extract = create.copy(type = OperationType.EXTRACT_ARCHIVE, name = null, sources = listOf(archive))
                readRefs.clear()
                events.clear()
                assertTrue(engine.run(extract) { if (it is OperationEvent.Progress) events += it }.successful)
                assertEquals(!delete, data.exists(archive))
                if (delete) assertEquals(2, readRefs.count { it == archive })
                assertEquals(if (verify) 1 else 0, readRefs.count { it != archive })
                assertEquals(verify, events.any { it.phase == ProgressPhase.VERIFYING })
                assertEquals("hello", data.text(requireNotNull(data.childRef(destination, "input-$delete-$verify"))))
            }
        }
    }

    @Test fun `extracting over an existing file checks staging only once if requested`() = runBlocking {
        val create = copy.copy(type = OperationType.CREATE_ARCHIVE, name = "notes.zip", archive = ArchiveSpec())
        val archive = requireNotNull(engine.run(create).outcomes.single().destination)
        val extract = copy.copy(type = OperationType.EXTRACT_ARCHIVE, sources = listOf(archive), destination = data.root)
        for (verify in listOf(false, true)) {
            readRefs.clear()
            assertTrue(engine.run(extract.copy(verify = verify)).successful)
            assertEquals(if (verify) 1 else 0, readRefs.count { it != archive })
        }
    }

    @Test fun `a default copy reads the original once without reading back or claiming verification`() = runBlocking {
        val events = mutableListOf<OperationEvent>()
        val result = engine.run(copy) { events += it }
        assertTrue(result.successful)
        assertEquals("12345", data.text(result.outcomes.single().destination!!))
        assertEquals(1, sourceReads)
        assertEquals(0, outputReads)
        assertFalse(events.filterIsInstance<OperationEvent.Journal>().any { it.phase == JournalPhase.VERIFIED })
        val progress = events.filterIsInstance<OperationEvent.Progress>()
        assertTrue(progress.all { it.phase == ProgressPhase.COPYING })
        assertEquals(5L, progress.last().bytesCopied)
    }

    @Test fun `an unchecked move with stable metadata does not read either file twice`() = runBlocking {
        assertTrue(engine.run(copy.copy(type = OperationType.MOVE, verify = false)).successful)
        assertFalse(data.exists(original))
        assertEquals(1, sourceReads)
        assertEquals(0, outputReads)
    }

    @Test fun `verified move checks destination once and only rehashes source at removal`() = runBlocking {
        val progress = mutableListOf<OperationEvent.Progress>()
        assertTrue(engine.run(copy.copy(type = OperationType.MOVE, verify = true)) {
            if (it is OperationEvent.Progress) progress += it
        }.successful)
        val checking = progress.single { it.phase == ProgressPhase.CHECKING_ORIGINAL }
        assertEquals(5L, checking.phaseTotal)
        assertEquals(5L, checking.bytesCopied)
        assertEquals(2, sourceReads)
        assertEquals(1, outputReads)
    }

    @Test fun `unchecked writes still reject a short destination before replacing a file`() = runBlocking {
        val old = data.file(destination, "notes", "old")
        val short = object : StorageProvider by provider {
            override suspend fun openWrite(ref: NodeRef) = object : OutputStream() {
                override fun write(b: Int) = Unit
            }
        }
        val result = OperationEngine(ProviderRegistry(listOf(short))).run(copy.copy(type = OperationType.MOVE,
            conflictPolicy = ConflictPolicy.REPLACE, verify = false))
        assertFalse(result.successful)
        assertEquals("old", data.text(old))
        assertTrue(data.exists(original))
        assertFalse(data.hasStages())
    }

    @Test fun `an unknown destination size cannot hide a short write before deleting a source`() = runBlocking {
        val short = object : StorageProvider by provider {
            override suspend fun stat(ref: NodeRef) = data.stat(ref).let {
                if (ref == original || it.directory) it else it.copy(size = null)
            }
            override suspend fun openWrite(ref: NodeRef) = object : OutputStream() {
                override fun write(b: Int) = Unit
            }
        }
        val result = OperationEngine(ProviderRegistry(listOf(short))).run(copy.copy(type = OperationType.MOVE))
        assertFalse(result.successful)
        assertNull(data.childRef(destination, "notes"))
        assertTrue(data.exists(original))
        assertFalse(data.hasStages())
    }

    @Test fun `a verified copy catches a damaged temporary input before publishing`() = runBlocking {
        val expected = ExpectedOperationSource(data.stat(original)).copy(sha256 = "00".repeat(32))
        assertFalse(engine.run(copy.copy(expectedSources = listOf(expected), verify = true)).successful)
        assertNull(data.childRef(destination, "notes"))
        assertTrue(data.exists(original))
    }

    @Test fun `a guarded save checks the original without claiming it verified the new file`() = runBlocking {
        val old = data.file(destination, "notes", "older")
        val entry = data.stat(old)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest("older".toByteArray()).toHexString()
        val request = copy.copy(conflictPolicy = ConflictPolicy.REPLACE, name = entry.name, verify = false,
            expectedReplacement = ExpectedReplacement(old, entry.modified, entry.version, 5, digest))
        val phases = mutableListOf<ProgressPhase>()
        val result = engine.run(request) { event ->
            if (event is OperationEvent.Progress) phases += event.phase
            if (event is OperationEvent.Journal && event.phase == JournalPhase.COMMITTING) {
                data.openWrite(old).use { it.write("newer".toByteArray()) }
            }
        }
        assertEquals(StorageError.CONFLICT, result.outcomes.single().error)
        assertEquals("newer", data.text(old))
        assertTrue(ProgressPhase.CHECKING_ORIGINAL in phases)
        assertFalse(ProgressPhase.VERIFYING in phases)
        assertEquals(listOf(original, old), readRefs)
    }

    @Test fun `a replacement during the final source read keeps the original`() = runBlocking {
        val replacing = object : StorageProvider by provider {
            override suspend fun openRead(ref: NodeRef): InputStream {
                val input = provider.openRead(ref)
                if (ref == original && sourceReads == 2) {
                    data.setText(requireNotNull(data.childRef(destination, "notes")), "different")
                }
                return input
            }
        }
        val result = OperationEngine(ProviderRegistry(listOf(replacing))).run(copy.copy(type = OperationType.MOVE, verify = true))
        assertFalse(result.successful)
        assertEquals("12345", data.text(original))
    }

    @Test fun `a late source edit blocks even an unchecked move`() = runBlocking {
        val move = copy.copy(type = OperationType.MOVE, verify = false)
        val result = engine.run(move) {
            if (it is OperationEvent.Progress && it.phase == ProgressPhase.DELETING) data.setText(original, "abcde")
        }
        assertFalse(result.successful)
        assertEquals("abcde", data.text(original))
    }

    @Test fun `checked move refuses to delete a same-size mutation with unchanged metadata`() = runBlocking {
        val move = copy.copy(type = OperationType.MOVE, verify = true)
        val result = engine.run(move) {
            if (it is OperationEvent.Progress && it.phase == ProgressPhase.DELETING)
                data.openWrite(original).use { out -> out.write("abcde".toByteArray()) }
        }
        assertFalse(result.successful)
        assertEquals("abcde", data.text(original))
    }
}
