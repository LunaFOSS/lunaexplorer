package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.lockboxWriteKey
import com.lunaexplorer.app.model.lockboxWritesFor
import com.lunaexplorer.app.model.withLockboxWriteOverride
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.remoteLocationId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class LockboxWriteSettingsTest {
    private val global = "vaults.lockboxWritesByDefault"
    private val overrides = "vaults.lockboxWriteOverrides"
    private val local = VaultKind.LOCKBOX_LOCAL
    private val location = requireNotNull(local.lockboxWriteKey(RememberedVault.localId(local, "/private/local-box")))
    private val webDav = VaultKind.LOCKBOX_WEBDAV
    private fun remote(account: String, url: String = "https://dav.example/remote-box") =
        requireNotNull(webDav.lockboxWriteKey(webDav.remoteLocationId(url, "", "", "", account)))

    @Test fun `read only by default and both overrides follow the location and account`() {
        val account = remote("owner")
        assertFalse(Preferences().lockboxWritesFor(account))
        val allowOne = Preferences().withLockboxWriteOverride(account, true)
        assertTrue(allowOne.lockboxWritesFor(remote("owner", "https://dav.example/remote-box/")))
        assertFalse(allowOne.lockboxWritesFor(remote("guest")))
        assertFalse(allowOne.lockboxWritesFor(remote("owner", "https://dav.example/another")))
        assertFalse(allowOne.lockboxWritesFor(location))
        val allowAll = allowOne.copy(lockboxWritesByDefault = true).withLockboxWriteOverride(location, false)
        assertFalse(allowAll.lockboxWritesFor(location))
        assertTrue(allowAll.lockboxWritesFor(remote("guest")))
        assertTrue(allowAll.withLockboxWriteOverride(location, null).lockboxWritesFor(location))
        assertFalse(allowAll.lockboxWritesFor(null))
        assertNull(VaultKind.GOCRYPTFS.lockboxWriteKey("ab".repeat(32)))
    }

    @Test fun `settings transfer is selective and only exports opaque location IDs`() {
        val dav = remote("owner")
        val source = Preferences(lockboxWritesByDefault = true)
            .withLockboxWriteOverride(location, false).withLockboxWriteOverride(dav, true)
        val encoded = TransferCodec.encode(TransferCodec.export(TransferSource(preferences = source),
            setOf(global, overrides), "test", 0))
        listOf("local-box", "remote-box", "dav.example", "owner").forEach { assertFalse(encoded.contains(it)) }
        val target = TransferSource(preferences = Preferences().withLockboxWriteOverride(dav, false))
        val preview = SettingsPreviewer.of(requireNotNull(TransferCodec.decode(encoded)), target)
        assertTrue(preview.suggested.isEmpty())
        val result = SettingsPreviewer.apply(preview, target, setOf(global, overrides), mapOf(overrides to setOf(location)))
        assertTrue(result.refused.isEmpty())
        val applied = result.source.preferences
        assertTrue(applied.lockboxWritesByDefault)
        assertEquals(mapOf(location to false, dav to false), applied.lockboxWriteOverrides)
        val onlyOverrides = SettingsPreviewer.apply(preview, target, setOf(overrides)).source.preferences
        assertFalse(onlyOverrides.lockboxWritesByDefault)
        assertTrue(onlyOverrides.lockboxWritesFor(dav))
    }

    @Test fun `a bad protocol path or nonboolean override refuses the entire map`() {
        for ((key, value) in listOf("Local:/private/local-box" to JsonPrimitive(true),
            "Other:" + "ab".repeat(32) to JsonPrimitive(true), remote("owner") to JsonPrimitive("true"))) {
            val entries = JsonObject(mapOf(location to JsonPrimitive(true), key to value))
            val destination = TransferSource()
            val preview = SettingsPreviewer.of(TransferDocument(luna = 1, values = mapOf(overrides to entries)), destination)
            assertFalse(preview.rows.single().usable)
            assertTrue(preview.rows.single().items.isEmpty())
            val applied = SettingsPreviewer.apply(preview, destination, setOf(overrides))
            assertTrue(applied.source.preferences.lockboxWriteOverrides.isEmpty())
        }
    }
}
