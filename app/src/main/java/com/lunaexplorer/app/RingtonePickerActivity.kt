package com.lunaexplorer.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.storage.CustomSounds
import com.lunaexplorer.app.storage.soundDirectory
import com.lunaexplorer.app.ui.ChoiceRow
import com.lunaexplorer.app.ui.LunaTheme
import com.lunaexplorer.app.ui.VaultOverview
import com.lunaexplorer.app.ui.VerifyCheckbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class SoundChoice(val key: String, val label: String, val uri: Uri?, val preview: Uri?)

internal class SoundPickerRequest(intent: Intent) {
    val type = (intent.getIntExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_RINGTONE) and
        RingtoneManager.TYPE_ALL).takeIf { it != 0 } ?: RingtoneManager.TYPE_RINGTONE
    val title = intent.getCharSequenceExtra(RingtoneManager.EXTRA_RINGTONE_TITLE)?.toString() ?: when (type) {
        RingtoneManager.TYPE_ALARM -> "Alarm sound"
        RingtoneManager.TYPE_NOTIFICATION -> "Notification sound"
        else -> "Ringtone"
    }
    private val showDefault = intent.getBooleanExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
    private val showSilent = intent.getBooleanExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
    private val default = IntentCompat.getParcelableExtra(intent, RingtoneManager.EXTRA_RINGTONE_DEFAULT_URI, Uri::class.java)
        ?: requireNotNull(RingtoneManager.getDefaultUri(type))
    private val existing = IntentCompat.getParcelableExtra(intent, RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, Uri::class.java)
    private val hasExisting = intent.hasExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI)

    fun choices(tones: List<SoundChoice>) = buildList {
        if (showDefault) {
            // A caller-supplied default can be returned to its owner without opening it using Luna's permissions.
            val preview = default.takeIf { it in systemDefaults || tones.any { tone -> tone.uri == it } }
            add(SoundChoice("default", "Default", default, preview))
        }
        if (showSilent) add(SoundChoice("silent", "Silent", null, null))
        addAll(tones)
    }

    fun initial(choices: List<SoundChoice>): String? {
        if (!hasExisting) return choices.firstOrNull()?.key
        if (showDefault && existing in systemDefaults) return "default"
        val media = existing?.let(::catalogUri)
        return choices.firstOrNull { it.uri == existing }?.key
            ?: media?.let { id -> choices.firstOrNull { it.uri?.let(::catalogUri) == id }?.key }
    }

    private fun catalogUri(uri: Uri): Uri? {
        if (uri.authority != MediaStore.AUTHORITY) return null
        val path = uri.encodedPath.orEmpty()
        // Android's catalog uses the combined external collection for primary-volume rows.
        val catalogPath = if (path.startsWith("/external_primary/audio/media/"))
            path.replaceFirst("/external_primary/", "/external/") else path
        return uri.buildUpon().encodedPath(catalogPath).clearQuery().build()
    }

    private companion object {
        val systemDefaults = setOf(Settings.System.DEFAULT_RINGTONE_URI, Settings.System.DEFAULT_ALARM_ALERT_URI,
            Settings.System.DEFAULT_NOTIFICATION_URI)
    }
}

private fun installedSounds(context: Context, type: Int): List<SoundChoice> {
    // The Context constructor leaves ownership of the cursor here.
    val manager = RingtoneManager(context.applicationContext).apply { setType(type) }
    return manager.cursor.use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                val uri = manager.getRingtoneUri(cursor.position) ?: continue
                val title = cursor.getString(RingtoneManager.TITLE_COLUMN_INDEX) ?: continue
                add(SoundChoice(uri.toString(), title, uri, uri))
            }
        }
    }
}

class RingtonePickerActivity : FragmentActivity() {
    private var preview: Job? = null
    private val overview = VaultOverview(this)
    private lateinit var appScreenLock: AppScreenLock

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action != RingtoneManager.ACTION_RINGTONE_PICKER) { finish(); return }
        val app = application as LunaApplication
        appScreenLock = AppScreenLock(this, overview, app.graph.appScreenLockGrace)
        val lockSetting = app.graph.appScreenLockSettings
        lifecycleScope.launch { lockSetting.filterNotNull().collect(appScreenLock::configure) }
        val request = SoundPickerRequest(intent)
        val usage = when (request.type) {
            RingtoneManager.TYPE_ALARM -> AudioAttributes.USAGE_ALARM
            RingtoneManager.TYPE_NOTIFICATION -> AudioAttributes.USAGE_NOTIFICATION
            else -> AudioAttributes.USAGE_NOTIFICATION_RINGTONE
        }
        volumeControlStream = when (usage) {
            AudioAttributes.USAGE_ALARM -> AudioManager.STREAM_ALARM
            AudioAttributes.USAGE_NOTIFICATION -> AudioManager.STREAM_NOTIFICATION
            else -> AudioManager.STREAM_RING
        }
        enableEdgeToEdge()
        val customSounds = CustomSounds(applicationContext)
        setContent {
            var preferences by remember { mutableStateOf(Preferences()) }
            LaunchedEffect(Unit) {
                try {
                    val saved = withContext(Dispatchers.IO) { app.graph.database.loadSession() }
                    if (saved != null) preferences = saved.preferences
                } catch (_: Exception) { ensureActive() }
                lockSetting.compareAndSet(null, preferences.appScreenLockSettings)
                app.configureStartupEmojiFont(preferences.requestEmojiFontOnStartup)
            }
            if (!appScreenLock.hasOpened) return@setContent
            var choices by remember { mutableStateOf<List<SoundChoice>?>(null) }
            var catalogFailed by remember { mutableStateOf(false) }
            var selected by rememberSaveable { mutableStateOf<String?>(null) }
            var customUri by rememberSaveable { mutableStateOf<Uri?>(null) }
            var customLabel by rememberSaveable { mutableStateOf<String?>(null) }
            var verify by rememberSaveable(preferences.verifyTransfers) { mutableStateOf(preferences.verifyTransfers) }
            var error by remember { mutableStateOf<String?>(null) }
            var pending by remember { mutableStateOf<Job?>(null) }
            var permissionResult by rememberSaveable { mutableStateOf<Boolean?>(null) }
            val busy = pending != null
            val scope = rememberCoroutineScope()
            fun cancel() {
                pending?.cancel()
                finish()
            }
            BackHandler(onBack = ::cancel)
            fun runAction(failure: String, action: suspend () -> Unit) {
                if (pending != null) return
                error = null
                pending = scope.launch {
                    try { action() }
                    catch (_: Exception) { ensureActive(); error = failure }
                    finally { pending = null }
                }
            }
            fun importSound() {
                val source = customUri ?: return
                preview?.cancel()
                runAction("Could not save this sound") {
                    finishWithSound(customSounds.install(source, request.type, verify), grantRead = true)
                }
            }
            val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                permissionResult = granted
            }
            LaunchedEffect(appScreenLock.canAccess, permissionResult) {
                if (!appScreenLock.canAccess) return@LaunchedEffect
                val granted = permissionResult ?: return@LaunchedEffect
                permissionResult = null
                if (granted) importSound() else error = "Allow storage access to save this sound"
            }
            val browse = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                val uri = result.data?.data
                if (result.resultCode == RESULT_OK && uri != null) {
                    runAction("Could not open this audio file") {
                        customLabel = customSounds.describe(uri)
                        customUri = uri
                        selected = CUSTOM_SOUND
                        play(uri, usage, fromDocument = true)
                    }
                }
            }
            LaunchedEffect(request) {
                val tones = try { withContext(Dispatchers.IO) { installedSounds(applicationContext, request.type) } }
                catch (_: Exception) { ensureActive(); catalogFailed = true; emptyList() }
                val options = request.choices(tones)
                choices = options
                if (selected == null) selected = request.initial(options)
            }
            LunaTheme(preferences) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp)) {
                        Text(request.title, Modifier.padding(vertical = 16.dp), style = MaterialTheme.typography.titleLarge)
                        OutlinedButton(enabled = !busy, onClick = {
                            error = null
                            try {
                                browse.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                                    .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/*", "application/ogg")))
                            } catch (_: ActivityNotFoundException) { error = "Could not open the Android file picker" }
                        }) { Text("Browse files…") }
                        Text("Files chosen with Browse files may fail in apps that require system sounds.",
                            Modifier.padding(bottom = 10.dp), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        HorizontalDivider()
                        val options = choices
                        if (options == null && customUri == null) {
                            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                        } else {
                            if (catalogFailed) Text("Could not load device sounds")
                            else if (options.isNullOrEmpty() && customUri == null) Text("No sounds available")
                            LazyColumn(Modifier.weight(1f)) {
                                val label = customLabel
                                if (label != null) item(key = CUSTOM_SOUND) {
                                    ChoiceRow(label, selected == CUSTOM_SOUND) {
                                        if (!busy) {
                                            error = null
                                            selected = CUSTOM_SOUND
                                            play(customUri, usage, fromDocument = true)
                                        }
                                    }
                                }
                                items(options.orEmpty(), key = { it.key }) { sound ->
                                    ChoiceRow(sound.label, selected == sound.key) {
                                        if (!busy) {
                                            error = null
                                            selected = sound.key
                                            play(sound.preview, usage)
                                        }
                                    }
                                }
                            }
                        }
                        val chosen = options?.firstOrNull { it.key == selected }
                        val custom = selected == CUSTOM_SOUND && customUri != null
                        if (custom) {
                            Text("A copy will be saved in ${soundDirectory(request.type)}.", style = MaterialTheme.typography.bodySmall)
                            VerifyCheckbox(verify, enabled = !busy) { verify = it }
                        }
                        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = ::cancel) { Text("Cancel") }
                            if (options != null || custom) TextButton(enabled = !busy && (chosen != null || custom), onClick = {
                                if (custom) {
                                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && ContextCompat.checkSelfPermission(
                                            this@RingtonePickerActivity, Manifest.permission.WRITE_EXTERNAL_STORAGE
                                        ) != PackageManager.PERMISSION_GRANTED) {
                                        storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                    } else importSound()
                                } else if (chosen != null) finishWithSound(chosen.uri)
                            }) { Text("Use sound") }
                        }
                    }
                }
            }
        }
    }

    private fun finishWithSound(uri: Uri?, grantRead: Boolean = false) {
        val result = Intent().putExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, uri)
        if (grantRead && uri != null) {
            result.clipData = ClipData.newRawUri("Sound", uri)
            result.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        setResult(RESULT_OK, result)
        finish()
    }

    private fun play(uri: Uri?, usage: Int, fromDocument: Boolean = false) {
        preview?.cancel()
        if (uri == null || !appScreenLock.canAccess) return
        preview = lifecycleScope.launch(Dispatchers.IO) {
            val attributes = AudioAttributes.Builder().setUsage(usage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            if (fromDocument) {
                val player = MediaPlayer()
                try {
                    player.setAudioAttributes(attributes)
                    player.setDataSource(applicationContext, uri)
                    player.prepare()
                    ensureActive()
                    player.start()
                    delay(5_000)
                } catch (_: Exception) { ensureActive() }
                finally { player.release() }
                return@launch
            }
            val sound = try { RingtoneManager.getRingtone(applicationContext, uri) }
                catch (_: Exception) { ensureActive(); null } ?: return@launch
            try {
                sound.audioAttributes = attributes
                ensureActive()
                sound.play()
                delay(5_000)
            } catch (_: Exception) { ensureActive() }
            finally { sound.stop() }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        overview.windowFocusChanged(hasFocus)
    }

    override fun onPause() {
        preview?.cancel()
        super.onPause()
    }

    @androidx.annotation.RequiresApi(29)
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        if (::appScreenLock.isInitialized) appScreenLock.topResumed(isTopResumedActivity)
        super.onTopResumedActivityChanged(isTopResumedActivity)
    }

    override fun onDestroy() {
        overview.close()
        super.onDestroy()
    }

    private companion object {
        const val CUSTOM_SOUND = "custom"
    }
}
