package com.lunaexplorer.app.storage.lockbox

import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class SmbLockboxStoreTest {
    private val stage = ".llb-publish"
    private val head = "head.llb"
    private val id = "0123456789abcdef".repeat(4)
    private val original = "abc".encodeToByteArray()
    private val replacement = "defg".encodeToByteArray()
    private val share = MemoryShare()
    private fun store(writable: Boolean = true) = SmbLockboxStore(share, writable)

    @Test fun acceptsExplicitSharesAndEscapedNamesButNeverCredentialsOrAlternateStreams() {
        val url = "smb://nas.local:1445/Photos/my%20test/a+b/"
        assertEquals(url, SmbLockboxStore.normalize("smb://NAS.local:1445/Photos/my test/a+b"))
        assertEquals("nas.local", SmbLockboxStore.host(url))
        assertEquals("smb://nas/share/e%CC%81/", SmbLockboxStore.normalize("smb://nas/share/e\u0301"))
        assertEquals("smb://[::1]/share/", SmbLockboxStore.normalize("smb://[::1]:445/share"))
        for (bad in listOf("smb://nas", "smb://nas:0/share", "smb://nas:/share", "smb://nas/IPC$/box",
            "smb://alice:pw@nas/files", "smb://nas/files?password", "smb://nas/files#id", "smb://nas//files",
            "smb://010.0.0.1/files", "smb://127.1/files", "smb://nas/files/%2e%2e", "smb://nas/files/%2F",
            "smb://nas/files/%5Cfile", "smb://nas/files/%FF", "smb://nas/files/%00", "smb://nas/files/%",
            "smb://nas/files/@GMT-2026", "smb://nas/files/File%20", "smb://nas/share/a:b", "smb://nas/share/a.")) {
            val error = assertThrows(IllegalArgumentException::class.java) { SmbLockboxStore.normalize(bad) }
            assertFalse(error.stackTraceToString().contains(bad))
        }
        SmbLockboxStore(url, "MYDOM\\user", "password", false).close()
        for (user in listOf("", "user;inject", "domain\\", "a\\b\\c", "@name")) {
            assertThrows(IllegalArgumentException::class.java) { SmbLockboxStore(url, user, "pw", false) }
        }
        assertThrows(IllegalArgumentException::class.java) { SmbLockboxStore(url, "me", "", true) }
    }

    @Test fun readOnlyNeverCreatesOrReturnsMutableRevisions() {
        share.files[head] = original
        store(false).use {
            val (bytes, revision) = it.head(128)
            assertArrayEquals(original, bytes)
            assertTrue(revision.isEmpty())
            assertThrows(IOException::class.java) { it.create(id, replacement) }
            assertThrows(IOException::class.java) { it.prepareCreate() }
            assertThrows(IOException::class.java) { it.publish(null, replacement) }
        }
        assertEquals(listOf(head), share.opened)
        assertFalse(share.prepared)
    }

    @Test fun checkedExclusiveObjectsAndPublishUseTheSameOpenHandleUntilClose() {
        store().use {
            it.prepareCreate()
            assertTrue(share.prepared)
            val rev = it.publish(null, original)
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(original), rev)
            assertEquals(listOf("new:$stage", "write", "flush", "read", "eof", "rename:false", "rename", "flush", "close"), share.events)
            it.create(id, replacement)
            assertThrows(IOException::class.java) { it.create(id, original) }
            assertArrayEquals(replacement, it.read(id, replacement.size))
            val next = it.publish(rev, replacement)
            assertArrayEquals(next, it.head(128)[1])
            assertArrayEquals(replacement, share.files[head])
            assertFalse(stage in share.files)
        }
    }

    @Test fun staleHeadIsCheckedAfterTakingTheStageAndReleasesOnlyOurOwnHandle() {
        share.files[head] = original
        store().use {
            val revision = it.head(128)[1]
            share.afterStage = { share.files[head] = byteArrayOf(42) }
            val error = assertThrows(LockboxException::class.java) { it.publish(revision, replacement) }
            assertEquals(LockboxException.CONFLICT, error.code)
            assertArrayEquals(byteArrayOf(42), share.files[head])
            assertFalse(stage in share.files)
            assertTrue("discard" in share.events)
            assertEquals(0, share.renames)
        }
    }

    @Test fun strandedStageAndNamesOutsideTheFormatAreUntouched() {
        share.files[stage] = original
        store().use {
            for (bad in listOf(stage, "../outside", "abcd", id.uppercase(), ".llb-conditions")) {
                assertThrows(IOException::class.java) { it.read(bad, 10) }
                assertThrows(IOException::class.java) { it.create(bad, replacement) }
            }
            assertThrows(IOException::class.java) { it.create(head, original) }
            assertThrows(IOException::class.java) { it.publish(ByteArray(0), replacement) }
            assertTrue(share.opened.isEmpty())
            assertThrows(IOException::class.java) { it.publish(null, replacement) }
            assertArrayEquals(original, share.files[stage])
            assertFalse("discard" in share.events)
        }
    }

    @Test fun falseLengthsAndFailedReadbackDoNotPermitCommit() {
        share.files[id] = original
        store().use {
            assertThrows(IOException::class.java) { it.read(id, 2) }
            share.lieAboutLength = true
            assertThrows(IOException::class.java) { it.read(id, 100) }
            share.lieAboutLength = false
            share.badReadback = true
            assertThrows(IOException::class.java) { it.publish(null, replacement) }
            assertFalse(head in share.files || stage in share.files)
            assertEquals(0, share.renames)
        }
    }

    @Test fun ambiguousRenameOrCloseDoesNotTouchTheNextWritersStageOrRetry() {
        for (lostAt in listOf("rename", "flush", "close")) {
            val channel = MemoryShare()
            channel.failAfterCommit = lostAt
            SmbLockboxStore(channel, true).use {
                val error = assertThrows(LockboxException::class.java) { it.publish(null, original) }
                assertEquals(LockboxException.COMMIT_UNCERTAIN, error.code)
                assertFalse(error.stackTraceToString().contains("server-secret"))
                assertEquals(1, channel.renames)
                assertFalse("discard" in channel.events)
                assertArrayEquals(original, channel.files[head])
                assertArrayEquals(replacement, channel.files[stage])
            }
        }
    }

    @Test fun closingVaultInterruptsPendingReadAndRevokesReturnedBytes() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        share.files[head] = original
        share.beforeRead = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        share.onCancel = { release.countDown() }
        val store = store(false)
        val pending = async(Dispatchers.IO) { assertThrows(IOException::class.java) { store.head(128) } }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        store.close()
        withTimeout(2000) { pending.await() }
        assertThrows(IOException::class.java) { store.head(128) }
        assertEquals(listOf(head), share.opened)
    }

    private fun page(key: String = id, attrs: Int = 0): ByteArray {
        val name = key.toByteArray(Charsets.UTF_16LE)
        return ByteBuffer.allocate(80 + name.size).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(8, 1L).putLong(24, 2L).putLong(32, 3L).putLong(40, 3L)
            .putInt(56, attrs).putInt(60, name.size).putLong(72, 7L).apply { position(80); put(name) }.array()
    }

    private fun preview(): ByteArray = store(false).listObjects(512).let {
        val input = DataInputStream(it.inputStream())
        assertArrayEquals(id.hexToByteArray(), ByteArray(32).also(input::readFully))
        assertEquals(original.size.toLong(), input.readLong())
        ByteArray(input.readUnsignedShort()).also(input::readFully).also { assertEquals(-1, input.read()) }
    }

    @Test fun cleanupPreviewSkipsControlsAndDeletionRequiresThePreviewedHandle() {
        share.files[id] = original
        share.files[head] = replacement
        val expected = preview()
        store(false).use {
            assertThrows(LockboxException::class.java) { it.prepareCleanup() }
            assertThrows(LockboxException::class.java) { it.deleteObject(id, expected) }
        }
        val writable = store()
        writable.prepareCleanup()
        assertThrows(LockboxException::class.java) { writable.deleteObject(head, expected) }
        assertTrue(share.events.isEmpty())
        share.changed = true
        assertEquals(LockboxException.CONFLICT, assertThrows(LockboxException::class.java) {
            writable.deleteObject(id, expected)
        }.code)
        assertEquals(listOf("exclusive:$id", "identity", "close"), share.events)
        assertArrayEquals(original, share.files[id])
        share.events.clear()
        share.changed = false
        writable.deleteObject(id, expected)
        assertEquals(listOf("exclusive:$id", "identity", "discard", "close", "check:$id"), share.events)
        assertFalse(id in share.files)
        assertArrayEquals(replacement, share.files[head])
    }

    @Test fun cleanupStopsOnAmbiguousIdentityUncertainDeleteOrCancellation() {
        val writable = store()
        share.files[id] = original
        val expected = preview()
        share.files["a".repeat(64)] = original
        assertThrows(LockboxException::class.java) { writable.listObjects(512) }
        share.files.remove("a".repeat(64))
        assertThrows(LockboxException::class.java) { writable.listObjects(1) }
        share.beforeDelete = writable::cancel
        assertThrows(LockboxException::class.java) { writable.deleteObject(id, expected) }
        assertFalse("discard" in share.events)
        share.beforeDelete = {}
        share.recreateOnClose = true
        assertThrows(LockboxException::class.java) { writable.deleteObject(id, expected) }
        assertEquals(1, share.events.count { it == "discard" })
        assertArrayEquals(replacement, share.files[id])
    }

    @Test fun cleanupRejectsTruncatedOrOverlappingDirectoryPagesAndLinks() {
        val valid = page()
        val volume = ByteArray(12) { 1 }
        var found = false
        visitSmbObjects(valid, volume) { name, meta ->
            assertEquals(id, name)
            assertEquals(7L, meta.file)
            assertEquals(3L, meta.bytes)
            found = true
        }
        assertTrue(found)
        for (bad in listOf(
            valid.copyOf(62), valid.copyOf(valid.size - 1), valid + valid,
            page().apply { this[0] = 88 }, page().apply { this[60] = 127 },
            page().apply { this[72] = 0 }, page(attrs = 0x10), page(attrs = 0x400)
        )) {
            assertThrows(LockboxException::class.java) { visitSmbObjects(bad, volume) { _, meta -> meta.encode() } }
        }
    }

    private inner class MemoryShare : LockboxSmbShare {
        val files = mutableMapOf<String, ByteArray>()
        val opened = mutableListOf<String>()
        val events = mutableListOf<String>()
        var renames = 0
        var prepared = false
        var afterStage: () -> Unit = {}
        var beforeRead: () -> Unit = {}
        var onCancel: () -> Unit = {}
        var lieAboutLength = false
        var badReadback = false
        var failAfterCommit = ""
        var changed = false
        var recreateOnClose = false
        var beforeDelete: () -> Unit = {}
        private fun identity(name: String) = LockboxSmbIdentity(ByteArray(12) { 1 }, 11, files.getValue(name).size.toLong(),
            1, 2, if (changed) 4 else 3, 0)

        override fun list(visit: (String, LockboxSmbIdentity) -> Unit) {
            for (name in files.keys) visit(name, identity(name))
        }

        override fun confirmRemoved(name: String) {
            events += "check:$name"
            if (name in files) throw LockboxException(LockboxException.CONFLICT)
        }

        override fun prepareFolder() { prepared = true }
        override fun cancel() = onCancel()
        override fun close() = cancel()

        override fun open(name: String, create: Boolean, forRemoval: Boolean): LockboxSmbFile {
            opened += name
            events += if (create) "new:$name" else if (forRemoval) "exclusive:$name" else "open:$name"
            if (create) {
                if (name in files) throw LockboxException(LockboxException.CONFLICT)
                files[name] = byteArrayOf()
                if (name == stage) afterStage()
            } else if (name !in files) throw LockboxException(LockboxException.NOT_FOUND)
            return object : LockboxSmbFile {
                override fun identity(): LockboxSmbIdentity {
                    check(forRemoval)
                    events += "identity"
                    beforeDelete()
                    return identity(name)
                }
                private var key = name
                private var renamed = false
                override val length: Long get() = files.getValue(key).size.toLong() - if (lieAboutLength) 1 else 0
                override fun read(bytes: ByteArray, offset: Int, size: Int): Int {
                    beforeRead()
                    val content = files.getValue(key)
                    if (offset >= content.size) {
                        events += "eof"
                        return -1
                    }
                    events += "read"
                    val count = minOf(size, content.size - offset)
                    content.copyInto(bytes, 0, offset, offset + count)
                    if (badReadback) bytes[0] = 0
                    return count
                }
                override fun write(bytes: ByteArray) {
                    events += "write"
                    files[key] = bytes
                }
                override fun flush() = finish("flush")
                override fun close() {
                    finish("close")
                    if (forRemoval && recreateOnClose) files[name] = replacement
                }
                private fun finish(event: String) {
                    events += event
                    if (renamed && event == failAfterCommit) throw IOException("server-secret")
                }
                override fun discard() {
                    events += "discard"
                    files.remove(key)
                }
                override fun renameToHead(replace: Boolean) {
                    events += "rename:$replace"
                    if (head in files && !replace) throw LockboxException(LockboxException.CONFLICT)
                    files[head] = files.remove(key)!!
                    key = head
                    renamed = true
                    renames++
                    if (failAfterCommit.isNotEmpty()) files[stage] = replacement
                    finish("rename")
                }
            }
        }
    }
}
