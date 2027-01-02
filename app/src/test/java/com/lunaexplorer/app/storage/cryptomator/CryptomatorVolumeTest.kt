package com.lunaexplorer.app.storage.cryptomator

import com.lunaexplorer.core.ReadBudget
import com.lunaexplorer.core.ReadBudgetExceeded
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageFailureDetail.Delete
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.Channels
import java.util.zip.ZipInputStream
import org.cryptomator.cryptolib.common.DecryptingReadableByteChannel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CryptomatorVolumeTest {
    @get:Rule val temp = TemporaryFolder()

    @Before fun requireLocalVaultLibrary() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
    }

    private fun open(folder: File, create: Boolean = false, password: String = "pássword") =
        CryptomatorVolume.open(LocalCryptomatorStore(folder), password.encodeToByteArray(), create)

    private fun CryptomatorVolume.list(parent: CryptomatorNode) = listBatches(parent).flatten().toList()

    @Test fun `recursive deletion detects hidden backing objects before removing visible children`() {
        val folder = temp.newFolder()
        open(folder, create = true).use { vault ->
            val dir = vault.create(vault.root, "folder", true).node
            val visible = vault.create(dir, "visible", false).node
            val content = requireNotNull(File(folder, visible.payload).parentFile)
            val extra = File(content, ".DS_Store").apply { writeText("unknown") }
            assertEquals(listOf(visible), vault.list(dir))
            val error = assertThrows(StorageException::class.java) { vault.listBatches(dir, deleting = true).toList() }
            assertEquals(Delete.UNEXPECTED_CONTENT, error.detail)
            assertEquals(Delete.UNEXPECTED_CONTENT, assertThrows(StorageException::class.java) { vault.delete(dir) }.detail)
            assertEquals("unknown", extra.readText())
            assertEquals(visible, vault.child(dir, visible.name))
            check(extra.delete())
            assertEquals(Delete.NOT_EMPTY, assertThrows(StorageException::class.java) { vault.delete(dir) }.detail)
            vault.delete(visible)
            assertEquals(emptyList<CryptomatorNode>(), vault.listBatches(dir, deleting = true).flatten().toList())
            vault.delete(dir)
            assertFalse(content.exists())
        }
    }

    @Test fun `unexpected wrapper children preserve directory backups payloads and shortened names`() {
        val folder = temp.newFolder()
        open(folder, create = true).use { vault ->
            for ((name, directory) in listOf("folder" to true, "d".repeat(220) to true, "f".repeat(220) to false)) {
                val node = vault.create(vault.root, name, directory).node
                val extra = File(folder, "${node.path}/unknown").apply { writeText("unknown") }
                val before = folder.walk().filter { it.isFile }.associate { it.path to it.readBytes().toList() }
                assertEquals(Delete.UNEXPECTED_WRAPPER, assertThrows(StorageException::class.java) {
                    vault.listBatches(vault.root, deleting = true).toList()
                }.detail)
                // Recheck, even when the node itself predates the unexpected object.
                assertEquals(Delete.UNEXPECTED_WRAPPER, assertThrows(StorageException::class.java) { vault.delete(node) }.detail)
                assertEquals(before, folder.walk().filter { it.isFile }.associate { it.path to it.readBytes().toList() })
                check(extra.delete())
                vault.delete(requireNotNull(vault.child(vault.root, name)))
                assertFalse(File(folder, node.path).exists())
            }
        }
    }

    @Test fun `changed directory marker cannot remove the old backup or the replacement folder`() {
        val folder = temp.newFolder()
        open(folder, create = true).use { vault ->
            val dir = vault.create(vault.root, "old", true).node
            val other = vault.create(vault.root, "other", true).node
            File(folder, dir.payload).writeText(requireNotNull(other.dirId))
            val before = folder.walk().filter { it.isFile }.toSet()
            assertEquals(Delete.CHANGED, assertThrows(StorageException::class.java) { vault.delete(dir) }.detail)
            assertEquals(before, folder.walk().filter { it.isFile }.toSet())
        }
    }

    @Test fun `a backing object that arrives during lock acquisition preserves both directory markers`() {
        val folder = temp.newFolder()
        open(folder, create = true).use { vault -> vault.create(vault.root, "folder", true) }
        val disk = LocalCryptomatorStore(folder)
        val store = object : CryptomatorStore by disk {
            override fun withDeletionLocks(wrapper: String, content: String?, action: () -> Unit) {
                File(folder, "${requireNotNull(content)}/late").writeText("unrecognized")
                action()
            }
        }
        CryptomatorVolume.open(store, "pássword".encodeToByteArray(), false).use { vault ->
            val node = vault.list(vault.root).single()
            val before = folder.walk().filter { it.isFile }.toSet()
            assertEquals(emptyList<CryptomatorNode>(), vault.listBatches(node, deleting = true).flatten().toList())
            val failure = assertThrows(StorageException::class.java) { vault.delete(node) }
            assertEquals(Delete.UNEXPECTED_CONTENT, failure.detail)
            assertEquals(before, folder.walk().filter { it.isFile && it.name != "late" }.toSet())
        }
    }

    @Test fun `failed wrapper uploads do not publish a malformed child`() {
        val folder = temp.newFolder()
        open(folder, create = true).use { vault -> vault.create(vault.root, "sibling", false) }
        val disk = LocalCryptomatorStore(folder)
        val store = object : CryptomatorStore by disk {
            override val stageWrappers = true
            override fun write(path: String, replace: Boolean, expectedVersion: String?): VaultOutputStream {
                if (path.endsWith("/dir.c9r") || path.endsWith("/contents.c9r")) throw StorageException(StorageError.CONFLICT, "Upload rejected")
                return disk.write(path, replace, expectedVersion)
            }
        }
        CryptomatorVolume.open(store, "pássword".encodeToByteArray(), false).use { vault ->
            for ((name, directory) in listOf(".luna-staging.partial" to true, "long".repeat(60) to true, "document".repeat(30) to false)) {
                assertEquals(StorageError.CONFLICT, assertThrows(StorageException::class.java) {
                    vault.create(vault.root, name, directory)
                }.reason)
                assertEquals(null, vault.child(vault.root, name))
            }
        }
        open(folder).use { vault -> assertEquals(listOf("sibling"), vault.list(vault.root).map { it.name }) }
    }

    @Test fun `reads nested and shortened filenames written by Cryptomator CryptoFS 2_8_0`() {
        readFixture("cryptofs-2.8.0.zip")
        readFixture("cryptofs-2.8.0-ctrmac.zip")
    }

    private fun unpackFixture(resource: String): File {
        val folder = temp.newFolder()
        ZipInputStream(requireNotNull(javaClass.getResourceAsStream("/cryptomator/$resource"))).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val file = File(folder, entry.name)
                require(file.canonicalFile.toPath().startsWith(folder.toPath()))
                file.parentFile!!.mkdirs()
                file.outputStream().use { zip.copyTo(it) }
            }
        }
        return folder
    }

    private fun readFixture(resource: String) {
        open(unpackFixture(resource), password = "interop").use { vault ->
            val dir = vault.list(vault.root).single()
            assertEquals("Folder", dir.name)
            val files = vault.list(dir).associate { item ->
                item.name to vault.read(item).use { it.readBytes().decodeToString() }
            }
            assertEquals(mapOf("message.txt" to "Hello from Cryptomator.\n",
                "x".repeat(200) + ".txt" to "Long filename\n"), files)
        }
    }

    @Test fun `CryptoFS vaults accept new empty and exact chunk files readable by cryptolib`() {
        for (resource in listOf("cryptofs-2.8.0.zip", "cryptofs-2.8.0-ctrmac.zip")) {
            val folder = unpackFixture(resource)
            val sizes = listOf(0, 32_768, 65_536)
            fun payload(size: Int) = ByteArray(size) { (it * 31).toByte() }
            val files = open(folder, password = "interop").use { vault ->
                sizes.associateWith { size ->
                    val file = vault.create(vault.root, "new-$size", false).node
                    vault.write(file).use { it.write(payload(size)) }
                    File(folder, file.payload)
                }
            }
            LocalCryptomatorStore(folder).use { store ->
                CryptomatorConfig.load(store, "interop".encodeToByteArray(), false).cryptor.use { cryptor ->
                    for ((size, file) in files) {
                        val channel = DecryptingReadableByteChannel(file.inputStream().channel, cryptor, true)
                        assertArrayEquals(payload(size), Channels.newInputStream(channel).use { it.readBytes() })
                    }
                }
            }
            open(folder, password = "interop").use { vault ->
                for (size in sizes) {
                    val file = requireNotNull(vault.child(vault.root, "new-$size"))
                    assertEquals(size.toLong(), file.size)
                    assertArrayEquals(payload(size), vault.read(file).use { it.readBytes() })
                }
            }
        }
    }

    @Test fun `nested long names survive reopening and streamed reads authenticate chunk boundaries`() {
        val folder = temp.newFolder()
        val payload = ByteArray(70_003) { (it * 31).toByte() }
        val long = "é".repeat(150) + ".txt"
        open(folder, create = true).use { vault ->
            val dir = vault.create(vault.root, "my folder", true).node
            val f = vault.create(dir, long, false).node
            vault.write(f).use { it.write(payload) }
            vault.write(requireNotNull(vault.child(dir, long))).also { it.write(42); it.abort() }
        }
        assertFalse(folder.walk().any { it.name == long || it.name == "my folder" })
        open(folder, password = "pa\u0301ssword").use { vault ->
            val dir = vault.list(vault.root).single()
            val f = vault.list(dir).single()
            assertEquals(long, f.name)
            assertEquals(payload.size.toLong(), f.size)
            val bound = ReadBudget(65536)
            assertArrayEquals(payload.copyOfRange(65531, payload.size), vault.read(f, 65531, bound).use { it.readBytes() })
            assertThrows(ReadBudgetExceeded::class.java) { vault.read(f, 3, ReadBudget(200)).use { it.read() } }
            val renamed = vault.rename(f, vault.root, "moved")
            assertArrayEquals(payload, vault.read(renamed).use { it.readBytes() })
            vault.delete(dir)
            val ciphertext = File(folder, renamed.payload)
            val modified = ciphertext.lastModified()
            RandomAccessFile(ciphertext, "rw").use {
                it.seek(it.length() - 1)
                val last = it.read()
                it.seek(it.length() - 1)
                it.write(last xor 1)
            }
            check(ciphertext.setLastModified(modified + 2_000))
            assertEquals(StorageError.CONFLICT, assertThrows(StorageException::class.java) { vault.delete(renamed) }.reason)
            val corrupt = requireNotNull(vault.child(vault.root, renamed.name))
            assertEquals(StorageError.IO, assertThrows(StorageException::class.java) {
                vault.read(corrupt).use { it.readBytes() }
            }.reason)
            vault.delete(corrupt)
            assertEquals(emptyList<CryptomatorNode>(), vault.list(vault.root))
        }
    }

    @Test fun `unlock authenticates the configuration and bounds untrusted scrypt settings`() {
        val folder = temp.newFolder()
        open(folder, create = true).close()
        assertEquals(StorageError.AUTH, assertThrows(StorageException::class.java) { open(folder, password = "wrong") }.reason)
        val jwt = File(folder, VAULT_FILE)
        val token = jwt.readText()
        val at = token.lastIndexOf('.') + 1
        jwt.writeText(token.replaceRange(at, at + 1, if (token[at] == 'A') "B" else "A"))
        assertThrows(StorageException::class.java) { open(folder) }
        jwt.writeText(token)
        val key = File(folder, KEY_FILE)
        val original = key.readText()
        for (cost in listOf("262144", "1073741824")) {
            key.writeText(original.replace("32768", cost))
            assertEquals(StorageError.UNSUPPORTED, assertThrows(StorageException::class.java) { open(folder) }.reason)
        }
        key.writeText(original.replace("32768", "4096").replace("\"scryptBlockSize\": 8", "\"scryptBlockSize\": 128"))
        assertEquals(StorageError.UNSUPPORTED, assertThrows(StorageException::class.java) { open(folder) }.reason)
    }

    @Test fun `renaming into an occupied shortened name preserves both files`() {
        val folder = temp.newFolder()
        open(folder, create = true).use { vault ->
            val a = vault.create(vault.root, "a".repeat(180), false).node
            val b = vault.create(vault.root, "b".repeat(180), false).node
            vault.write(a).use { it.write(1) }
            vault.write(b).use { it.write(2) }
            assertThrows(StorageException::class.java) { vault.rename(a, vault.root, b.name) }
            for ((name, value) in listOf(a.name to 1, b.name to 2)) {
                val item = requireNotNull(vault.child(vault.root, name))
                assertEquals(value, vault.read(item).use { it.read() })
            }
        }
    }
}
