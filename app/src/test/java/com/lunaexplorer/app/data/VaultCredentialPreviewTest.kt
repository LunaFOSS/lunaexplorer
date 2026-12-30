package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.Bookmark
import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.SavedRemoteVaultCredentials
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.VaultPasswordTransfer
import com.lunaexplorer.app.storage.cryptomator.RemoteVaultConnection
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class VaultCredentialPreviewTest {
    private val path = "/vaults/private"
    private val first = VaultPasswordTransfer("gocryptfs",
        MessageDigest.getInstance("SHA-256").digest(path.encodeToByteArray()).toHexString(),
        "21".repeat(32), "a password with spaces")
    private val second = first.copy(folderId = "32".repeat(32), password = "a different secret")
    private val chosen = setOf(VAULT_PASSWORDS)

    @Test fun `credential preview identifies vaults without displaying passwords and applies only selected records`() {
        val source = TransferSource(vaultPasswords = listOf(first, second))
        val document = TransferCodec.export(source, chosen, "test", 0)
        val here = TransferSource(bookmarks = listOf(Bookmark("Private photos", Destination.Vault(path))))
        val preview = SettingsPreviewer.of(document, here)
        val row = preview.rows.single()
        val item = row.items.single { it.label == "Private photos" }
        assertTrue(row.current.isEmpty() && row.offered.isEmpty())
        assertTrue(row.items.all { it.probe.isEmpty() })
        assertTrue(row.items.none { first.password in it.toString() || second.password in it.toString() })
        assertTrue(row.items.any { it.label.contains(second.folderId.take(12)) })
        val result = SettingsPreviewer.apply(preview, here, chosen, mapOf(VAULT_PASSWORDS to setOf(item.key)))
        assertTrue(result.refused.isEmpty())
        assertEquals(listOf(first), result.source.vaultPasswords)
    }

    @Test fun `local lockboxes round trip as sensitive locations and passwords and never as remote bookmarks`() {
        val location = RememberedVault(VaultKind.LOCKBOX_LOCAL, "Personal", first.configDigest, path)
        val password = first.copy(format = "lunalockbox", folderId = requireNotNull(location.localPasswordId))
        val here = TransferSource(bookmarks = listOf(Bookmark("Photos", Destination.Vault(path))))
        val source = TransferSource(rememberedVaults = listOf(location), vaultPasswords = listOf(password))
        val ids = setOf(REMEMBERED_VAULTS, VAULT_PASSWORDS)
        assertTrue(SettingsRegistry.units.filter { it.id in ids }.all { it.sensitive && !it.selectedByDefaultForExport })
        val document = TransferCodec.export(source, ids, "test", 0)
        val preview = SettingsPreviewer.of(document, here)
        val items = preview.rows.flatMap { it.items }
        assertEquals(setOf("Personal", "Photos"), items.map { it.label }.toSet())
        assertFalse(password.password in items.toString())
        val result = SettingsPreviewer.apply(preview, here, ids)
        assertTrue(result.refused.isEmpty())
        assertEquals(listOf(location), result.source.rememberedVaults)
        assertEquals(listOf(password), result.source.vaultPasswords)
        assertTrue(result.source.remoteVaultCredentials.isEmpty())

        val malformed = Bookmark("Other", Destination.RemoteVault(location.id, location.kind, "smb://nas/share"))
        val bookmarks = setOf("vaults.sidebarBookmarks")
        val bad = TransferCodec.export(TransferSource(bookmarks = listOf(malformed)), bookmarks, "test", 0)
        val filtered = SettingsPreviewer.apply(SettingsPreviewer.of(bad, here), here, bookmarks)
        assertEquals(here.bookmarks, filtered.source.bookmarks)
    }

    @Test fun `malformed or ambiguous credentials are refused without including input in the preview`() {
        val source = TransferSource(vaultPasswords = listOf(first))
        val document = TransferCodec.export(source, chosen, "test", 0)
        val record = (document.values.getValue(VAULT_PASSWORDS) as JsonArray).single() as JsonObject
        val bad = listOf(
            JsonPrimitive(first.password),
            JsonArray(listOf(record, record)),
            JsonArray(listOf(JsonObject(record + ("format" to JsonPrimitive(first.password))))),
            JsonArray(listOf(JsonObject(record + ("password" to JsonPrimitive(1234))))),
        )
        for (value in bad) {
            val preview = SettingsPreviewer.of(document.copy(values = mapOf(VAULT_PASSWORDS to value)), source)
            val row = preview.rows.single()
            assertEquals(TransferVerdict.UNREADABLE, row.verdict)
            assertTrue(row.items.isEmpty() && row.offered.isEmpty() && row.current.isEmpty())
            assertFalse(row.refusal.contains(first.password))
            assertFalse(preview.suggested.contains(VAULT_PASSWORDS))
            val result = SettingsPreviewer.apply(preview, source, chosen)
            assertEquals(listOf(first), result.source.vaultPasswords)
            assertTrue(result.applied.isEmpty())
        }
    }

    @Test fun `remote credential imports select vaults by location without displaying connection secrets`() {
        val credentials = listOf("photos", "documents").map { bucket ->
            val access = "access-$bucket"
            val location = RememberedVault(VaultKind.S3, bucket, "da".repeat(32), region = "us-east-1", bucket = bucket,
                account = access, remoteId = RemoteVaultConnection.S3.locationId("", "us-east-1", bucket, "", access))
            SavedRemoteVaultCredentials(location, access, "secret-$bucket", "password-$bucket", "token-$bucket")
        }
        val ids = setOf(REMOTE_VAULT_CREDENTIALS)
        val document = TransferCodec.export(TransferSource(remoteVaultCredentials = credentials), ids, "test", 0)
        val here = TransferSource()
        val preview = SettingsPreviewer.of(document, here)
        val row = preview.rows.single()
        assertEquals(listOf("photos", "documents"), row.items.map { it.label })
        assertTrue(row.items.all { it.probe.isEmpty() })
        for (record in credentials) {
            for (secret in listOf(record.username, record.password, record.serverPassword, record.sessionToken)) {
                assertFalse(secret in row.items.toString())
            }
        }
        val selected = mapOf(REMOTE_VAULT_CREDENTIALS to setOf(row.items.last().key))
        val result = SettingsPreviewer.apply(preview, here, ids, selected)
        assertTrue(result.refused.isEmpty())
        assertEquals(listOf(credentials.last()), result.source.remoteVaultCredentials)
        assertTrue(result.source.rememberedVaults.isEmpty())
    }

    @Test fun `existing vault preference backups open under Vaults`() {
        val document = requireNotNull(TransferCodec.decode(
            """{"luna":1,"values":{"files.vaultThumbnailsMaxMb":7,"files.vaultLockTimeoutMinutes":2}}"""))
        val here = TransferSource()
        val preview = SettingsPreviewer.of(document, here)
        assertTrue(preview.unknown.isEmpty())
        assertEquals(setOf("Vaults"), preview.rows.map { it.page }.toSet())
        val preferences = SettingsPreviewer.apply(preview, here, preview.suggested).source.preferences
        assertEquals(7, preferences.vaultThumbnailsMaxMb)
        assertEquals(2, preferences.vaultLockTimeoutMinutes)
    }
}
