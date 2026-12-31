package com.lunaexplorer.app.storage

import com.lunaexplorer.core.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ConversionStreamTest {
    private val ref = NodeRef("test", "table")
    private var data = "a,b\n1,2\n"
    private var file = Entry(ref, "table.csv", false, size = data.length.toLong(),
        capabilities = setOf(Capability.READ))
    private var closed = false
    private val provider = object : StorageProvider by MemoryStorageProvider("test"), BudgetedReads {
        override suspend fun stat(ref: NodeRef) = file
        override suspend fun openRead(ref: NodeRef): InputStream = error("Unbounded network read")
        override suspend fun openRead(ref: NodeRef, budget: ReadBudget): InputStream =
            object : ByteArrayInputStream(data.toByteArray()) {
                override fun close() { closed = true }
            }
    }

    @Test fun `a stream-only table converts without staging or seeking`() = runBlocking {
        val target = ByteArrayOutputStream()
        provider.withConversionStream(ref, data.length.toLong(), remote = true) {
            convertTable(it, TableConversionFormat.CSV, TableConversionFormat.TSV, target)
        }
        assertEquals("a\tb\r\n1\t2", target.toString("UTF-8").trimEnd())
        assertTrue(closed)
    }

    @Test fun `truncated or changed streams are rejected before publication`() {
        assertThrows(StorageException::class.java) {
            runBlocking {
                provider.withConversionStream(ref, 100L, true) {
                    it.readBytes()
                    file = file.copy(version = "new")
                }
            }
        }
        assertTrue(closed)
        data = "a"
        assertThrows(StorageException::class.java) {
            runBlocking { provider.withConversionStream(ref, 100L, true) { it.readBytes() } }
        }
    }

    @Test fun `unknown length cannot evade the limit`() {
        file = file.copy(size = null)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { provider.withConversionStream(ref, 4L, true) { it.readBytes() } }
        }
        assertTrue(closed)
    }
}
