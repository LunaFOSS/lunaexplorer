package com.lunaexplorer.app.storage.lockbox

import java.io.IOException
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

class NativeLockboxTest {
    @Before fun requireHostLibrary() { assumeTrue(System.getProperty("os.name") == "Linux") }

    private fun password() = "correct 🕯".encodeToByteArray()

    @Test fun `official formats round trip through opaque storage with random reads and encrypted tag queries`() {
        val path = "旅行/🔎.bin"
        val data = ByteArray(1_048_897) { (it * 19).toByte() }
        for (cipher in 1..3) {
            val store = MemoryLockboxStore()
            val config = NativeLockbox(store).use {
                it.open(password(), true, cipher)
                val identity = it.passwordConfig()
                it.add(path, data.size.toLong(), data.inputStream(), listOf("album:summer", "private-tag"))
                assertEquals(path, it.search("album:summer -draft ext:bin").single().path)
                assertArrayEquals(identity, it.passwordConfig())
                it.setTags(path, listOf("winter", "private-tag"))
                it.edit(mapOf(path to "移動.bin"))
                it.checkCurrent()
                identity
            }
            assertTrue(store.closed)
            assertTrue(store.objects.keys.all { it == "head.llb" || it.matches(Regex("[0-9a-f]{64}")) })
            assertTrue(store.objects.values.none { it.decodeToString().contains("private-tag") })
            NativeLockbox(MemoryLockboxStore(false, store.objects)).use {
                it.open(password(), false)
                assertArrayEquals(config, it.passwordConfig())
                val target = it.files().single().path
                assertEquals("移動.bin", target)
                assertEquals(listOf("private-tag", "winter"), it.tags(target))
                val out = ByteArray(300)
                assertEquals(290, it.read(target, 1_048_560, out, 5, 290))
                assertArrayEquals(data.copyOfRange(1_048_560, 1_048_850), out.copyOfRange(5, 295))
                assertEquals(LockboxException.READ_ONLY, assertThrows(LockboxException::class.java) {
                    it.edit(mapOf(target to null))
                }.code)
            }
        }
    }

    @Test fun `a competing writer cannot replace the winning head or keep using a failed snapshot`() {
        val store = MemoryLockboxStore()
        NativeLockbox(store).use { first ->
            first.open(password(), true)
            NativeLockbox(MemoryLockboxStore(true, store.objects)).use { other ->
                other.open(password(), false)
                first.add("first", 0, byteArrayOf().inputStream())
                assertEquals(LockboxException.CONFLICT, assertThrows(LockboxException::class.java) { other.checkCurrent() }.code)
                assertThrows(LockboxException::class.java) { other.add("second", 0, byteArrayOf().inputStream()) }
                assertThrows(LockboxException::class.java) { other.files() }
            }
            first.checkCurrent()
        }
        NativeLockbox(MemoryLockboxStore(true, store.objects)).use {
            it.open(password(), false)
            assertEquals("first", it.files().single().path)
        }
    }

    @Test fun `damaged ciphertext and failed reads never copy plaintext to the caller`() {
        val store = MemoryLockboxStore()
        NativeLockbox(store).use {
            it.open(password(), true)
            val data = ByteArray(64 * 1024) { 87 }
            it.add("file", data.size.toLong(), data.inputStream())
            val chunk = store.objects.values.single { bytes -> bytes.size == data.size + it.chunkOverhead() }
            chunk[4] = (chunk[4].toInt() xor 1).toByte()
            val target = ByteArray(16)
            assertThrows(IOException::class.java) { it.read("file", 0L, target, 0, 16) }
            assertArrayEquals(ByteArray(16), target)
        }
        NativeLockbox(MemoryLockboxStore(true, store.objects)).use {
            assertThrows(IOException::class.java) { it.open("incorrect".encodeToByteArray(), false) }
        }
    }

    @Test fun `batched browse preserves Unicode paths and can cancel between batches`() {
        NativeLockbox(MemoryLockboxStore()).use { vault ->
            vault.open(password(), true, 3)
            assertEquals(3, vault.cipher())
            val base = ("a".repeat(240) + "/").repeat(14)
            val paths = List(10) { "$base$it-猫🌙" }
            for (path in paths) vault.add(path, 0, byteArrayOf().inputStream(), listOf("🌙"))
            var calls = 0
            val partial = mutableListOf<String>()
            assertThrows(kotlinx.coroutines.CancellationException::class.java) {
                vault.scan("", 0, null, linkedMapOf(), {
                    if (++calls == 2) throw kotlinx.coroutines.CancellationException("cancelled")
                }) { partial.add(it) }
            }
            assertTrue(partial.size in 1 until paths.size)
            val counts = linkedMapOf<String, Int>()
            val found = mutableListOf<String>()
            vault.scan("🌙", 1, 1, counts, {}) { found.add(it) }
            assertEquals(paths, found)
            assertEquals(mapOf("🌙" to paths.size), counts)
            val all = mutableListOf<String>()
            vault.scan("", 0, null, linkedMapOf(), {}) { all.add(it) }
            assertEquals(paths, all)
        }
    }
}
