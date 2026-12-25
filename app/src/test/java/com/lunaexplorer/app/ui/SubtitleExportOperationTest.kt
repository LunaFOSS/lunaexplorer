package com.lunaexplorer.app.ui

import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.work.TransferVerification
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class SubtitleExportOperationTest : RobolectricBrowserUiTest() {
    @Test fun savesGeneratedSubtitleMetadataInTheChosenFolder() {
        awaitListing()
        val files = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java].files }
        val folder = File(fixture.directory, "alpha")
        val destination = requireNotNull(fixture.graph.local.refFor(folder.absolutePath))
        val name = "Captions - metadata.txt"
        val report = "Track: 2\nLanguage: jpn\n\nCue 1\nStart: 1000000 µs\n日本語\n"

        val id = runBlocking { files.saveSubtitle(report, destination, name, sourceVault = null, vaultConfirmed = false) }

        awaitCondition("Subtitle export finished", 30_000) {
            fixture.graph.database.queue.value.any { it.id == id && it.status !in setOf("QUEUED", "RUNNING") }
        }
        assertEquals("SUCCEEDED", fixture.graph.database.queue.value.single { it.id == id }.status)
        assertArrayEquals(report.encodeToByteArray(), File(folder, name).readBytes())
        val request = runBlocking { requireNotNull(fixture.graph.database.request(id)) }
        assertEquals(false, request.verify)
        assertNull(request.expectedSources.single().sha256)
    }

    @Test fun verifiedExportUsesTheOriginalUtf8Digest() {
        awaitListing()
        val files = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java].files }
        val folder = File(fixture.directory, "alpha")
        val destination = requireNotNull(fixture.graph.local.refFor(folder.absolutePath))
        val report = "1\n00:00:00,100 --> 00:00:01,000\n日本語\n"
        val id = runBlocking(TransferVerification(true)) {
            files.saveSubtitle(report, destination, "test.srt", sourceVault = null, vaultConfirmed = false)
        }
        awaitCondition("Verified subtitle export finished", 30_000) {
            fixture.graph.database.queue.value.any { it.id == id && it.status == "SUCCEEDED" }
        }
        val request = runBlocking { requireNotNull(fixture.graph.database.request(id)) }
        assertEquals(true, request.verify)
        assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(report.encodeToByteArray()).toHexString(),
            request.expectedSources.single().sha256)
        assertArrayEquals(report.encodeToByteArray(), File(folder, "test.srt").readBytes())
    }
}
