package com.lunaexplorer.core

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProcedureCopyChangesTest {
    @get:Rule val temporary = TemporaryFolder()
    private val storage = MemoryStorageProvider("device")
    private val registry = ProviderRegistry(listOf(storage))
    private val source = storage.folder(storage.root, "source")
    private val destination = storage.folder(storage.root, "destination")
    private val history = History()

    @Test fun `backup readback is optional and enabling it checks earlier unverified destinations once`() = runBlocking {
        storage.file(source, "data", "source")
        var destinationReads = 0
        val counted = object : StorageProvider by storage {
            override suspend fun openRead(ref: NodeRef) = storage.openRead(ref).also {
                if (storage.under(ref, destination)) destinationReads++
            }
        }
        val providers = ProviderRegistry(listOf(counted))
        val step = step()
        assertTrue(run(step, providers).successful)
        assertTrue(run(step, providers).outcomes.isEmpty())
        assertEquals(0, destinationReads)

        val verified = step.copy(verify = true)
        assertEquals(CopyChangesAction.CHECK, preview(verified).rows.single().action)
        assertTrue(run(verified, providers).outcomes.isEmpty())
        assertEquals(1, destinationReads)
        assertTrue(run(verified, providers).outcomes.isEmpty())
        assertEquals(1, destinationReads)
    }

    @Test fun `a size change needs only one source read and still checks the backup before replacing it`() = runBlocking {
        val file = storage.file(source, "data", "first")
        val step = step()
        assertTrue(run(step).successful)
        val previous = requireNotNull(storage.childRef(destination, "data"))
        storage.setText(file, "now larger")
        val reads = mutableListOf<NodeRef>()
        val counted = object : StorageProvider by storage {
            override suspend fun openRead(ref: NodeRef) = storage.openRead(ref).also { reads += ref }
        }

        assertTrue(run(step, ProviderRegistry(listOf(counted))).successful)
        assertEquals(1, reads.count { it == file })
        assertEquals(1, reads.count { it == previous })
        assertEquals("now larger", storage.text(requireNotNull(storage.childRef(destination, "data"))))
        assertTrue(run(step).outcomes.isEmpty())
    }

    @Test fun `a queued size change protects destination edits even with identical metadata and readback off`() = runBlocking {
        val file = storage.file(source, "data", "first")
        val step = step()
        assertTrue(run(step).successful)
        val previous = requireNotNull(storage.childRef(destination, "data"))
        storage.setText(file, "now larger")
        val execution = ProcedureExecution(ProcedurePlanner(registry, copyHistory = history), OperationEngine(registry))
        val request = OperationRequest(type = OperationType.PROCEDURE, procedureId = "backup",
            steps = listOf(step), verify = false)
        val result = execution.run(request, onStep = { _, _ -> }, onEvent = {}, onOperation = {
            storage.openWrite(previous).use { it.write("other".toByteArray()) }
        })

        assertFalse(result.successful)
        assertEquals("other", storage.text(previous))
        assertFalse(storage.hasStages())
    }

    @Test fun `an inherited verification failure leaves no backup baseline`() = runBlocking {
        storage.file(source, "data", "source")
        storage.corruptStageReads = true
        val step = step()
        val execution = ProcedureExecution(ProcedurePlanner(registry, copyHistory = history), OperationEngine(registry))
        val request = OperationRequest(type = OperationType.PROCEDURE, procedureId = "backup",
            steps = listOf(step), verify = true)
        val result = execution.run(request, onStep = { _, _ -> }, onEvent = {})

        assertFalse(result.successful)
        assertNull(storage.childRef(destination, "data"))
        assertTrue(history.readCopies(CopyChangesScope("backup", step.id, source, destination)).isEmpty())
    }

    @Test fun `later backups copy changed files only and preserve destination-only files`() = runBlocking {
        val nested = storage.folder(source, "photos")
        val changed = storage.file(nested, "picture.jpg", "first")
        storage.file(nested, "preview.tmp", "excluded")
        val private = storage.folder(source, "private")
        storage.file(private, "excluded.txt", "excluded")
        storage.file(source, "unchanged.txt", "same")
        val extra = storage.file(destination, "extra.txt", "keep")
        val step = step(ProcedureCopyChanges(exclusions = listOf("*.tmp", "private")))
        val initial = preview(step)
        assertEquals(listOf(listOf("photos", "picture.jpg"), listOf("unchanged.txt")), initial.rows.map { it.path })
        assertEquals(1, initial.destinationOnly)
        assertNull(storage.childRef(destination, "photos"))

        assertTrue(run(step).successful)
        val backedUpPhotos = storage.childRef(destination, "photos")!!
        assertNull(storage.childRef(backedUpPhotos, "preview.tmp"))
        assertNull(storage.childRef(destination, "private"))
        assertEquals("keep", storage.text(extra))
        storage.setText(changed, "changed photo")
        assertEquals(listOf(CopyChangesRow(listOf("photos", "picture.jpg"), CopyChangesAction.UPDATE)), preview(step).rows)
        assertEquals(1, preview(step).unchanged)

        val second = run(step)
        assertTrue(second.successful)
        assertEquals(listOf(changed), second.outcomes.map { it.source })
        assertEquals("changed photo", storage.text(storage.childRef(backedUpPhotos, "picture.jpg")!!))
        assertEquals("keep", storage.text(extra))
        assertTrue(run(step).outcomes.isEmpty())
    }

    @Test fun `overlapping edits are conflicts and separately changed files still back up`() = runBlocking {
        val conflict = storage.file(source, "conflict.txt", "baseline")
        val safe = storage.file(source, "safe.txt", "baseline")
        val step = step()
        assertTrue(run(step).successful)
        val editedBackup = storage.childRef(destination, "conflict.txt")!!
        storage.setText(editedBackup, "destination edit")
        storage.setText(conflict, "source edit")
        storage.setText(safe, "safe update")

        val result = run(step)

        assertFalse(result.successful)
        assertEquals(listOf(ItemStatus.SUCCESS, ItemStatus.CONFLICT), result.outcomes.map { it.status })
        assertEquals("destination edit", storage.text(editedBackup))
        assertEquals("safe update", storage.text(storage.childRef(destination, "safe.txt")!!))
        assertEquals("source edit", storage.text(conflict))
        assertEquals(1, result.steps.single().outputCount)
    }

    @Test fun `preexisting files are adopted only after equal contents and protect untracked edits`() = runBlocking {
        val equal = storage.file(source, "equal.txt", "equal")
        val different = storage.file(source, "different.txt", "left")
        storage.file(destination, "equal.txt", "equal")
        val independent = storage.file(destination, "different.txt", "rght")
        val step = step()

        assertEquals(setOf(CopyChangesAction.CHECK), preview(step).rows.mapTo(mutableSetOf()) { it.action })
        assertEquals(listOf(different), run(step).outcomes.map { it.source })
        assertEquals("rght", storage.text(independent))
        storage.setText(equal, "now larger")
        assertEquals(listOf(equal, different), run(step).outcomes.map { it.source })
        assertEquals("now larger", storage.text(storage.childRef(destination, "equal.txt")!!))
        assertEquals("rght", storage.text(independent))
    }

    @Test fun `scoped backups preserve relative paths and skip out of scope conflicts`() = runBlocking {
        storage.file(source, "top", "top")
        val nested = storage.folder(source, "nested")
        storage.file(nested, "inside", "inside")
        storage.file(nested, "skip.tmp", "skip")
        val shallow = step(ProcedureCopyChanges(listOf("*.tmp"))).copy(folderDepth = ProcedureDepth.TOP_LEVEL)
        val guarded = object : StorageProvider by storage {
            override fun list(parent: NodeRef, complete: Boolean) = storage.list(parent, complete).also {
                assertNotEquals(nested, parent)
            }
        }
        assertEquals(listOf(listOf("top")), preview(shallow).rows.map { it.path })
        assertTrue(run(shallow, ProviderRegistry(listOf(guarded))).successful)
        assertNull(storage.childRef(destination, "nested"))
        val existing = requireNotNull(storage.childRef(destination, "top"))
        storage.setText(existing, "independent changes")

        val nestedOnly = shallow.copy(folderDepth = ProcedureDepth.SUBFOLDERS_ONLY)
        assertEquals(listOf(listOf("nested", "inside")), preview(nestedOnly).rows.map { it.path })
        assertTrue(run(nestedOnly).successful)
        assertEquals("independent changes", storage.text(existing))
        val target = requireNotNull(storage.childRef(destination, "nested"))
        assertEquals("inside", storage.text(requireNotNull(storage.childRef(target, "inside"))))
        assertNull(storage.childRef(target, "skip.tmp"))
    }

    @Test fun `backup refuses a destination within the source before any copy`() = runBlocking {
        val nested = storage.folder(source, "nested")
        storage.file(source, "source.txt", "file")
        val result = run(step().copy(destination = ProcedureLocation(nested)))
        assertFalse(result.successful)
        assertNull(storage.childRef(nested, "source.txt"))
    }

    @Test fun `backup refuses a nested alias across providers before listing either folder`() = runBlocking {
        val sourceDirectory = temporary.newFolder()
        val destinationDirectory = sourceDirectory.resolve("alias").apply { mkdir() }
        val aliasStorage = MemoryStorageProvider("alias")
        val sourceProvider = object : StorageProvider by storage, LocalPathComparison {
            override fun localPathForComparison(ref: NodeRef): File? = sourceDirectory.takeIf { ref == source }
        }
        val destinationProvider = object : StorageProvider by aliasStorage, LocalPathComparison {
            override fun localPathForComparison(ref: NodeRef): File? = destinationDirectory.takeIf { ref == aliasStorage.root }
        }
        val providers = ProviderRegistry(listOf(sourceProvider, destinationProvider))
        storage.file(source, "data.txt", "file")

        val result = run(step().copy(destination = ProcedureLocation(aliasStorage.root)), providers)

        assertFalse(result.successful)
        assertEquals(0, storage.listings)
        assertEquals(0, aliasStorage.listings)
        assertNull(aliasStorage.childRef(aliasStorage.root, "data.txt"))
    }

    private fun step(options: ProcedureCopyChanges = ProcedureCopyChanges()) = ProcedureStep(
        sources = listOf(ProcedureSource(ProcedureLocation(source))),
        destination = ProcedureLocation(destination),
        copyChanges = options,
    )

    private suspend fun preview(step: ProcedureStep) = checkNotNull(
        ProcedurePreview(registry, copies = history).inspect(listOf(step), procedureId = "backup").single().copyChanges,
    )

    private suspend fun run(step: ProcedureStep, providers: ProviderRegistry = registry): ProcedureExecutionResult =
        ProcedureExecution(ProcedurePlanner(providers, copyHistory = history), OperationEngine(providers))
            .run(OperationRequest(type = OperationType.PROCEDURE, procedureId = "backup", steps = listOf(step)),
                onStep = { _, _ -> }, onEvent = {})

    private class History : CopyChangesHistory {
        private val copies = mutableMapOf<CopyChangesScope, MutableMap<List<String>, ComparedCopy>>()
        override suspend fun readCopies(scope: CopyChangesScope) = copies[scope].orEmpty()
        override suspend fun rememberCopies(scope: CopyChangesScope, copies: List<ComparedCopy>) {
            this.copies.getOrPut(scope, ::mutableMapOf).putAll(copies.associateBy { it.path })
        }
    }
}
