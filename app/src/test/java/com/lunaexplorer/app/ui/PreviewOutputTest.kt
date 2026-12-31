package com.lunaexplorer.app.ui

import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PreviewOutputTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `overflow preserves everything already encoded and continues to one file`() {
        var creates = 0
        val output = PreviewOutput(4) { creates++; temp.newFile() }
        output.use {
            it.write(byteArrayOf(0, 1, 2, 3, 4), 1, 4)
            assertNull(it.file)
            it.write(5)
            it.write(byteArrayOf(6, 7))
            it.finish()
            assertEquals(1, creates)
            assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7), requireNotNull(it.file).readBytes())
        }
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun `a completed preview owns the file until dismissed`() {
        val file = PreviewOutput(1) { temp.newFile() }.use {
            it.write(byteArrayOf(1, 2))
            it.finish()
            it.retainFile()
            requireNotNull(it.file)
        }
        assertArrayEquals(byteArrayOf(1, 2), file.readBytes())
    }

    @Test fun `a failed approval cannot be retried by an encoder or hidden by its error`() {
        var attempts = 0
        val denied = IOException("Denied")
        PreviewOutput(2) { attempts++; throw denied }.use {
            it.write(1)
            repeat(2) { _ -> assertSame(denied, assertThrows(IOException::class.java) { it.write(byteArrayOf(2, 3)) }) }
            assertEquals(1, attempts)
            assertThrows(IOException::class.java) { it.finish() }
            assertNull(it.file)
        }
    }

    @Test fun `a memory only preview never spills`() {
        PreviewOutput(4, null).use {
            it.write(byteArrayOf(1, 2, 3, 4))
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), it.toByteArray())
            assertThrows(IOException::class.java) { it.write(5) }
            assertNull(it.file)
        }
    }
}
