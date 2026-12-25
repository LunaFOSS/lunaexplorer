package com.lunaexplorer.app.ui

import android.app.Activity
import android.os.Looper
import android.view.Gravity
import android.view.WindowId
import android.view.WindowManager.LayoutParams
import android.widget.PopupWindow
import android.widget.TextView
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.BrowserTab
import com.lunaexplorer.app.model.Crumb
import com.lunaexplorer.app.model.Location
import com.lunaexplorer.app.model.Screen
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageRoot
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VaultOverviewTest {
    @Test fun `a locked app reveals only the composed PiP picture and restores the cover on exit`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val overview = VaultOverview(activity.get())
        fun covered() = ShadowDialog.getLatestDialog()?.isShowing == true
        try {
            overview.appLock(enabled = true, locked = true)
            assertTrue(covered())
            overview.pipVideo(true)
            assertTrue(covered())
            overview.pipVideo(false)
            activity.get().enterPictureInPictureMode(android.app.PictureInPictureParams.Builder().build())
            assertTrue(covered())
            overview.pipVideo(true)
            assertFalse(covered())
            assertTrue(activity.get().window.attributes.flags and LayoutParams.FLAG_SECURE != 0)
            overview.pipVideo(false)
            assertTrue(covered())
        } finally {
            overview.close()
            activity.pause().stop().destroy()
        }
    }

    @Implements(WindowId::class)
    class WindowFocus {
        var focused = false
        @Implementation fun isFocused() = focused
    }

    @Config(shadows = [WindowFocus::class])
    @Test fun `temporary focus loss keeps an unlocked ordinary folder visible but still covers sensitive content`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val window = activity.get().window
        val overview = VaultOverview(activity.get())
        val main = shadowOf(Looper.getMainLooper())
        fun covered() = ShadowDialog.getLatestDialog()?.isShowing == true
        try {
            val focus = Shadow.extract<WindowFocus>(window.decorView.windowId)
            focus.focused = true
            overview.browser(false)
            overview.appLock(enabled = true, locked = false)
            main.idle()
            focus.focused = false
            overview.windowFocusChanged(false)
            main.idle()
            assertFalse(covered())
            assertFalse(window.attributes.flags and LayoutParams.FLAG_SECURE != 0)
            overview.addDialog()
            assertTrue(covered())
            overview.removeDialog()
            assertFalse(covered())
            overview.leaving(true)
            assertTrue(covered())
            overview.appLock(enabled = true, locked = true)
            overview.leaving(false)
            assertTrue(covered())
        } finally {
            overview.close()
            activity.pause().stop().destroy()
        }
    }

    @Config(shadows = [WindowFocus::class])
    @Test fun `a protected folder stays visible while its menu takes focus`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val window = activity.get().window
        val overview = VaultOverview(activity.get())
        val menu = PopupWindow(TextView(activity.get()).apply { text = "Folder actions" }, 180, 64, true)
        val main = shadowOf(Looper.getMainLooper())
        fun covered() = ShadowDialog.getLatestDialog()?.isShowing == true
        try {
            val activityFocus = Shadow.extract<WindowFocus>(window.decorView.windowId)
            activityFocus.focused = true
            overview.browser(true)
            activity.windowFocusChanged(true)
            main.idle()
            menu.showAtLocation(window.decorView, Gravity.TOP or Gravity.END, 0, 0)
            main.idle()
            val menuFocus = Shadow.extract<WindowFocus>(menu.contentView.rootView.windowId)
            activityFocus.focused = false
            menuFocus.focused = true
            activity.windowFocusChanged(false)
            main.idle()
            assertTrue(menu.isShowing)
            assertFalse("The activity lost focus to its own popup", covered())
            assertTrue(window.attributes.flags and LayoutParams.FLAG_SECURE != 0)

            menuFocus.focused = false
            overview.windowFocusChanged(false)
            main.idle()
            assertTrue("The popup lost focus to another app", covered())
            menuFocus.focused = true
            overview.windowFocusChanged(true)
            main.idle()
            assertFalse(covered())
            overview.leaving(true)
            assertTrue(covered())
        } finally {
            menu.dismiss()
            overview.close()
            activity.pause().stop().destroy()
        }
    }

    @Test fun `opening overview twice with a parked vault keeps the regular folder visible`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val overview = VaultOverview(activity.get())
        val folder = NodeRef("local", "documents")
        val vault = NodeRef("vault-work", "root")
        fun tab(ref: NodeRef) = BrowserTab(history = listOf(Location(listOf(Crumb(ref, "Folder")))))
        val plain = tab(folder)
        val vaultTab = tab(vault)
        val browser = BrowserState(screen = Screen.BROWSER, tabs = listOf(vaultTab, plain),
            roots = listOf(StorageRoot(vault, "Work")), activeTabId = plain.id)
        val policy = VaultScreenshots()
        fun covered() = ShadowDialog.getLatestDialog()?.isShowing == true
        fun secure() = activity.get().window.attributes.flags and LayoutParams.FLAG_SECURE != 0
        try {
            overview.browser(policy.protectRecents(browser))
            overview.leaving(true)
            assertFalse(covered())
            overview.leaving(true)
            assertFalse(covered())
            overview.leaving(false)
            val granted = VaultScreenshots(allowed = vault.provider)
            val inside = browser.copy(activeTabId = vaultTab.id)
            overview.browser(granted.protectRecents(inside), granted.secureBrowser(inside))
            assertFalse(secure())
            overview.leaving(true)
            assertTrue(covered())
            assertTrue(secure())
            overview.browser(false)
            assertTrue(covered())
            overview.leaving(false)
            assertFalse(covered())
            assertFalse(secure())
            overview.addDialog()
            overview.leaving(true)
            assertTrue(covered())
            overview.removeDialog()
            overview.leaving(false)
            assertFalse(covered())
        } finally {
            overview.close()
            activity.pause().stop().destroy()
        }
    }
}
