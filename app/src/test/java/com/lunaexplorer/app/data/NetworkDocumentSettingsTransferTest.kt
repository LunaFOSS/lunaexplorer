package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.ServedFolder
import com.lunaexplorer.core.NodeRef
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkDocumentSettingsTransferTest {
    private val id = "documents.folders"

    @Test fun `network grants survive session and selective transfers without credential data or local path probes`() {
        val first = ServedFolder("/typed/folder ", "Photos", NodeRef("smb", "one:media:"), networkIdentity = "a".repeat(64))
        val second = ServedFolder(first.path, "Public", NodeRef("smb", "two:media:"), false, "b".repeat(64))
        val local = ServedFolder("/typed/folder ", readOnly = true)
        val settings = Preferences(servedFolders = listOf(first, second, local))
        val restored = SessionCodec.decode(SessionCodec.encode(BrowserState(preferences = settings)))
        assertEquals(settings.servedFolders, restored.preferences.servedFolders)
        val source = TransferSource(preferences = settings, passwords = mapOf("one" to "sensitive"))
        val raw = TransferCodec.encode(TransferCodec.export(source, setOf(id), "test", 0))
        assertFalse("sensitive" in raw)
        val target = TransferSource(preferences = Preferences(servedFolders = listOf(first.copy(name = "Prior"))))
        val preview = SettingsPreviewer.of(requireNotNull(TransferCodec.decode(raw)), target)
        val rows = preview.rows.single().items
        assertEquals(3, rows.size)
        assertTrue(rows.take(2).all { it.probe.isEmpty() })
        assertEquals(local.path, rows.last().probe)
        val result = SettingsPreviewer.apply(preview, target, setOf(id), mapOf(id to setOf(second.identity, local.identity)))
        assertEquals(target.preferences.servedFolders + second + local, result.source.preferences.servedFolders)
    }

    @Test fun `old local settings keep access and malformed remote references never become local grants`() {
        val endpoint = "c".repeat(64)
        val value = Json.parseToJsonElement("""
            [
                {"path":"/legacy "},
                {"path":"/invalid","remote":{"provider":"smb"}},
                {"path":"/forbidden","remote":{"provider":"vault-locked","key":"root"},"networkIdentity":"$endpoint"},
                {"path":"/unbound","remote":{"provider":"smb","key":"one:bad:"}},
                {"path":"/no-reference","networkIdentity":"$endpoint"},
                {"path":"NAS/photos","remote":{"provider":"smb","key":"one:photos:"},"networkIdentity":"$endpoint"},
                {"path":"DAV","remote":{"provider":"webdav","key":"remote"},"readOnly":false,"networkIdentity":"$endpoint"}
            ]
        """.trimIndent())
        val imported = servedFolders().write(TransferValue(value), TransferSource()) as TransferWrite.Applied
        assertEquals(listOf(
            ServedFolder("/legacy "),
            ServedFolder("NAS/photos", remote = NodeRef("smb", "one:photos:"), readOnly = true, networkIdentity = endpoint),
            ServedFolder("DAV", remote = NodeRef("webdav", "remote"), readOnly = true, networkIdentity = endpoint),
        ), imported.source.preferences.servedFolders)
    }
}
