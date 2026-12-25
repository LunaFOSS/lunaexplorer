package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.OverwriteDeleteDefault
import com.lunaexplorer.app.model.Preferences
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsInputTest {
    @Test fun `disabling tab history inheritance survives export import and restart`() {
        val current = TransferSource()
        val selected = setOf("advanced.inheritTabHistory")
        val source = TransferSource(preferences = Preferences(inheritTabHistory = false))
        val document = TransferCodec.export(source, selected, "test", 0)
        val imported = SettingsPreviewer.apply(SettingsPreviewer.of(document, current), current, selected).source
        val reopened = SessionCodec.decode(SessionCodec.encode(BrowserState(preferences = imported.preferences)))
        assertFalse(reopened.preferences.inheritTabHistory)
    }

    @Test fun `opening system Files in a new window survives export import and restart`() {
        val current = TransferSource()
        val selected = setOf("advanced.newSystemFilesWindow")
        val source = TransferSource(preferences = Preferences(newSystemFilesWindow = true))
        val document = TransferCodec.export(source, selected, "test", 0)
        val imported = SettingsPreviewer.apply(SettingsPreviewer.of(document, current), current, selected).source
        val reopened = SessionCodec.decode(SessionCodec.encode(BrowserState(preferences = imported.preferences)))
        assertTrue(reopened.preferences.newSystemFilesWindow)
    }

    @Test fun `transfer verification survives export import and restart`() {
        val selected = setOf("advanced.verifyTransfers")
        val source = TransferSource(preferences = Preferences(verifyTransfers = true))
        val current = TransferSource()
        val document = TransferCodec.export(source, selected, "test", 0)
        val imported = SettingsPreviewer.apply(SettingsPreviewer.of(document, current), current, selected).source
        val reopened = SessionCodec.decode(SessionCodec.encode(BrowserState(preferences = imported.preferences)))
        assertTrue(reopened.preferences.verifyTransfers)
    }

    @Test fun `overwrite preselection survives export import and restart`() {
        val selected = setOf("advanced.overwriteDeleteDefault")
        val source = TransferSource(preferences = Preferences(overwriteDeleteDefault = OverwriteDeleteDefault.EVERYWHERE))
        val current = TransferSource()
        val document = TransferCodec.export(source, selected, "test", 0)
        val imported = SettingsPreviewer.apply(SettingsPreviewer.of(document, current), current, selected).source
        val reopened = SessionCodec.decode(SessionCodec.encode(BrowserState(preferences = imported.preferences)))
        assertTrue(reopened.preferences.overwriteBeforeDelete)
    }

    @Test fun `operation history retention can be imported changed to keep all and reopened`() {
        val id = "advanced.operationHistoryLimit"
        val selected = setOf(id)
        val source = TransferSource(preferences = Preferences(operationHistoryLimit = 250))
        val current = TransferSource()
        val document = TransferCodec.export(source, selected, "test", 0)
        val imported = SettingsPreviewer.apply(SettingsPreviewer.of(document, current), current, selected).source
        val reopened = SessionCodec.decode(SessionCodec.encode(BrowserState(preferences = imported.preferences)))
        assertEquals(250, reopened.preferences.operationHistoryLimit)

        val keepAll = TransferCodec.export(current, selected, "test", 0)
        assertEquals(JsonNull, keepAll.values[id])
        val restored = SettingsPreviewer.apply(SettingsPreviewer.of(keepAll, imported), imported, selected).source
        assertEquals(null, restored.preferences.operationHistoryLimit)
    }

    @Test fun `invalid operation history retention does not replace the current limit`() {
        val id = "advanced.operationHistoryLimit"
        val current = TransferSource(preferences = Preferences(operationHistoryLimit = 50))
        for (invalid in listOf(JsonPrimitive(0), JsonPrimitive(10_001), JsonPrimitive("50"))) {
            val document = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(id to invalid))
            val preview = SettingsPreviewer.of(document, current)
            val imported = SettingsPreviewer.apply(preview, current, setOf(id)).source
            assertEquals(TransferVerdict.UNREADABLE, preview.rows.single().verdict)
            assertEquals(50, imported.preferences.operationHistoryLimit)
        }
        val reopened = SessionCodec.decode("""{"preferences":{"operationHistoryLimit":0}}""")
        assertEquals(null, reopened.preferences.operationHistoryLimit)
    }

    @Test fun `an old vault-only playback opt-in cannot override disabled background playback under app lock`() {
        val previous = SessionCodec.decode("""{"preferences":{"appScreenLock":true,"playbackWhileAppLocked":false,"vaultPlaybackWhileLocked":true}}""")
        assertTrue(previous.preferences.appScreenLock)
        assertFalse(previous.preferences.playbackWhileAppLocked)

        val legacyId = "vaults.vaultPlaybackWhileLocked"
        val olderExport = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(
            legacyId to JsonPrimitive(true),
            "files.showHidden" to JsonPrimitive(true),
        ))
        val current = TransferSource(preferences = previous.preferences)
        val preview = SettingsPreviewer.of(olderExport, current)
        val imported = SettingsPreviewer.apply(preview, current, olderExport.values.keys).source.preferences

        assertEquals(listOf(legacyId), preview.unknown)
        assertTrue(imported.showHidden)
        assertFalse(imported.playbackWhileAppLocked)
    }

    @Test fun `app lock playback controls can be disabled independently through settings import and restart`() {
        val background = "advanced.playbackWhileAppLocked"
        val pip = "advanced.pipWhileAppLocked"
        val disabled = TransferSource(preferences = Preferences(playbackWhileAppLocked = false, pipWhileAppLocked = false))
        val document = TransferCodec.export(disabled, setOf(background, pip), "test", 0)
        val current = TransferSource(preferences = Preferences(appScreenLock = true))
        val preview = SettingsPreviewer.of(document, current)
        fun apply(id: String): Preferences {
            val imported = SettingsPreviewer.apply(preview, current, setOf(id)).source.preferences
            return SessionCodec.decode(SessionCodec.encode(BrowserState(preferences = imported))).preferences
        }

        val audioOff = apply(background)
        assertTrue(audioOff.appScreenLock)
        assertFalse(audioOff.playbackWhileAppLocked)
        assertTrue(audioOff.pipWhileAppLocked)
        val pipOff = apply(pip)
        assertTrue(pipOff.playbackWhileAppLocked)
        assertFalse(pipOff.pipWhileAppLocked)
    }

    @Test fun `vault import move preference survives selective transfer and restart`() {
        val ids = setOf("vaults.moveOnVaultImport")
        val source = TransferSource(preferences = Preferences(moveOnVaultImport = true))
        val current = TransferSource()
        val document = TransferCodec.export(source, ids, "test", 0)
        val imported = SettingsPreviewer.apply(SettingsPreviewer.of(document, current), current, ids).source
        val reopened = SessionCodec.decode(SessionCodec.encode(BrowserState(preferences = imported.preferences)))
        assertTrue(reopened.preferences.moveOnVaultImport)
    }

    @Test fun `the app lock timeout survives export and restart`() {
        val ids = setOf("advanced.appScreenLockTimeoutSeconds")
        val source = TransferSource(preferences = Preferences(appScreenLockTimeoutSeconds = 90))
        val document = TransferCodec.export(source, ids, "test", 0)
        val current = TransferSource(preferences = Preferences(appScreenLock = true))
        val preview = SettingsPreviewer.of(document, current)
        val imported = SettingsPreviewer.apply(preview, current, ids).source.preferences
        val reopened = SessionCodec.decode(SessionCodec.encode(BrowserState(preferences = imported)))

        assertTrue(reopened.preferences.appScreenLock)
        assertEquals(90, reopened.preferences.appScreenLockTimeoutSeconds)
    }

    @Test fun `the emoji font opt-in survives a selective settings import and a restart`() {
        val ids = setOf("advanced.requestEmojiFontOnStartup")
        val enabled = TransferSource(preferences = Preferences(requestEmojiFontOnStartup = true))
        val document = TransferCodec.export(enabled, ids, "test", 0)
        val previous = SessionCodec.decode("""{"preferences":{"showHidden":true}}""")
        val current = TransferSource(preferences = previous.preferences)
        val preview = SettingsPreviewer.of(document, current)

        assertFalse(SettingsPreviewer.apply(preview, current, emptySet()).source.preferences.requestEmojiFontOnStartup)
        val imported = SettingsPreviewer.apply(preview, current, ids).source.preferences
        val reopened = SessionCodec.decode(SessionCodec.encode(BrowserState(preferences = imported)))
        assertTrue(reopened.preferences.requestEmojiFontOnStartup)
        assertTrue(reopened.preferences.showHidden)
    }

    @Test fun `an import replaces existing defaults in place and appends new entries in file order`() {
        val id = "defaults.apps"
        val kept = OpenDefault("ext:md", "reader", "", "")
        val old = OpenDefault("ext:txt", "old", "", "")
        val replacement = old.copy(target = "first")
        val added = OpenDefault("ext:log", "viewer", "", "")
        val another = added.copy(target = "editor")
        val current = TransferSource(openDefaults = listOf(kept, old))
        val incoming = TransferSource(openDefaults = listOf(added, replacement, old.copy(target = "second"), another))
        val document = TransferCodec.export(incoming, setOf(id), "test", 0)

        val preview = SettingsPreviewer.of(document, current)
        val result = SettingsPreviewer.apply(preview, current, setOf(id))

        assertEquals(listOf(kept, replacement, added, another), result.source.openDefaults)
    }

    @Test fun `a malformed scalar setting does not prevent other settings from importing`() {
        val source = TransferSource()
        val document = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(
            "files.showHidden" to JsonArray(emptyList()),
            "files.descending" to JsonPrimitive(true),
        ))

        val preview = SettingsPreviewer.of(document, source)
        val result = SettingsPreviewer.apply(preview, source, document.values.keys)

        assertEquals(TransferVerdict.UNREADABLE, preview.rows.single { it.id == "files.showHidden" }.verdict)
        assertEquals(1, result.refused.size)
        assertEquals(source.preferences.copy(descending = true), result.source.preferences)
    }

    @Test fun `nontext credentials cannot replace stored passwords or keys`() {
        val source = TransferSource(passwords = mapOf("nas" to "password"), b2Keys = mapOf("cloud" to "key"))
        val document = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(
            "network.smbPasswords" to JsonObject(mapOf("nas" to JsonArray(emptyList()))),
            "network.b2Keys" to JsonObject(mapOf("cloud" to JsonPrimitive(false))),
        ))

        val preview = SettingsPreviewer.of(document, source)
        val result = SettingsPreviewer.apply(preview, source, document.values.keys)

        assertTrue(preview.rows.all { it.verdict == TransferVerdict.UNREADABLE })
        assertEquals(source.passwords, result.source.passwords)
        assertEquals(source.b2Keys, result.source.b2Keys)
    }

    @Test fun `a nonfinite display scale is refused without changing preferences`() {
        val source = TransferSource()
        val document = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(
            "appearance.uiScale" to JsonPrimitive("NaN"),
        ))

        val preview = SettingsPreviewer.of(document, source)
        val result = SettingsPreviewer.apply(preview, source, document.values.keys)

        assertEquals(TransferVerdict.UNREADABLE, preview.rows.single().verdict)
        assertEquals(source.preferences, result.source.preferences)
    }

    @Test fun `a malformed folder view does not discard valid rows`() {
        val document = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(
            "files.folderViews" to JsonArray(listOf(
                JsonObject(mapOf("folder" to JsonObject(emptyMap()))),
                JsonObject(mapOf("folder" to JsonPrimitive("/photos"), "view" to JsonPrimitive("GRID_LARGE"),
                    "sort" to JsonPrimitive("NAME"), "descending" to JsonPrimitive(false))),
            )),
        ))

        val preview = SettingsPreviewer.of(document, TransferSource())
        val result = SettingsPreviewer.apply(preview, TransferSource(), document.values.keys)

        assertEquals(setOf("/photos"), result.source.folderViews.keys)
        assertTrue(result.refused.isEmpty())
    }
}
