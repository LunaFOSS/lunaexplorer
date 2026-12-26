package com.lunaexplorer.app.storage.gocryptfs

import com.lunaexplorer.app.storage.FileVaults
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

@OptIn(ExperimentalCoroutinesApi::class)
class FileVaultTimeoutTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `a changed credential binding rejects the mounted snapshot before the vault becomes visible`() = runBlocking {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        val registry = ProviderRegistry(emptyList())
        val volumes = FileVaults(registry, { false }, {}, { 0L })
        val backing = temp.newFolder()
        for (name in listOf("gocryptfs.diriv", "gocryptfs.conf")) {
            javaClass.getResourceAsStream("/gocryptfs/$name")!!.use { backing.resolve(name).writeBytes(it.readBytes()) }
        }
        val file = backing.resolve("gocryptfs.conf")
        val expected = file.readBytes()
        val replacement = expected + '\n'.code.toByte()
        file.writeBytes(replacement)
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                volumes.open(backing, "test".encodeToByteArray(), create = false) { contents ->
                    assertArrayEquals(replacement, contents)
                    assertTrue(registry.all.isEmpty())
                    assertTrue(volumes.unlocked.value.isEmpty())
                    expected.contentEquals(contents)
                }
            }
        }
        val reopened = volumes.open(backing, "test".encodeToByteArray(), create = false, acceptConfig = replacement::contentEquals).root
        try { assertTrue(registry.provider(reopened.ref).stat(reopened.ref).directory) }
        finally { volumes.lock() }
    }

    @Test fun `unlocking a mounted vault through an alias returns its existing root`() = runBlocking {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        val volumes = FileVaults(ProviderRegistry(emptyList()), { false }, {}, { 0L })
        val folder = temp.newFolder("encrypted")
        val alias = Files.createSymbolicLink(temp.root.toPath().resolve("alias"), folder.toPath()).toFile()
        try {
            val first = volumes.open(folder, "initial password".encodeToByteArray(), create = true)
            val unused = "other text".encodeToByteArray()
            val second = volumes.open(alias, unused, create = false)
            assertEquals(first.root, second.root)
            assertTrue(first.newlyOpened)
            assertFalse(second.newlyOpened)
            assertEquals(setOf(first.root.ref.provider), volumes.unlocked.value)
            assertArrayEquals(ByteArray(unused.size), unused)
        } finally { volumes.lock() }
    }

    @Test fun `testing a local vault never registers a mount and can verify an existing one`() = runBlocking {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        val registry = ProviderRegistry(emptyList())
        val volumes = FileVaults(registry, { false }, {}, { 0L })
        val backing = temp.newFolder()
        for (name in listOf("gocryptfs.diriv", "gocryptfs.conf")) {
            javaClass.getResourceAsStream("/gocryptfs/$name")!!.use { backing.resolve(name).writeBytes(it.readBytes()) }
        }
        val pass = { "test".encodeToByteArray() }
        val expected = backing.resolve("gocryptfs.conf").readBytes()
        assertArrayEquals(expected, volumes.testLocal(backing, pass(), false))
        assertTrue(registry.all.isEmpty())
        assertTrue(volumes.unlocked.value.isEmpty())
        val opened = volumes.open(backing, pass(), create = false)
        try {
            val wrong = "wrong".encodeToByteArray()
            assertThrows(StorageException::class.java) { runBlocking { volumes.testLocal(backing, wrong, false) } }
            assertArrayEquals(ByteArray(wrong.size), wrong)
            assertArrayEquals(expected, volumes.testLocal(backing, pass(), false))
            assertEquals(setOf(opened.root.ref.provider), volumes.unlocked.value)
        } finally { volumes.lock() }
    }

    @Test fun `verifying another unlock checks the password and leaves the existing mount usable`() = runBlocking {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        val registry = ProviderRegistry(emptyList())
        val volumes = FileVaults(registry, { false }, {}, { 0L })
        val folder = temp.newFolder()
        val pass = { "vault password".encodeToByteArray() }
        val first = volumes.open(folder, pass(), create = true)
        try {
            val wrongPassword = assertThrows(StorageException::class.java) {
                runBlocking { volumes.open(folder, "incorrect".encodeToByteArray(), create = false, verifyExisting = true) }
            }
            assertEquals(StorageError.AUTH, wrongPassword.reason)
            assertTrue(registry.provider(first.root.ref).stat(first.root.ref).directory)
            val second = volumes.open(folder, pass(), create = false, verifyExisting = true)
            assertEquals(first.root, second.root)
            assertFalse(second.newlyOpened)
            val config = folder.resolve("gocryptfs.conf")
            val replacement = folder.resolve("updated.conf").apply { writeText(config.readText() + "\n") }
            Files.move(replacement.toPath(), config.toPath(), REPLACE_EXISTING)
            val changedConfig = assertThrows(StorageException::class.java) {
                runBlocking { volumes.open(folder, pass(), create = false, verifyExisting = true) }
            }
            assertEquals(StorageError.CONFLICT, changedConfig.reason)
        } finally { volumes.lock() }
    }

    @Test fun `open ciphertext storage and its descendants cannot host a second live vault`() = runBlocking {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        val registry = ProviderRegistry(emptyList())
        val volumes = FileVaults(registry, { false }, {}, { 0L })
        val backing = temp.newFolder()
        val secret = { "separate password".encodeToByteArray() }
        val unlocked = volumes.open(backing, secret(), create = true).root
        try {
            val nested = backing.resolve("other").apply { mkdir() }
            assertThrows(IllegalStateException::class.java) { runBlocking { volumes.open(nested, secret(), create = true) } }
            assertFalse(nested.resolve("gocryptfs.conf").exists())
            assertEquals(setOf(unlocked.ref.provider), volumes.unlocked.value)
        } finally { volumes.lock() }
    }

    @Test fun `a failed thumbnail cleanup cannot skip interrupting vault work`() = runBlocking {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        val registry = ProviderRegistry(emptyList())
        val interrupted = CompletableDeferred<String>()
        val volumes = FileVaults(registry, { interrupted.complete(it); true }, {}, { 0L },
            clearThumbnails = { throw IllegalStateException() })
        val root = volumes.open(temp.newFolder(), "password".encodeToByteArray(), create = true).root
        val provider = registry.provider(root.ref)
        volumes.lock()
        assertTrue(provider.roots().isEmpty())
        assertTrue(registry.all.isEmpty())
        assertTrue(volumes.unlocked.value.isEmpty())
        assertEquals(root.ref.provider, withTimeout(10_000) { interrupted.await() })
    }

    @Test fun `returning early keeps a vault open and expiry revokes access even before the timer runs`() = runBlocking {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        val main = StandardTestDispatcher()
        Dispatchers.setMain(main)
        val registry = ProviderRegistry(emptyList())
        val interrupted = CompletableDeferred<String>()
        val notification = CompletableDeferred<String>()
        var elapsed = 0L
        val volumes = FileVaults(registry, { interrupted.complete(it); true }, { notification.complete(it) }, { elapsed })
        try {
            val root = volumes.open(temp.newFolder(), "password".encodeToByteArray(), create = true).root
            val provider = registry.provider(root.ref)
            volumes.allowScreenshots(root.ref.provider, true)
            assertTrue(root.ref.provider in volumes.screenshotExceptions.value)
            volumes.background(2)
            assertTrue(volumes.screenshotExceptions.value.isEmpty())
            volumes.allowScreenshots(root.ref.provider, true)
            assertTrue(volumes.screenshotExceptions.value.isEmpty())
            elapsed += 119_000
            volumes.foreground()
            elapsed += 200_000
            assertTrue(provider.stat(root.ref).directory)
            volumes.background(2)
            elapsed += 90_000
            volumes.background(2)
            val inputs = com.lunaexplorer.app.storage.VaultSubtitleInputs(volumes::allowsAccess)
            inputs.withQueuedSubtitle(root.ref.provider, "private", { emptySet() }) { ref ->
                inputs.openRead(ref).use { stream ->
                    assertEquals('p'.code, stream.read())
                    elapsed += 30_000
                    assertFalse(volumes.allowsAccess(root.ref.provider))
                    assertThrows(StorageException::class.java) { stream.read() }
                }
            }
            assertThrows(StorageException::class.java) { runBlocking { provider.stat(root.ref) } }
            assertTrue(volumes.unlocked.value.isEmpty())
            volumes.foreground()
            withTimeout(10_000) {
                assertEquals(root.ref.provider, interrupted.await())
                assertTrue(notification.await().contains("interrupted", ignoreCase = true))
            }
            assertThrows(StorageException::class.java) { registry.provider(root.ref) }
            Unit
        } finally {
            volumes.lock()
            Dispatchers.resetMain()
        }
    }

    @Test fun `background expiry interrupts and notifies with no foreground activity or further reads`() = runBlocking {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        val main = StandardTestDispatcher()
        Dispatchers.setMain(main)
        val interrupted = CompletableDeferred<String>()
        val notification = CompletableDeferred<String>()
        val volumes = FileVaults(ProviderRegistry(emptyList()), { interrupted.complete(it); true },
            { notification.complete(it) }, { main.scheduler.currentTime })
        try {
            val root = volumes.open(temp.newFolder(), "password".encodeToByteArray(), create = true).root
            volumes.background(1)
            main.scheduler.advanceTimeBy(60_000)
            main.scheduler.runCurrent()
            assertTrue(volumes.unlocked.value.isEmpty())
            withTimeout(10_000) {
                assertEquals(root.ref.provider, interrupted.await())
                assertTrue(notification.await().contains("interrupted", ignoreCase = true))
            }
        } finally {
            volumes.lock()
            Dispatchers.resetMain()
        }
    }
}
