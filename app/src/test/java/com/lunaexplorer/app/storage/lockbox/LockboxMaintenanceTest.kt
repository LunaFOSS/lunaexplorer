package com.lunaexplorer.app.storage.lockbox

import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.core.*
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LockboxMaintenanceTest {
    @get:Rule val temp = TemporaryFolder()

    @Before fun requireNative() = assumeTrue(System.getProperty("os.name") == "Linux")

    private fun pass() = "test vault password".encodeToByteArray()

    @Test fun `trusted checkpoint rejects rollback while password changes preserve files and metadata`() {
        val store = MemoryLockboxStore()
        val pin = temp.root.resolve("trusted.pin")
        val path = "猫".repeat(305) + ":summer.jpeg"
        val early = NativeLockbox(store).use {
            it.open(pass(), true)
            val snapshot = store.objects.toMutableMap()
            it.add(path, 3L, byteArrayOf(1, 2, 3).inputStream(), listOf("winter"), 1609459200000L)
            it.checkpoint(pin.path)
            val bytes = pin.readBytes()
            assertThrows(LockboxException::class.java) { it.checkpoint(pin.path) }
            assertArrayEquals(bytes, pin.readBytes())
            it.changePassword(pass(), "new password".encodeToByteArray())
            snapshot
        }
        NativeLockbox(MemoryLockboxStore(objects = early)).use {
            val error = assertThrows(LockboxException::class.java) { it.open(pass(), false, checkpoint = pin.path) }
            assertEquals(LockboxException.HISTORY, error.code)
        }
        NativeLockbox(MemoryLockboxStore(objects = store.objects)).use {
            assertThrows(LockboxException::class.java) { it.open(pass(), false) }
            it.open("new password".encodeToByteArray(), false, checkpoint = pin.path)
            assertEquals(1609459200000L, it.files().single().modified)
            assertEquals(path, it.search("winter modified:>=2021-01-01").single().path)
            it.verify()
            store.objects.values.single { data -> data.size == it.chunkOverhead() + 3 }[0]++
            assertThrows(LockboxException::class.java) { it.verify() }
        }
    }

    private suspend fun exerciseCleanup(vault: LockboxStorageProvider, local: Boolean, replaceOrphan: (Boolean) -> Unit) {
        fun credential() = pass().takeIf { local }
        val old = temp.root.resolve("early.pin")
        val current = temp.root.resolve("current.pin")
        val root = vault.roots().single().ref
        try {
            vault.checkpoint(old.path)
            val keep = vault.create(root, "keep", false)
            vault.openWrite(keep.ref).use { it.write("payload".toByteArray()) }
            vault.setTags(keep.ref, listOf("one"))
            vault.setTags(keep.ref, listOf("two"))
            vault.checkpoint(current.path)
            replaceOrphan(false)
            val prior = vault.cleanup(credential())
            replaceOrphan(true)
            assertTrue(runCatching { vault.cleanup(credential(), current.path, prior) }.isFailure)
            val plan = vault.cleanup(credential())
            assertTrue(plan.objects > 0)
            assertTrue(runCatching { vault.cleanup(credential(), old.path, plan) }.isFailure)
            assertTrue(runCatching { vault.cleanup(credential(), current.path, plan.copy(bytes = 0)) }.isFailure)
            assertEquals(plan, vault.cleanup(credential()))
            vault.cleanup(credential(), current.path, plan)
            vault.verifyCatalog()
            assertEquals("payload", vault.openRead(keep.ref).bufferedReader().use { it.readText() })
            assertEquals(listOf("two"), vault.tags(keep.ref))
            assertEquals(0, vault.cleanup(credential()).objects)
        } finally { vault.lockAll() }
    }

    @Test fun `exclusive local cleanup rechecks the trusted checkpoint and restores the active session`() = runBlocking {
        val directory = temp.newFolder("vault")
        val vault = LockboxStorageProvider.openLocal(directory, temp.newFolder("cache"), pass(), true, writable = true)
        exerciseCleanup(vault, true) { replace ->
            val orphan = directory.resolve("a".repeat(64))
            if (replace) assertTrue(orphan.renameTo(directory.resolve("b".repeat(64))))
            else orphan.writeBytes(ByteArray(600))
        }
        assertTrue(directory.resolve("head.llb").exists())
    }

    @Test fun `remote cleanup publishes a new generation before deleting only validated orphans`() = runBlocking {
        val store = object : MemoryLockboxStore() {
            private fun identity(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            private var before: ByteArray? = null
            override fun prepareCleanup() { before = objects[LOCKBOX_HEAD] }
            override fun listObjects(limit: Int) = lockboxListing(limit) {
                for ((name, bytes) in objects) if (name != LOCKBOX_HEAD) add(name, bytes.size.toLong(), identity(bytes))
            }
            override fun deleteObject(name: String, identity: ByteArray) {
                assertNotNull(before)
                assertFalse(before.contentEquals(objects[LOCKBOX_HEAD]))
                checkLockboxObject(name)
                assertArrayEquals(identity, identity(objects.getValue(name)))
                objects.remove(name)
            }
        }
        val bookmark = Destination.RemoteVault("test", VaultKind.LOCKBOX_WEBDAV, "https://example.org/dav/box/")
        val vault = LockboxStorageProvider.open(store, pass(), true, "test", bookmark, temp.root)
        exerciseCleanup(vault, false) { replace ->
            store.objects["c".repeat(64)] = ByteArray(600) { if (replace) 1 else 0 }
        }
    }
}
