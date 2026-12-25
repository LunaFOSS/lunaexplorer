package com.lunaexplorer.app.storage.gocryptfs

import com.lunaexplorer.app.storage.LocalRoot
import com.lunaexplorer.app.storage.LocalStorageProvider
import com.lunaexplorer.app.storage.PathProbe
import com.lunaexplorer.app.storage.checkVaultDeletion
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.JournalPhase
import com.lunaexplorer.core.OperationEngine
import com.lunaexplorer.core.OperationEvent
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.StorageCall
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageProviderContract
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GocryptfsProviderTest : StorageProviderContract() {
    @get:Rule val temp = TemporaryFolder()
    override val provider = GocryptfsStorageProvider()
    private lateinit var root: NodeRef
    private lateinit var backing: File

    @Before fun prepare() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        backing = temp.newFolder()
        // Desktop gocryptfs reference volume from v2.6.1/tests/example_filesystems/v1.3.
        for (name in listOf("gocryptfs.conf", "gocryptfs.diriv", "mGj2_hdnHe34Sp0iIQUwuw")) {
            javaClass.getResourceAsStream("/gocryptfs/$name")!!.use { File(backing, name).writeBytes(it.readBytes()) }
        }
        root = runBlocking { provider.unlock(backing, "test".encodeToByteArray()) }
    }

    @After fun finish() = runBlocking { provider.lockAll() }

    override suspend fun freshRoot(): NodeRef = provider.create(root, "work", true).ref

    @Test fun `checked deletion preserves active writes, replacements and nonempty folders`() = runBlocking {
        checkVaultDeletion(provider, root)
    }

    @Test fun `a direct move publishes in another encrypted vault before removing the source`() = runBlocking {
        val target = GocryptfsStorageProvider()
        val otherDirectory = temp.newFolder()
        val source = requireNotNull(provider.child(root, "status.txt"))
        val contents = provider.openRead(source.ref).use { it.readBytes() }
        try {
            val targetRoot = target.unlock(otherDirectory, "different password".encodeToByteArray(), create = true)
            val folder = target.create(targetRoot, "Inbox", true)
            val engine = OperationEngine(ProviderRegistry(listOf(provider, target)))
            val move = OperationRequest(type = OperationType.MOVE, sources = listOf(source.ref),
                destination = folder.ref, vaultConfirmed = true)
            var published = false
            val result = engine.run(move) { event ->
                if (event is OperationEvent.Journal && event.phase == JournalPhase.PUBLISHED) {
                    val delivered = requireNotNull(target.child(folder.ref, source.name))
                    assertArrayEquals(contents, target.openRead(delivered.ref).use { it.readBytes() })
                    assertEquals(source.ref, provider.child(root, source.name)?.ref)
                    published = true
                }
            }
            assertTrue(result.outcomes.toString(), result.successful)
            assertTrue(published)
            assertNull(provider.child(root, source.name))
        } finally { target.lockAll() }
        val reopened = GocryptfsStorageProvider()
        try {
            val newRoot = reopened.unlock(otherDirectory, "different password".encodeToByteArray())
            val inbox = requireNotNull(reopened.child(newRoot, "Inbox"))
            val delivered = reopened.list(inbox.ref, complete = true).toList().flatten().single()
            assertEquals(source.name, delivered.name)
            assertArrayEquals(contents, reopened.openRead(delivered.ref).use { it.readBytes() })
        } finally { reopened.lockAll() }
    }

    @Test fun `verified local copies and moves into an existing encrypted-name vault survive reopening`() = runBlocking {
        val dir = temp.newFolder()
        val local = LocalStorageProvider(listOf(LocalRoot("source", "Files", dir)), probe = PathProbe.OF_FILESYSTEM)
        val engine = OperationEngine(ProviderRegistry(listOf(local, provider)))
        val name = "資料".repeat(38)
        val content = ByteArray(310_201) { (it * 37).toByte() }
        val source = dir.resolve(name).apply { writeBytes(content) }
        val ref = requireNotNull(local.child(local.root("source"), name)).ref
        for (type in listOf(OperationType.COPY, OperationType.MOVE)) {
            val result = engine.run(OperationRequest(type = type, sources = listOf(ref), destination = root,
                name = name + type.name, vaultConfirmed = true))
            assertTrue(result.outcomes.toString(), result.successful)
            assertEquals(type == OperationType.COPY, source.exists())
        }
        provider.lockAll()
        val reopened = GocryptfsStorageProvider()
        try {
            val folder = reopened.unlock(backing, "test".encodeToByteArray())
            val entries = reopened.list(folder, complete = true).toList().flatten()
            assertFalse(entries.any { it.name.startsWith(".luna-") })
            for (type in listOf(OperationType.COPY, OperationType.MOVE)) {
                val restored = entries.single { it.name == name + type.name }
                assertArrayEquals(content, reopened.openRead(restored.ref).use { it.readBytes() })
            }
        } finally { reopened.lockAll() }
    }

    @Test fun `inspected configuration is the exact document used to unlock until the session closes`() = runBlocking {
        val file = File(backing, "gocryptfs.conf")
        val opened = file.readBytes()
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(opened), gocryptfsConfigDigest(backing))
        val replacement = opened + '\n'.code.toByte()
        val settingsId = requireNotNull(provider.vaultSettingsId)
        val moved = temp.newFolder()
        file.copyTo(File(moved, "gocryptfs.conf"))
        assertEquals(settingsId, gocryptfsSettingsId(gocryptfsConfigDigest(moved)))
        file.writeBytes(replacement)
        assertFalse(settingsId == gocryptfsSettingsId(gocryptfsConfigDigest(backing)))
        assertEquals(settingsId, provider.vaultSettingsId)
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(replacement), gocryptfsConfigDigest(backing))
        assertArrayEquals(opened, provider.configContents())
        provider.lockAll()
        expect(StorageError.DISCONNECTED) { provider.configContents() }
    }

    @Test fun `locked credential lookup refuses a configuration linked from another folder`() = runBlocking {
        val different = temp.newFolder()
        Files.createSymbolicLink(File(different, "gocryptfs.conf").toPath(), File(backing, "gocryptfs.conf").toPath())
        expect(StorageError.IO) { gocryptfsConfigDigest(different) }
    }

    @Test fun `desktop fixture decrypts and an open reader is revoked at lock`() = runBlocking {
        val file = requireNotNull(provider.child(root, "status.txt"))
        val reader = provider.openChannel(file.ref)
        assertEquals("It works!\n", provider.openRead(file.ref).use { it.readBytes().decodeToString() })
        provider.lockAll()
        assertThrows(StorageException::class.java) { reader.read(ByteBuffer.allocate(4)) }
        reader.close()
    }

    @Test fun `an expired session rejects active readers and writers before lock cleanup`() = runBlocking {
        val file = requireNotNull(provider.child(root, "status.txt"))
        val reader = provider.openRead(file.ref)
        val writer = provider.openWrite(provider.create(root, "new.bin", false).ref)
        try {
            provider.accessAllowed = { false }
            expect(StorageError.DISCONNECTED) { reader.read() }
            expect(StorageError.DISCONNECTED) { writer.write(42) }
            assertTrue(provider.roots().isEmpty())
        } finally {
            reader.close()
            writer.close()
        }
    }

    @Test fun `altered ciphertext fails authenticated reads`() = runBlocking {
        val ciphertext = File(backing, "mGj2_hdnHe34Sp0iIQUwuw")
        val bytes = ciphertext.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        ciphertext.writeBytes(bytes)
        val file = requireNotNull(provider.child(root, "status.txt"))
        expect(StorageError.IO) { provider.openRead(file.ref).use { it.readBytes() } }
    }

    @Test fun `a mismatched encrypted long name fails a complete listing`() = runBlocking {
        val name = "long".repeat(50)
        provider.create(root, name, false)
        provider.create(root, "${name}b", false)
        val sidecars = requireNotNull(backing.listFiles()).filter { it.name.endsWith(".name") }
        assertEquals(2, sidecars.size)
        val metadata = sidecars.first().readBytes()
        sidecars.last().also { it.setWritable(true); it.writeBytes(metadata) }
        expect(StorageError.IO) { provider.list(root, complete = true).toList() }
    }

    @Test fun `an invalid UTF-16 filename cannot address another item`() = runBlocking {
        val existing = provider.create(root, "?", false)
        expect(StorageError.INVALID_NAME) { provider.create(root, "\uD800", false) }
        assertEquals(existing.ref, provider.child(root, "?")?.ref)
    }

    @Test fun `a sidecar must be a regular file within the vault`() = runBlocking {
        provider.create(root, "long".repeat(50), false)
        val sidecar = requireNotNull(backing.listFiles()).single { it.name.endsWith(".name") }
        val outside = temp.newFile().apply { writeBytes(sidecar.readBytes()) }
        Files.delete(sidecar.toPath())
        Files.createSymbolicLink(sidecar.toPath(), outside.toPath())
        expect(StorageError.IO) { provider.list(root, complete = true).toList() }
    }

    @Test fun `a file with another hard link cannot be opened for writing`() = runBlocking {
        val before = backing.list()!!.toSet()
        val entry = provider.create(root, "item", false)
        val ciphertext = backing.listFiles()!!.single { it.name !in before }
        Files.createLink(File(temp.root, "second").toPath(), ciphertext.toPath())
        expect(StorageError.IO) { provider.openWrite(entry.ref).use { it.write(42) } }
        assertEquals(0L, ciphertext.length())
    }

    @Test fun `a rejected vault staging write reports the failing call and preserves the move source`() = runBlocking {
        val dir = temp.newFolder()
        val local = LocalStorageProvider(listOf(LocalRoot("source", "Files", dir)), probe = PathProbe.OF_FILESYSTEM)
        val source = dir.resolve("original.txt").apply { writeText("keep this file") }
        val ref = requireNotNull(local.child(local.root("source"), source.name)).ref
        val originals = backing.list()!!.toSet()
        val engine = OperationEngine(ProviderRegistry(listOf(local, provider)))
        val result = engine.run(OperationRequest(type = OperationType.MOVE, sources = listOf(ref), destination = root,
            vaultConfirmed = true)) { event ->
            if (event is OperationEvent.Journal && event.phase == JournalPhase.STAGING && event.artifact != null) {
                val ciphertext = backing.listFiles()!!.single { it.name !in originals }
                Files.createLink(dir.resolve("linked-stage").toPath(), ciphertext.toPath())
            }
        }
        assertFalse(result.successful)
        val detail = requireNotNull(result.outcomes.single().errno)
        assertEquals(StorageCall.OPEN, detail.call)
        assertTrue(detail.number > 0)
        assertEquals("keep this file", source.readText())
        assertEquals(null, provider.child(root, source.name))
    }

    @Test fun `a plaintext name cannot address the configuration through a second link`() = runBlocking {
        val dir = temp.newFolder()
        val config = File(dir, "gocryptfs.conf")
        javaClass.getResourceAsStream("/gocryptfs/plaintextnames.conf")!!.use { config.writeBytes(it.readBytes()) }
        Files.createLink(File(dir, "other").toPath(), config.toPath())
        val fresh = GocryptfsStorageProvider()
        try {
            val opened = fresh.unlock(dir, "test".encodeToByteArray())
            expect(StorageError.PERMISSION) { fresh.child(opened, "other") }
        } finally { fresh.lockAll() }
    }

    @Test fun `a paged listing can be cancelled and read again to completion`() = runBlocking {
        val folder = freshRoot()
        val names = (1..135).map { "item-$it" }
        for (name in names) provider.create(folder, name, false)
        assertTrue(provider.list(folder).first().size < names.size)
        val listed = provider.list(folder, complete = true).toList().flatten().map { it.name }
        assertEquals(names.sorted(), listed.sorted())
    }

    @Test fun `new vault reopens with long names and seekable multi-block content`() = runBlocking {
        val dir = temp.newFolder()
        val fresh = GocryptfsStorageProvider()
        val name = "é".repeat(110) + ".txt"
        val data = ByteArray(400_100) { (it % 251).toByte() }
        val password = "different password"
        try {
            val folder = fresh.unlock(dir, password.encodeToByteArray(), create = true)
            val ref = fresh.create(folder, name, false).ref
            fresh.openWrite(ref).use { it.write(data) }
            assertTrue(dir.listFiles()!!.none { it.name == name })
        } finally { fresh.lockAll() }
        val reopened = GocryptfsStorageProvider()
        try {
            expect(StorageError.AUTH) { reopened.unlock(dir, "wrong".encodeToByteArray()) }
            val folder = reopened.unlock(dir, password.encodeToByteArray())
            val entry = requireNotNull(reopened.child(folder, name))
            val piece = ByteBuffer.allocate(44)
            reopened.openChannel(entry.ref).use { it.position(131_071); it.read(piece) }
            assertArrayEquals(data.copyOfRange(131_071, 131_115), piece.array())
        } finally { reopened.lockAll() }
    }
}
