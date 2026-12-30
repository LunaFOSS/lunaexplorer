package com.lunaexplorer.core

import org.junit.Assert.assertEquals
import org.junit.Test

class FileTypesTest {
    @Test fun `specific provider MIME types take precedence over misleading file names`() {
        assertEquals("application/pdf", mimeTypeForFileName("report.jpg", "application/pdf"))
        assertEquals("text/csv; charset=utf-8", mimeTypeForFileName("image.psb", "text/csv; charset=utf-8"))
    }

    @Test fun `generic and missing provider types fall back to the same file recognition`() {
        for (reported in listOf(null, "", "*/*", "image/*", "Application/Octet-Stream; charset=binary", "b2/x-auto")) {
            assertEquals("video/x-matroska", mimeTypeForFileName("clip.MKV", reported))
            assertEquals("application/octet-stream", mimeTypeForFileName("no-extension", reported))
        }
    }
}
