package com.lunaexplorer.app.storage

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.media.RingtoneManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CustomSoundsTest {
    private val context: Application get() = ApplicationProvider.getApplicationContext()
    private val source = Uri.parse("content://other.app.audio/document/sound")

    @Test fun `a truncated source removes its pending sound instead of publishing`() = runBlocking {
        val (written, media) = fixtures("audio/mpeg", size = 64)
        val sounds = CustomSounds(context)
        val error = runCatching { sounds.install(source, RingtoneManager.TYPE_ALARM) }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(media.removed)
        assertFalse(media.published)
        assertFalse(written.exists())
    }

    @Test fun `a file without any audio track is never published even if the source reports audio`() = runBlocking {
        val (written, media) = fixtures("audio/mpeg", size = 3)
        val sounds = CustomSounds(context)
        val error = runCatching { sounds.install(source, RingtoneManager.TYPE_ALARM) }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(media.removed)
        assertFalse(media.published)
        assertFalse(written.exists())
    }

    @Test fun `an incoming Luna stream cannot be installed as a public sound`() = runBlocking {
        val uri = Uri.parse("content://0@${context.packageName}.stream/protected")
        val sounds = CustomSounds(context)
        val error = runCatching { sounds.describe(uri) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    private fun fixtures(mimeType: String, size: Long): Pair<File, SoundMedia> {
        val bytes = byteArrayOf(1, 2, 3)
        shadowOf(context.contentResolver).registerInputStreamSupplier(source) { ByteArrayInputStream(bytes) }
        Robolectric.buildContentProvider(SoundDocument::class.java).create(source.authority).get().apply {
            mime = mimeType
            reportedSize = size
        }
        val media = Robolectric.buildContentProvider(SoundMedia::class.java).create(MediaStore.AUTHORITY).get()
        val written = File(context.cacheDir, "registered.mp3")
        media.file = written
        return written to media
    }

    class SoundDocument : ContentProvider() {
        var mime = ""
        var reportedSize = 0L

        override fun onCreate() = true
        override fun getType(uri: Uri) = mime
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?,
            sortOrder: String?): Cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
            addRow(arrayOf<Any>("picked.mp3", reportedSize))
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) = 0
    }

    class SoundMedia : ContentProvider() {
        lateinit var file: File
        var published = false
            private set
        var removed = false
            private set

        override fun onCreate() = true
        override fun getType(uri: Uri) = "audio/mpeg"
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?,
            sortOrder: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?) = uri.buildUpon().appendPath("56").build()
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int {
            removed = true
            file.delete()
            return 1
        }
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int {
            published = values?.getAsInteger(MediaStore.Audio.Media.IS_PENDING) == 0
            return 1
        }
    }
}
