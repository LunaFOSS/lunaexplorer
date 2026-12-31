package com.lunaexplorer.app.storage

import com.lunaexplorer.core.StorageException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ViewerInputTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun `direct inputs preserve the original and detect changes`() = runBlocking {
        val photo = files.newFile("photo.png").apply { writeText("photo") }
        val provider = LocalStorageProvider(listOf(LocalRoot("test", "Test", files.root)))
        val entry = provider.stat(requireNotNull(provider.referenceTo(photo.absolutePath)))
        val original = requireNotNull(ViewerInput.direct(provider, entry, 100L, "Too large"))
        original.use {
            assertEquals(photo, it.file)
            it.checkUnchanged()
            photo.appendText(" has changed")
            assertThrows(StorageException::class.java) { it.checkUnchanged() }
        }
        assertEquals("photo has changed", photo.readText())
        assertThrows(StorageException::class.java) { ViewerInput.direct(provider, entry, 1L, "Too large") }
        Unit
    }

    @Test fun `a viewer cleans up only the copy it owns`() {
        val copy = files.newFile()
        ViewerInput.owned(copy).close()
        assertFalse(copy.exists())
    }
}
