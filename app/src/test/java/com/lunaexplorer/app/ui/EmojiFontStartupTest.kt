package com.lunaexplorer.app.ui

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.pm.ResolveInfo
import android.content.pm.Signature
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import androidx.emoji2.text.EmojiCompat
import androidx.startup.InitializationProvider
import com.lunaexplorer.app.LunaApplication
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(application = LunaApplication::class, sdk = [28, 35])
class EmojiFontStartupTest {
    @get:Rule val harness = BrowserViewModelHarness().startingWith {
        // Robolectric does not start the manifest provider that owns the process lifecycle.
        val app = RuntimeEnvironment.getApplication()
        InitializationProvider().attachInfo(app, app.packageManager.resolveContentProvider("${app.packageName}.androidx-startup", 0))
    }.withSession {
        it.copy(preferences = it.preferences.copy(requestEmojiFontOnStartup = true))
    }

    @After fun resetEmojiCompat() { EmojiCompat.reset(null as EmojiCompat?) }

    @Test fun `a saved opt-in requests only the emoji font on first foreground startup`() {
        val packageName = "test.system.fonts"
        val authority = "test.fonts"
        val application = ApplicationInfo().apply {
            this.packageName = packageName
            flags = ApplicationInfo.FLAG_SYSTEM
        }
        val info = ProviderInfo().apply {
            this.packageName = packageName
            this.authority = authority
            name = "FontProvider"
            applicationInfo = application
            exported = true
        }
        val pm = shadowOf(harness.application.packageManager)
        pm.installPackage(PackageInfo().apply {
            this.packageName = packageName
            applicationInfo = application
            providers = arrayOf(info)
            signatures = arrayOf(Signature(byteArrayOf(1, 2, 3)))
        })
        pm.addResolveInfoForIntent(Intent("androidx.content.action.LOAD_EMOJI_FONT"), ResolveInfo().apply { providerInfo = info })
        val fonts = FontProvider().apply { attachInfo(harness.application, info) }
        ShadowContentResolver.registerProviderInternal(authority, fonts)
        assertTrue(harness.awaitUntil(rounds = 2_000) { harness.state.ready })
        assertTrue(fonts.queries.isEmpty())

        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val looper = shadowOf(Looper.getMainLooper())
            looper.idleFor(Duration.ofSeconds(1))
            assertEquals(listOf("emojicompat-emoji-font"), fonts.queries.poll(5, TimeUnit.SECONDS))
            activity.pause().stop()
            looper.idleFor(Duration.ofSeconds(1))
            activity.restart().start().resume()
            looper.idleFor(Duration.ofSeconds(1))
            assertTrue(fonts.queries.isEmpty())
        } finally { activity.pause().stop().destroy() }
    }

    private class FontProvider : ContentProvider() {
        val queries = LinkedBlockingQueue<List<String>>()
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?,
            sortOrder: String?): MatrixCursor {
            queries.add(selectionArgs.orEmpty().toList())
            return MatrixCursor(projection.orEmpty())
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    }
}
