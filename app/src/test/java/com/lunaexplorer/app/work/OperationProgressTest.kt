package com.lunaexplorer.app.work

import com.lunaexplorer.core.*
import org.junit.Assert.*
import org.junit.Test

class OperationProgressTest {
    private val first = NodeRef("local", "file1")
    private val second = NodeRef("local", "file2")
    private val request = OperationRequest(type = OperationType.COPY, sources = listOf(first, second))

    @Test fun `parallel transfer speed combines interleaved streams without estimating from one file`() {
        var time = 0L
        val tracker = OperationProgressTracker(request) { time }
        val chunk = OperationEvent.Progress(request.id, first, "one", 0, 8192, 0, 2, activeFiles = 2)
        tracker.record(chunk)
        time += 500
        tracker.record(chunk.copy(source = second, currentName = "two", bytesCopied = 2048, phaseBytes = 2048))
        time += 500
        tracker.record(chunk.copy(bytesCopied = 1024, phaseBytes = 1024))
        with(tracker.updates.value) {
            assertEquals(3072L, transferred)
            assertEquals(3072L, bytesPerSecond)
            assertNull(secondsLeft)
        }
    }

    @Test fun `cleanup measures removed items independently of the interrupted transfer`() {
        var time = 0L
        val tracker = OperationProgressTracker(request) { time }
        tracker.record(OperationEvent.Progress(request.id, first, "one", 2048, 4096, 0, 2))
        val progress = OperationEvent.Progress(request.id, first, "", 2048, null, 0, 2,
            ProgressPhase.CLEANING_UP, phaseBytes = 0, counts = OperationCounts(0, 10))
        tracker.record(progress)
        time += 2000
        tracker.record(progress.copy(counts = OperationCounts(4, 10)))
        with(tracker.updates.value) {
            assertTrue(cleanup)
            assertEquals(2048L, transferred)
            assertEquals(40, percent)
            assertEquals(2.0, itemsPerSecond)
            assertEquals(3L, secondsLeft)
        }
    }

    @Test fun `deletion tracks confirmed items separately from selection progress and scan time`() {
        var time = 0L
        val tracker = OperationProgressTracker(request.copy(type = OperationType.DELETE)) { time }
        val scan = OperationEvent.Progress(request.id, first, "folder", 0, null, 0, 2,
            ProgressPhase.SCANNING, counts = OperationCounts(8))
        tracker.record(scan)
        assertNull(tracker.updates.value.percent)
        assertTrue(tracker.updates.value.heading.contains("8"))
        time += 30_000
        tracker.record(scan.copy(phase = ProgressPhase.DELETING, counts = OperationCounts(0, 8)))
        repeat(4) { index ->
            val child = NodeRef("local", "child$index")
            time += 500
            tracker.record(OperationEvent.SourceChanged(request.id, child, counts = OperationCounts(index + 1, 8)))
            tracker.record(OperationEvent.Journal(request.id, JournalPhase.DELETING_SOURCE, child))
        }
        with(tracker.updates.value) {
            assertEquals(50, percent)
            assertEquals(0f, batchFraction)
            assertEquals(2.0, itemsPerSecond)
            assertEquals(2L, secondsLeft)
            assertEquals(0L, transferred)
            assertTrue(heading.contains("4/8") && heading.contains("1/2"))
        }
        tracker.record(scan.copy(source = second, completedItems = 1))
        assertEquals(.5f, tracker.updates.value.batchFraction)
        assertNull(tracker.updates.value.itemsPerSecond)
        assertNull(tracker.updates.value.percent)
    }

    @Test fun `checking and removing items use separate counters and do not carry over to the next selection`() {
        val tracker = OperationProgressTracker(request.copy(type = OperationType.MOVE))
        val check = OperationEvent.Progress(request.id, first, "folder", 8192, null, 0, 2,
            ProgressPhase.CHECKING_DESTINATION, phaseBytes = 0, counts = OperationCounts(5, 8))
        tracker.record(check)
        assertEquals(62, tracker.updates.value.percent)
        tracker.record(OperationEvent.Journal(request.id, JournalPhase.DELETING_SOURCE, first))
        assertNull(tracker.updates.value.counts)
        tracker.record(check.copy(phase = ProgressPhase.DELETING, counts = OperationCounts(0, 8)))
        tracker.record(OperationEvent.SourceChanged(request.id, first, counts = OperationCounts(8, 8)))
        assertEquals(100, tracker.updates.value.percent)
        tracker.record(OperationEvent.Journal(request.id, JournalPhase.DELETING_SOURCE, second))
        assertNull(tracker.updates.value.counts)
        assertEquals(8192L, tracker.updates.value.transferred)
    }

    @Test fun `a new file and its verification have separate rates without counting verification as a second copy`() {
        var millis = 0L
        val tracker = OperationProgressTracker(request) { millis }
        tracker.record(OperationEvent.Started(request.id, 2))
        val chunk = OperationEvent.Progress(request.id, first, "one", 512, 4096, 0, 2)
        tracker.record(chunk)
        millis += 1000
        tracker.record(chunk.copy(bytesCopied = 2048, phaseBytes = 2048))
        with(tracker.updates.value) {
            assertEquals(50, percent)
            assertEquals(1536L, bytesPerSecond)
            assertEquals(2L, secondsLeft)
        }
        tracker.record(chunk.copy(bytesCopied = 4096, phase = ProgressPhase.VERIFYING, phaseBytes = 1024))
        with(tracker.updates.value) {
            assertEquals(25, percent)
            assertEquals(4096L, transferred)
            assertNull(bytesPerSecond)
        }
        tracker.record(chunk.copy(bytesCopied = 4096, phase = ProgressPhase.CHECKING_ORIGINAL, phaseBytes = 100))
        assertEquals("Checking original", tracker.updates.value.phase)
        assertEquals(4096L, tracker.updates.value.transferred)
        tracker.record(OperationEvent.Progress(request.id, second, "two", 20, null, 1, 2))
        with(tracker.updates.value) {
            assertEquals(4116L, transferred)
            assertEquals(50, percent)
            assertNull(secondsLeft)
            assertNull(bytesPerSecond)
        }
    }

    @Test fun `members already extracted are not counted again and unknown totals stay indeterminate`() {
        val tracker = OperationProgressTracker(request.copy(type = OperationType.EXTRACT_ARCHIVE))
        tracker.record(OperationEvent.Progress(request.id, first, "file", 4096, null, 3, 0, ProgressPhase.EXTRACTING))
        with(tracker.updates.value) {
            assertNull(fraction)
            assertTrue(position.contains("3"))
            assertEquals(4096L, bytes)
        }
    }

    @Test fun `publishing clears the copy percentage and elapsed estimates`() {
        val tracker = OperationProgressTracker(request)
        tracker.record(OperationEvent.Progress(request.id, first, "file", 100, 100, 0, 1))
        tracker.record(OperationEvent.Journal(request.id, JournalPhase.COMMITTING, first))
        with(tracker.updates.value) {
            assertNull(fraction)
            assertNull(bytesPerSecond)
            assertEquals(100L, transferred)
        }
    }

    @Test fun `deferred removal revisits earlier sources but a new procedure step copies them again`() {
        val tracker = OperationProgressTracker(request)
        val copied = OperationEvent.Progress(request.id, first, "one", 40, 40, 0, 2)
        tracker.record(copied)
        tracker.record(OperationEvent.Progress(request.id, second, "two", 70, 70, 1, 2))
        tracker.record(copied.copy(phase = ProgressPhase.DELETING, phaseBytes = 0, phaseTotal = null))
        assertEquals(110L, tracker.updates.value.transferred)
        tracker.step(2)
        tracker.record(OperationEvent.Started(request.id, 1))
        tracker.record(copied.copy(totalItems = 1))
        assertEquals(2, tracker.updates.value.step)
        assertEquals(150L, tracker.updates.value.transferred)
    }
}
