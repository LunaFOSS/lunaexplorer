package com.lunaexplorer.app.storage

import android.app.Application
import android.net.Uri
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class VaultIncomingInputsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()
    private val incoming by lazy { IncomingStorageProvider(app) }
    private var unlocked = true
    private val provider by lazy { VaultIncomingInputs(temporary.root, incoming) { unlocked } }

    private fun source(name: String, content: ByteArray): Entry {
        val uri = Uri.parse("content://other.app.share/$name")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(content) }
        return Entry(incoming.referenceTo(uri), name, false, size = content.size.toLong())
    }

    @Test fun `vault imports keep opaque inputs for conflict retries and revoke already opened readers on lock`() = runBlocking {
        val bytes = ByteArray(300_017) { it.toByte() }
        val items = listOf(source("secret.bin", bytes), source("empty", byteArrayOf()))
        val pending = mutableSetOf<NodeRef>()
        val staging = File(app.noBackupFilesDir, "incoming-saves")
        val before = staging.listFiles().orEmpty().toSet()
        provider.withQueuedCopies(items, "vault-test", { pending.toSet() }, verify = true) { inputs ->
            assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString(), inputs.first().sha256)
            val refs = inputs.map { it.ref }
            assertEquals(items.size, refs.size)
            assertTrue(refs.all { it.isVaultEntry && !it.key.contains("secret") && !it.key.contains("content:") })
            assertEquals(before, staging.listFiles().orEmpty().toSet())
            assertTrue(temporary.root.listFiles().orEmpty().isEmpty())
            pending += refs
        }
        val ref = pending.first()
        assertEquals("secret.bin", provider.stat(ref).name)
        assertEquals(0L, provider.stat(pending.last()).size)
        provider.openRead(ref).use { reader ->
            val partial = ByteArray(70_001)
            java.io.DataInputStream(reader).readFully(partial)
            assertArrayEquals(bytes.copyOf(partial.size), partial)
        }
        repeat(2) {
            assertArrayEquals(bytes, provider.openRead(ref).use { it.readBytes() })
            assertEquals(-1, provider.openRead(pending.last()).use { it.read() })
        }
        provider.openRead(ref).use { reader ->
            assertEquals(0, reader.read())
            unlocked = false
            assertThrows(StorageException::class.java) { reader.read() }
            provider.revoke("vault-test")
            unlocked = true
            assertThrows(StorageException::class.java) { reader.read() }
            Unit
        }
    }

    @Test fun `an incomplete vault batch is never queued and has no plaintext fallback`() {
        val items = listOf(source("good", byteArrayOf(1)), source("short", byteArrayOf(2)).copy(size = 3))
        var queued = false
        assertThrows(IllegalStateException::class.java) {
            runBlocking { provider.withQueuedCopies(items, "vault-test", { emptySet() }) { queued = true } }
        }
        assertFalse(queued)
        assertTrue(temporary.root.listFiles().orEmpty().isEmpty())
    }
}
