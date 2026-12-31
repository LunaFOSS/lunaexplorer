package com.lunaexplorer.app.storage

import android.app.Application
import android.content.pm.ProviderInfo
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.MemoryStorageProvider
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.StorageException
import kotlinx.coroutines.runBlocking
import java.io.FileNotFoundException
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowStorageManager
import java.io.File
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class StreamProviderTest {
    @get:Rule val temporary = TemporaryFolder()
    private val bytes = ByteArray(12) { it.toByte() }

    @Test
    @Config(application = LunaApplication::class, shadows = [CapturedStreamProxy::class])
    fun `a confirmed vault share grants one pinned read only file until revoked`(): Unit = runBlocking {
        val context = RuntimeEnvironment.getApplication() as LunaApplication
        val graph = context.graph
        val provider = LocalStorageProvider(listOf(LocalRoot("test", "Test", temporary.root)), id = "vault-test")
        graph.providers.register(provider)
        val file = temporary.newFile("private.txt").apply { writeBytes(bytes) }
        val entry = provider.stat(requireNotNull(provider.referenceTo(file.path)))
        val uri = graph.vaultShares.create(entry)
        val controller = Robolectric.buildContentProvider(StreamProvider::class.java)
            .create(ProviderInfo().apply { authority = "${context.packageName}.stream" })
        val stream = controller.get()
        val storage = Shadow.extract<CapturedStreamProxy>(context.getSystemService(StorageManager::class.java))
        ShadowBinder.setCallingPid(Process.myPid() + 1)
        try {
            assertFalse(uri.toString().contains(entry.name) || uri.toString().contains(entry.ref.provider))
            assertNull(storageUriOrNull(context, graph.providers, entry.ref))
            assertThrows(StorageException::class.java) { graph.incoming.referenceTo(uri) }
            assertNull(stream.getTypeAnonymous(uri))
            assertThrows(FileNotFoundException::class.java) { stream.openFile(StreamProvider.uriFor(context, entry.ref), "r") }
            assertThrows(FileNotFoundException::class.java) { stream.openFile(uri, "rw") }
            stream.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null).use {
                assertTrue(it.moveToFirst())
                assertEquals(entry.name, it.getString(0))
            }
            assertTrue(file.renameTo(File(temporary.root, "old")))
            file.writeText("replacement")
            stream.openFile(uri, "r").use {
                val proxy = requireNotNull(storage.callback)
                val actual = ByteArray(bytes.size)
                assertEquals(bytes.size, proxy.onRead(0, bytes.size, actual))
                assertArrayEquals(bytes, actual)
                graph.vaultShares.revokeMount(entry.ref.provider)
                assertThrows(ErrnoException::class.java) { proxy.onRead(0, bytes.size, actual) }
                assertThrows(ErrnoException::class.java) { proxy.onGetSize() }
                assertThrows(FileNotFoundException::class.java) { stream.openFile(uri, "r") }
                assertThrows(FileNotFoundException::class.java) { stream.query(uri, null, null, null, null) }
                assertNull(stream.getType(uri))
            }
        } finally {
            storage.callback?.onRelease()
            graph.vaultShares.revoke(uri)
            graph.providers.unregister(provider)
            ShadowBinder.reset()
            controller.shutdown()
        }
    }

    @Test fun `an unused vault share expires even if its cleanup timer slept`(): Unit = runBlocking {
        val provider = LocalStorageProvider(listOf(LocalRoot("test", "Test", temporary.root)), id = "vault-test")
        val entry = provider.stat(requireNotNull(provider.referenceTo(temporary.newFile().path)))
        var now = 0L
        val shares = VaultShares(RuntimeEnvironment.getApplication(), ProviderRegistry(listOf(provider))) { now }
        val uri = shares.create(entry)
        try {
            assertEquals(entry, shares.entry(uri))
            now += ExternalStreamLeases.HANDOFF_TIMEOUT_MS + 1
            assertThrows(FileNotFoundException::class.java) { shares.entry(uri) }
        } finally { shares.revoke(uri) }
    }

    @Test fun `a prepared non-vault item from a mixed share expires with either vault`(): Unit = runBlocking {
        val first = MemoryStorageProvider("vault-first")
        val second = MemoryStorageProvider("vault-second")
        val plain = MemoryStorageProvider("plain")
        val entry = plain.stat(plain.file(plain.root, "image", "data"))
        val owners = listOf(first, second).associate { it.stat(it.file(it.root, "photo", "data")) to it }
        val registry = ProviderRegistry(listOf(first, second, plain))
        val shares = VaultShares(RuntimeEnvironment.getApplication(), registry)
        val uri = shares.createPrepared(entry, MetadataMemoryChannel(bytes.copyOf()), owners)
        try {
            assertEquals(entry.name, shares.entry(uri).name)
            registry.unregister(second)
            assertThrows(FileNotFoundException::class.java) { shares.entry(uri) }
        } finally { shares.revoke(uri) }
    }

    @Test fun `prepared bytes cannot be granted against a replacement vault mount`() = runBlocking {
        val original = MemoryStorageProvider("vault-test")
        val entry = original.stat(original.file(original.root, "original", "secret"))
        val registry = ProviderRegistry(listOf(original))
        val shares = VaultShares(RuntimeEnvironment.getApplication(), registry)
        val payload = bytes.copyOf()
        val channel = MetadataMemoryChannel(payload)
        registry.register(MemoryStorageProvider(original.id))
        assertThrows(FileNotFoundException::class.java) { shares.createPrepared(entry, channel, original) }
        assertFalse(channel.isOpen)
        assertArrayEquals(ByteArray(payload.size), payload)
    }

    @Test fun `a selection cannot start reading a remounted vault while pinning an earlier file`(): Unit = runBlocking {
        val first = LocalStorageProvider(listOf(LocalRoot("test", "Test", temporary.root)), id = "vault-one")
        val second = LocalStorageProvider(listOf(LocalRoot("test", "Test", temporary.root)), id = "vault-two")
        val file = temporary.newFile("original")
        val one = first.stat(requireNotNull(first.referenceTo(file.path)))
        val two = second.stat(requireNotNull(second.referenceTo(file.path)))
        val registry = ProviderRegistry(listOf(second))
        registry.register(object : StorageProvider by first {
            override suspend fun openChannel(ref: NodeRef): SeekableByteChannel {
                registry.register(object : StorageProvider by second {})
                return first.openChannel(ref)
            }
        })
        val shares = VaultShares(RuntimeEnvironment.getApplication(), registry)
        assertThrows(FileNotFoundException::class.java) { runBlocking { shares.create(listOf(one, two)) } }
    }

    @Test
    @Config(shadows = [CapturedStreamProxy::class])
    fun `a prepared vault share stops publishing as soon as its mount is removed`(): Unit = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val provider = LocalStorageProvider(listOf(LocalRoot("test", "Test", temporary.root)), id = "vault-test")
        val registry = ProviderRegistry(listOf(provider))
        val entry = provider.stat(requireNotNull(provider.referenceTo(temporary.newFile().path)))
        val memory = MetadataMemoryChannel(bytes.copyOf())
        var lockDuringRead = false
        var failDuringRead = false
        val channel = object : SeekableByteChannel by memory {
            override fun read(dst: ByteBuffer): Int {
                val count = memory.read(dst)
                if (failDuringRead) throw IllegalStateException("private filename")
                if (lockDuringRead) registry.unregister(provider)
                return count
            }
        }
        val shares = VaultShares(context, registry)
        val uri = shares.createPrepared(entry, channel, provider)
        val handler = Handler(Looper.getMainLooper())
        val storage = Shadow.extract<CapturedStreamProxy>(context.getSystemService(StorageManager::class.java))
        try {
            shares.open(uri, handler).use {
                val callback = requireNotNull(storage.callback)
                try {
                    val actual = ByteArray(bytes.size)
                    assertEquals(bytes.size, callback.onRead(0, actual.size, actual))
                    assertArrayEquals(bytes, actual)

                    failDuringRead = true
                    assertThrows(ErrnoException::class.java) { callback.onRead(0, actual.size, actual) }
                    assertArrayEquals(ByteArray(bytes.size), actual)
                    failDuringRead = false
                    lockDuringRead = true
                    assertThrows(ErrnoException::class.java) { callback.onRead(0, actual.size, actual) }
                    assertArrayEquals(ByteArray(bytes.size), actual)
                    assertTrue(memory.isOpen)
                    assertThrows(ErrnoException::class.java) { callback.onRead(0, actual.size, actual) }
                    assertThrows(ErrnoException::class.java) { callback.onGetSize() }
                    assertThrows(FileNotFoundException::class.java) { shares.entry(uri) }
                    assertThrows(FileNotFoundException::class.java) { shares.open(uri, handler).close() }
                } finally { callback.onRelease() }
            }
        } finally { shares.revoke(uri) }
    }

    @Test fun `the background vault deadline ends a prepared share before cleanup runs`(): Unit = runBlocking {
        val provider = LocalStorageProvider(listOf(LocalRoot("test", "Test", temporary.root)), id = "vault-test")
        val registry = ProviderRegistry(listOf(provider))
        val entry = provider.stat(requireNotNull(provider.referenceTo(temporary.newFile().path)))
        var elapsed = 0L
        val vaults = FileVaults(registry, { false }, {}, elapsedMillis = { elapsed })
        val shares = VaultShares(RuntimeEnvironment.getApplication(), registry, vaults::withinAccessDeadline) { elapsed }
        val channel = MetadataMemoryChannel(bytes.copyOf())
        val uri = shares.createPrepared(entry, channel, provider)
        try {
            vaults.background(1)
            elapsed = 59_999L
            assertEquals(entry.name, shares.entry(uri).name)
            elapsed = 60_000L
            assertThrows(FileNotFoundException::class.java) { shares.entry(uri) }
            assertSame(provider, registry.provider(entry.ref))
            assertTrue(channel.isOpen)
        } finally {
            vaults.foreground()
            shares.revoke(uri)
        }
    }

    @Test fun `preparing a slow vault file preserves the handoff window for every selected file`(): Unit = runBlocking {
        val local = LocalStorageProvider(listOf(LocalRoot("test", "Test", temporary.root)), id = "vault-test")
        val files = listOf("first", "second").map { local.stat(requireNotNull(local.referenceTo(temporary.newFile(it).path))) }
        var now = 0L
        val provider = object : StorageProvider by local {
            override suspend fun openChannel(ref: NodeRef): SeekableByteChannel {
                if (ref == files.last().ref) now += ExternalStreamLeases.HANDOFF_TIMEOUT_MS + 1
                return local.openChannel(ref)
            }
        }
        val shares = VaultShares(RuntimeEnvironment.getApplication(), ProviderRegistry(listOf(provider))) { now }
        val uris = shares.create(files)
        try {
            assertEquals(files, uris.map(shares::entry))
            shares.revokeMount(provider.id)
            for (uri in uris) assertThrows(FileNotFoundException::class.java) { shares.entry(uri) }
        } finally { uris.forEach(shares::revoke) }
    }

    @Test fun `failure to prepare a later vault file closes the earlier pinned handle`(): Unit = runBlocking {
        val local = LocalStorageProvider(listOf(LocalRoot("test", "Test", temporary.root)), id = "vault-test")
        val files = listOf("first", "second").map { local.stat(requireNotNull(local.referenceTo(temporary.newFile(it).path))) }
        val closed = CountDownLatch(1)
        val provider = object : StorageProvider by local {
            override suspend fun openChannel(ref: NodeRef): SeekableByteChannel {
                if (ref == files.last().ref) throw FileNotFoundException()
                val source = local.openChannel(ref)
                return object : SeekableByteChannel by source {
                    override fun close() { source.close(); closed.countDown() }
                }
            }
        }
        val shares = VaultShares(RuntimeEnvironment.getApplication(), ProviderRegistry(listOf(provider)))
        assertThrows(FileNotFoundException::class.java) { runBlocking { shares.create(files) } }
        assertTrue(closed.await(5, TimeUnit.SECONDS))
    }

    @Test fun `sharing refuses a replacement at the path the user originally chose`(): Unit = runBlocking {
        val provider = LocalStorageProvider(listOf(LocalRoot("test", "Test", temporary.root)), id = "vault-test")
        val file = temporary.newFile("original").apply { writeText("first") }
        val chosen = provider.stat(requireNotNull(provider.referenceTo(file.path)))
        val shares = VaultShares(RuntimeEnvironment.getApplication(), ProviderRegistry(listOf(provider)))
        assertTrue(file.renameTo(File(temporary.root, "moved")))
        file.writeText("second")
        assertThrows(FileNotFoundException::class.java) { runBlocking { shares.create(chosen) } }
    }

    @Test
    @Config(application = LunaApplication::class, shadows = [CapturedStreamProxy::class])
    fun `an in-process stream reader receives bytes without a proxy descriptor`() {
        withStreamReader(external = false) { provider, uri, storage ->
            provider.openFile(uri, "r").use { descriptor ->
                assertNull("A process must not serve its own proxy descriptor", storage.callback)
                awaitPipeBytes(descriptor, bytes.size)
                assertArrayEquals(bytes, ParcelFileDescriptor.AutoCloseInputStream(descriptor).readBytes())
            }
        }
    }

    @Test
    @Config(application = LunaApplication::class, shadows = [CapturedStreamProxy::class])
    fun `an external stream reader retains offset reads through a proxy descriptor`() {
        withStreamReader(external = true) { provider, uri, storage ->
            provider.openFile(uri, "r").use {
                val callback = requireNotNull(storage.callback)
                try {
                    val range = ByteArray(4)
                    assertEquals(4, callback.onRead(5, range.size, range))
                    assertArrayEquals(bytes.copyOfRange(5, 9), range)
                    assertEquals(bytes.size.toLong(), callback.onGetSize())
                } finally { callback.onRelease() }
            }
        }
    }

    @Test fun `a cancelled pipe read closes its stream and releases its lease once`() {
        val context = RuntimeEnvironment.getApplication()
        val ref = NodeRef("pipe", "cancelled")
        val closed = AtomicInteger()
        val releases = AtomicInteger()
        val finished = CountDownLatch(1)
        val provider = object : StorageProvider by MemoryStorageProvider(ref.provider) {
            override suspend fun stat(ref: NodeRef) = Entry(ref, "clip.mp4", directory = false, size = bytes.size.toLong())
            override suspend fun openRead(ref: NodeRef) = object : ByteArrayInputStream(bytes) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int = throw CancellationException("Cancelled")
                override fun close() { closed.incrementAndGet() }
            }
        }
        StreamProvider.openForReading(context, provider, ref, Handler(Looper.getMainLooper()),
            context.packageName, allowProxy = false) { releases.incrementAndGet(); finished.countDown() }.use {
            assertTrue("Cancellation must finish the writer", finished.await(5, TimeUnit.SECONDS))
            assertEquals(1, closed.get())
            assertEquals(1, releases.get())
        }
    }

    private fun withStreamReader(
        external: Boolean,
        read: (StreamProvider, android.net.Uri, CapturedStreamProxy) -> Unit,
    ) {
        val context = RuntimeEnvironment.getApplication() as LunaApplication
        val graph = context.graph
        val root = temporary.newFolder()
        val file = File(root, "clip.mp4").apply { writeBytes(bytes) }
        graph.additionalRoots = listOf(LocalRoot("stream-test", "Stream", root))
        val ref = requireNotNull(graph.local.referenceTo(file.absolutePath))
        val authority = "${context.packageName}.stream"
        val controller = Robolectric.buildContentProvider(StreamProvider::class.java)
            .create(ProviderInfo().apply { this.authority = authority })
        val storage = Shadow.extract<CapturedStreamProxy>(context.getSystemService(StorageManager::class.java))
        ShadowBinder.setCallingPid(Process.myPid() + if (external) 1 else 0)
        try { read(controller.get(), StreamProvider.uriFor(context, ref), storage) }
        finally { storage.callback?.onRelease(); ShadowBinder.reset(); controller.shutdown() }
    }

    @Test fun `short channel reads fill the requested range and final reads stop at the known end`() {
        val channel = Reader(bytes, maxRead = 2)
        val proxy = StreamProvider.Proxy(channel, bytes.size.toLong()) { error("No reconnect expected") }
        val data = ByteArray(8) { 99 }

        assertEquals(8, proxy.onRead(3, data.size, data))
        assertArrayEquals(bytes.copyOfRange(3, 11), data)

        data.fill(99)
        assertEquals(2, proxy.onRead(10, data.size, data))
        assertArrayEquals(byteArrayOf(10, 11, 99, 99, 99, 99, 99, 99), data)
        assertEquals(0, proxy.onRead(12, data.size, data))
        proxy.onRelease()
    }

    @Test fun `a failed partial read closes the old channel and retries the whole range at the requested offset`() {
        val failed = Reader(ByteArray(bytes.size) { 99 }, maxRead = 2, failOnRead = 2)
        val replacement = Reader(bytes)
        var reopened = 0
        val proxy = StreamProvider.Proxy(failed, bytes.size.toLong()) {
            assertFalse("The failed handle must be closed before reconnecting", failed.isOpen())
            reopened++
            replacement
        }
        val data = ByteArray(6)

        assertEquals(6, proxy.onRead(3, data.size, data))
        assertArrayEquals(bytes.copyOfRange(3, 9), data)
        assertEquals(listOf(3L), replacement.seekOffsets)
        assertEquals(1, reopened)
        proxy.onRelease()
        assertEquals(1, replacement.closes)
    }

    @Test fun `a reconnect that cannot open the file reports EIO with its cause`() {
        val failed = Reader(bytes, failOnRead = 1)
        val reconnectFailure = IOException("The server is unavailable")
        val proxy = StreamProvider.Proxy(failed, bytes.size.toLong()) { throw reconnectFailure }

        val error = assertThrows(ErrnoException::class.java) { proxy.onRead(4, 3, ByteArray(3)) }

        assertEquals(OsConstants.EIO, error.errno)
        assertSame(reconnectFailure, error.cause)
        assertFalse(failed.isOpen())
        proxy.onRelease()
    }

    @Test fun `a second read failure reports EIO without an unbounded reconnect loop`() {
        val first = Reader(bytes, failOnRead = 1)
        val second = Reader(bytes, failOnRead = 1)
        var reopened = 0
        val proxy = StreamProvider.Proxy(first, bytes.size.toLong()) { reopened++; second }

        val error = assertThrows(ErrnoException::class.java) { proxy.onRead(4, 3, ByteArray(3)) }

        assertEquals(OsConstants.EIO, error.errno)
        assertEquals(1, reopened)
        proxy.onRelease()
        assertEquals(1, second.closes)
    }

    @Test fun `a read that makes no progress reconnects instead of telling the player the movie ended`() {
        val stalled = Reader(bytes, zeroOnRead = 1)
        val replacement = Reader(bytes)
        val proxy = StreamProvider.Proxy(stalled, bytes.size.toLong()) { replacement }
        val data = ByteArray(5)

        assertEquals(5, proxy.onRead(2, data.size, data))
        assertArrayEquals(bytes.copyOfRange(2, 7), data)
        assertFalse(stalled.isOpen())
        proxy.onRelease()
    }

    @Test fun `a premature end is an error when neither channel can supply the known file range`() {
        val first = Reader(bytes.copyOf(3))
        val second = Reader(bytes.copyOf(3))
        val proxy = StreamProvider.Proxy(first, bytes.size.toLong()) { second }

        val error = assertThrows(ErrnoException::class.java) { proxy.onRead(0, 6, ByteArray(6)) }

        assertEquals(OsConstants.EIO, error.errno)
        proxy.onRelease()
    }

    @Test fun `release closes the handle and foreground lease once even when handle cleanup fails`() {
        val channel = Reader(bytes, failOnClose = true)
        var releases = 0
        val proxy = StreamProvider.Proxy(channel, bytes.size.toLong(), release = { releases++ }) {
            error("A released descriptor must not reopen")
        }

        proxy.onRelease()
        proxy.onRelease()

        assertEquals(1, channel.closes)
        assertEquals(1, releases)
        val error = assertThrows(ErrnoException::class.java) { proxy.onRead(0, 2, ByteArray(2)) }
        assertEquals(OsConstants.EBADF, error.errno)
    }

    private class Reader(
        private val bytes: ByteArray,
        private val maxRead: Int = Int.MAX_VALUE,
        private val failOnRead: Int? = null,
        private val zeroOnRead: Int? = null,
        private val failOnClose: Boolean = false,
    ) : SeekableByteChannel {
        private var offset = 0L
        private var reads = 0
        private var open = true
        var closes = 0
            private set
        val seekOffsets = mutableListOf<Long>()

        override fun read(dst: ByteBuffer): Int {
            reads++
            if (reads == failOnRead) throw IOException("Connection dropped")
            if (reads == zeroOnRead) return 0
            if (offset >= bytes.size) return -1
            val count = minOf(dst.remaining(), maxRead, bytes.size - offset.toInt())
            dst.put(bytes, offset.toInt(), count)
            offset += count
            return count
        }

        override fun position(): Long = offset
        override fun position(newPosition: Long): SeekableByteChannel = apply {
            seekOffsets += newPosition
            offset = newPosition
        }
        override fun size(): Long = bytes.size.toLong()
        override fun isOpen(): Boolean = open
        override fun close() {
            closes++
            open = false
            if (failOnClose) throw IOException("Close failed")
        }
        override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()
        override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()
    }
}

@Implements(StorageManager::class)
class CapturedStreamProxy : ShadowStorageManager() {
    var callback: ProxyFileDescriptorCallback? = null
        private set

    @Implementation
    fun openProxyFileDescriptor(mode: Int, callback: ProxyFileDescriptorCallback, handler: Handler): ParcelFileDescriptor {
        this.callback = callback
        val file = File.createTempFile("stream-proxy-", ".tmp", RuntimeEnvironment.getApplication().cacheDir)
        return try { ParcelFileDescriptor.open(file, mode) } finally { file.delete() }
    }
}

internal fun awaitPipeBytes(descriptor: ParcelFileDescriptor, count: Int) {
    // Robolectric models a pipe as a file, so its reader cannot wait for the writer.
    val deadline = System.nanoTime() + 5_000_000_000L
    while (descriptor.statSize < count && System.nanoTime() < deadline) Thread.sleep(10)
    assertTrue("The stream writer must supply the file", descriptor.statSize >= count)
}
