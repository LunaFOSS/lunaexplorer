package com.lunaexplorer.app.storage

import android.graphics.Bitmap
import android.net.Uri
import com.lunaexplorer.core.BudgetedReads
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.MemoryStorageProvider
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.ReadBudget
import com.lunaexplorer.core.StorageProvider
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VaultThumbnailTest {
    @Test fun `remote vault image passes reuse one handle with the smaller ciphertext allowance`() = runBlocking {
        val memory = MemoryStorageProvider("vault-remote")
        val ref = memory.file(memory.root, "private.png", "")
        val bitmap = Bitmap.createBitmap(5, 3, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
        val size = bytes.size.toLong()
        val entry = memory.stat(ref).copy(size = size, mimeType = "image/png")
        val budgets = mutableListOf<ReadBudget>()
        var unbudgeted = 0
        val provider = object : StorageProvider by memory, BudgetedReads {
            override val features = setOf(Feature.NETWORK, Feature.RANGE_READ)
            override suspend fun stat(ref: NodeRef): Entry { unbudgeted++; return entry }
            override suspend fun openChannel(ref: NodeRef) = SeekableInMemoryByteChannel(bytes).also { unbudgeted++ }
            override suspend fun openRead(ref: NodeRef) = bytes.inputStream().also { unbudgeted++ }
            override suspend fun openRead(ref: NodeRef, budget: ReadBudget) = error("Expected seekable image access")
            override suspend fun openChannel(ref: NodeRef, budget: ReadBudget): SeekableInMemoryByteChannel {
                budgets += budget
                budget.read(bytes.size) { allowed -> check(allowed == bytes.size); allowed }
                return SeekableInMemoryByteChannel(bytes)
            }
        }
        val loader = ThumbnailLoader(RuntimeEnvironment.getApplication(), ProviderRegistry(listOf(provider)))
        loader.preloadLocalPicture(entry, 32)
        assertNull(loader.load(entry, 32, networkBudget = 0, vaultLimit = size * 2))
        assertTrue(budgets.isEmpty())
        for ((network, vault) in listOf(size to size * 2, size * 2 to size)) {
            assertNotNull(loader.load(entry, 32, networkBudget = network, vaultLimit = vault))
            assertEquals(size, budgets.single().max)
            budgets.clear()
        }
        assertNotNull(loader.load(entry, 32, networkBudget = size * 2, vaultLimit = size * 2))
        assertEquals(0, unbudgeted)
        assertNull(loader.cached(entry, 32))
    }

    @Test fun `vault previews honor current size and bypass the system provider and shared cache`() = runBlocking {
        val memory = MemoryStorageProvider("vault-test")
        val ref = memory.file(memory.root, "private.png", "")
        val bitmap = Bitmap.createBitmap(6, 5, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
        memory.openWrite(ref).use { it.write(bytes) }
        var systemCalls = 0
        var reads = 0
        var reportedSize: Long? = null
        val provider = object : StorageProvider by memory, ContentAddressable {
            override fun contentUri(ref: NodeRef): Uri? {
                systemCalls++
                return null
            }
            override suspend fun stat(ref: NodeRef): Entry = memory.stat(ref).let { it.copy(mimeType = "image/png", size = reportedSize ?: it.size) }
            override suspend fun openChannel(ref: NodeRef) = SeekableInMemoryByteChannel(bytes).also { reads++ }
        }
        val loader = ThumbnailLoader(RuntimeEnvironment.getApplication(), ProviderRegistry(listOf(provider)))
        val picture = provider.stat(ref)
        val size = bytes.size.toLong()
        assertNull(loader.load(picture, 32))
        assertNull(loader.load(picture.copy(size = null), 32, vaultLimit = size))
        assertNull(loader.load(picture.copy(size = 1), 32, vaultLimit = size - 1))
        assertNull(loader.load(picture.copy(mimeType = "application/pdf"), 32, vaultLimit = size))
        assertEquals(0, reads)
        assertNotNull(loader.load(picture, 32, vaultLimit = size))
        assertTrue(reads > 0)
        assertEquals(0, systemCalls)
        assertNull(loader.cached(picture, 32))
        reportedSize = 1
        assertNull(loader.load(picture.copy(size = 1), 32, vaultLimit = size - 1))
    }

    @Test fun `vault thumbnail retention evicts the least recently used bitmap across mounts`() = runBlocking {
        val first = MemoryStorageProvider("vault-first")
        val second = MemoryStorageProvider("vault-second")
        val picture = image(first)
        val another = image(first, "another.png")
        val elsewhere = image(second)
        val loader = ThumbnailLoader(RuntimeEnvironment.getApplication(), ProviderRegistry(listOf(provider(first), provider(second)))) { true }
        val limit = picture.size!!
        val one = requireNotNull(loader.load(picture, 32, vaultLimit = limit)).allocationByteCount
        loader.setVaultThumbnailBudget(one * 2)
        loader.setVaultThumbnailsForeground(true)

        val pic = requireNotNull(loader.load(picture, 32, vaultLimit = limit))
        assertNotNull(loader.load(another, 32, vaultLimit = limit))
        assertSame(pic, loader.cached(picture, 32, vaultLimit = limit))
        assertSame(pic, loader.cached(picture, 16, vaultLimit = limit))
        assertNull(loader.cached(picture, 64, vaultLimit = limit))
        val otherPic = loader.load(elsewhere, 32, vaultLimit = limit)
        assertNotNull(otherPic)
        assertSame(pic, loader.cached(picture, 32, vaultLimit = limit))
        assertNull(loader.cached(another, 32, vaultLimit = limit))
        assertNull(loader.cached(picture.copy(version = "next"), 32, vaultLimit = limit))
        assertNull(loader.load(picture.copy(version = "previous"), 32, vaultLimit = limit))
        assertNull(loader.cached(picture, 32, vaultLimit = limit + 1))

        loader.clearVaultThumbnails(setOf(first.id))
        assertNull(loader.cached(picture, 32, vaultLimit = limit))
        assertSame(otherPic, loader.cached(elsewhere, 32, vaultLimit = limit))
        loader.setVaultThumbnailBudget(0)
        assertNull(loader.cached(elsewhere, 32, vaultLimit = limit))
    }

    @Test fun `a vault thumbnail in progress cannot refill a cache cleared by pausing or locking`() = runBlocking {
        for ((locking, reopening, budget) in listOf(
            Triple(false, false, 1 shl 20), Triple(true, false, 1 shl 20),
            Triple(true, true, 1 shl 20), Triple(true, true, 0),
        )) {
            val memory = MemoryStorageProvider("vault-paused")
            val picture = image(memory)
            val limit = picture.size!!
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val unlocked = AtomicBoolean(true)
            val provider = object : StorageProvider by memory {
                override suspend fun stat(ref: NodeRef) = picture
                override suspend fun openChannel(ref: NodeRef): SeekableInMemoryByteChannel {
                    started.complete(Unit)
                    resume.await()
                    return SeekableInMemoryByteChannel(memory.openRead(ref).use { it.readBytes() })
                }
            }
            val loader = ThumbnailLoader(RuntimeEnvironment.getApplication(), ProviderRegistry(listOf(provider))) { unlocked.get() }
            loader.setVaultThumbnailBudget(budget)
            loader.setVaultThumbnailsForeground(true)
            val rendering = async { loader.load(picture, 32, vaultLimit = limit) }
            started.await()
            if (locking) {
                unlocked.set(false)
                loader.clearVaultThumbnails(setOf(provider.id))
                if (reopening) unlocked.set(true)
            } else {
                loader.setVaultThumbnailsForeground(false)
                loader.setVaultThumbnailsForeground(true)
            }
            resume.complete(Unit)
            if (locking) assertNull(rendering.await()) else assertNotNull(rendering.await())
            assertNull(loader.cached(picture, 32, vaultLimit = limit))
            if (!locking) {
                assertNotNull(loader.load(picture, 32, vaultLimit = limit))
                assertNotNull(loader.cached(picture, 32, vaultLimit = limit))
            }
        }
    }

    private suspend fun image(memory: MemoryStorageProvider, name: String = "private.png"): Entry {
        val ref = memory.file(memory.root, name, "")
        val bitmap = Bitmap.createBitmap(6, 5, Bitmap.Config.ARGB_8888)
        memory.openWrite(ref).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return memory.stat(ref).copy(mimeType = "image/png")
    }

    private fun provider(memory: MemoryStorageProvider) = object : StorageProvider by memory {
        override suspend fun stat(ref: NodeRef) = memory.stat(ref).copy(mimeType = "image/png")
        override suspend fun openChannel(ref: NodeRef) = SeekableInMemoryByteChannel(memory.openRead(ref).use { it.readBytes() })
    }
}
