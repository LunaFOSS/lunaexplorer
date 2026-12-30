package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.ExplorerAction.*
import com.lunaexplorer.app.model.ExplorerMenus
import com.lunaexplorer.app.model.ExplorerMenuLayout
import com.lunaexplorer.app.model.ExplorerSection
import com.lunaexplorer.app.model.ExplorerSurface.*
import com.lunaexplorer.app.model.Preferences
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExplorerMenusTransferTest {
    private val units = setOf("explorer.locationMenu", "explorer.selectionMenu", "explorer.selectionBar", "explorer.selectionMore",
        "explorer.viewerMenu", "explorer.lockboxBar", "explorer.lockboxMore")

    @Test fun everyDefaultLayoutUsesOnlyItsAvailableActions() {
        val menus = ExplorerMenus()
        for (surface in com.lunaexplorer.app.model.ExplorerSurface.entries) {
            val defaults = menus.actions(surface)
            assertEquals(surface.name, defaults, menus.withActions(surface, defaults).actions(surface))
        }
        assertFalse(MOVE_WITHIN_LOCKBOX in menus.available(VIEWER_MENU))
        assertFalse(OVERWRITE_DELETE in menus.available(LOCKBOX_MORE))
    }

    @Test fun `a customized folder menu gains procedures on upgrade until explicitly hidden`() {
        val old = SessionCodec.decode("""{"preferences":{"explorerMenus":{"layouts":{"LOCATION_MENU":["REFRESH","NEW_TAB"]}}}}""")
        val menus = old.preferences.explorerMenus
        assertEquals(listOf(REFRESH, NEW_TAB, STORED_PROCEDURES), menus.actions(LOCATION_MENU))

        val hidden = menus.withActions(LOCATION_MENU, listOf(REFRESH, NEW_TAB))
        val restored = SessionCodec.decode(SessionCodec.encode(old.copy(preferences = old.preferences.copy(explorerMenus = hidden))))
        assertEquals(listOf(REFRESH, NEW_TAB), restored.preferences.explorerMenus.actions(LOCATION_MENU))
    }

    @Test fun `customized layouts retain order and empty lists through a session and transfer`() {
        val menus = ExplorerMenus()
            .withActions(LOCATION_MENU, listOf(STORED_PROCEDURES, VIEW_SORT, REFRESH))
            .withActions(SELECTION_MENU, listOf(PROPERTIES, OPEN))
            .withActions(SELECTION_BAR, listOf(SHARE_WITHOUT_METADATA, SHARE, COPY))
            .withActions(SELECTION_MORE, emptyList())
            .withActions(VIEWER_MENU, listOf(SHARE, PROPERTIES, COPY))
            .withActions(LOCKBOX_BAR, listOf(LOCKBOX_TAGS, SHARE))
            .withActions(LOCKBOX_MORE, listOf(MOVE_WITHIN_LOCKBOX, MOVE, COPY, DELETE))
        val preferences = Preferences(explorerMenus = menus)

        val restored = SessionCodec.decode(SessionCodec.encode(BrowserState(preferences = preferences)))
        assertEquals(menus, restored.preferences.explorerMenus)
        assertTrue(restored.preferences.explorerMenus.isCustomized(SELECTION_MORE))
        assertTrue(restored.preferences.explorerMenus.actions(SELECTION_MORE).isEmpty())

        val export = TransferCodec.export(TransferSource(preferences = preferences), units, "test", 0)
        val document = requireNotNull(TransferCodec.decode(TransferCodec.encode(export)))
        val recipient = TransferSource()
        val imported = SettingsPreviewer.apply(SettingsPreviewer.of(document, recipient), recipient, units)
        assertTrue(imported.refused.isEmpty())
        assertEquals(menus, imported.source.preferences.explorerMenus)
    }

    @Test fun `an older session and an imported default use the default layout`() {
        val old = SessionCodec.decode("""{"preferences":{"showHidden":true}}""")
        assertTrue(old.preferences.showHidden)
        assertFalse(old.preferences.explorerMenus.isCustomized(SELECTION_BAR))

        val recipient = TransferSource(preferences = Preferences(explorerMenus = ExplorerMenus()
            .withActions(SELECTION_BAR, listOf(LOOK_INSIDE))
            .withActions(SELECTION_MORE, emptyList())))
        val barUnit = setOf("explorer.selectionBar")
        val document = TransferCodec.export(TransferSource(), barUnit, "test", 0)
        val imported = SettingsPreviewer.apply(SettingsPreviewer.of(document, recipient), recipient, barUnit)
        assertTrue(imported.refused.isEmpty())
        val menus = imported.source.preferences.explorerMenus
        assertFalse(menus.isCustomized(SELECTION_BAR))
        assertTrue(menus.isCustomized(SELECTION_MORE))
        assertTrue(menus.actions(SELECTION_MORE).isEmpty())
    }

    @Test fun `invalid imported actions do not replace an existing layout`() {
        val recipient = TransferSource(preferences = Preferences(explorerMenus = ExplorerMenus()
            .withActions(SELECTION_BAR, listOf(COPY, SHARE))))
        val document = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(
            "explorer.selectionBar" to JsonArray(listOf(JsonPrimitive("NEW_FOLDER"))),
            "explorer.selectionMenu" to JsonArray(listOf(JsonPrimitive("FUTURE_ACTION"))),
            "explorer.locationMenu" to JsonPrimitive(false),
        ))
        val preview = SettingsPreviewer.of(document, recipient)
        assertTrue(preview.rows.all { it.verdict == TransferVerdict.UNREADABLE })
        val imported = SettingsPreviewer.apply(preview, recipient, units)
        assertEquals(3, imported.refused.size)
        assertEquals(recipient, imported.source)
    }

    @Test fun `grouped menus retain section order and expansion when transferring one menu`() {
        val menu = ExplorerMenuLayout(listOf(
            ExplorerSection("Tools", listOf(PROPERTIES, COMPARE_FOLDERS), collapsed = true),
            ExplorerSection("Quick", listOf(NEW_FOLDER, VIEW_SORT)),
            ExplorerSection("Later", emptyList()),
        ))
        val menus = ExplorerMenus().withLayout(LOCATION_MENU, menu)
        val preferences = Preferences(explorerMenus = menus)
        val session = SessionCodec.decode(SessionCodec.encode(BrowserState(preferences = preferences)))
        assertEquals(menu, session.preferences.explorerMenus.layout(LOCATION_MENU))
        val recipient = TransferSource(preferences = Preferences(explorerMenus = ExplorerMenus()
            .withActions(LOCATION_MENU, listOf(NEW_TAB)).withActions(SELECTION_MENU, listOf(COPY))))
        val requested = setOf("explorer.locationMenu")
        val exported = TransferCodec.export(TransferSource(preferences = preferences), requested, "test", 0)
        val document = requireNotNull(TransferCodec.decode(TransferCodec.encode(exported)))
        val applied = SettingsPreviewer.apply(SettingsPreviewer.of(document, recipient), recipient, requested)
        assertTrue(applied.refused.isEmpty())
        val result = applied.source.preferences.explorerMenus
        assertEquals(menu, result.layout(LOCATION_MENU))
        assertEquals(listOf(COPY), result.actions(SELECTION_MENU))
        val legacy = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(
            "explorer.locationMenu" to JsonArray(listOf(JsonPrimitive("NEW_TAB"), JsonPrimitive("REFRESH")))))
        val previous = SettingsPreviewer.apply(SettingsPreviewer.of(legacy, applied.source), applied.source, requested)
        val flat = previous.source.preferences.explorerMenus.layout(LOCATION_MENU).sections.single()
        assertEquals(listOf(NEW_TAB, REFRESH), flat.actions)
        assertFalse(flat.collapsed)
    }

    @Test fun `invalid section data cannot replace a customized layout`() {
        val recipient = TransferSource(preferences = Preferences(explorerMenus = ExplorerMenus()
            .withActions(LOCATION_MENU, listOf(NEW_TAB))))
        val invalid = listOf(
            """{"sections":[]}""",
            """{"sections":[{"title":" ","actions":["NEW_FILE"]}]}""",
            """{"sections":[{"title":"Files","actions":["DELETE"]}]}""",
            """{"sections":[{"title":"Files","actions":["LOCK_VAULT"],"collapsed":true}]}""",
            """{"sections":[{"title":"Files","actions":["NEW_FILE"]},{"title":"files","actions":[]}]}""",
            """{"sections":[{"title":"Files","actions":["NEW_FILE"]},{"title":"Other","actions":["NEW_FILE"]}]}""",
            """{"sections":[{"title":"Files","actions":["UNKNOWN"]}]}""",
        )
        for (json in invalid) {
            val document = TransferDocument(luna = TRANSFER_FORMAT, values = mapOf(
                "explorer.locationMenu" to TransferCodec.json.parseToJsonElement(json)))
            val preview = SettingsPreviewer.of(document, recipient)
            assertEquals(json, TransferVerdict.UNREADABLE, preview.rows.single().verdict)
            assertEquals(recipient, SettingsPreviewer.apply(preview, recipient, units).source)
        }
    }

    @Test fun `dragging between sections follows the target row and removal keeps actions`() {
        val menu = ExplorerMenuLayout(listOf(
            ExplorerSection("First", listOf(NEW_FOLDER, NEW_FILE)),
            ExplorerSection("Next", listOf(REFRESH, FILTER), collapsed = true),
        ))
        val moved = menu.reorder(0, 2)
        assertEquals(listOf(NEW_FILE), moved.sections.first().actions)
        assertEquals(listOf(REFRESH, NEW_FOLDER, FILTER), moved.sections.last().actions)
        assertTrue(moved.sections.last().collapsed)
        assertEquals(menu, moved.reorder(2, 0))
        assertEquals(moved.actions, moved.removeSection(1).actions)
        assertEquals(moved.actions, moved.removeSection(0).actions)
    }
}
