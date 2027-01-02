package com.lunaexplorer.core

import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream

class ArchiveEngineTest {
    private val storage = MemoryStorageProvider("archive")
    private val engine = ArchiveEngine(ProviderRegistry(listOf(storage)))
    private val source = storage.folder(storage.root, "source")
    private val destination = storage.folder(storage.root, "destination")

    private fun roundTrip(format: ArchiveFormat, level: Int = CompressionPreset.NORMAL.level) = runBlocking {
        val tree = storage.folder(source, "notes")
        storage.file(tree, "one.txt", "first file")
        val nested = storage.folder(tree, "nested")
        storage.file(nested, "two.txt", "second file, a little longer so compression has something to do")

        val name = "bundle.${format.extension}"
        val created = engine.create(listOf(tree), destination, name, ArchiveOptions(format, level)).last()
        assertTrue(created.complete)
        assertNotNull(created.produced)
        assertFalse("Staging must not survive a successful archive", storage.hasStages())

        val archive = storage.childRef(destination, name)!!
        val into = storage.folder(storage.root, "extracted-${format.name}")
        engine.extract(archive, into, null).last()
        assertTree(into)
    }

    @Test fun `a zip round trip preserves a nested tree`() = roundTrip(ArchiveFormat.ZIP)
    @Test fun `a stored zip round trip preserves a nested tree`() = roundTrip(ArchiveFormat.ZIP, CompressionPreset.STORE.level)
    @Test fun `a tar round trip preserves a nested tree`() = roundTrip(ArchiveFormat.TAR)
    @Test fun `a gzipped tar round trip preserves a nested tree`() = roundTrip(ArchiveFormat.TAR_GZ)
    @Test fun `a tar xz round trip preserves a nested tree`() = roundTrip(ArchiveFormat.TAR_XZ)

    @Test fun `each ZIP compression slider level produces a readable archive`() = runBlocking {
        val text = "compress me ".repeat(1000)
        val item = storage.file(source, "one.txt", text)
        for (level in 0..9) {
            val archive = engine.create(listOf(item), destination, "level-$level.zip", ArchiveOptions(level = level))
                .last().produced!!
            val into = storage.folder(storage.root, "out-$level")
            engine.extract(archive, into, null).last()
            assertEquals(text, storage.text(storage.childRef(into, "one.txt")!!))
            if (level == 0) assertTrue(storage.stat(archive).size!! >= text.length)
            else assertTrue(storage.stat(archive).size!! < text.length)
        }
    }

    @Test fun `an xz single file round trips`() = runBlocking {
        val item = storage.file(source, "one.txt", "compress me ".repeat(200))
        engine.create(listOf(item), destination, "one.xz", ArchiveOptions(ArchiveFormat.XZ)).last()
        val archive = storage.childRef(destination, "one.xz")!!
        val into = storage.folder(storage.root, "xz-out")
        engine.extract(archive, into, null).last()
        assertEquals("compress me ".repeat(200), storage.text(storage.childRef(into, "one")!!))
    }

    private fun encryptedRoundTrip(scheme: ZipEncryption, level: Int = CompressionPreset.NORMAL.level): Unit = runBlocking {
        val body = "secret contents that must survive ".repeat(40)
        val fileName = "secret-${scheme.name}-$level.txt"
        val item = storage.file(source, fileName, body)
        val name = "locked-${scheme.name}-$level.zip"
        engine.create(listOf(item), destination, name,
            ArchiveOptions(ArchiveFormat.ZIP, level, encryption = scheme, password = "correct horse")).last()
        val archive = storage.childRef(destination, name)!!

        val into = storage.folder(storage.root, "open-${scheme.name}-$level")
        engine.extract(archive, into, null, password = "correct horse").last()
        assertEquals(body, storage.text(storage.childRef(into, fileName)!!))

        val wrong = storage.folder(storage.root, "wrong-${scheme.name}-$level")
        assertThrows(Exception::class.java) {
            runBlocking { engine.extract(archive, wrong, null, password = "not the password").last() }
        }
    }

    @Test fun `a zipcrypto archive round trips deflated`() = encryptedRoundTrip(ZipEncryption.ZIP_CRYPTO)
    @Test fun `a zipcrypto archive round trips stored`() =
        encryptedRoundTrip(ZipEncryption.ZIP_CRYPTO, CompressionPreset.STORE.level)
    @Test fun `an aes archive round trips deflated`() = encryptedRoundTrip(ZipEncryption.AES_256)
    @Test fun `an aes archive round trips stored`() =
        encryptedRoundTrip(ZipEncryption.AES_256, CompressionPreset.STORE.level)

    @Test fun `indexed formats are looked inside anywhere, compressed tars only where reads are local`() {
        fun entry(name: String) = Entry(NodeRef(storage.id, name), name, directory = false)
        for (name in listOf("photos.zip", "library.jar", "book.epub", "backup.tar", "backup.7z", "backup.rar")) {
            assertTrue(name, engine.canBrowse(entry(name)))
        }
        assertTrue("Local reads may decompress the whole file", engine.canBrowse(entry("backup.tar.gz")))
        assertTrue(engine.canBrowse(entry("backup.tar.bz2")))
        assertFalse(engine.canBrowse(entry("notes.gz")))
        assertFalse(engine.canBrowse(entry("notes.bz2")))
        assertFalse(engine.canBrowse(entry("notes.txt")))

        val remote = object : StorageProvider by storage {
            override val id = "remote"
            override val features = setOf(Feature.NETWORK)
        }
        val overNetwork = ArchiveEngine(ProviderRegistry(listOf(remote)))
        fun remoteEntry(name: String) = Entry(NodeRef("remote", name), name, directory = false)
        assertFalse(overNetwork.canBrowse(remoteEntry("backup.tar.gz")))
        assertFalse(overNetwork.canBrowse(remoteEntry("backup.tbz2")))
        assertFalse(overNetwork.canBrowse(remoteEntry("backup.txz")))
        assertTrue(overNetwork.canBrowse(remoteEntry("backup.tar")))
        assertTrue(overNetwork.canBrowse(remoteEntry("backup.7z")))
        assertTrue(overNetwork.canBrowse(remoteEntry("backup.rar")))
        assertTrue(overNetwork.canBrowse(remoteEntry("photos.zip")))
        assertFalse("Unknown providers are not browsed", engine.canBrowse(remoteEntry("backup.tar.gz")))

        for (name in listOf("a.zip", "a.jar", "a.apk", "a.apks", "a.xapk", "a.apkm", "a.epub", "a.tar", "a.tgz", "a.tar.gz",
            "a.txz", "a.tar.xz", "a.tbz2", "a.tar.bz2", "a.tbz", "a.gz", "a.xz", "a.bz2", "a.7z", "a.rar")) {
            assertTrue("$name is extracted", engine.canExtract(entry(name)))
        }
        assertFalse(engine.canExtract(entry("notes.txt")))
        assertFalse(engine.canExtract(Entry(NodeRef(storage.id, "a.zip"), "a.zip", directory = true)))
        assertFalse(engine.canBrowse(Entry(NodeRef(storage.id, "a.tar"), "a.tar", directory = true)))
        assertEquals(ArchiveFormat.TAR_BZ2, engine.formatOf("a.TBZ2"))
        assertEquals(ArchiveFormat.SEVEN_Z, engine.formatOf("a.7z"))
        assertEquals(ArchiveFormat.RAR, engine.formatOf("a.rar"))
        assertEquals(ArchiveFormat.BZIP2, engine.formatOf("a.bz2"))
        assertEquals("Unknown names are still tried as zip", ArchiveFormat.ZIP, engine.formatOf("a.bin"))
    }

    @Test fun `read-only formats cannot be created`() = runBlocking {
        val item = storage.file(source, "single.txt", "content")
        for (format in listOf(ArchiveFormat.SEVEN_Z, ArchiveFormat.RAR, ArchiveFormat.TAR_BZ2, ArchiveFormat.BZIP2)) {
            val failure = runCatching {
                engine.create(listOf(item), destination, "out.${format.extension}", ArchiveOptions(format)).last()
            }.exceptionOrNull()
            assertEquals(format.name, StorageError.UNSUPPORTED, (failure as? StorageException)?.reason)
            assertNull(storage.childRef(destination, "out.${format.extension}"))
            assertFalse(storage.hasStages())
        }
    }

    @Test fun `compressing actually shrinks repetitive content`() = runBlocking {
        val repetitive = "the same sentence over and over. ".repeat(400)
        storage.file(source, "repeats.txt", repetitive)
        val item = storage.childRef(source, "repeats.txt")!!

        engine.create(listOf(item), destination, "stored.zip", ArchiveOptions(ArchiveFormat.ZIP, CompressionPreset.STORE.level)).last()
        engine.create(listOf(item), destination, "small.zip", ArchiveOptions(ArchiveFormat.ZIP, CompressionPreset.BEST.level)).last()

        val stored = storage.stat(storage.childRef(destination, "stored.zip")!!).size!!
        val compressed = storage.stat(storage.childRef(destination, "small.zip")!!).size!!
        assertTrue("Compressed $compressed should be well under stored $stored", compressed < stored / 2)
    }

    @Test fun `progress names each entry and finishes complete`() = runBlocking {
        val folder = storage.folder(source, "many")
        repeat(5) { storage.file(folder, "file-$it.txt", "contents $it") }
        val steps = engine.create(listOf(folder), destination, "many.zip", ArchiveOptions()).toList()
        assertTrue(steps.first().entriesTotal >= 6)
        assertTrue(steps.any { it.currentName.endsWith("file-3.txt") })
        assertTrue(steps.last().complete)
        assertEquals(steps.first().entriesTotal, steps.last().entriesDone)
    }

    @Test fun `zip reports uncompressed bytes while a member is still transferring`() = runBlocking {
        val text = "abcd".repeat(128 * 1024)
        val item = storage.file(source, "large.txt", text)
        val created = engine.create(listOf(item), destination, "large.zip", ArchiveOptions()).toList()
        val extracted = engine.extract(requireNotNull(created.last().produced), destination, null).toList()
        for (steps in listOf(created, extracted)) {
            assertTrue(steps.any { it.currentName == "large.txt" && it.entriesDone == 0 &&
                it.bytesDone in 1L until text.length.toLong() && it.bytesTotal == text.length.toLong() })
            assertTrue(steps.zipWithNext().all { (before, after) -> before.bytesDone <= after.bytesDone })
            assertEquals(text.length.toLong(), steps.last().bytesDone)
            assertEquals(1, steps.last().entriesDone)
        }
    }

    @Test fun `single stream archives report partial bytes even when sizes are unknown`() = runBlocking {
        val text = "abcd".repeat(128 * 1024)
        val item = storage.file(source, "large.txt", text)
        storage.unknownMetadata = true
        val created = engine.create(listOf(item), destination, "large.txt.gz", ArchiveOptions(ArchiveFormat.GZIP)).toList()
        val extracted = engine.extract(requireNotNull(created.last().produced), destination, null).toList()
        for (steps in listOf(created, extracted)) {
            assertTrue(steps.any { it.currentName == "large.txt" && it.bytesDone in 1L until text.length.toLong() })
            assertTrue(steps.all { it.bytesTotal == null })
            assertEquals(text.length.toLong(), steps.last().bytesDone)
        }
    }

    @Test fun `tar streams known sizes and still archives files whose size is unavailable`() = runBlocking {
        val text = "abcd".repeat(128 * 1024)
        val item = storage.file(source, "large.txt", text)
        for (unknown in listOf(false, true)) {
            storage.unknownMetadata = unknown
            val created = engine.create(listOf(item), destination, "$unknown.tar", ArchiveOptions(ArchiveFormat.TAR)).toList()
            assertTrue(created.any { it.bytesDone in 1L until text.length.toLong() })
            assertEquals(if (unknown) null else text.length.toLong(), created.last().bytesTotal)
            val into = storage.folder(storage.root, "tar-$unknown")
            val extracted = engine.extract(requireNotNull(created.last().produced), into, null).toList()
            assertTrue(extracted.any { !it.complete && it.entriesDone == 1 && it.entriesTotal == 1 &&
                it.bytesDone == text.length.toLong() })
            assertEquals(text, storage.text(requireNotNull(storage.childRef(into, "large.txt"))))
        }
    }

    @Test fun `a failed output close leaves neither an archive nor its staging file`() {
        val item = storage.file(source, "data.bin", "content")
        val failing = object : StorageProvider by storage {
            override suspend fun openWrite(ref: NodeRef): OutputStream = object : ByteArrayOutputStream() {
                override fun close() { throw StorageException(StorageError.IO, "Refused") }
            }
        }
        val writer = ArchiveEngine(ProviderRegistry(listOf(failing)))
        val failure = assertThrows(StorageException::class.java) {
            runBlocking { writer.create(listOf(item), destination, "broken.zip", ArchiveOptions()).last() }
        }
        assertEquals(StorageError.IO, failure.reason)
        assertNull("A failed archive must not be published", storage.childRef(destination, "broken.zip"))
        assertFalse("and must not leave its staging object", storage.hasStages())
    }

    @Test fun `entry paths from an archive cannot escape the chosen folder`() = runBlocking {
        val bytes = jdkZipBytes(mapOf(
            "../../escaped.txt" to bytesOf("should not land outside"),
            "one//./two\\..\\ padded " to bytesOf("nested"),
        ))
        val archive = storedArchive("evil.zip", bytes)
        val into = storage.folder(storage.root, "safe")

        engine.extract(archive, into, null).last()
        assertNotNull("The name is kept, its traversal is not", storage.childRef(into, "escaped.txt"))
        assertNull(storage.childRef(storage.root, "escaped.txt"))
        assertNull(storage.childRef(source, "escaped.txt"))
        val one = requireNotNull(storage.childRef(into, "one"))
        val two = requireNotNull(storage.childRef(one, "two"))
        assertEquals("nested", storage.text(requireNotNull(storage.childRef(two, " padded "))))
    }

    @Test fun `extracting into a new folder keeps the destination tidy`() = runBlocking {
        val tree = storage.folder(source, "docs")
        storage.file(tree, "readme.md", "hello")
        engine.create(listOf(tree), destination, "docs.zip", ArchiveOptions()).last()
        val archive = storage.childRef(destination, "docs.zip")!!

        engine.extract(archive, destination, "unpacked").last()
        val folder = storage.childRef(destination, "unpacked")!!
        assertEquals("hello", storage.text(storage.childRef(storage.childRef(folder, "docs")!!, "readme.md")!!))
    }

    @Test fun `gzip refuses a selection it cannot represent`() = runBlocking {
        val folder = storage.folder(source, "pair")
        storage.file(folder, "a.txt", "a")
        storage.file(folder, "b.txt", "b")
        val failure = runCatching {
            engine.create(listOf(folder), destination, "pair.gz", ArchiveOptions(ArchiveFormat.GZIP)).last()
        }
        assertTrue(failure.isFailure)
        assertEquals(StorageError.UNSUPPORTED, (failure.exceptionOrNull() as? StorageException)?.reason)
        assertFalse(storage.hasStages())
    }

    private val tree: Members = linkedMapOf(
        "notes" to null,
        "notes/one.txt" to bytesOf("first file"),
        "notes/nested/two.txt" to bytesOf("second file, a little longer so compression has something to do"),
    )

    private fun assertTree(into: NodeRef) {
        val root = storage.childRef(into, "notes")!!
        assertEquals("first file", storage.text(storage.childRef(root, "one.txt")!!))
        val deeper = storage.childRef(root, "nested")!!
        assertEquals("second file, a little longer so compression has something to do", storage.text(storage.childRef(deeper, "two.txt")!!))
    }

    private fun extractionFailure(archive: NodeRef, into: NodeRef, password: String = ""): StorageException =
        storageFailure { runBlocking { engine.extract(archive, into, null, password).last() } }

    @Test fun `a tar bz2 is extracted`() = runBlocking {
        val archive = storedArchive("bundle.tar.bz2", tarBytes(ArchiveFormat.TAR_BZ2, tree))
        val into = storage.folder(storage.root, "from-tbz2")
        engine.extract(archive, into, null).last()
        assertTree(into)
    }

    @Test fun `a bzip2 single file is extracted under its own name`() = runBlocking {
        val body = "compress me ".repeat(200)
        val packed = ByteArrayOutputStream().also { raw ->
            BZip2CompressorOutputStream(raw).use { it.write(body.toByteArray()) }
        }.toByteArray()
        val archive = storedArchive("one.txt.bz2", packed)
        val into = storage.folder(storage.root, "from-bz2")
        engine.extract(archive, into, null).last()
        assertEquals(body, storage.text(storage.childRef(into, "one.txt")!!))
    }

    @Test fun `a 7z is extracted, staged when the source cannot seek`() = runBlocking {
        val archive = storedArchive("bundle.7z", sevenZBytes(tree))
        val into = storage.folder(storage.root, "from-7z")
        val steps = engine.extract(archive, into, null).toList()
        assertTree(into)
        assertTrue(steps.last().complete)
        assertTrue(steps.any { it.bytesDone in 1L until steps.last().bytesDone && it.bytesTotal == steps.last().bytesDone })
        assertTrue(steps.any { it.currentName == "notes/nested/two.txt" })
    }

    @Test fun `indexed archives count explicit folders and empty files but exclude unnamed members`() = runBlocking {
        val members = tree + mapOf("./.." to bytesOf("skipped"), "empty" to bytesOf(""))
        val expectedBytes = tree.values.sumOf { it?.size?.toLong() ?: 0L }
        for ((extension, bytes) in listOf("zip" to jdkZipBytes(members), "7z" to sevenZBytes(members))) {
            val archive = storedArchive("bundle.$extension", bytes)
            val into = storage.folder(storage.root, "from-$extension")
            val steps = engine.extract(archive, into, null).toList().filter { !it.complete && it.target == null }
            val expected = tree.size + 1
            assertTrue(steps.all { it.entriesTotal == expected && it.bytesTotal == expectedBytes })
            assertEquals(expected, steps.last().entriesDone)
            assertEquals("empty", steps.last().currentName)
            assertTree(into)
        }
    }

    @Test fun `a 7z over a channel is extracted without staging`() = runBlocking {
        val remote = ByteSource("bundle.7z", sevenZBytes(tree), id = "remote")
        val over = ArchiveEngine(ProviderRegistry(listOf(remote, storage)))
        val into = storage.folder(storage.root, "from-7z-channel")
        over.extract(remote.ref, into, null).last()
        assertTree(into)
        assertEquals(0, remote.streamOpens)
        assertEquals(1, remote.channelOpens)
        assertEquals(0, remote.openHandles)
    }

    @Test fun `an encrypted 7z needs its password to extract`() = runBlocking {
        val content = storedArchive("enc.7z", ArchiveFixtureData.ENC_7Z)
        val headers = storedArchive("hdr.7z", ArchiveFixtureData.HDR_7Z)
        for ((archive, label) in listOf(content to "content", headers to "headers")) {
            val missing = extractionFailure(archive, storage.folder(storage.root, "$label-missing"))
            assertEquals(label, StorageError.AUTH, missing.reason)
            val wrong = extractionFailure(archive, storage.folder(storage.root, "$label-wrong"), "wrong")
            assertEquals(label, StorageError.AUTH, wrong.reason)

            val into = storage.folder(storage.root, "$label-right")
            engine.extract(archive, into, null, password = "Secret1").last()
            assertEquals("top level text\n", storage.text(storage.childRef(into, "readme.txt")!!))
            val docs = storage.childRef(into, "docs")!!
            assertEquals("second doc\n", storage.text(storage.childRef(docs, "second.txt")!!))
            assertEquals("nested notes, a little longer so the codec has something to do " + (1..40).joinToString(" ") + "\n",
                storage.text(storage.childRef(storage.childRef(docs, "nested")!!, "notes.txt")!!))
        }
    }

    @Test fun `rar archives are extracted, solid blocks and rar5 included`() = runBlocking {
        val folders = storedArchive("dirs.rar", ArchiveFixtureData.RAR4_DIRECTORY)
        val intoFolders = storage.folder(storage.root, "from-rar-dirs")
        engine.extract(folders, intoFolders, null).last()
        assertEquals("baz\n", storage.text(storage.childRef(storage.childRef(intoFolders, "foo")!!, "bar.txt")!!))

        for ((bytes, label) in listOf(ArchiveFixtureData.RAR4_SOLID to "rar4", ArchiveFixtureData.RAR5_SOLID to "rar5")) {
            val archive = storedArchive("solid-$label.rar", bytes)
            val into = storage.folder(storage.root, "from-solid-$label")
            val steps = engine.extract(archive, into, null).toList()
            val first = steps.first { it.target == null }
            assertEquals(9, first.entriesTotal)
            assertEquals(0, first.entriesDone)
            assertEquals("file1.txt", first.currentName)
            assertTrue(steps.any { it.bytesDone in 1L until steps.last().bytesDone && it.bytesTotal == steps.last().bytesDone })
            for (index in 1..9) assertEquals("file$index\n", storage.text(storage.childRef(into, "file$index.txt")!!))
        }
    }

    @Test fun `an encrypted rar needs its password to extract`() = runBlocking {
        val fixtures = listOf(
            ArchiveFixtureData.RAR4_ENCRYPTED_HEADERS to "rar4-headers",
            ArchiveFixtureData.RAR4_ENCRYPTED_FILES to "rar4-files",
            ArchiveFixtureData.RAR5_ENCRYPTED_HEADERS to "rar5-headers",
            ArchiveFixtureData.RAR5_ENCRYPTED_FILES to "rar5-files",
        )
        for ((bytes, label) in fixtures) {
            val archive = storedArchive("$label.rar", bytes)
            assertEquals(label, StorageError.AUTH, extractionFailure(archive, storage.folder(storage.root, "$label-missing")).reason)
            assertEquals(label, StorageError.AUTH, extractionFailure(archive, storage.folder(storage.root, "$label-wrong"), "wrong").reason)

            val into = storage.folder(storage.root, "$label-right")
            engine.extract(archive, into, null, password = "junrar").last()
            assertEquals(label, "file1\n", storage.text(storage.childRef(into, "file1.txt")!!))
        }
    }

    private suspend fun storedArchive(name: String, bytes: ByteArray): NodeRef {
        val archive = storage.create(source, name, directory = false)
        storage.openWrite(archive.ref).use { it.write(bytes) }
        return archive.ref
    }
}
