package com.lunaexplorer.app

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.media.MediaFormat
import android.media.RingtoneManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.content.IntentCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.lunaexplorer.app.storage.FakeShareProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaExtractor
import org.robolectric.shadows.util.DataSource
import java.io.File
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class CustomSoundPickerTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val temporary = TemporaryFolder()

    @Test fun browsingForAudioPublishesTheChosenAlarmOnlyOnConfirmation() = saveSound(verify = false)

    @Test fun verificationOfABrowsedSoundReadsItBackBeforePublication() = saveSound(verify = true)

    private fun saveSound(verify: Boolean) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "Morning demo.wav"
        val audio = "wave fixture".toByteArray()
        val sourceUri = Uri.parse("content://${FakeShareProvider.AUTHORITY}/document/audio")
        FakeShareProvider.reset()
        FakeShareProvider.name = name
        FakeShareProvider.size = audio.size.toLong()
        FakeShareProvider.type = "audio/wav"
        FakeShareProvider.file = temporary.newFile("source.wav").apply { writeBytes(audio) }
        Robolectric.buildContentProvider(FakeShareProvider::class.java).create(FakeShareProvider.AUTHORITY)
        val catalog = Robolectric.buildContentProvider(SharedAudio::class.java).create(MediaStore.AUTHORITY).get()
        catalog.file = temporary.newFile("media.wav")
        ShadowMediaExtractor.addTrack(DataSource.toDataSource(context, SharedAudio.sound, null),
            MediaFormat.createAudioFormat("audio/raw", 8_000, 1), audio)
        val request = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).setClass(context, RingtonePickerActivity::class.java)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALARM)
        ActivityScenario.launchActivityForResult<RingtonePickerActivity>(request).use { scenario ->
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Browse files…").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Files chosen with Browse files may fail in apps that require system sounds.").assertExists()
            compose.onNodeWithText("Verify (SHA-256)").assertDoesNotExist()
            compose.onNodeWithText("Browse files…").performClick()
            scenario.onActivity { activity ->
                val browse = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
                assertEquals(Intent.ACTION_OPEN_DOCUMENT, browse.intent.action)
                assertTrue(browse.intent.hasCategory(Intent.CATEGORY_OPENABLE))
                val types = browse.intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES).orEmpty().toList() +
                    listOfNotNull(browse.intent.type)
                assertTrue("audio/*" in types)
                assertTrue("application/ogg" in types)
                val chosen = Intent().setData(sourceUri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                assertTrue(activity.activityResultRegistry.dispatchResult(browse.requestCode, Activity.RESULT_OK, chosen))
            }

            compose.waitUntil(10_000) { compose.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty() }
            assertNull(catalog.savedName)
            if (verify) compose.onNodeWithText("Verify (SHA-256)").performClick()
            compose.onNodeWithText("Use sound").performClick()
            compose.waitUntil(10_000) {
                var finishing = false
                scenario.onActivity { finishing = it.isFinishing }
                finishing
            }
            val result = scenario.result
            assertEquals(Activity.RESULT_OK, result.resultCode)
            assertTrue(catalog.published)
            assertEquals(if (verify) 1 else 0, catalog.reads)
            val data = requireNotNull(result.resultData)
            assertEquals(SharedAudio.sound, IntentCompat.getParcelableExtra(data, RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java))
            assertEquals(SharedAudio.sound, data.clipData?.getItemAt(0)?.uri)
            assertTrue(data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(name, catalog.savedName)
            assertTrue(catalog.folder.orEmpty().startsWith("Alarms"))
            assertArrayEquals(audio, catalog.file.readBytes())
        }
    }

    class SharedAudio : ContentProvider() {
        lateinit var file: File
        @Volatile var savedName: String? = null
        @Volatile var folder: String? = null
        @Volatile var published = false
        @Volatile var reads = 0

        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?,
            sortOrder: String?): Cursor = MatrixCursor(requireNotNull(projection))
        override fun canonicalize(uri: Uri): Uri = uri
        override fun getType(uri: Uri): String = "audio/wav"
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (uri != sound) throw FileNotFoundException()
            if (mode == "r") reads++
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri {
            require(uri == MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY))
            val entry = requireNotNull(values)
            savedName = entry.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)
            folder = entry.getAsString(MediaStore.MediaColumns.RELATIVE_PATH)
            assertEquals(1, entry.getAsInteger(MediaStore.MediaColumns.IS_PENDING)?.toInt())
            return sound
        }
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int {
            require(uri == sound)
            published = values?.getAsInteger(MediaStore.MediaColumns.IS_PENDING) == 0
            return 1
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 1

        companion object {
            val sound: Uri = Uri.parse("content://media/external_primary/audio/media/57")
        }
    }
}
