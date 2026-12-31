package com.lunaexplorer.app.storage.b2

import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.ReadBudget
import java.io.InputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class B2MediaReadTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `whole file reads reuse the response and seek within the same object version`() = runBlocking {
        val size = 4 shl 20
        val backend = FakeB2Backend("media")
        backend.put("media", "video.mp4", "a".repeat(size))
        val account = B2Account(id = "cloud", name = "Cloud", keyId = "key", bucket = "media")
        val delegate = FakeB2Connector(backend)
        val offsets = mutableListOf<Long>()
        val original = backend.bucket("media")
        val bucket = object : B2Bucket by original {
            override fun open(item: B2Item, from: Long): InputStream {
                offsets += from
                return original.open(item, from)
            }
        }
        val connector = B2Connector { object : B2Session by delegate.connect(it) {
            override fun bucket(name: String) = bucket
        } }
        val provider = B2StorageProvider({ listOf(account) }, { it.copy(applicationKey = "key") },
            connector, B2ListingCache(temporary.newFolder()), temporary.newFolder())
        val budget = ReadBudget.wholeFile(2L * size)
        provider.openChannel(NodeRef("b2", "cloud:media:video.mp4"), budget).use { channel ->
            val buffer = ByteBuffer.allocate(128 * 1024)
            while (channel.position() < size) {
                buffer.clear()
                assertTrue(channel.read(buffer) > 0)
                assertEquals('a'.code.toByte(), buffer[0])
            }
            assertEquals(size.toLong(), budget.bytesRead)
            assertEquals(listOf(0L), offsets)
            backend.put("media", "video.mp4", "b".repeat(size))
            channel.position(0)
            buffer.clear()
            assertTrue(channel.read(buffer) > 0)
            assertEquals('a'.code.toByte(), buffer[0])
            assertEquals(listOf(0L, 0L), offsets)
        }
    }
}
