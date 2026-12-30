package com.lunaexplorer.app.storage.lockbox

import com.lunaexplorer.core.OperationControl
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalLockboxStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = "a".repeat(64)
    private val initial = byteArrayOf(1, 2, 3)
    private val next = byteArrayOf(4, 5, 6)

    @Before fun requireHostLibrary() { assumeTrue(System.getProperty("os.name") == "Linux") }

    @Test fun `local errors identify the failing step while preserving conflicts and uncertain writes`() {
        val locking = localLockboxFailure((2 shl 16) or (38 shl 8) or LockboxException.UNAVAILABLE)
        assertTrue(locking.message!!.contains("lock the folder"))
        assertTrue(locking.message!!.contains("38"))
        val busy = localLockboxFailure((4 shl 16) or (11 shl 8) or LockboxException.CONFLICT)
        assertEquals(LockboxException.CONFLICT, busy.code)
        assertTrue(busy.message!!.contains("busy"))
        val sync = localLockboxFailure((9 shl 16) or (5 shl 8) or LockboxException.COMMIT_UNCERTAIN)
        assertEquals(LockboxException.COMMIT_UNCERTAIN, sync.code)
        assertTrue(sync.message!!.contains("before retrying"))
    }

    @Test fun `only an empty directory can be initialized and stale writers cannot overwrite a newer head`() {
        val folder = temp.newFolder("vault")
        LocalLockboxStore(folder, true).use { first ->
            first.prepareCreate()
            val revision = first.publish(null, initial)
            LocalLockboxStore(folder, true).use { second ->
                assertEquals(LockboxException.CONFLICT,
                    assertThrows(LockboxException::class.java) { second.prepareCreate() }.code)
                assertThrows(LockboxException::class.java) { second.publish(null, next) }
                assertArrayEquals(initial, second.read(LOCKBOX_HEAD, initial.size))
                val newRevision = second.publish(revision, next)
                assertThrows(LockboxException::class.java) { first.publish(revision, initial) }
                val (bytes, current) = first.head(next.size)
                assertArrayEquals(next, bytes)
                assertArrayEquals(newRevision, current)
            }
            first.create(key, initial)
            assertThrows(LockboxException::class.java) { first.create(key, next) }
            assertThrows(LockboxException::class.java) { first.create(LOCKBOX_HEAD, next) }
            assertThrows(LockboxException::class.java) { first.read(key, initial.size - 1) }
            assertArrayEquals(initial, first.read(key, initial.size))
        }
        assertEquals(setOf(key, LOCKBOX_HEAD, ".publish.lock"), folder.list()!!.toSet())
    }

    @Test fun `read only mounts do not create locks or expose usable revisions`() {
        val folder = temp.newFolder("vault")
        folder.resolve(LOCKBOX_HEAD).writeBytes(initial)
        LocalLockboxStore(folder, false).use {
            val (head, revision) = it.head(128)
            assertTrue(revision.isEmpty())
            assertArrayEquals(initial, head)
            assertThrows(LockboxException::class.java) { it.prepareCreate() }
            assertThrows(LockboxException::class.java) { it.prepareUpdate() }
            assertThrows(LockboxException::class.java) { it.create(key, initial) }
            assertThrows(LockboxException::class.java) { it.publish(null, next) }
        }
        assertEquals(listOf(LOCKBOX_HEAD), folder.list()!!.toList())
        assertArrayEquals(initial, folder.resolve(LOCKBOX_HEAD).readBytes())
    }

    @Test fun `no links are followed and an opened folder stays bound to the same directory`() {
        val original = temp.newFolder("original")
        val folder = original.resolve("vault").apply { mkdir() }
        val alias = temp.root.resolve("alias")
        Files.createSymbolicLink(alias.toPath(), original.toPath())
        for (path in listOf(alias, alias.resolve("vault"))) {
            val failure = assertThrows(LockboxException::class.java) { LocalLockboxStore(path, true).close() }
            assertFalse("alias" in failure.message.orEmpty())
        }
        val secret = temp.newFile("outside").apply { writeBytes(next) }
        Files.createSymbolicLink(folder.resolve(key).toPath(), secret.toPath())
        Files.createSymbolicLink(folder.resolve(LOCKBOX_HEAD).toPath(), secret.toPath())
        LocalLockboxStore(folder, true).use {
            assertThrows(LockboxException::class.java) { it.read(key, 100) }
            assertThrows(LockboxException::class.java) { it.head(100) }
            assertThrows(LockboxException::class.java) { it.read("../outside", 100) }
            assertThrows(LockboxException::class.java) { it.publish(null, initial) }
            val moved = temp.root.resolve("moved")
            Files.move(original.toPath(), moved.toPath())
            assertTrue(folder.mkdirs())
            val anotherKey = "b".repeat(64)
            it.create(anotherKey, initial)
            assertArrayEquals(initial, moved.resolve("vault/$anotherKey").readBytes())
            assertTrue(folder.list()!!.isEmpty())
        }
        assertArrayEquals(next, secret.readBytes())
    }

    @Test fun `cancelling an operation does not revoke the next one and closing revokes the mount`() {
        val folder = temp.newFolder("vault")
        val store = LocalLockboxStore(folder, true)
        store.use {
            val control = OperationControl()
            assertThrows(CancellationException::class.java) {
                runBlocking {
                    withContext(control) {
                        control.cancel()
                        it.publish(null, initial)
                    }
                }
            }
            assertTrue(folder.list()!!.isEmpty())
            it.publish(null, next)
            assertArrayEquals(next, it.head(100)[0])
        }
        store.close()
        assertEquals(LockboxException.CLOSED, assertThrows(LockboxException::class.java) { store.head(100) }.code)
    }

    @Test fun `local files and the network backend share catalog and tag formats`() {
        val folder = temp.newFolder(" 旅 🌙 ")
        val path = "folder/sunrise"
        val data = ByteArray(1_048_800) { it.toByte() }
        fun password() = "test password".encodeToByteArray()
        val identity = NativeLockbox(LocalLockboxStore(folder, true)).use {
            it.open(password(), true)
            it.add(path, data.size.toLong(), data.inputStream(), listOf("private-tag"))
            it.passwordConfig()
        }
        val objects = folder.listFiles()!!.filterNot { it.name == ".publish.lock" }
            .associateByTo(mutableMapOf(), { it.name }, { it.readBytes() })
        assertTrue(objects.values.none { "private-tag" in it.decodeToString() })
        for (store in listOf(MemoryLockboxStore(false, objects), LocalLockboxStore(folder, false))) {
            NativeLockbox(store).use {
                it.open(password(), false)
                assertArrayEquals(identity, it.passwordConfig())
                assertEquals(path, it.search("private-tag").single().path)
                val result = ByteArray(400)
                assertEquals(400, it.read(path, data.size - 400L, result, 0, 400))
                assertArrayEquals(data.copyOfRange(data.size - 400, data.size), result)
            }
        }
    }
}
