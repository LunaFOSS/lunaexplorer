package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.ThumbnailContext.*
import com.lunaexplorer.app.model.withThumbnailQuality
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlinx.serialization.json.JsonPrimitive

class ThumbnailQualityTest {
    @Test fun separateSurfacesRequestTheirOwnResolutionEvenInRemoteVaults() {
        val qualities = mapOf(FILE_GRID to 200, VAULT to 137, NETWORK to 75,
            PICKER to 75, LOCKBOX_GALLERY to 200)
        assertEquals(640, FILE_GRID.pixels(qualities, 320))
        assertEquals(240, FILE_GRID.pixels(qualities, 320, network = true))
        assertEquals(438, FILE_GRID.pixels(qualities, 320, network = true, vault = true))
        assertEquals(240, PICKER.pixels(qualities, 320, network = true, vault = true))
        assertEquals(640, LOCKBOX_GALLERY.pixels(qualities, 320, network = true, vault = true))
        assertEquals(320, SEARCH.pixels(qualities, 320, network = true, vault = true))
        assertEquals(1024, LOCKBOX_GALLERY.pixels(qualities, 900))
    }

    @Test fun percentageOverridesSurviveRestartAndOutOfRangeImportsAreRefused() {
        val preferences = Preferences().withThumbnailQuality(LOCKBOX_GALLERY, 182).withThumbnailQuality(FILE_GRID, 96)
        val state = SessionCodec.decode("{}").copy(preferences = preferences)
        assertEquals(preferences, SessionCodec.decode(SessionCodec.encode(state)).preferences)
        val key = "appearance.thumbnailQuality.FILE_GRID"
        for (bad in listOf(74, 201)) {
            val document = TransferDocument(luna = 1, values = mapOf(key to JsonPrimitive(bad)))
            val preview = SettingsPreviewer.of(document, TransferSource(preferences = preferences))
            assertEquals(false, preview.rows.single().usable)
        }
    }

    @Test fun selectiveImportLeavesOtherQualitySettingsIntact() {
        val source = Preferences(lockboxGalleryByDefault = true)
            .withThumbnailQuality(LOCKBOX_GALLERY, 113).withThumbnailQuality(FILE_LIST, 200)
        val selection = setOf("appearance.thumbnailQuality.LOCKBOX_GALLERY", "vaults.lockboxGalleryByDefault")
        val encoded = TransferCodec.encode(TransferCodec.export(TransferSource(preferences = source), selection, "test", 0))
        val target = TransferSource(preferences = Preferences().withThumbnailQuality(FILE_LIST, 75))
        val preview = SettingsPreviewer.of(requireNotNull(TransferCodec.decode(encoded)), target)
        val applied = SettingsPreviewer.apply(preview, target, selection).source.preferences
        assertEquals(target.preferences.withThumbnailQuality(LOCKBOX_GALLERY, 113)
            .copy(lockboxGalleryByDefault = true), applied)
    }
}
