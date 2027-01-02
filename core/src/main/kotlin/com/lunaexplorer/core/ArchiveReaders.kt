package com.lunaexplorer.core

import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.IdentityHashMap
import java.util.zip.CRC32
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import net.lingala.zip4j.exception.ZipException as Zip4jException
import net.lingala.zip4j.io.inputstream.ZipInputStream as Zip4jInputStream
import net.lingala.zip4j.model.FileHeader as Zip4jHeader
import org.apache.commons.compress.MemoryLimitException
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.fitDictionariesToContent
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarFile
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import org.apache.commons.compress.archivers.zip.UnicodePathExtraField
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.tukaani.xz.CorruptedInputException

internal data class ArchiveMember(
    val path: String,
    val directory: Boolean,
    val size: Long?,
    val modified: Long?,
    /** Per-member flag for zip and rar; for 7z, the whole archive's. */
    val encrypted: Boolean = false,
)

// A ".." member segment is discarded without walking back up the archive tree.
internal fun archivePathSegments(name: String): List<String> =
    name.split('/', '\\').filter { it.isNotEmpty() && it != "." && it != ".." }

internal fun normalizedMemberPath(name: String): String = archivePathSegments(name).joinToString("/")

internal const val ZIP_LEGACY_CHARSET = "CP437"
private val zipJapanese = Charset.forName("windows-31j")

// Robolectric's Android sandbox links the original ZIP-specific method signature.
@Suppress("DEPRECATION")
internal fun ZipArchiveInputStream.nextMember(): ZipArchiveEntry? = nextZipEntry

internal fun zipMemberName(entry: ZipArchiveEntry): String {
    if (entry.generalPurposeBit.usesUTF8ForNames()) return entry.name
    val raw = entry.rawName ?: return entry.name
    val unicode = entry.getExtraField(UnicodePathExtraField.UPATH_ID) as? UnicodePathExtraField
    if (unicode != null && CRC32().apply { update(raw) }.value == unicode.nameCRC32) {
        unicode.unicodeName.decodeZipName(Charsets.UTF_8)?.let { return it }
    }
    raw.decodeZipName(Charsets.UTF_8)?.let { return it }
    // Single-byte kana also overlaps the default ZIP code page.
    val japanese = raw.decodeZipName(zipJapanese)
    if (japanese != null && japanese.any { it in '\u3040'..'\u30ff' || it in '\u3400'..'\u9fff' }) return japanese
    return entry.name
}

private fun ByteArray.decodeZipName(charset: Charset): String? = try {
    charset.newDecoder().decode(ByteBuffer.wrap(this)).toString()
} catch (_: CharacterCodingException) {
    null
}

internal class MemberIndex {
    private val members = LinkedHashMap<String, ArchiveMember>()

    /** Returns false for an empty path. A duplicate path replaces the earlier member. */
    fun add(member: ArchiveMember): Boolean {
        if (member.path.isEmpty()) return false
        members[member.path] = member
        var parent = member.path.substringBeforeLast('/', "")
        while (parent.isNotEmpty() && members[parent] == null) {
            members[parent] = ArchiveMember(parent, directory = true, size = null, modified = null)
            parent = parent.substringBeforeLast('/', "")
        }
        return true
    }

    fun toList(): List<ArchiveMember> = members.values.sortedBy { it.path }
}

internal class ReaderBusy : Exception()

/**
 * An archive index kept open with its source handle. Member streams are counted so [retire]
 * closes the source only after the last one has finished.
 */
internal abstract class KeptReader {
    private var reading = 0
    private var retired = false

    /** Whether the library serves one member stream at a time. */
    protected open val exclusive: Boolean get() = false

    val usable: Boolean @Synchronized get() = !retired

    /**
     * Returns null if [path] is absent. Throws [ReaderBusy] when an exclusive reader already has a
     * stream open. [caller] lets a reader that must decode earlier members stop when that job is
     * cancelled.
     */
    @Synchronized fun open(path: String, password: String?, caller: Job? = null): InputStream? {
        if (retired) throw IOException("This archive was closed")
        if (exclusive && reading > 0) throw ReaderBusy()
        reading++
        var handed = false
        try {
            val stream = stream(path, password, caller, ::release) ?: return null
            handed = true
            return stream
        } finally {
            if (!handed) reading--
        }
    }

    /** The returned stream must call [release] exactly once, when it is done with the source. */
    protected abstract fun stream(path: String, password: String?, caller: Job?, release: () -> Unit): InputStream?

    protected abstract fun closeSource()

    @Synchronized private fun release() {
        reading--
        if (retired && reading == 0) runCatching { closeSource() }
    }

    @Synchronized fun retire() {
        retired = true
        if (reading == 0) runCatching { closeSource() }
    }
}

internal class Counted(private val stream: InputStream, private val release: () -> Unit) : InputStream() {
    private var closed = false
    override fun read(): Int = stream.read()
    override fun read(b: ByteArray, off: Int, len: Int): Int = stream.read(b, off, len)
    override fun available(): Int = stream.available()
    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        runCatching { stream.close() }
        release()
    }
}

/** Serializes reads of streams that share one seekable channel, since each read seeks first. */
internal class Locked(private val stream: InputStream, private val lock: Any) : InputStream() {
    override fun read(): Int = synchronized(lock) { stream.read() }
    override fun read(b: ByteArray, off: Int, len: Int): Int = synchronized(lock) { stream.read(b, off, len) }
    override fun available(): Int = stream.available()
    override fun close() = stream.close()
}

internal class Mapped(private val stream: InputStream, private val map: (Throwable) -> Throwable) : InputStream() {
    override fun read(): Int = try { stream.read() } catch (failure: Throwable) { throw map(failure) }
    override fun read(b: ByteArray, off: Int, len: Int): Int =
        try { stream.read(b, off, len) } catch (failure: Throwable) { throw map(failure) }
    override fun available(): Int = stream.available()
    override fun close() = stream.close()
}

internal class ChannelSlice(
    private val channel: SeekableByteChannel,
    private var position: Long,
    private val end: Long,
) : InputStream() {
    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) == 1) one[0].toInt() and 0xff else -1
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        val want = minOf(len.toLong(), end - position).toInt()
        if (want <= 0) return -1
        val got = synchronized(channel) {
            channel.position(position)
            channel.read(ByteBuffer.wrap(b, off, want))
        }
        if (got > 0) position += got
        return got
    }

    override fun close() {}
}

/** Ignores close(); the owner closes the underlying channel. */
internal class NonClosingChannel(private val inner: SeekableByteChannel) : SeekableByteChannel by inner {
    override fun close() {}
}

internal interface CancellableSource {
    /** Stops reads once [job] is cancelled; null detaches the previous one. */
    fun readFor(job: Job?)
}

/** Fails reads once [owner], or the job attached through [readFor], is cancelled. */
internal class JobChannel(
    private val inner: SeekableByteChannel,
    private val owner: Job? = null,
) : SeekableByteChannel, CancellableSource {
    @Volatile private var reader: Job? = null

    override fun readFor(job: Job?) { reader = job }

    override fun read(dst: ByteBuffer): Int {
        // Cancelled, not merely finished: a stream is read after the coroutine that opened it has returned.
        if (owner?.isCancelled == true || reader?.isCancelled == true) {
            throw InterruptedIOException("Reading the archive was given up")
        }
        return inner.read(dst)
    }

    override fun write(src: ByteBuffer): Int = inner.write(src)
    override fun position(): Long = inner.position()
    override fun position(newPosition: Long): SeekableByteChannel = apply { inner.position(newPosition) }
    override fun size(): Long = inner.size()
    override fun truncate(size: Long): SeekableByteChannel = apply { inner.truncate(size) }
    override fun isOpen(): Boolean = inner.isOpen
    override fun close() = inner.close()
}

/**
 * The cancellation, read-limit or [StorageException] in [failure]'s cause chain, if any. These must
 * reach the caller unchanged even when a library wrapped them.
 */
internal fun interruption(failure: Throwable): Throwable? {
    var cursor: Throwable? = failure
    var depth = 0
    while (cursor != null && depth++ < 8) {
        if (cursor is InterruptedIOException || cursor is CancellationException || cursor is StorageException) return cursor
        cursor = cursor.cause
    }
    return null
}

/** Set for both ZipCrypto and WinZip AES. */
internal fun ZipArchiveEntry.isEncryptedMember(): Boolean = generalPurposeBit.usesEncryption()

/**
 * Decrypts one zip member with zip4j. With [entry], [source] must start at the member's local file
 * header; the entry supplies sizes and CRC so no data descriptor is needed. Without it, [source] is
 * walked from its start until [expected] is found, decoding every member before it. Closing the
 * result closes [source].
 */
internal fun decryptZipMember(source: InputStream, entry: ZipArchiveEntry?, expected: String?, password: String): InputStream {
    val zip = Zip4jInputStream(source, password.toCharArray())
    try {
        if (entry != null) {
            val header = Zip4jHeader().apply {
                crc = entry.crc
                compressedSize = entry.compressedSize
                uncompressedSize = entry.size
                isDirectory = entry.isDirectory
                isEncrypted = entry.isEncryptedMember()
            }
            zip.getNextEntry(header, false) ?: throw IOException("The member's local header could not be read")
        } else {
            while (true) {
                val local = zip.getNextEntry()
                    ?: throw StorageException(StorageError.NOT_FOUND, "That item is not in this archive")
                if (normalizedMemberPath(local.fileName) == expected) break
            }
        }
    } catch (failure: Throwable) {
        runCatching { zip.close() }
        runCatching { source.close() }
        throw zipFailure(failure)
    }
    val member = object : InputStream() {
        override fun read(): Int = zip.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = zip.read(b, off, len)
        override fun close() {
            runCatching { zip.close() }
            source.close()
        }
    }
    return Mapped(member, ::zipFailure)
}

internal fun zipFailure(failure: Throwable): Throwable {
    interruption(failure)?.let { return it }
    if (failure !is Zip4jException) return failure
    return when (failure.type) {
        Zip4jException.Type.WRONG_PASSWORD -> StorageException(StorageError.AUTH, "Wrong password", failure)
        Zip4jException.Type.UNSUPPORTED_ENCRYPTION, Zip4jException.Type.UNKNOWN_COMPRESSION_METHOD ->
            StorageException(StorageError.UNSUPPORTED, failure.message ?: "This item cannot be read", failure)
        else -> failure
    }
}

internal fun tarStream(input: InputStream, format: ArchiveFormat): InputStream = when (format) {
    ArchiveFormat.TAR_GZ -> GzipCompressorInputStream.builder().setInputStream(input).setDecompressConcatenated(true).get()
    ArchiveFormat.TAR_XZ -> XZCompressorInputStream.builder().setInputStream(input).setDecompressConcatenated(true).get()
    ArchiveFormat.TAR_BZ2 -> BZip2CompressorInputStream(input, true)
    else -> input
}

/** Null for links, FIFOs and device nodes, which carry no data. */
private fun TarArchiveEntry.member(): ArchiveMember? {
    val path = normalizedMemberPath(name)
    if (path.isEmpty() || isSymbolicLink || isLink || isFIFO || isCharacterDevice || isBlockDevice) return null
    return ArchiveMember(path, isDirectory, if (isDirectory) null else realSize,
        modified = lastModifiedDate?.time?.takeIf { it > 0 })
}

internal fun indexTar(tar: TarFile): Pair<List<ArchiveMember>, Map<String, TarArchiveEntry>> {
    val index = MemberIndex()
    val entries = HashMap<String, TarArchiveEntry>()
    for (entry in tar.entries) {
        val member = entry.member() ?: continue
        if (index.add(member)) entries[member.path] = entry
    }
    return index.toList() to entries
}

internal fun walkTar(input: InputStream, format: ArchiveFormat, check: () -> Unit): List<ArchiveMember> {
    val index = MemberIndex()
    TarArchiveInputStream(tarStream(input, format)).use { tar ->
        while (true) {
            check()
            val record = tar.nextEntry ?: break
            record.member()?.let { index.add(it) }
        }
    }
    return index.toList()
}

/** Opens [path] by walking [input] from its start. Closing the result closes [input]. */
internal fun tarMemberStream(input: InputStream, format: ArchiveFormat, path: String, check: () -> Unit): InputStream {
    val tar = TarArchiveInputStream(tarStream(input, format))
    try {
        while (true) {
            check()
            val record = tar.nextEntry
                ?: throw StorageException(StorageError.NOT_FOUND, "That item is not in this archive")
            if (normalizedMemberPath(record.name) != path) continue
            return object : InputStream() {
                override fun read(): Int = tar.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int = tar.read(b, off, len)
                override fun close() = tar.close()
            }
        }
    } catch (failure: Throwable) {
        runCatching { tar.close() }
        throw failure
    }
}

/** Member reads seek on the shared [channel], so they are serialized on it. */
internal class KeptTar(
    private val tar: TarFile,
    private val channel: SeekableByteChannel,
    private val entries: Map<String, TarArchiveEntry>,
) : KeptReader() {
    override fun stream(path: String, password: String?, caller: Job?, release: () -> Unit): InputStream? {
        val entry = entries[path] ?: return null
        val stream = synchronized(channel) { tar.getInputStream(entry) }
        return Counted(Locked(stream, channel), release)
    }

    override fun closeSource() = tar.close()
}

/**
 * Memory limit for 7z decoders: half the max heap, and never less than a 64 MiB dictionary needs.
 * That is 7-Zip's Ultra preset, and its decoder asks for the dictionary plus about 100 KiB.
 */
private fun sevenZMemoryLimitKiB(): Int =
    (Runtime.getRuntime().maxMemory() / 2 / 1024).coerceIn(72L * 1024, Int.MAX_VALUE.toLong()).toInt()

/** Header-encrypted archives need [password] here. */
internal fun openSevenZ(
    channel: SeekableByteChannel, name: String, password: String?, memoryLimitKiB: Int = sevenZMemoryLimitKiB(),
): SevenZFile = try {
    // SevenZFile reads the signature from wherever the channel is, and a reopened channel is mid-archive.
    channel.position(0)
    SevenZFile.builder()
        .setSeekableByteChannel(channel)
        .setDefaultName(name)
        .setUseDefaultNameForUnnamedEntries(true)
        .setMaxMemoryLimitKiB(memoryLimitKiB)
        .apply { if (password != null) setPassword(password) }
        .get()
        .also(::fitDictionariesToContent)
} catch (failure: Throwable) {
    throw sevenZFailure(failure, encrypted = true, passwordGiven = password != null)
}

/**
 * Maps commons-compress 7z failures. A wrong password has no dedicated signal: AES decrypts to
 * garbage that the decoder or checksum rejects, so those failures count as a wrong password only
 * when the data is known to be encrypted and a password was given.
 */
internal fun sevenZFailure(failure: Throwable, encrypted: Boolean, passwordGiven: Boolean): Throwable {
    interruption(failure)?.let { return it }
    val message = failure.message.orEmpty()
    return when {
        failure is PasswordRequiredException ->
            StorageException(StorageError.AUTH, "This archive needs a password", failure)
        encrypted && passwordGiven && (failure is CorruptedInputException ||
            message.startsWith("Checksum verification failed") || message.contains("premature end") ||
            message.contains("no Header") || message.contains("not in the BZip2 format")) ->
            StorageException(StorageError.AUTH, "Wrong password", failure)
        failure is MemoryLimitException || failure is OutOfMemoryError ->
            StorageException(StorageError.UNSUPPORTED, "This 7z archive needs more memory than is available", failure)
        message.startsWith("Unsupported compression method") || message.startsWith("Multi input/output stream coders") ->
            StorageException(StorageError.UNSUPPORTED, message, failure)
        // The library's own state errors carry messages that mean nothing to a user, such as "origin".
        failure is RuntimeException -> StorageException(StorageError.IO, "This 7z archive could not be read", failure)
        else -> failure
    }
}

internal fun sevenZMembers(file: SevenZFile): Pair<List<ArchiveMember>, Map<String, SevenZArchiveEntry>> {
    val index = MemberIndex()
    val entries = HashMap<String, SevenZArchiveEntry>()
    for (entry in file.entries) {
        if (entry.isAntiItem) continue
        val path = normalizedMemberPath(entry.name ?: continue)
        val member = ArchiveMember(path, entry.isDirectory, if (entry.isDirectory) null else entry.size,
            modified = if (entry.hasLastModifiedDate) entry.lastModifiedDate.time.takeIf { it > 0 } else null)
        if (index.add(member)) entries[path] = entry
    }
    return index.toList() to entries
}

/**
 * The first member with data in archive order, used to detect encryption. Opening a later member
 * of a solid block would decompress everything before it.
 */
internal fun sevenZSample(file: SevenZFile): SevenZArchiveEntry? =
    file.entries.firstOrNull { !it.isAntiItem && !it.isDirectory && it.hasStream() && it.size > 0 }

/**
 * Whether the content is encrypted, judged from [sevenZSample]: building its decoder reveals the
 * AES coder without reading data. With a password, one byte is decoded so a wrong one fails here.
 * A sample the library cannot decode counts as not encrypted; its own read reports the failure.
 */
/** [unusable] runs when the sample could not be opened, which leaves [file] unfit for another open. */
internal fun sevenZEncrypted(file: SevenZFile, password: String?, unusable: () -> Unit = {}): Boolean {
    val sample = sevenZSample(file) ?: return false
    val stream = try {
        file.getInputStream(sample)
    } catch (failure: Throwable) {
        unusable()
        if (failure is PasswordRequiredException) return true
        val mapped = sevenZFailure(failure, encrypted = true, passwordGiven = password != null)
        if ((mapped as? StorageException)?.reason == StorageError.UNSUPPORTED) return false
        throw mapped
    }
    val encrypted = sample.contentMethods?.any { it.method == SevenZMethod.AES256SHA256 } == true
    if (!encrypted) return false
    if (password == null) return true
    try {
        stream.read()
    } catch (failure: Throwable) {
        throw sevenZFailure(failure, encrypted = true, passwordGiven = true)
    }
    return true
}

/**
 * Random-access stream for [entry]; in a solid block this first decodes the members before it.
 * [failed] runs when a read of the returned stream throws.
 */
internal fun sevenZMemberStream(
    file: SevenZFile,
    entry: SevenZArchiveEntry,
    encrypted: Boolean,
    passwordGiven: Boolean,
    failed: () -> Unit = {},
    release: () -> Unit,
): InputStream {
    val stream = try {
        file.getInputStream(entry)
    } catch (failure: Throwable) {
        throw sevenZFailure(failure, encrypted, passwordGiven)
    }
    return Counted(Mapped(stream) { failed(); sevenZFailure(it, encrypted, passwordGiven) }, release)
}

/**
 * SevenZFile cannot be used again after an open or a read of a member failed, a cancelled one
 * included: it records the block it is in before that block's decoder exists, so the next open in
 * the same block reads from a null stream, and a read cut short leaves the block's decoder at an
 * unknown offset. Any failure therefore reopens the archive over the same channel first.
 */
internal class KeptSevenZ(
    private var file: SevenZFile,
    entries: Map<String, SevenZArchiveEntry>,
    private val encrypted: Boolean,
    private val passwordGiven: Boolean,
    private val source: CancellableSource? = null,
    /** Opens another view of the same source; the shared channel outlives each view. */
    private val reopen: () -> SevenZFile,
    private val closeChannel: () -> Unit,
    /** Whether an open on [file] has already failed, as the index-time encryption probe's can. */
    @Volatile private var stale: Boolean = false,
) : KeptReader() {
    override val exclusive: Boolean get() = true

    /** Member positions in the archive's entry list; a reopened archive repeats the same order. */
    private val positions: Map<String, Int> = IdentityHashMap<SevenZArchiveEntry, Int>().let { byEntry ->
        file.entries.forEachIndexed { position, entry -> byEntry[entry] = position }
        entries.mapNotNull { (path, entry) -> byEntry[entry]?.let { path to it } }.toMap()
    }

    override fun stream(path: String, password: String?, caller: Job?, release: () -> Unit): InputStream? {
        val position = positions[path] ?: return null
        // Building the stream decodes every earlier member of a solid block; tie those reads to the caller.
        source?.readFor(caller)
        try {
            if (stale) restart()
            val entry = file.entries.elementAtOrNull(position) ?: return null
            stale = true
            val stream = sevenZMemberStream(file, entry, encrypted, passwordGiven, failed = { stale = true }, release = release)
            stale = false
            return stream
        } finally {
            source?.readFor(null)
        }
    }

    private fun restart() {
        val fresh = reopen()
        runCatching { file.close() }
        file = fresh
        stale = false
    }

    override fun closeSource() {
        runCatching { file.close() }
        closeChannel()
    }
}
