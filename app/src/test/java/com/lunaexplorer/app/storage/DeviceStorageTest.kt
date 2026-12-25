package com.lunaexplorer.app.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.core.content.IntentCompat
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class DeviceStorageTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val primary = Environment.getExternalStorageDirectory()

    @Test fun `system Files starts at the parent of Android data without forcing a separate window`() {
        val path = File(primary, "Android/data").absolutePath
        val intents = DeviceStorage.systemBrowseIntents(context, path)
        val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Android")

        assertEquals(uri, intents.first().data)
        assertNull(intents.last().data)
        for (intent in intents) {
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(DocumentsContract.Document.MIME_TYPE_DIR, intent.type)
            assertEquals(uri, IntentCompat.getParcelableExtra(intent, DocumentsContract.EXTRA_INITIAL_URI, Uri::class.java))
            assertEquals(0, intent.flags and (Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
            assertEquals(0, intent.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        }
    }

    @Test fun `system Files still opens ordinary folders directly`() {
        for (relative in listOf("Android/media", "Download", "Download/Android/data", "Android/database")) {
            val path = File(primary, relative).absolutePath
            val direct = DeviceStorage.systemBrowseIntents(context, path).first()
            assertEquals("primary:$relative", DocumentsContract.getDocumentId(requireNotNull(direct.data)))
            assertEquals(0, direct.flags and (Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
        }
    }

    @Test fun `separate Files windows are opt in and keep the Android parent location`() {
        val path = File(primary, "Android/data").absolutePath
        val intents = DeviceStorage.systemBrowseIntents(context, path, newWindow = true)
        assertEquals("primary:Android", DocumentsContract.getDocumentId(requireNotNull(intents.first().data)))
        for (intent in intents) {
            assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_DOCUMENT != 0)
            assertTrue(intent.flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK != 0)
        }
    }

    @Test fun `only the system browser fallback changes the folder picker target for Android data`() {
        val path = File(primary, "Android/data").absolutePath
        fun initial(intent: Intent) = DocumentsContract.getDocumentId(requireNotNull(
            IntentCompat.getParcelableExtra(intent, DocumentsContract.EXTRA_INITIAL_URI, Uri::class.java)))
        assertEquals("primary:Android", initial(DeviceStorage.pickerIntent(context, path, forSystemBrowser = true)))
        assertEquals("primary:Android/data", initial(DeviceStorage.pickerIntent(context, path)))
    }

    @Test fun `the folder picker still requests grants at the exact nested folder`() {
        val folder = File(primary, "Download/A #1/100%")
        val picker = DeviceStorage.pickerIntent(context, folder.absolutePath)
        val uri = IntentCompat.getParcelableExtra(picker, DocumentsContract.EXTRA_INITIAL_URI, Uri::class.java)!!
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, picker.action)
        assertEquals("primary:Download/A #1/100%", DocumentsContract.getDocumentId(uri))
        assertEquals(folder, DeviceStorage.pathForExternalDocument(context, uri))
        assertTrue(picker.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
        assertTrue(picker.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0)
    }

    @Test fun `a removable folder uses the volume id and respects path boundaries`() {
        val card = LocalRoot("volume-1234-5678", "Card", File("/storage/card"))
        fun id(path: String) = DeviceStorage.externalDocumentId(path) { listOf(card) }
        assertEquals("1234-5678:", id("/storage/card"))
        assertEquals("1234-5678:Android/data", id("/storage/card/Android/data/"))
        assertNull(id("/storage/card2/Android/data"))
        assertNull(id("/storage/card/../other"))
    }
}
