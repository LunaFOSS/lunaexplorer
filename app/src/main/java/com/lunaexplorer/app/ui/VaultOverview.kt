package com.lunaexplorer.app.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager.LayoutParams
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.staticCompositionLocalOf
import com.lunaexplorer.app.R

internal class VaultOverview(private val activity: Activity) {
    private var browser: Boolean? = null
    private var secure = false
    private var appLockEnabled = false
    private var appLocked = false
    private var unlock: (() -> Unit)? = null
    private var unlockButton: Button? = null
    private var showingPipVideo = false
    private var privateDialogs = 0
    private var leaving = false
    private var inactive = false
    private var hadFocus = false
    private var unfocused = false
    private var snapshotsBlocked: Boolean? = null
    private var cover: Dialog? = null
    private val watched = mutableSetOf<View>()
    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener(::windowFocusChanged)
    private val checkFocus = Runnable(::checkWindowFocus)

    private fun checkWindowFocus() {
        if (Build.VERSION.SDK_INT < 29 || snapshotsBlocked != true || leaving) return
        val main = activity.window.decorView
        val token = (main.layoutParams as? LayoutParams)?.token
        val all = WindowInspector.getGlobalWindowViews().filter { it !== cover?.window?.decorView && it.isShown }
        val appWindows = all.filter { it === main || token != null && (it.layoutParams as? LayoutParams)?.token == token }
        val parents = appWindows.mapNotNull { it.windowToken }
        val windows = all.filter { view ->
            view in appWindows || (view.layoutParams as? LayoutParams)?.token in parents || view.applicationWindowToken in parents
        }
        val attaching = windows.any { view ->
            view !in watched && !view.isAttachedToWindow &&
                (view.layoutParams as? LayoutParams)?.flags?.and(LayoutParams.FLAG_NOT_FOCUSABLE) == 0
        }
        (watched - windows.toSet()).forEach(::unwatch)
        windows.forEach {
            if (watched.add(it)) it.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
        }
        // WindowManager knows the focused window before both views have received their focus callbacks.
        val focused = windows.any { it.windowId?.isFocused == true }
        if (!focused && attaching) {
            main.post(checkFocus)
            return
        }
        if (focused) hadFocus = true
        unfocused = hadFocus && !focused
        update()
    }

    fun browser(protected: Boolean, blockScreenshots: Boolean = protected) {
        if (browser == protected && secure == blockScreenshots) return
        browser = protected
        secure = blockScreenshots
        update()
    }

    fun appLock(enabled: Boolean, locked: Boolean, onUnlock: (() -> Unit)? = null) {
        if (appLockEnabled == enabled && appLocked == locked && unlock === onUnlock) return
        appLockEnabled = enabled
        appLocked = locked
        unlock = onUnlock
        update()
    }

    fun addDialog() { privateDialogs++; update() }
    fun removeDialog() { privateDialogs--; update() }

    fun pipVideo(visible: Boolean) {
        if (showingPipVideo == visible) return
        showingPipVideo = visible
        update()
    }

    fun leaving(value: Boolean) {
        if (leaving == value) return
        leaving = value
        if (!value) unfocused = false
        update()
    }

    fun inactive(value: Boolean) {
        if (inactive == value) return
        inactive = value
        update()
    }

    fun windowFocusChanged(focused: Boolean) {
        if (Build.VERSION.SDK_INT < 29 || snapshotsBlocked != true || leaving) return
        hadFocus = true
        if (focused && unfocused) checkWindowFocus() else observeWindows()
    }

    private fun observeWindows() {
        val decor = activity.window.decorView
        decor.removeCallbacks(checkFocus)
        decor.post(checkFocus)
    }

    private fun unwatch(view: View) {
        if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
        watched.remove(view)
    }

    private fun update() {
        val privateContent = browser == true || privateDialogs > 0
        val protect = appLockEnabled || privateContent || leaving && snapshotsBlocked == true
        if (browser == null && snapshotsBlocked == null && !protect) return
        if (protect != snapshotsBlocked) {
            if (Build.VERSION.SDK_INT >= 33) activity.setRecentsScreenshotEnabled(!protect)
            snapshotsBlocked = protect
            if (protect) {
                observeWindows()
            } else {
                unfocused = false
                hadFocus = false
                watched.toList().forEach(::unwatch)
            }
        }
        // An unlocked folder can remain visible without focus while its Recents snapshot stays blocked.
        val hide = appLocked || protect && leaving || privateContent && (inactive || unfocused)
        val window = activity.window
        val flag = LayoutParams.FLAG_SECURE
        val blockScreenshots = secure || hide
        if (blockScreenshots != (window.attributes.flags and flag != 0)) {
            if (blockScreenshots) window.addFlags(flag) else window.clearFlags(flag)
        }
        if (!hide || showingPipVideo && activity.isInPictureInPictureMode) {
            cover?.dismiss()
            cover = null
            unlockButton = null
        } else if (cover == null && !activity.isFinishing && !activity.isDestroyed) {
            // Overview can animate the live task before switching to the saved snapshot.
            val dialog = Dialog(activity, android.R.style.Theme_Material_NoActionBar_Fullscreen)
            dialog.setCancelable(false)
            dialog.window!!.apply {
                setBackgroundDrawable(ColorDrawable(activity.getColor(R.color.luna_window_background)))
                addFlags(LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_SECURE)
                clearFlags(LayoutParams.FLAG_DIM_BEHIND)
                setLayout(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
                setWindowAnimations(0)
            }
            cover = dialog
            coverTouchPolicy()
            dialog.show()
        } else coverTouchPolicy()
    }

    private fun coverTouchPolicy() {
        val dialog = cover ?: return
        val window = dialog.window ?: return
        val actionable = appLocked && unlock != null
        if (actionable && unlockButton == null) {
            val button = Button(dialog.context).apply {
                setText(R.string.unlock_luna)
                isAllCaps = false
                setOnClickListener { unlock?.invoke() }
            }
            unlockButton = button
            dialog.setContentView(FrameLayout(dialog.context).apply {
                addView(button, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            })
        }
        unlockButton?.visibility = if (actionable) View.VISIBLE else View.GONE
        val mask = LayoutParams.FLAG_NOT_TOUCHABLE or LayoutParams.FLAG_NOT_FOCUSABLE
        val flags = when {
            actionable -> 0
            appLocked -> LayoutParams.FLAG_NOT_FOCUSABLE
            else -> mask
        }
        if (window.attributes.flags and mask != flags) window.setFlags(flags, mask)
    }

    fun close() {
        activity.window.decorView.removeCallbacks(checkFocus)
        watched.toList().forEach(::unwatch)
        leaving = false
        unfocused = false
        cover?.dismiss()
        cover = null
        unlockButton = null
        unlock = null
    }
}

internal val LocalVaultOverview = staticCompositionLocalOf<VaultOverview?> { null }

@Composable
internal fun ProtectDialogOverview(protected: Boolean) {
    val overview = LocalVaultOverview.current
    if (protected && overview != null) DisposableEffect(overview) {
        overview.addDialog()
        onDispose { overview.removeDialog() }
    }
}
