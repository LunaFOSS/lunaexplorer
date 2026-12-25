package com.lunaexplorer.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderComparisonTest {
    private val left = MemoryStorageProvider("left")
    private val right = MemoryStorageProvider("right")
    private val registry = ProviderRegistry(listOf(left, right))
    private val comparison = FolderComparison(registry)

    @Test fun `comparison checks and copy readback can be selected independently`() = runBlocking {
        left.file(left.root, "new", "new data")
        right.corruptStageReads = true
        val checked = comparison.compare(left.root, right.root)
            .copyRequest(FolderCopyDirection.LEFT_TO_RIGHT, setOf(listOf("new")), verify = true)
        assertFalse(OperationEngine(registry).run(checked).successful)
        assertNull(right.childRef(right.root, "new"))

        val fast = comparison.compare(left.root, right.root, verifyContents = true)
            .copyRequest(FolderCopyDirection.LEFT_TO_RIGHT, setOf(listOf("new")), verify = false)
        assertTrue(OperationEngine(registry).run(fast).successful)
        assertEquals("new data", right.text(checkNotNull(right.childRef(right.root, "new"))))
    }

    @Test fun `names are matched by their full relative path and checksums detect same sized edits`() = runBlocking {
        val leftNested = left.folder(left.root, "{date}")
        val rightNested = right.folder(right.root, "{date}")
        left.file(leftNested, "same-name.txt", "abc")
        right.file(rightNested, "same-name.txt", "xyz")
        left.file(left.root, "same-name.txt", "root")
        right.file(right.root, "other.txt", "right")
        left.file(left.root, ".hidden", "hidden")

        val fast = comparison.compare(left.root, right.root, includeHidden = false)
        assertEquals(mapOf(
            listOf("{date}", "same-name.txt") to FolderDifferenceKind.MATCH,
            listOf("same-name.txt") to FolderDifferenceKind.LEFT_ONLY,
            listOf("other.txt") to FolderDifferenceKind.RIGHT_ONLY,
        ), fast.rows.associate { it.path to it.kind })

        val checked = comparison.compare(left.root, right.root, includeHidden = false, verifyContents = true)
        assertEquals(FolderDifferenceKind.CHANGED, checked.rows.single { it.path.size == 2 }.kind)
    }

    @Test fun `selecting a nested missing file creates only its parents and replaces reviewed changed files`() = runBlocking {
        val nested = left.folder(left.root, " a {date} ")
        left.file(nested, " file ", "nested")
        left.file(nested, "skip.txt", "not selected")
        left.file(left.root, "changed.txt", "new")
        right.file(right.root, "changed.txt", "old version")
        right.file(right.root, "keep.txt", "right only")

        val review = comparison.compare(left.root, right.root)
        val request = review.copyRequest(FolderCopyDirection.LEFT_TO_RIGHT, setOf(
            listOf(" a {date} ", " file "), listOf("changed.txt"),
        ))
        val result = OperationEngine(registry).run(request)

        assertTrue(result.outcomes.toString(), result.successful)
        val made = checkNotNull(right.childRef(right.root, " a {date} "))
        assertEquals("nested", right.text(checkNotNull(right.childRef(made, " file "))))
        assertEquals("new", right.text(checkNotNull(right.childRef(right.root, "changed.txt"))))
        assertEquals("right only", right.text(checkNotNull(right.childRef(right.root, "keep.txt"))))
        assertNull(right.childRef(made, "skip.txt"))
        assertFalse(right.hasStages())
    }

    @Test fun `files that changed after the comparison are kept and a newly occupied name is never replaced`() = runBlocking {
        left.file(left.root, "replace.txt", "new version")
        val reviewedTarget = right.file(right.root, "replace.txt", "old")
        val reviewedSource = left.file(left.root, "copy.txt", "new")
        left.file(left.root, "missing.txt", "left")
        val review = comparison.compare(left.root, right.root)
        val request = review.copyRequest(FolderCopyDirection.LEFT_TO_RIGHT, review.rows.mapTo(HashSet()) { it.path })
        right.setText(reviewedTarget, "concurrent edit")
        left.setText(reviewedSource, "changed since review")
        val unexpected = right.file(right.root, "missing.txt", "appeared")

        val result = OperationEngine(registry).run(request)

        assertEquals(listOf(ItemStatus.FAILED, ItemStatus.FAILED, ItemStatus.FAILED), result.outcomes.map { it.status })
        assertEquals("concurrent edit", right.text(reviewedTarget))
        assertEquals("appeared", right.text(unexpected))
        assertNull(right.childRef(right.root, "copy.txt"))
        assertFalse(right.hasStages())
    }

    @Test fun `a file at the other side's folder path blocks it and its children`() = runBlocking {
        val directory = left.folder(left.root, "blocked")
        left.file(directory, "child.txt", "left")
        right.file(right.root, "blocked", "right")

        val review = comparison.compare(left.root, right.root)

        assertEquals(listOf(listOf("blocked"), listOf("blocked", "child.txt")), review.rows.map { it.path })
        assertTrue(review.rows.all { it.kind == FolderDifferenceKind.BLOCKED })
    }

    @Test fun `a digest mismatch cleans the in-place file but reports the created parent`() = runBlocking {
        right.canRename = false
        val sourceParent = left.folder(left.root, "nested")
        val original = left.file(sourceParent, "notes.txt", "original")
        val review = comparison.compare(left.root, right.root)
        val request = review.copyRequest(FolderCopyDirection.LEFT_TO_RIGHT, setOf(listOf("nested", "notes.txt")))
        val target = request.folderCopyTargets.single().copy(sourceSha256 = "0".repeat(64))
        val events = mutableListOf<OperationEvent>()

        val result = OperationEngine(registry).run(request.copy(folderCopyTargets = listOf(target)), onEvent = { events += it })

        assertEquals(ItemStatus.FAILED, result.outcomes.single().status)
        val parent = requireNotNull(right.childRef(right.root, "nested"))
        assertTrue(events.filterIsInstance<OperationEvent.ItemFinished>().any {
            it.outcome.status == ItemStatus.SUCCESS && it.outcome.destination == parent
        })
        assertNull(right.childRef(parent, "notes.txt"))
        assertFalse(right.hasStages())
        assertEquals("original", left.text(original))
    }
}
