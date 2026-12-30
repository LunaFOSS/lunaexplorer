package com.lunaexplorer.app.storage.lockbox

import com.lunaexplorer.app.storage.FileVaults
import com.lunaexplorer.app.storage.LocalRoot
import com.lunaexplorer.app.storage.LocalStorageProvider
import com.lunaexplorer.app.storage.PathProbe
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.core.*
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalLockboxMountTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var local: LocalStorageProvider
    private lateinit var providers: ProviderRegistry
    private lateinit var vaults: FileVaults
    private lateinit var directory: File
    private lateinit var cache: File

    @Before fun prepare() {
        assumeTrue(System.getProperty("os.name") == "Linux")
        local = LocalStorageProvider(listOf(LocalRoot("input", "Files", temp.root)), probe = PathProbe.OF_FILESYSTEM)
        providers = ProviderRegistry(listOf(local))
        vaults = FileVaults(providers, { false }, {}, elapsedMillis = { 0L })
        directory = temp.newFolder("local vault")
        cache = temp.newFolder("cache")
    }

    private fun ref(file: File) = requireNotNull(local.refFor(file.absolutePath))
    private fun password() = "test password 123".encodeToByteArray()

    private suspend fun mount(folder: File = directory, create: Boolean = false, writable: Boolean = create,
        cipher: Int = 1, acceptConfig: ((ByteArray) -> Boolean)? = null): NodeRef {
        val secret = password()
        try {
            return vaults.openLocalLockbox(folder, cache, secret, create, writable, cipher,
                acceptConfig = acceptConfig).root.ref
        } finally { assertTrue(secret.all { it == 0.toByte() }) }
    }

    private suspend fun lock() {
        vaults.lock()
        withTimeout(5000) {
            while (runCatching { providers.protectVaultBacking(ref(temp.root), includesChildren = true) }.isFailure)
                delay(10)
        }
    }

    @After fun finish() {
        if (::vaults.isInitialized) runBlocking { lock() }
    }

    @Test fun `local manifest import is encrypted and readable after locking and reopening read only`() = runBlocking {
        val root = mount(create = true)
        val vault = requireNotNull(vaults.lockbox(root.provider))
        assertTrue(vault.writable)
        assertEquals(VaultKind.LOCKBOX_LOCAL, vault.vaultKind)
        assertEquals(directory, vault.backingDirectory)
        assertEquals(root, vaults.openedRoot(directory)?.ref)
        assertNull(vault.remoteBookmark)
        assertFalse(Feature.NETWORK in vault.features)
        val config = vaults.passwordConfig(vault.id)
        assertArrayEquals(config, lockboxPasswordConfig(directory))
        val album = temp.newFolder("Album")
        album.resolve("冬.jpg").writeText("sensitive content")
        val manifest = temp.newFile("tags.jsonl")
        manifest.writeText("""{"path":"冬.jpg","tags":["season:winter","portrait"]}""")
        val source = local.stat(ref(album))
        val request = OperationRequest(type = OperationType.COPY, sources = listOf(source.ref), destination = root,
            expectedSources = listOf(ExpectedOperationSource(source)), tagManifest = ExpectedOperationSource(local.stat(ref(manifest))),
            vaultConfirmed = true, verify = true)
        assertTrue(OperationEngine(providers).run(request).successful)
        assertArrayEquals(config, lockboxPasswordConfig(directory))
        assertTrue(directory.resolve(LOCKBOX_HEAD).isFile)
        for (file in (directory.walk() + cache.walk()).filter { it.isFile }) {
            val text = file.readBytes().decodeToString()
            assertTrue(listOf("sensitive content", "season:winter", "冬.jpg", "Album").none { it in text || it in file.name })
        }
        val reader = vault.openRead(vault.searchTags("portrait").single().second.ref)
        lock()
        assertNull(vaults.lockbox(vault.id))
        reader.use { assertTrue(runCatching { it.read() }.isFailure) }
        assertTrue(runCatching { vault.searchTags("portrait") }.isFailure)
        val probe = password()
        assertArrayEquals(config, vaults.testLocalLockbox(directory, cache, probe))
        assertTrue(probe.all { it == 0.toByte() })
        assertTrue(vaults.unlocked.value.isEmpty())
        val reopened = mount(acceptConfig = { it.contentEquals(config) })
        val readOnly = requireNotNull(vaults.lockbox(reopened.provider))
        assertFalse(readOnly.writable)
        assertEquals(vault.vaultSettingsId, readOnly.vaultSettingsId)
        val (path, photo) = readOnly.searchTags("season:winter portrait").single()
        assertEquals("Album/冬.jpg", path)
        assertEquals("sensitive content", readOnly.openRead(photo.ref).use { it.readBytes().decodeToString() })
        assertTrue(runCatching { readOnly.create(reopened, "blocked", true) }.isFailure)
        assertTrue(runCatching { mount(writable = true) }.isFailure)
    }

    @Test fun `mount protects the local backing folder and prevents a second writable catalog`() = runBlocking {
        val root = mount(create = true, cipher = 2)
        val head = directory.resolve(LOCKBOX_HEAD)
        for (file in listOf(head, directory, temp.root)) {
            val error = runCatching { providers.protectVaultBacking(ref(file), includesChildren = true) }.exceptionOrNull()
            assertTrue(error is StorageException)
        }
        val deletion = OperationRequest(type = OperationType.DELETE, sources = listOf(ref(head)), vaultConfirmed = true)
        assertFalse(runCatching { OperationEngine(providers).run(deletion).successful }.getOrDefault(false))
        assertTrue(head.isFile)
        val duplicate = temp.newFolder("copy")
        assertTrue(directory.copyRecursively(duplicate))
        assertTrue(runCatching { mount(duplicate, writable = true) }.isFailure)
        assertEquals(setOf(root.provider), vaults.unlocked.value)
        providers.protectVaultBacking(ref(duplicate))
        val second = mount(duplicate)
        assertFalse(requireNotNull(vaults.lockbox(second.provider)).writable)
        lock()
        providers.protectVaultBacking(ref(head))
    }

    @Test fun `links and mismatched saved configurations never mount or leave a reserved folder`() = runBlocking {
        val alias = temp.root.resolve("alias")
        Files.createSymbolicLink(alias.toPath(), directory.toPath())
        assertTrue(runCatching { mount(alias, create = true) }.isFailure)
        assertTrue(directory.list()!!.isEmpty())
        mount(create = true, cipher = 3)
        lock()
        assertTrue(runCatching { mount(alias) }.isFailure)
        assertTrue(runCatching { mount(acceptConfig = { false }) }.isFailure)
        val wrong = "different password".encodeToByteArray()
        assertTrue(runCatching { vaults.openLocalLockbox(directory, cache, wrong, false, false) }.isFailure)
        assertTrue(wrong.all { it == 0.toByte() })
        assertTrue(vaults.unlocked.value.isEmpty())
        providers.protectVaultBacking(ref(directory))
        assertNotNull(vaults.lockbox(mount().provider))
    }
}
