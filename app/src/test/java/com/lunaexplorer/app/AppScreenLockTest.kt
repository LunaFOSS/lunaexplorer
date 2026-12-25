package com.lunaexplorer.app

import android.app.Activity
import android.app.Application
import android.os.Build
import android.view.View
import android.view.WindowManager.LayoutParams
import androidx.fragment.app.FragmentActivity
import com.lunaexplorer.app.ui.VaultOverview
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AppScreenLockTest {
    @Config(sdk = [35])
    @Test fun `entering split through Recents restores an ordinary folder during grace even if the other pane is active`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).create()
        val activity = controller.get()
        val shadow = shadowOf(activity)
        val overview = VaultOverview(activity)
        val lock = AppScreenLock(activity, overview, AppScreenLockGrace())
        try {
            controller.start().resume()
            overview.browser(false)
            lock.configure(AppScreenLockSettings(enabled = true, timeoutSeconds = 60))
            val prompt = requireNotNull(shadow.nextStartedActivityForResult)
            activity.activityResultRegistry.dispatchResult(prompt.requestCode, Activity.RESULT_OK, null)
            lock.topResumed(false)
            controller.userLeaving().pause().stop()
            assertFalse(lock.canAccess)
            shadow.setInMultiWindowMode(true)
            controller.restart().start().resume()
            assertTrue(lock.canAccess)
            assertNull(shadow.nextStartedActivityForResult)
            assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
            overview.browser(true)
            assertTrue(ShadowDialog.getLatestDialog()?.isShowing == true)
            lock.topResumed(true)
            assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
        } finally {
            overview.close()
            controller.pause().stop().destroy()
        }
    }

    @Config(sdk = [28, 35])
    @Test fun `a split mode change without another resume releases the old Recents cover during grace`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).create()
        val activity = controller.get()
        val shadow = shadowOf(activity)
        val overview = VaultOverview(activity)
        val lock = AppScreenLock(activity, overview, AppScreenLockGrace())
        try {
            controller.start().resume()
            overview.browser(false)
            lock.configure(AppScreenLockSettings(enabled = true, timeoutSeconds = 60))
            val prompt = requireNotNull(shadow.nextStartedActivityForResult)
            activity.activityResultRegistry.dispatchResult(prompt.requestCode, Activity.RESULT_OK, null)
            if (Build.VERSION.SDK_INT >= 29) lock.topResumed(false)
            controller.userLeaving()
            if (Build.VERSION.SDK_INT < 29) controller.pause()
            assertTrue(ShadowDialog.getLatestDialog()?.isShowing == true)
            shadow.setInMultiWindowMode(true)
            activity.onMultiWindowModeChanged(true, activity.resources.configuration)
            assertTrue(lock.canAccess)
            assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
            assertEquals(0, activity.window.attributes.flags and LayoutParams.FLAG_SECURE)
            assertNull(shadow.nextStartedActivityForResult)
            if (Build.VERSION.SDK_INT < 29) controller.resume()
        } finally {
            overview.close()
            controller.close()
        }
    }

    @Config(sdk = [35])
    @Test fun `a locked split pane has a usable unlock action without having to resize or become top first`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).create()
        val activity = controller.get()
        val shadow = shadowOf(activity)
        val overview = VaultOverview(activity)
        val lock = AppScreenLock(activity, overview, AppScreenLockGrace())
        fun unlockFromPane() {
            assertFalse(lock.canAccess)
            assertNull(shadow.nextStartedActivityForResult)
            val dialog = requireNotNull(ShadowDialog.getLatestDialog())
            assertTrue(dialog.isShowing)
            val window = requireNotNull(dialog.window)
            assertTrue(window.attributes.flags and LayoutParams.FLAG_SECURE != 0)
            assertEquals(0, window.attributes.flags and LayoutParams.FLAG_NOT_TOUCHABLE)
            val actions = arrayListOf<View>()
            window.decorView.findViewsWithText(actions, "Unlock Luna", View.FIND_VIEWS_WITH_TEXT)
            assertTrue(actions.single().performClick())
            assertFalse(lock.canAccess)
            val prompt = requireNotNull(shadow.nextStartedActivityForResult)
            assertEquals(AppUnlockActivity::class.java.name, prompt.intent.component?.className)
            lock.topResumed(true)
            assertNull(shadow.nextStartedActivityForResult)
            activity.activityResultRegistry.dispatchResult(prompt.requestCode, Activity.RESULT_OK, null)
            assertTrue(lock.canAccess)
            assertFalse(dialog.isShowing)
        }
        try {
            shadow.setInMultiWindowMode(true)
            lock.topResumed(false)
            controller.start().resume()
            lock.configure(AppScreenLockSettings(enabled = true, timeoutSeconds = 5))
            assertFalse(lock.hasOpened)
            unlockFromPane()
            overview.browser(false)
            shadow.setInMultiWindowMode(false)
            lock.topResumed(false)
            controller.userLeaving().pause().stop()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
            shadow.setInMultiWindowMode(true)
            controller.restart().start().resume()
            unlockFromPane()
        } finally {
            overview.close()
            controller.pause().stop().destroy()
        }
    }

    @Config(sdk = [28, 35])
    @Test fun `using the other split screen pane keeps Luna visible until it actually stops`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).create()
        val activity = controller.get()
        val shadow = shadowOf(activity)
        val overview = VaultOverview(activity)
        val lock = AppScreenLock(activity, overview, AppScreenLockGrace())
        try {
            controller.start().resume()
            overview.browser(false)
            lock.configure(AppScreenLockSettings(enabled = true))
            val prompt = requireNotNull(shadow.nextStartedActivityForResult)
            activity.activityResultRegistry.dispatchResult(prompt.requestCode, Activity.RESULT_OK, null)
            shadow.setInMultiWindowMode(true)
            if (Build.VERSION.SDK_INT >= 29) lock.topResumed(false)
            assertTrue(lock.canAccess)
            controller.userLeaving().pause()
            assertTrue(lock.canAccess)
            assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
            overview.browser(true)
            assertTrue(ShadowDialog.getLatestDialog()?.isShowing == true)
            overview.browser(false)
            assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
            controller.resume()
            if (Build.VERSION.SDK_INT >= 29) lock.topResumed(true)
            assertNull(shadow.nextStartedActivityForResult)

            if (Build.VERSION.SDK_INT >= 29) lock.topResumed(false)
            controller.pause().stop()
            assertFalse(lock.canAccess)
            assertTrue(ShadowDialog.getLatestDialog()?.isShowing == true)
            controller.restart().start().resume()
            if (Build.VERSION.SDK_INT >= 29) {
                assertNull(shadow.nextStartedActivityForResult)
                lock.topResumed(true)
            }
            assertEquals(AppUnlockActivity::class.java.name, shadow.nextStartedActivityForResult?.intent?.component?.className)
        } finally {
            overview.close()
            controller.pause().stop().destroy()
        }
    }

    @Config(sdk = [35])
    @Test fun `losing top position briefly does not lock the app but leaving for Home does`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).create()
        val activity = controller.get()
        val shadow = shadowOf(activity)
        val overview = VaultOverview(activity)
        val lock = AppScreenLock(activity, overview, AppScreenLockGrace())
        try {
            controller.start().resume()
            overview.browser(false)
            lock.configure(AppScreenLockSettings(enabled = true))
            val prompt = requireNotNull(shadow.nextStartedActivityForResult)
            activity.activityResultRegistry.dispatchResult(prompt.requestCode, Activity.RESULT_OK, null)
            lock.topResumed(false)
            controller.pause()
            assertTrue(lock.canAccess)
            assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
            controller.resume()
            lock.topResumed(true)
            assertNull(shadow.nextStartedActivityForResult)
            controller.userLeaving()
            assertFalse(lock.canAccess)
            assertTrue(ShadowDialog.getLatestDialog()?.isShowing == true)
        } finally {
            overview.close()
            controller.pause().stop().destroy()
        }
    }

    @Test fun `picture in picture locks the browser and waits for expansion to ask for unlock`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).create()
        val activity = controller.get()
        val shadow = shadowOf(activity)
        val overview = VaultOverview(activity)
        val lock = AppScreenLock(activity, overview, AppScreenLockGrace())
        try {
            controller.start().resume()
            lock.configure(AppScreenLockSettings(enabled = true))
            val first = requireNotNull(shadow.nextStartedActivityForResult)
            activity.activityResultRegistry.dispatchResult(first.requestCode, Activity.RESULT_OK, null)
            assertTrue(lock.canAccess)
            activity.onPictureInPictureModeChanged(true, activity.resources.configuration)
            assertFalse(lock.canAccess)
            assertNull(shadow.nextStartedActivityForResult)
            activity.onPictureInPictureModeChanged(false, activity.resources.configuration)
            assertFalse(lock.canAccess)
            val second = requireNotNull(shadow.nextStartedActivityForResult)
            assertEquals(AppUnlockActivity::class.java.name, second.intent.component?.className)
        } finally {
            overview.close()
            controller.pause().stop().destroy()
        }
    }

    @Test fun `app access requires unlock on opening and after an immediate lock`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).create()
        val activity = controller.get()
        val shadow = shadowOf(activity)
        val overview = VaultOverview(activity)
        val lock = AppScreenLock(activity, overview, AppScreenLockGrace())
        val accessTransitions = mutableListOf<Boolean>()
        val watch = lock.observeAccess { accessTransitions.add(lock.canAccess) }
        try {
            controller.start().resume()
            assertFalse(lock.hasOpened)
            assertNull(shadow.nextStartedActivityForResult)

            lock.configure(AppScreenLockSettings(enabled = true))
            val first = requireNotNull(shadow.nextStartedActivityForResult)
            assertEquals(AppUnlockActivity::class.java.name, first.intent.component?.className)
            assertFalse(lock.canAccess)
            assertFalse(lock.hasOpened)
            activity.activityResultRegistry.dispatchResult(first.requestCode, Activity.RESULT_OK, null)
            assertTrue(lock.canAccess)
            assertTrue(lock.hasOpened)

            controller.pause().stop()
            assertTrue(lock.hasOpened)
            assertFalse(lock.canAccess)
            assertEquals(listOf(true, false), accessTransitions)
            assertNull(shadow.nextStartedActivityForResult)

            lock.configure(AppScreenLockSettings(enabled = true, timeoutSeconds = 30))
            controller.restart().start().resume()
            val second = requireNotNull(shadow.nextStartedActivityForResult)
            assertFalse(lock.canAccess)
            activity.activityResultRegistry.dispatchResult(second.requestCode, Activity.RESULT_CANCELED, null)
            assertFalse(lock.canAccess)
            assertFalse(activity.isFinishing)
            val restarted = requireNotNull(shadow.nextStartedActivityForResult)
            activity.activityResultRegistry.dispatchResult(restarted.requestCode, Activity.RESULT_FIRST_USER, null)
            assertTrue(activity.isFinishing)
        } finally {
            watch.close()
            overview.close()
            controller.pause().stop().destroy()
        }
    }

    @Test fun `the grace period starts when leaving and expires at the configured time`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).create()
        val activity = controller.get()
        val shadow = shadowOf(activity)
        val overview = VaultOverview(activity)
        val lock = AppScreenLock(activity, overview, AppScreenLockGrace())
        try {
            lock.configure(AppScreenLockSettings(enabled = true, timeoutSeconds = 30))
            controller.start().resume()
            val first = requireNotNull(shadow.nextStartedActivityForResult)
            activity.activityResultRegistry.dispatchResult(first.requestCode, Activity.RESULT_OK, null)

            controller.pause().stop()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(29))
            controller.restart().start().resume()
            assertTrue(lock.canAccess)
            assertNull(shadow.nextStartedActivityForResult)

            lock.leaving()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
            controller.pause().stop()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
            controller.restart().start().resume()
            assertFalse(lock.canAccess)
            val unlock = requireNotNull(shadow.nextStartedActivityForResult)
            assertEquals(AppUnlockActivity::class.java.name, unlock.intent.component?.className)
        } finally {
            overview.close()
            controller.pause().stop().destroy()
        }
    }
}
