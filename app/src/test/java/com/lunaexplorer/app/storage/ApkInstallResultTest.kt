package com.lunaexplorer.app.storage

import android.content.Intent
import android.content.pm.PackageInstaller
import com.lunaexplorer.core.ProviderRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class ApkInstallResultTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val installer = ApkInstaller(context, ProviderRegistry(emptyList()))

    private fun result(reason: Int? = null): String {
        val intent = Intent().putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_ABORTED)
            .putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, "Aborted")
        if (reason != null) intent.putExtra(PackageInstaller.EXTRA_DEVELOPER_VERIFICATION_FAILURE_REASON, reason)
        val messages = mutableListOf<String>()
        val receiver = installer.observe({ error("Unexpected prompt") }) { success, message ->
            assertFalse(success)
            messages += message
        }
        try {
            receiver.onReceive(context, intent)
            return messages.single()
        } finally {
            installer.stopObserving(receiver)
        }
    }

    @Test fun `aborted verification distinguishes network errors from a blocked developer`() {
        val network = result(PackageInstaller.DEVELOPER_VERIFICATION_FAILED_REASON_NETWORK_UNAVAILABLE)
        val blocked = result(PackageInstaller.DEVELOPER_VERIFICATION_FAILED_REASON_DEVELOPER_BLOCKED)
        assertTrue(network.contains("network", ignoreCase = true))
        assertTrue(blocked.contains("developer", ignoreCase = true))
        assertFalse(blocked.contains("network", ignoreCase = true))
        assertTrue(result(PackageInstaller.DEVELOPER_VERIFICATION_FAILED_REASON_UNKNOWN)
            .contains("verification", ignoreCase = true))
    }

    @Config(sdk = [28, 37])
    @Test fun `ordinary cancellations keep the Android status message`() {
        assertEquals("Aborted", result())
    }
}
