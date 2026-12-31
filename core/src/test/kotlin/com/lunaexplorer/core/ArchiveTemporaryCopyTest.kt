package com.lunaexplorer.core

import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchiveTemporaryCopyTest {
    @get:Rule val temporary = TemporaryFolder()

    private val storage = MemoryStorageProvider("local")
    private val members = mapOf("note.txt" to "original".toByteArray())
    private val purposes = mutableListOf<String>()
    private val blocked = StorageException(StorageError.PERMISSION, "Temporary copies are disabled")

    private fun refuse(purpose: String) {
        assertTrue(temporary.root.listFiles().orEmpty().isEmpty())
        purposes += purpose
        throw blocked
    }

    private suspend fun denied(action: suspend () -> Unit) {
        try {
            action()
            fail("The operation was not blocked")
        } catch (failure: StorageException) {
            assertEquals(StorageError.PERMISSION, failure.reason)
        }
    }

    @Test fun `only a stream that needs seeking asks to make a local copy for browsing`() = runBlocking {
        val stream = ByteSource("notes.7z", sevenZBytes(members), seekable = false)
        val plain = ByteSource("notes.zip", jdkZipBytes(members), seekable = false, id = "plain")
        val registry = ProviderRegistry(listOf(stream, plain))
        val archives = ArchiveProvider({ registry }, stagingDirectory = temporary.root, beforeCopy = { refuse(it) })
        assertEquals(listOf("note.txt"), archives.names(archives.open(plain.ref, plain.name)))
        assertTrue(purposes.isEmpty())
        denied { archives.open(stream.ref, stream.name) }
        assertEquals(1, purposes.size)
        assertEquals(0, stream.streamOpens)
    }

    @Test fun `extracting without a channel and extracting before deletion both ask before creating anything`() = runBlocking {
        val stream = ByteSource("notes.zip", jdkZipBytes(members), seekable = false)
        val direct = ByteSource("notes.zip", jdkZipBytes(members), id = "direct")
        val engine = ArchiveEngine(ProviderRegistry(listOf(storage, stream, direct)), stagingDirectory = temporary.root,
            beforeCopy = { refuse(it) })
        denied { engine.extract(stream.ref, storage.root, "new").last() }
        denied { engine.extract(direct.ref, storage.root, "new", onStagedSource = { _, _ -> fail() }).last() }
        assertEquals(2, purposes.size)
        assertNull(storage.childRef(storage.root, "new"))
        assertEquals(0, stream.streamOpens)
        assertEquals(0, direct.streamOpens)
        assertTrue(engine.extract(direct.ref, storage.root, "new").last().complete)
        assertEquals(0, direct.openHandles)
        assertEquals(2, purposes.size)
    }

    @Test fun `denying a ZIP member or rewrite leaves no scratch files or pending changes`() = runBlocking {
        val zip = storage.file(storage.root, "notes.zip", "")
        val original = jdkZipBytes(members)
        storage.openWrite(zip).use { it.write(original) }
        val registry = ProviderRegistry(listOf(storage))
        val archives = ArchiveProvider({ registry }, stagingDirectory = temporary.root, beforeCopy = { refuse(it) })
        val root = archives.open(zip, "notes.zip")
        denied { archives.create(root, "added", directory = false) }
        denied { archives.rename(archives.entryNamed(root, "note.txt").ref, "renamed.txt") }
        assertEquals(2, purposes.size)
        assertEquals(1, purposes.distinct().size)
        assertEquals(listOf("note.txt"), archives.names(root))
        assertArrayEquals(original, storage.openRead(zip).use { it.readBytes() })
        assertTrue(temporary.root.listFiles().orEmpty().isEmpty())

        // A caller's consent can never allow vault bytes to reach the ZIP scratch area.
        val failure = runCatching {
            withContext(StorageRun(sourcesContainVaultData = true)) {
                archives.create(root, "private", directory = false)
            }
        }.exceptionOrNull()
        assertTrue(failure is StorageException && failure.reason == StorageError.UNSUPPORTED)
        val mixed = StorageRun(sourcesContainVaultData = true)
        withContext(mixed) { archives.rename(archives.entryNamed(root, "note.txt").ref, "renamed.txt") }
        val refused = runCatching { archives.flush(mixed) }.exceptionOrNull()
        assertTrue(refused is StorageException && refused.reason == StorageError.UNSUPPORTED)
        assertEquals(2, purposes.size)
        assertEquals(listOf("note.txt"), archives.names(root))
    }

    @Test fun `vault copy prohibitions apply before asking the user`() = runBlocking {
        val vault = ByteSource("notes.zip", jdkZipBytes(members), seekable = false, id = "vault-test")
        val registry = ProviderRegistry(listOf(vault, storage))
        val engine = ArchiveEngine(registry, stagingDirectory = temporary.root, beforeCopy = { refuse(it) })
        val archives = ArchiveProvider({ registry }, stagingDirectory = temporary.root, beforeCopy = { refuse(it) })
        suspend fun unsupported(action: suspend () -> Unit) {
            val failure = runCatching { action() }.exceptionOrNull()
            assertTrue(failure is StorageException && failure.reason == StorageError.UNSUPPORTED)
        }
        val rewriter = ArchiveRewriter(registry, scratchDirectory = temporary.root, beforeCopy = { refuse(it) })
        unsupported { rewriter.rewrite(vault.ref, ArchiveEdits(removed = setOf("note.txt"))).last() }
        unsupported { archives.open(vault.ref, vault.name) }
        unsupported { engine.extract(vault.ref, storage.root, null).last() }
        unsupported { engine.extract(vault.ref, storage.root, null, onStagedSource = { _, _ -> fail() }).last() }
        assertTrue(purposes.isEmpty())
        assertEquals(0, vault.streamOpens)
    }
}
