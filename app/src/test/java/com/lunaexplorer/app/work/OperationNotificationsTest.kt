package com.lunaexplorer.app.work

import android.app.Application
import android.app.Notification
import com.lunaexplorer.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class OperationNotificationsTest {
    private val notifications get() = OperationNotifications(RuntimeEnvironment.getApplication())

    @Test fun `recursive vault removal shows a count and percentage without naming the source`() {
        val ref = NodeRef("vault-private", "private-key")
        val request = OperationRequest(type = OperationType.DELETE, sources = listOf(ref))
        val tracker = OperationProgressTracker(request)
        val scanning = OperationEvent.Progress(request.id, ref, "private-name", 0, null, 0, 1,
            ProgressPhase.SCANNING, counts = OperationCounts(4))
        tracker.record(scanning)
        val scan = notifications.build(tracker.updates.value)
        assertTrue(scan.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertTrue("4" in scan.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        tracker.record(scanning.copy(phase = ProgressPhase.DELETING, counts = OperationCounts(0, 4)))
        tracker.record(OperationEvent.SourceChanged(request.id, ref, counts = OperationCounts(1, 4)))
        val notice = notifications.build(tracker.updates.value)
        assertEquals(25, notice.extras.getInt(Notification.EXTRA_PROGRESS))
        assertFalse(notice.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertTrue("1/4" in notice.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        for (notification in listOf(scan, notice)) {
            for (key in listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT))
                assertFalse("private" in notification.extras.getCharSequence(key).toString())
        }
    }

    @Test fun `vault progress shows the phase and bar without disclosing file names`() {
        val ref = NodeRef("vault-123", "secret")
        val request = OperationRequest(type = OperationType.COPY, sources = listOf(ref))
        val tracker = OperationProgressTracker(request)
        tracker.record(OperationEvent.Progress(request.id, ref, "private.jpg", 100, 100, 0, 3,
            ProgressPhase.VERIFYING, 25, 100))
        val notice = notifications.build(tracker.updates.value)
        assertEquals(25, notice.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(100, notice.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertFalse(notice.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        val text = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT)
            .joinToString { notice.extras.getCharSequence(it).toString() }
        assertTrue(text.contains("Verifying") && text.contains("1/3"))
        assertFalse(text.contains("private.jpg"))
        assertEquals(OperationNotifications.ACTION, shadowOf(notice.contentIntent).savedIntent.action)
    }

    @Test fun `unknown sizes show transferred bytes without claiming a percentage`() {
        val ref = NodeRef("local", "abc")
        val tracker = OperationProgressTracker(OperationRequest(type = OperationType.COPY))
        tracker.record(OperationEvent.Progress("test", ref, "photo.jpg", 2048, null, 0, 1))
        val notice = notifications.build(tracker.updates.value)
        assertTrue(notice.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        val text = notice.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertTrue(text.contains("photo.jpg") && text.contains("KiB"))
        assertFalse(text.contains("%"))
    }
}
