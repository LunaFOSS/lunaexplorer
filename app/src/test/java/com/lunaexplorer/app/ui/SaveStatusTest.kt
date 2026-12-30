package com.lunaexplorer.app.ui

import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class SaveStatusTest {
    @Test fun `conflict handoff is neither success nor failure in the save dialog`() {
        val resolved = saveStatus("RESOLVED")
        assertFalse(resolved.waiting)
        assertFalse(resolved.failed)
        assertFalse(resolved.saved)
        assertTrue(saveStatus(null).waiting)
        assertTrue(saveStatus("SUCCEEDED").saved)
        assertFalse(saveStatus("PARTIAL").saved)
        assertTrue(saveStatus("PARTIAL").failed)
        assertFalse(saveStatus("CANCELLED").failed)
        assertFalse(saveStatus("unknown").saved)
    }
}
