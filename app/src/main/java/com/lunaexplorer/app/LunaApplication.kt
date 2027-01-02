package com.lunaexplorer.app

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.webkit.WebView
import androidx.annotation.MainThread
import androidx.emoji2.text.DefaultEmojiCompatConfig
import androidx.emoji2.text.EmojiCompat
import androidx.emoji2.text.EmojiCompatInitializer
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import androidx.media3.common.util.Log as MediaLog
import com.lunaexplorer.app.debug.DebugLog
import com.lunaexplorer.app.playback.PLAYBACK_NOTIFICATION_ID
import java.util.logging.Level
import java.util.logging.LogManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LunaApplication : Application() {
    private val appGraph = lazy { AppGraph(this) }
    val graph: AppGraph by appGraph
    private var emojiStartupChecked = false

    @MainThread
    internal fun configureStartupEmojiFont(enabled: Boolean) {
        if (emojiStartupChecked) return
        emojiStartupChecked = true
        if (!enabled) return
        if (Build.VERSION.SDK_INT < 35) {
            EmojiCompatInitializer().create(this)
            return
        }
        // Emoji2 skips font requests on Android 15+ unless explicitly enabled.
        val process = ProcessLifecycleOwner.get()
        process.lifecycleScope.launch {
            process.lifecycle.withResumed { }
            delay(500)
            withContext(Dispatchers.IO) {
                try {
                    val config = DefaultEmojiCompatConfig.create(this@LunaApplication) ?: return@withContext
                    EmojiCompat.init(config.setUseAfterUpdatableSystemFonts(true))
                } catch (_: RuntimeException) {
                    ensureActive()
                }
            }
        }
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // Block provider startup before any dependency's content providers are installed.
        if (Build.VERSION.SDK_INT >= 28) WebView.disableWebView()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (appGraph.isInitialized()) graph.thumbnails.clearVaultThumbnails()
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        if (appGraph.isInitialized()) graph.thumbnails.clearVaultThumbnails()
    }

    // Media3 requests a session ID even when platform diagnostics are disabled.
    override fun getSystemService(name: String): Any? =
        if (Build.VERSION.SDK_INT >= 31 && name == MEDIA_METRICS_SERVICE) null else super.getSystemService(name)

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        if (if (Build.VERSION.SDK_INT >= 28) Process.isIsolated() else Process.myUid() != applicationInfo.uid) return
        MediaLog.setLogLevel(MediaLog.LOG_LEVEL_OFF)
        // OkHttp's startup provider registers its own Android log handlers before Application.onCreate.
        val logs = LogManager.getLogManager()
        for (name in logs.loggerNames) {
            if (name == "okhttp3" || name.startsWith("okhttp3.")) logs.getLogger(name)?.level = Level.OFF
        }
        // Install logging before creating providers or their libraries.
        DebugLog.install(this)
        // No player survives the process, so a playback notification still showing is stale.
        getSystemService(NotificationManager::class.java)?.cancel(PLAYBACK_NOTIFICATION_ID)
    }
}
