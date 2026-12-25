package com.lunaexplorer.app

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.ui.LunaTheme
import com.lunaexplorer.app.ui.VaultOverview
import kotlinx.coroutines.launch

internal fun hasDeviceScreenLock(context: Context): Boolean =
    context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

internal data class AppScreenLockSettings(val enabled: Boolean, val timeoutSeconds: Int = 0)

internal val Preferences.appScreenLockSettings: AppScreenLockSettings
    get() = AppScreenLockSettings(appScreenLock, appScreenLockTimeoutSeconds)

internal class AppScreenLockGrace {
    private var leftAt: Long? = null

    fun leave() { leftAt = SystemClock.elapsedRealtime() }

    fun clear() { leftAt = null }

    fun resume(timeoutSeconds: Int): Boolean {
        val left = leftAt ?: return false
        clear()
        return SystemClock.elapsedRealtime() - left < timeoutSeconds * 1_000L
    }
}

internal class AppScreenLock(private val activity: FragmentActivity, private val overview: VaultOverview,
    private val grace: AppScreenLockGrace) : DefaultLifecycleObserver {
    var hasOpened by mutableStateOf(false)
        private set
    var canAccess by mutableStateOf(false)
        private set

    private val accessObservers = mutableSetOf<() -> Unit>()
    private var settings: AppScreenLockSettings? = null
    private var unlocked = false
    private var topResumed = true
    private var inPip = activity.isInPictureInPictureMode
    private val unlockFromPane = { update(fromPane = true) }
    private var pipReturn: Application.ActivityLifecycleCallbacks? = null
    val returningFromPip: Boolean get() = pipReturn != null
    val unlockingPip: Boolean get() = returningFromPip && requested
    private var requested = activity.savedStateRegistry.consumeRestoredStateForKey(STATE_KEY)?.getBoolean("requested") == true
    private val launcher = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        requested = false
        if (result.resultCode != Activity.RESULT_OK) endPipReturn()
        if (result.resultCode == Activity.RESULT_FIRST_USER) {
            activity.finish()
        } else {
            unlocked = result.resultCode == Activity.RESULT_OK
            update()
        }
    }

    init {
        activity.savedStateRegistry.registerSavedStateProvider(STATE_KEY) {
            Bundle().apply { putBoolean("requested", requested) }
        }
        activity.lifecycle.addObserver(this)
        activity.addOnUserLeaveHintListener {
            // In split screen, interacting with the other pane can also trigger a leave hint.
            if (!activity.isInMultiWindowMode) {
                overview.leaving(true)
                leaving()
            }
        }
        activity.addOnMultiWindowModeChangedListener {
            if (it.isInMultiWindowMode) showSplitPane()
        }
        activity.addOnPictureInPictureModeChangedListener { mode ->
            val wasInPip = inPip
            inPip = mode.isInPictureInPictureMode
            if (inPip) leaving()
            else {
                overview.pipVideo(false)
                if (wasInPip && hasOpened && !canAccess && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    beginPipReturn()
                }
                update()
            }
        }
    }

    private fun beginPipReturn() {
        if (returningFromPip) return
        // The unlock activity can stop the viewer. Leaving that activity ends the return to the video.
        val watch = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStopped(other: Activity) {
                if (other is AppUnlockActivity && other.taskId == activity.taskId &&
                    !other.isFinishing && !other.isChangingConfigurations) endPipReturn()
            }
            override fun onActivityCreated(other: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(other: Activity) = Unit
            override fun onActivityResumed(other: Activity) = Unit
            override fun onActivityPaused(other: Activity) = Unit
            override fun onActivitySaveInstanceState(other: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(other: Activity) = Unit
        }
        pipReturn = watch
        activity.application.registerActivityLifecycleCallbacks(watch)
    }

    private fun endPipReturn() {
        val watch = pipReturn ?: return
        pipReturn = null
        activity.application.unregisterActivityLifecycleCallbacks(watch)
        if (!canAccess) accessObservers.toList().forEach { it() }
    }

    fun configure(settings: AppScreenLockSettings) {
        if (this.settings == settings) return
        this.settings = settings
        if (!settings.enabled || settings.timeoutSeconds <= 0) grace.clear()
        update()
    }

    fun observeAccess(observer: () -> Unit): AutoCloseable {
        accessObservers.add(observer)
        return AutoCloseable { accessObservers.remove(observer) }
    }

    // Split screen can start a paused pane or resize a resumed activity without resuming it again.
    private fun showSplitPane() {
        val state = activity.lifecycle.currentState
        if (!state.isAtLeast(Lifecycle.State.STARTED) || inPip || activity.isInPictureInPictureMode) return
        overview.inactive(!topResumed || !state.isAtLeast(Lifecycle.State.RESUMED))
        overview.leaving(false)
        update()
    }

    override fun onStart(owner: LifecycleOwner) {
        if (activity.isInMultiWindowMode) showSplitPane()
    }

    override fun onResume(owner: LifecycleOwner) {
        overview.inactive(!topResumed)
        overview.leaving(false)
        update()
    }

    override fun onPause(owner: LifecycleOwner) {
        overview.inactive(true)
        // Older Android versions lack setRecentsScreenshotEnabled, so cover before the snapshot.
        if (Build.VERSION.SDK_INT < 33 && !activity.isInMultiWindowMode) overview.leaving(true)
    }

    override fun onStop(owner: LifecycleOwner) {
        overview.leaving(true)
        if (!requested) endPipReturn()
        leaving()
    }

    override fun onDestroy(owner: LifecycleOwner) = endPipReturn()

    fun leaving() {
        val settings = settings
        if (unlocked && settings != null && settings.enabled && settings.timeoutSeconds > 0) grace.leave()
        unlocked = false
        update(launchUnlock = false)
    }

    fun topResumed(active: Boolean) {
        topResumed = active
        val resumed = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        overview.inactive(!active || !resumed)
        if (active) {
            if (resumed) overview.leaving(false)
            update()
        }
    }

    private fun update(launchUnlock: Boolean = true, fromPane: Boolean = false) {
        val settings = settings ?: return
        val state = activity.lifecycle.currentState
        val visible = launchUnlock && state.isAtLeast(Lifecycle.State.STARTED) && !activity.isFinishing &&
            !inPip && !activity.isInPictureInPictureMode
        val split = visible && activity.isInMultiWindowMode
        val interactive = visible && topResumed && state.isAtLeast(Lifecycle.State.RESUMED)
        // A visible pane may reuse a valid timeout without launching a prompt over the other app.
        if (settings.enabled && !unlocked && !requested && (interactive || split)) {
            unlocked = grace.resume(settings.timeoutSeconds)
        }
        val locked = settings.enabled && !unlocked
        val action = unlockFromPane.takeIf { locked && split && !requested }
        overview.appLock(settings.enabled, locked && (hasOpened || split), action)
        val access = !locked
        if (canAccess != access) {
            canAccess = access
            if (access) endPipReturn()
            accessObservers.toList().forEach { it() }
        }
        if (!locked) hasOpened = true
        if (locked && !requested && (interactive || fromPane && split)) {
            requested = true
            launcher.launch(Intent(activity, AppUnlockActivity::class.java))
        }
    }

    private companion object {
        const val STATE_KEY = "app-screen-lock"
    }
}

class AppUnlockActivity : FragmentActivity() {
    private lateinit var authentication: DeviceAuthentication

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(FLAG_SECURE)
        authentication = DeviceAuthentication(this)
        onBackPressedDispatcher.addCallback(this) {
            setResult(RESULT_FIRST_USER)
            finish()
        }
        enableEdgeToEdge()
        val theme = Preferences()
        setContent {
            var secure by remember { mutableStateOf(hasDeviceScreenLock(this)) }
            var attempted by remember { mutableStateOf(false) }
            var busy by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()
            fun unlock() {
                if (busy) return
                busy = true
                scope.launch {
                    try {
                        if (authentication.authenticate("Unlock Luna")) {
                            setResult(RESULT_OK)
                            finish()
                        }
                    } finally {
                        busy = false
                    }
                }
            }
            LifecycleResumeEffect(Unit) {
                secure = hasDeviceScreenLock(this@AppUnlockActivity)
                if (secure && !attempted) {
                    attempted = true
                    unlock()
                }
                onPauseOrDispose { }
            }
            LunaTheme(theme) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding(), verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Luna is locked", style = MaterialTheme.typography.titleLarge)
                        if (secure) Button(onClick = ::unlock, enabled = !busy) { Text("Unlock") }
                        else Button(onClick = {
                            try { startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
                            catch (_: ActivityNotFoundException) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
                        }) { Text("Set device screen lock") }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        authentication.close()
        super.onDestroy()
    }
}
