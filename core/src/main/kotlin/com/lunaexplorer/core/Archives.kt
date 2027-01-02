package com.lunaexplorer.core

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.StandardOpenOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import com.github.junrar.rarfile.HostSystem
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile as SeekableZip
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZInputStream
import org.tukaani.xz.XZOutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

val BROWSABLE_ARCHIVE_EXTENSIONS = setOf("zip", "jar", "epub") + FileTypes.packages

@Serializable
enum class ArchiveFormat(
    val label: String,
    val extension: String,
    val compressible: Boolean,
    val creatable: Boolean = true,
) {
    ZIP("Zip", "zip", true),
    TAR("Tar", "tar", false),
    TAR_GZ("Tar + gzip", "tar.gz", true),
    TAR_XZ("Tar + xz", "tar.xz", true),
    GZIP("Gzip", "gz", true),
    XZ("Xz", "xz", true),
    TAR_BZ2("Tar + bzip2", "tar.bz2", true, creatable = false),
    BZIP2("Bzip2", "bz2", true, creatable = false),
    SEVEN_Z("7z", "7z", true, creatable = false),
    RAR("Rar", "rar", true, creatable = false),
}

fun archiveFormatOf(name: String): ArchiveFormat? {
    val lower = name.lowercase()
    return when {
        lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> ArchiveFormat.TAR_GZ
        lower.endsWith(".tar.xz") || lower.endsWith(".txz") -> ArchiveFormat.TAR_XZ
        lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2") || lower.endsWith(".tbz") -> ArchiveFormat.TAR_BZ2
        lower.endsWith(".tar") -> ArchiveFormat.TAR
        lower.endsWith(".gz") -> ArchiveFormat.GZIP
        lower.endsWith(".xz") -> ArchiveFormat.XZ
        lower.endsWith(".bz2") -> ArchiveFormat.BZIP2
        lower.endsWith(".7z") -> ArchiveFormat.SEVEN_Z
        lower.endsWith(".rar") -> ArchiveFormat.RAR
        lower.substringAfterLast('.', "") in BROWSABLE_ARCHIVE_EXTENSIONS -> ArchiveFormat.ZIP
        else -> null
    }
}

private val STAGING_PREFIXES = listOf("luna-archive", "luna-extract", "luna-rewrite", "luna-member")

internal fun archiveStagingName(): String = ".luna-archive-${UUID.randomUUID()}.partial"

/** Direct archive callers clean up here. Queued operations use the engine's journaled cleanup. */
internal suspend fun ProviderRegistry.discardArchiveStage(
    stage: Entry, expected: ExpectedOperationSource?, onDiscard: ((Entry, ExpectedOperationSource?) -> Unit)? = null,
) {
    if (onDiscard != null) return onDiscard(stage, expected)
    withContext(NonCancellable) {
        val remove: suspend () -> Unit = {
            val target = provider(stage.ref)
            suspend fun discard() {
                val current = if (target is CheckedDeletion) target.statForDeletion(stage.ref) else target.stat(stage.ref)
                if (current.ref != stage.ref || current.name != stage.name || current.directory || current.link) return
                if (expected?.matches(current) == false) return
                protectVaultBacking(stage.ref)
                ensureOperationActive()
                if (target is CheckedDeletion) target.deleteStaged(current) else target.delete(stage.ref)
            }
            if (target is CheckedDeletion) target.withDeletionScope { discard() } else discard()
        }
        // Preserve the original failure if cleanup also fails.
        try {
            val control = currentCoroutineContext()[OperationControl]
            if (control == null) remove() else control.cleanup(remove)
        } catch (_: Exception) { /* The original failure will be rethrown. */ }
    }
}

fun sweepArchiveStaging(directory: File) {
    directory.listFiles { file -> STAGING_PREFIXES.any { file.name.startsWith(it) } }?.forEach { it.delete() }
}

enum class CompressionPreset(val label: String, val level: Int) {
    STORE("Store", 0),
    FAST("Fast", 1),
    NORMAL("Normal", 6),
    BEST("Best", 9),
}

private fun zipLevel(requested: Int): CompressionLevel =
    CompressionLevel.entries.minBy { kotlin.math.abs(it.level - requested.coerceIn(1, 9)) }

fun ArchiveFormat.compressionLevel(requested: Int): Int =
    if (this == ArchiveFormat.ZIP && requested > 0) zipLevel(requested).level else requested.coerceIn(0, 9)

data class ArchiveOptions(
    val format: ArchiveFormat = ArchiveFormat.ZIP,
    /** 0 stores, 1 is fastest, 9 is smallest. */
    val level: Int = CompressionPreset.NORMAL.level,
    val comment: String = "",
    val encryption: ZipEncryption = ZipEncryption.NONE,
    val password: String = "",
) {
    val stored: Boolean get() = level <= 0
}

// Queue payloads record only whether a password is needed; the password stays in memory.
@Serializable
data class ArchiveSpec(
    val format: ArchiveFormat = ArchiveFormat.ZIP,
    val level: Int = CompressionPreset.NORMAL.level,
    val comment: String = "",
    val encryption: ZipEncryption = ZipEncryption.NONE,
    val needsPassword: Boolean = false,
)

fun ArchiveOptions.spec(): ArchiveSpec =
    ArchiveSpec(format, level, comment, encryption, needsPassword = password.isNotEmpty())

fun ArchiveSpec.options(password: String): ArchiveOptions =
    ArchiveOptions(format, level, comment, encryption, password)

data class ArchiveProgress(
    val currentName: String = "",
    val entriesDone: Int = 0,
    val entriesTotal: Int = 0,
    val bytesDone: Long = 0,
    val complete: Boolean = false,
    val produced: NodeRef? = null,
    /** Total uncompressed bytes when known. */
    val bytesTotal: Long? = null,
    // Emitted before any member: the staging file when creating, the destination folder when extracting.
    val target: NodeRef? = null,
    val verifying: Boolean = false,
)

internal class ZipFolderCollision(val folder: String) : Exception()

private fun hasMemberName(name: String?): Boolean = name != null &&
    (name.any { it != '/' && it != '\\' && it != '.' } || archivePathSegments(name).isNotEmpty())

private class MemberProgress(
    private var count: Int = 0,
    private val report: suspend (ArchiveProgress) -> Unit,
) {
    private var total: Long? = null
    private var done = 0
    private var bytes = 0L
    private val started = System.nanoTime()
    private var lastUpdate: Long? = null

    // Null skips a member. A negative size keeps the member count but makes the byte total unknown.
    suspend fun <T> index(entries: Iterator<T>, sizeOf: (T) -> Long?) {
        val context = currentCoroutineContext()
        total = 0L
        for (entry in entries) {
            context.checkOperationActive()
            val size = sizeOf(entry) ?: continue
            count++
            total = total?.let { if (size < 0 || size > Long.MAX_VALUE - it) null else it + size }
        }
    }

    suspend fun target(ref: NodeRef) = report(ArchiveProgress(entriesTotal = count, bytesTotal = total, target = ref))

    suspend fun writing(name: String, written: Long) {
        val now = System.nanoTime()
        val previous = lastUpdate
        if ((previous != null || written in 1L until 128 * 1024) && now - (previous ?: started) < 100_000_000L) return
        lastUpdate = now
        report(ArchiveProgress(name, done, count, bytes + written, bytesTotal = total))
    }

    suspend fun finished(name: String, written: Long?) {
        if (written == null) return
        done++
        bytes += written
        report(ArchiveProgress(name, done, count, bytes, bytesTotal = total))
    }

    suspend fun endOfStream(name: String) {
        if (count == 0 && done > 0 && total == null) report(ArchiveProgress(name, done, done, bytes))
    }

    suspend fun verifying(name: String) = report(ArchiveProgress(name, done, done, bytes, bytesTotal = total, verifying = true))

    fun complete(name: String, produced: NodeRef) =
        ArchiveProgress(name, done, done, bytes, complete = true, produced = produced, bytesTotal = total)
}

// A grant for ordinary scratch files never authorizes plaintext from a vault or a mixed selection.
internal suspend fun requireArchiveScratchAllowed(vaultSource: Boolean, message: String = "Vault files cannot be kept in temporary archive storage") {
    if (vaultSource || currentCoroutineContext()[StorageRun]?.sourcesContainVaultData == true) {
        throw StorageException(StorageError.UNSUPPORTED, message)
    }
}

/** No reader owns this copy yet if opening the channel fails. */
internal fun File.openArchiveStage(): FileChannel = try {
    FileChannel.open(toPath(), StandardOpenOption.READ)
} catch (failure: Throwable) {
    delete()
    throw failure
}

class ArchiveEngine(
    private val registry: ProviderRegistry,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Where stream-only ZIP, 7z and RAR sources are staged; null uses the JVM's temporary directory. */
    private val stagingDirectory: File? = null,
    private val beforeCopy: suspend (String) -> Unit = {},
) {
    fun create(
        sources: List<NodeRef>,
        parent: NodeRef,
        name: String,
        options: ArchiveOptions,
        verify: Boolean = false,
        onSource: ((Entry, Long, ByteArray?) -> Unit)? = null,
        onPublishedCheck: ((suspend () -> Unit) -> Unit)? = null,
        onStage: (suspend (String, NodeRef?) -> Unit)? = null,
        checkSource: (suspend (Entry) -> Unit)? = null,
        onDiscard: ((Entry, ExpectedOperationSource?) -> Unit)? = null,
    ): Flow<ArchiveProgress> = flow {
        validateName(name)
        if (!options.format.creatable) {
            throw StorageException(StorageError.UNSUPPORTED, "${options.format.label} archives can be opened but not created")
        }
        val target = registry.provider(parent)
        if (target is ArchiveProvider) requireArchiveScratchAllowed(sources.any { it.isVaultEntry })
        registry.protectVaultBacking(parent)
        val stageName = archiveStagingName()
        onStage?.invoke(stageName, null)
        ensureOperationActive()
        val staged = target.create(parent, stageName, directory = false, mimeType = "application/octet-stream")
        var stageState: ExpectedOperationSource? = ExpectedOperationSource(staged)
        var commitStarted = false
        var published: Entry? = null
        try {
            onStage?.invoke(stageName, staged.ref)
            val plan = mutableListOf<Planned>()
            for (source in sources) {
                val provider = registry.provider(source)
                val entry = provider.stat(source)
                checkSource?.invoke(entry)
                plan(provider, entry, "", plan)
            }
            val strict = verify || onPublishedCheck != null || parent.isVaultEntry || sources.any { it.isVaultEntry }
            if (strict) {
                val paths = plan.map { normalizedMemberPath(it.path) }
                val files = plan.indices.filter { !plan[it].entry.directory }.mapTo(hashSetOf()) { paths[it] }
                val overlaps = paths.any { path ->
                    generateSequence(path.substringBeforeLast('/', "")) { parent ->
                        parent.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }
                    }.any { it in files }
                }
                if (paths.any { it.isEmpty() } || paths.toSet().size != paths.size ||
                    overlaps) {
                    throw StorageException(StorageError.CONFLICT, "Archive member names collide; source retained")
                }
            }
            val progress = MemberProgress { emit(it) }
            progress.index(plan.iterator()) { if (it.entry.directory) 0L else it.entry.size ?: -1L }
            progress.target(staged.ref)

            if (strict && options.format in setOf(ArchiveFormat.GZIP, ArchiveFormat.XZ) &&
                (plan.size != 1 || plan.single().entry.directory)) {
                throw StorageException(StorageError.UNSUPPORTED, "A compressed file cannot retain source folders")
            }
            val written = target.openWrite(staged.ref).useForWrite { raw ->
                if (Feature.VERSIONED !in target.features) stageState = null
                val tracked = TrackedOutput(raw, verify, currentCoroutineContext())
                val sink = BufferedOutputStream(tracked, 128 * 1024)
                when (options.format) {
                    ArchiveFormat.ZIP -> writeZip(plan, sink, options, progress, onSource, checkSource)
                    ArchiveFormat.TAR -> writeTar(plan, sink, progress, onSource, checkSource)
                    ArchiveFormat.TAR_GZ -> GZIPOutputStream(NonClosing(sink)).use { writeTar(plan, it, progress, onSource, checkSource) }
                    ArchiveFormat.TAR_XZ -> XZOutputStream(NonClosing(sink), xzOptions(options.level)).use { writeTar(plan, it, progress, onSource, checkSource) }
                    ArchiveFormat.GZIP, ArchiveFormat.XZ -> {
                        val single = plan.singleOrNull { !it.entry.directory }
                            ?: throw StorageException(StorageError.UNSUPPORTED,
                                "${options.format.label} holds a single file; choose Tar + ${options.format.label.lowercase()} for more than one")
                        checkSource?.invoke(single.entry)
                        val wrapped = if (options.format == ArchiveFormat.XZ) {
                            XZOutputStream(NonClosing(sink), xzOptions(options.level))
                        } else {
                            GZIPOutputStream(NonClosing(sink))
                        }
                        val sourceDigest = onSource?.let { MessageDigest.getInstance("SHA-256") }
                        val written = wrapped.use { output ->
                            registry.provider(single.entry.ref).openRead(single.entry.ref).use { input ->
                                copy(input, if (sourceDigest != null) DigestOutputStream(output, sourceDigest) else output,
                                    single.entry.name, progress)
                            }
                        }
                        single.entry.requireWrittenSize(written)
                        checkSource?.invoke(single.entry)
                        onSource?.invoke(single.entry, written, sourceDigest?.digest())
                        progress.finished(single.entry.name, written)
                    }
                    ArchiveFormat.TAR_BZ2, ArchiveFormat.BZIP2, ArchiveFormat.SEVEN_Z, ArchiveFormat.RAR ->
                        throw StorageException(StorageError.UNSUPPORTED, "${options.format.label} archives can be opened but not created")
                }
                sink.flush()
                tracked
            }
            val saved = target.stat(staged.ref)
            stageState = ExpectedOperationSource(saved)
            if (verify) {
                progress.verifying(name)
                verifyBytes(target, staged.ref, requireNotNull(written.digest).digest())
            } else saved.checkSavedLength(target, written.bytes, destructive = onPublishedCheck != null)
            ensureOperationActive()
            registry.protectVaultBacking(parent)
            commitStarted = true
            published = target.commit(staged.ref, parent, name)
            onPublishedCheck?.invoke { checkPublished(target, published) }
            emit(progress.complete(name, published.ref))
        } finally {
            val uncertain = commitStarted && (parent.isVaultEntry || sources.any { it.isVaultEntry })
            if (published == null && !uncertain) registry.discardArchiveStage(staged, stageState, onDiscard)
        }
    }.flowOn(dispatcher)

    fun extract(
        archive: NodeRef,
        parent: NodeRef,
        into: String?,
        password: String = "",
        verify: Boolean = false,
        onPublishedCheck: ((suspend () -> Unit) -> Unit)? = null,
        onStagedSource: ((Long, ByteArray) -> Unit)? = null,
        keepBoth: Boolean = false,
        onStage: (suspend (String, NodeRef?) -> Unit)? = null,
        checkSource: (suspend (Entry) -> Unit)? = null,
        checkZipFolders: Boolean = false,
        onRetained: RetainedObjects? = null,
        overwriteStage: Boolean = false,
        onDiscard: ((Entry, ExpectedOperationSource?) -> Unit)? = null,
    ): Flow<ArchiveProgress> = flow {
        val source = registry.provider(archive)
        val item = source.stat(archive)
        checkSource?.invoke(item)
        val format = formatOf(item.name)
        val target = registry.provider(parent)
        val vaultSource = archive.isVaultEntry || item.ref.isVaultEntry
        if (target is ArchiveProvider) requireArchiveScratchAllowed(vaultSource)
        val result = withExtractionSource(source, item, format, vaultSource, onStagedSource, overwriteStage) { prepared ->
            registry.protectVaultBacking(parent)
            val destination = if (into == null) parent else {
                validateName(into)
                val name = if (keepBoth) extractionName(target, parent, into, directory = true) else into
                ensureOperationActive()
                target.create(parent, name, directory = true).ref
            }
            val checkFolders = checkZipFolders && into == null && format == ArchiveFormat.ZIP
            val single = format == ArchiveFormat.GZIP || format == ArchiveFormat.XZ || format == ArchiveFormat.BZIP2
            val progress = MemberProgress(if (single) 1 else 0) { emit(it) }
            if (!checkFolders) progress.target(destination)
            checkSource?.invoke(item)
            // Deletion and vault operations must reject omitted members even without readback.
            val strict = verify || onPublishedCheck != null || vaultSource || parent.isVaultEntry
            val verification = if (strict) ExtractionVerification(verify, deleting = onPublishedCheck != null) else null
            val names = ExtractionNames(archive, keepBoth, onStage, onRetained, onDiscard)
            val onMember: suspend (String, Boolean, InputStream) -> Unit = { name, directory, stream ->
                val written = unpackWith(target, destination, name, directory, verification, names) { output ->
                    copy(stream, output, name, progress)
                }
                progress.finished(name, written)
            }
            when (format) {
                ArchiveFormat.ZIP -> {
                    extractZip(checkNotNull(prepared), password, strict, onMember) { zip ->
                        val folders = if (checkFolders) mutableSetOf<String>() else null
                        progress.index(zip.entries.iterator()) { entry ->
                            val name = zipMemberName(entry)
                            if (folders != null) {
                                val path = archivePathSegments(name)
                                if (path.isEmpty()) return@index null
                                if (path.size > 1 || entry.isDirectory) folders.add(path.first())
                            } else if (!hasMemberName(name)) return@index null
                            if (entry.isDirectory) 0L else entry.size
                        }
                        if (folders != null) {
                            checkZipFolderCollisions(folders, target, destination)
                            progress.target(destination)
                        }
                    }
                }
                ArchiveFormat.SEVEN_Z -> extractSevenZ(checkNotNull(prepared), item.name, password, strict, progress, onMember)
                ArchiveFormat.RAR -> extractRar(checkNotNull(prepared), password, target, destination, verification, names, progress)
                else -> (prepared?.let(Channels::newInputStream) ?: source.openRead(archive)).use { raw ->
                    val buffered = raw.buffered(128 * 1024)
                    when (format) {
                        ArchiveFormat.TAR -> readTar(buffered, strict, onMember)
                        ArchiveFormat.TAR_GZ -> GZIPInputStream(buffered).use { readTar(it, strict, onMember) }
                        ArchiveFormat.TAR_XZ -> XZInputStream(buffered).use { readTar(it, strict, onMember) }
                        ArchiveFormat.TAR_BZ2 -> BZip2CompressorInputStream(buffered, true).use { readTar(it, strict, onMember) }
                        ArchiveFormat.GZIP, ArchiveFormat.XZ, ArchiveFormat.BZIP2 -> {
                            val stream = when (format) {
                                ArchiveFormat.XZ -> XZInputStream(buffered)
                                ArchiveFormat.BZIP2 -> BZip2CompressorInputStream(buffered, true)
                                else -> GZIPInputStream(buffered)
                            }
                            stream.use {
                                val name = item.name.removeSuffix(".gz").removeSuffix(".xz").removeSuffix(".bz2").ifBlank { "extracted" }
                                onMember(name, false, it)
                            }
                        }
                        ArchiveFormat.ZIP, ArchiveFormat.SEVEN_Z, ArchiveFormat.RAR -> error("handled above")
                    }
                }
            }
            progress.endOfStream(item.name)
            if (verification != null) {
                if (verify) {
                    progress.verifying(item.name)
                    verification.files.forEach { (entry, digest) ->
                        if (digest != null) verifyBytes(target, entry.ref, digest)
                    }
                }
                suspend fun checkFolders() {
                    verification.directories.forEach { ref ->
                        val folder = target.stat(ref)
                        if (!folder.directory || folder.link) throw StorageException(StorageError.IO, "Extracted folder changed; source retained")
                    }
                }
                if (onPublishedCheck == null) checkFolders() else onPublishedCheck {
                    verification.files.forEach { (entry, _) -> checkPublished(target, entry) }
                    checkFolders()
                }
            }
            progress.complete(item.name, destination)
        }
        emit(result)
    }.flowOn(dispatcher)

    fun formatOf(name: String): ArchiveFormat = archiveFormatOf(name) ?: ArchiveFormat.ZIP

    fun canExtract(entry: Entry): Boolean = !entry.directory && archiveFormatOf(entry.name) != null

    // Compressed tar listings decompress the whole file, so browsing them is limited to local sources.
    fun canBrowse(entry: Entry): Boolean {
        if (entry.directory || entry.ref.isVaultEntry) return false
        return when (archiveFormatOf(entry.name)) {
            ArchiveFormat.ZIP, ArchiveFormat.TAR, ArchiveFormat.SEVEN_Z, ArchiveFormat.RAR -> true
            ArchiveFormat.TAR_GZ, ArchiveFormat.TAR_XZ, ArchiveFormat.TAR_BZ2 -> overNetwork(entry.ref) == false
            ArchiveFormat.GZIP, ArchiveFormat.XZ, ArchiveFormat.BZIP2, null -> false
        }
    }

    /** Whether reads of [ref] cross the network; null when its provider cannot be resolved. */
    private fun overNetwork(ref: NodeRef): Boolean? {
        var current = ref
        repeat(8) {
            val provider = runCatching { registry.provider(current) }.getOrNull() ?: return null
            if (Feature.NETWORK in provider.features) return true
            // Members of an archive are read from the archive's own source.
            current = (provider as? ArchiveProvider)?.let { runCatching { it.sourceOf(current) }.getOrNull() } ?: return false
        }
        return null
    }

    private data class Planned(val entry: Entry, val path: String)

    private suspend fun plan(provider: StorageProvider, entry: Entry, prefix: String, into: MutableList<Planned>, depth: Int = 0) {
        ensureOperationActive()
        if (depth > 128) throw StorageException(StorageError.UNSUPPORTED, "Folder tree is too deeply nested to archive")
        val path = if (prefix.isEmpty()) entry.name else "$prefix/${entry.name}"
        if (entry.link) return
        into += Planned(entry, path)
        if (!entry.directory) return
        val children = mutableListOf<Entry>()
        provider.list(entry.ref, complete = true).collect { children.addAll(it) }
        for (child in children) plan(provider, child, path, into, depth + 1)
    }

    private suspend fun writeZip(
        plan: List<Planned>,
        sink: OutputStream,
        options: ArchiveOptions,
        progress: MemberProgress,
        onSource: ((Entry, Long, ByteArray?) -> Unit)?,
        checkSource: (suspend (Entry) -> Unit)?,
    ) {
        val encrypting = options.encryption != ZipEncryption.NONE && options.password.isNotEmpty()
        // zip4j closes its output stream; the sink belongs to the caller.
        val shielded = NonClosing(sink)
        val zip = if (encrypting) ZipOutputStream(shielded, options.password.toCharArray())
        else ZipOutputStream(shielded)
        if (options.comment.isNotBlank()) zip.setComment(options.comment)
        val deflateLevel = zipLevel(options.level)

        for (planned in plan) {
            ensureOperationActive()
            checkSource?.invoke(planned.entry)
            val provider = registry.provider(planned.entry.ref)
            val directory = planned.entry.directory
            val parameters = ZipParameters().apply {
                fileNameInZip = if (directory) "${planned.path}/" else planned.path
                compressionMethod = if (options.stored) CompressionMethod.STORE else CompressionMethod.DEFLATE
                compressionLevel = deflateLevel
                planned.entry.modified?.let { lastModifiedFileTime = it }
                if (encrypting && !directory) {
                    isEncryptFiles = true
                    encryptionMethod = options.encryption.method
                    aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                }
                // Stored ZIP entries require the uncompressed size in their header.
                if (options.stored && !directory) entrySize = planned.entry.size ?: -1L
            }
            zip.putNextEntry(parameters)
            val sourceDigest = if (onSource != null && !directory) MessageDigest.getInstance("SHA-256") else null
            val written = if (directory) 0L else provider.openRead(planned.entry.ref).use { input ->
                copy(input, if (sourceDigest != null) DigestOutputStream(zip, sourceDigest) else zip, planned.path, progress)
            }
            zip.closeEntry()
            if (!directory) planned.entry.requireWrittenSize(written)
            checkSource?.invoke(planned.entry)
            onSource?.invoke(planned.entry, written, sourceDigest?.digest())
            progress.finished(planned.path, written)
        }
        zip.close()
    }

    private suspend fun writeTar(
        plan: List<Planned>,
        sink: OutputStream,
        progress: MemberProgress,
        onSource: ((Entry, Long, ByteArray?) -> Unit)?,
        checkSource: (suspend (Entry) -> Unit)?,
    ) {
        val tar = TarArchiveOutputStream(NonClosing(sink))
        // POSIX (pax) records carry paths longer than the ustar name field.
        tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
        tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
        for (planned in plan) {
            ensureOperationActive()
            checkSource?.invoke(planned.entry)
            val provider = registry.provider(planned.entry.ref)
            val directory = planned.entry.directory
            val record = TarArchiveEntry(if (directory) "${planned.path}/" else planned.path)
            planned.entry.modified?.let { record.setModTime(it) }
            if (directory) {
                tar.putArchiveEntry(record)
                tar.closeArchiveEntry()
                onSource?.invoke(planned.entry, 0, null)
                progress.finished(planned.path, 0)
                continue
            }
            // TAR headers require the content size before the entry is written.
            val size = planned.entry.size?.takeIf { it >= 0 }
            val digest = onSource?.let { MessageDigest.getInstance("SHA-256") }
            val written = provider.openRead(planned.entry.ref).use { input ->
                val buffer = if (size == null) ByteArrayOutputStream() else null
                if (size != null) {
                    record.size = size
                    tar.putArchiveEntry(record)
                }
                val output = buffer ?: tar
                val count = copy(input, if (digest != null) DigestOutputStream(output, digest) else output, planned.path, progress)
                if (buffer != null) {
                    record.size = count
                    tar.putArchiveEntry(record)
                    buffer.writeTo(tar)
                }
                count
            }
            tar.closeArchiveEntry()
            planned.entry.requireWrittenSize(written)
            checkSource?.invoke(planned.entry)
            onSource?.invoke(planned.entry, written, digest?.digest())
            progress.finished(planned.path, written)
        }
        tar.finish()
        tar.flush()
    }

    private suspend fun readTar(
        source: InputStream,
        verify: Boolean,
        onEntry: suspend (String, Boolean, InputStream) -> Unit,
    ) {
        TarArchiveInputStream(source).use { tar ->
            while (true) {
                ensureOperationActive()
                val record = tar.nextEntry ?: return
                if (verify && !record.isFile && !record.isDirectory) {
                    throw StorageException(StorageError.UNSUPPORTED, "Archive contains an unsupported member: ${record.name}")
                }
                val name = record.name.trimEnd('/')
                if (name.isEmpty()) {
                    if (verify) throw StorageException(StorageError.UNSUPPORTED, "Archive contains an unnamed member")
                    continue
                }
                onEntry(name, record.isDirectory, tar)
            }
        }
    }

    // Resolve the need for a local copy before creating even the destination folder.
    private suspend fun withExtractionSource(provider: StorageProvider, item: Entry, format: ArchiveFormat, vaultSource: Boolean,
        onStagedSource: ((Long, ByteArray) -> Unit)?, overwrite: Boolean,
        read: suspend (SeekableByteChannel?) -> ArchiveProgress): ArchiveProgress {
        val ref = item.ref
        if (onStagedSource == null) return when (format) {
            ArchiveFormat.ZIP, ArchiveFormat.SEVEN_Z, ArchiveFormat.RAR -> indexedSource(provider, ref, format, vaultSource).use { read(it) }
            else -> read(null)
        }
        requireArchiveScratchAllowed(vaultSource, "Extract without deleting the vault archive")
        beforeCopy("Luna needs a temporary local copy to verify the extracted archive before deleting the original.")
        ensureOperationActive()
        val folder = stagingDirectory ?: File(System.getProperty("java.io.tmpdir"))
        val path = File(folder, "luna-extract-${UUID.randomUUID()}.verified").toPath()
        return FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
            StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE).use { staged ->
            // A conflict or failed verification can also leave a complete copy in the temporary file.
            val cleanup = if (overwrite) AutoCloseable { overwriteVerifiedStage(staged) } else null
            cleanup.use {
                val channel = NonClosingChannel(staged)
                // Parse exactly the stream whose fingerprint is checked before removal.
                // Reading the provider separately here could fetch another version.
                val digest = MessageDigest.getInstance("SHA-256")
                val bytes = DigestOutputStream(Channels.newOutputStream(channel), digest).use { output ->
                    provider.openRead(ref).use { input -> copy(input, output) }
                }
                item.requireWrittenSize(bytes)
                if (staged.size() != bytes) throw StorageException(StorageError.IO, "Incomplete temporary archive")
                onStagedSource(bytes, digest.digest())
                staged.position(0)
                read(channel)
            }
        }
    }

    private fun overwriteVerifiedStage(stage: FileChannel) {
        val zeros = ByteBuffer.allocate(128 * 1024)
        var remaining = stage.size()
        stage.position(0)
        while (remaining > 0) {
            zeros.clear()
            zeros.limit(minOf(zeros.capacity().toLong(), remaining).toInt())
            val count = stage.write(zeros)
            if (count == 0) throw StorageException(StorageError.IO, "Could not overwrite the temporary archive")
            remaining -= count
        }
        stage.force(true)
    }

    /** The provider's channel, or a temporary local copy that is deleted on close. */
    private suspend fun indexedSource(source: StorageProvider, archive: NodeRef, format: ArchiveFormat, vaultSource: Boolean): SeekableByteChannel {
        source.openChannel(archive)?.let { return it }
        requireArchiveScratchAllowed(vaultSource, "This archive needs seekable vault storage")
        beforeCopy("Luna needs a temporary local copy to extract this archive.")
        ensureOperationActive()
        val staged = File.createTempFile("luna-extract", ".${format.extension}", stagingDirectory)
        try {
            source.openRead(archive).use { input ->
                staged.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        ensureOperationActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
            }
        } catch (failure: Throwable) {
            staged.delete()
            throw failure
        }
        val channel = staged.openArchiveStage()
        return object : SeekableByteChannel by channel {
            override fun close() {
                try { channel.close() } finally { staged.delete() }
            }
        }
    }

    private suspend fun checkZipFolderCollisions(folders: Set<String>, target: StorageProvider, destination: NodeRef) {
        // Check implicit folders in the central directory before the first member can be written.
        if (folders.isEmpty()) return
        target.list(destination, complete = true).collect { batch ->
            val existing = batch.firstOrNull { it.directory && !it.link && it.name in folders }
            if (existing != null) throw ZipFolderCollision(existing.name)
        }
    }

    private suspend fun extractZip(
        channel: SeekableByteChannel,
        password: String,
        verify: Boolean,
        onMember: suspend (String, Boolean, InputStream) -> Unit,
        beforeMembers: suspend (SeekableZip) -> Unit,
    ) {
        val job = currentCoroutineContext().job
        val watched = JobChannel(NonClosingChannel(channel), job)
        try {
            SeekableZip.builder().setSeekableByteChannel(watched).setCharset(ZIP_LEGACY_CHARSET)
                .setIgnoreLocalFileHeader(true).get().use { zip ->
                beforeMembers(zip)
                val entries = zip.entriesInPhysicalOrder
                val end = channel.size()
                while (entries.hasMoreElements()) {
                    ensureOperationActive()
                    val entry = entries.nextElement()
                    val name = zipMemberName(entry)
                    if (verify && entry.isUnixSymlink) {
                        throw StorageException(StorageError.UNSUPPORTED, "Archive contains a symbolic link: $name")
                    }
                    val stream = ChannelSlice(watched, entry.localHeaderOffset, end).buffered(128 * 1024)
                    // Stored members with data descriptors may have no sizes in their local headers.
                    decryptZipMember(stream, entry, null, password).use {
                        onMember(name, entry.isDirectory, it)
                    }
                }
            }
        } catch (failure: Exception) {
            job.ensureActive()
            throw interruption(failure) ?: failure
        }
    }

    /** Reads 7z members in archive order, which keeps solid blocks sequential. */
    private suspend fun extractSevenZ(
        channel: SeekableByteChannel,
        name: String,
        password: String,
        verify: Boolean,
        progress: MemberProgress,
        onMember: suspend (String, Boolean, InputStream) -> Unit,
    ) {
        val passwordGiven = password.isNotEmpty()
        openSevenZ(channel, name, password.takeIf { it.isNotEmpty() }).use { file ->
            progress.index(file.entries.iterator()) { entry ->
                if (entry.isAntiItem || !hasMemberName(entry.name)) return@index null
                if (entry.isDirectory) 0L else entry.size
            }
            while (true) {
                ensureOperationActive()
                val entry = try {
                    file.nextEntry
                } catch (failure: Throwable) {
                    throw sevenZFailure(failure, encrypted = true, passwordGiven = passwordGiven)
                } ?: break
                // 7z stores Unix mode bits in the upper half of its Windows attributes.
                val special = entry.hasWindowsAttributes &&
                    (unsupportedFileMode(entry.windowsAttributes ushr 16) || entry.windowsAttributes and 0x400 != 0)
                if (verify && (entry.isAntiItem || entry.name.isNullOrEmpty() || special)) {
                    throw StorageException(StorageError.UNSUPPORTED, "Archive contains an unsupported member")
                }
                if (entry.isAntiItem) continue
                val memberName = normalizedMemberPath(entry.name ?: continue)
                if (memberName.isEmpty()) {
                    if (verify) throw StorageException(StorageError.UNSUPPORTED, "Archive contains an unnamed member")
                    continue
                }
                val encrypted = entry.contentMethods?.any { it.method == SevenZMethod.AES256SHA256 } == true
                val stream = Mapped(object : InputStream() {
                    override fun read(): Int = file.read()
                    override fun read(b: ByteArray, off: Int, len: Int): Int = file.read(b, off, len)
                }) { sevenZFailure(it, encrypted, passwordGiven) }
                onMember(memberName, entry.isDirectory, stream)
            }
        }
    }

    /** Extracts RAR members in archive order on the calling thread; solid blocks stay sequential. */
    private suspend fun extractRar(
        channel: SeekableByteChannel,
        password: String,
        target: StorageProvider,
        destination: NodeRef,
        verification: ExtractionVerification?,
        names: ExtractionNames,
        progress: MemberProgress,
    ) {
        val passwordGiven = password.isNotEmpty()
        val job = currentCoroutineContext().job
        openRar(channel, channel.size(), password.takeIf { it.isNotEmpty() }).use { rar ->
            progress.index(rar.fileHeaders.iterator()) { header ->
                if (!hasMemberName(header.fileName)) return@index null
                if (header.isDirectory) 0L else header.fullUnpackSize
            }
            for (header in rar.fileHeaders) {
                ensureOperationActive()
                if (verification != null && (header.redirection != null ||
                    (header.hostOS == HostSystem.unix && unsupportedFileMode(header.fileAttr)))) {
                    throw StorageException(StorageError.UNSUPPORTED, "Archive contains an unsupported member")
                }
                val name = normalizedMemberPath(header.fileName.orEmpty())
                if (name.isEmpty()) {
                    if (verification != null) throw StorageException(StorageError.UNSUPPORTED, "Archive contains an unnamed member")
                    continue
                }
                if (!header.isDirectory) progress.writing(name, 0)
                val written = unpackWith(target, destination, name, header.isDirectory, verification, names) { output ->
                    val checked = object : OutputStream() {
                        override fun write(b: Int) { job.ensureActive(); output.write(b) }
                        override fun write(b: ByteArray, off: Int, len: Int) { job.ensureActive(); output.write(b, off, len) }
                        override fun flush() = output.flush()
                    }
                    try {
                        rar.extractFile(header, checked)
                    } catch (failure: Throwable) {
                        job.ensureActive()
                        throw rarFailure(failure, header.isEncrypted, passwordGiven)
                    }
                }
                progress.finished(name, written)
            }
        }
    }

    private suspend fun unpackWith(
        target: StorageProvider,
        destination: NodeRef,
        rawName: String,
        directory: Boolean,
        verification: ExtractionVerification?,
        names: ExtractionNames,
        write: suspend (OutputStream) -> Unit,
    ): Long? {
        val segments = archivePathSegments(rawName)
        if (segments.isEmpty()) {
            if (verification != null) throw StorageException(StorageError.UNSUPPORTED, "Archive contains an unnamed member")
            return null
        }
        var parent = destination
        var path = ""
        for (segment in segments.dropLast(1)) {
            path = if (path.isEmpty()) segment else "$path/$segment"
            parent = folder(target, parent, segment, path, names)
        }
        val name = segments.last()
        val memberPath = segments.joinToString("/")
        if (directory) {
            val ref = folder(target, parent, name, memberPath, names)
            verification?.directories?.add(ref)
            return 0
        }
        validateName(name)
        if (!names.keepBoth && memberPath in names.filePaths) {
            throw StorageException(StorageError.CONFLICT, "Duplicate archive member: $rawName")
        }
        registry.protectVaultBacking(parent)
        val existing = extractionChild(target, parent, name, requireExactName = !names.keepBoth)
        if (!names.keepBoth && existing?.ref == names.archive) {
            throw StorageException(StorageError.CONFLICT, "Extraction would replace the source archive")
        }
        val replace = existing?.takeUnless { names.keepBoth }
        if (replace != null) {
            registry.protectVaultBacking(replace.ref)
            if (replace.directory || replace.name != name || replace.ref in names.files) {
                throw StorageException(StorageError.CONFLICT, "Name collision: $rawName and ${replace.name}")
            }
            val folder = target.stat(parent)
            if ((replace.ref.isVaultEntry || names.archive.isVaultEntry) &&
                (Capability.ATOMIC_REPLACE !in folder.capabilities || Feature.UNGUARDED_REPLACE in target.features)) {
                throw StorageException(StorageError.UNSUPPORTED, "This storage cannot safely replace $name; rename conflicting files")
            }
            requireSafeReplacement(folder, replace, sourceDirectory = false)
        }
        val outputName = if (names.keepBoth && existing != null) extractionName(target, parent, name, directory = false) else name
        val stagedName = if (replace != null) archiveStagingName() else outputName
        if (replace != null) names.onStage?.invoke(stagedName, null)
        ensureOperationActive()
        val created = target.create(parent, stagedName, directory = false)
        var stageState: ExpectedOperationSource? = ExpectedOperationSource(created)
        var commitStarted = false
        try {
            if (replace != null) names.onStage?.invoke(stagedName, created.ref)
            val written = target.openWrite(created.ref).useForWrite { output ->
                if (Feature.VERSIONED !in target.features) stageState = null
                TrackedOutput(output, verification?.verify == true, currentCoroutineContext()).also { write(it) }
            }
            val expected = written.digest?.digest()
            val saved = target.stat(created.ref)
            stageState = ExpectedOperationSource(saved)
            saved.checkSavedLength(target, written.bytes, destructive = expected == null &&
                (replace != null || verification?.deleting == true))
            val result = if (replace == null) saved else {
                if (expected != null) verifyBytes(target, created.ref, expected)
                ensureOperationActive()
                registry.protectVaultBacking(parent)
                registry.protectVaultBacking(replace.ref)
                commitStarted = true
                target.commit(created.ref, parent, outputName, replace, names.onRetained)
            }
            if (replace != null) names.onStage?.invoke(stagedName, null)
            names.files += result.ref
            names.filePaths += memberPath
            // A replacement has already been checked before committing over the old file.
            verification?.files?.add(result to expected.takeIf { replace == null })
            return written.bytes
        } finally {
            if (!commitStarted && replace != null) registry.discardArchiveStage(created, stageState, names.onDiscard)
        }
    }

    // A compressor may finish writing buffered data from close() after its input was cancelled.
    private class TrackedOutput(private val output: OutputStream, verify: Boolean, private val context: CoroutineContext) : OutputStream() {
        val digest = if (verify) MessageDigest.getInstance("SHA-256") else null
        var bytes = 0L
            private set
        override fun write(b: Int) {
            context.checkOperationActive()
            output.write(b)
            digest?.update(b.toByte())
            bytes++
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            context.checkOperationActive()
            output.write(b, off, len)
            digest?.update(b, off, len)
            bytes += len
        }
        override fun flush() { context.checkOperationActive(); output.flush() }
    }

    private suspend fun checkPublished(target: StorageProvider, saved: Entry) {
        val current = target.stat(saved.ref)
        if (current.name != saved.name || !ExpectedOperationSource(saved).matches(current)) {
            throw StorageException(StorageError.CONFLICT, "Archive output changed; source retained")
        }
    }

    private class ExtractionVerification(val verify: Boolean, val deleting: Boolean) {
        val files = mutableListOf<Pair<Entry, ByteArray?>>()
        val directories = mutableSetOf<NodeRef>()
    }

    private class ExtractionNames(val archive: NodeRef, val keepBoth: Boolean,
        val onStage: (suspend (String, NodeRef?) -> Unit)?, val onRetained: RetainedObjects?,
        val onDiscard: ((Entry, ExpectedOperationSource?) -> Unit)?) {
        val folders = mutableMapOf<String, NodeRef>()
        val files = mutableSetOf<NodeRef>()
        val filePaths = mutableSetOf<String>()
    }

    private fun unsupportedFileMode(mode: Int): Boolean = (mode and 0xf000) !in setOf(0, 0x4000, 0x8000)

    private suspend fun verifyBytes(provider: StorageProvider, ref: NodeRef, expected: ByteArray) {
        provider.openRead(ref).use { input -> verifyBytes(input, expected) }
    }

    private suspend fun verifyBytes(input: InputStream, expected: ByteArray) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        while (true) {
            ensureOperationActive()
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        if (!digest.digest().contentEquals(expected)) {
            throw StorageException(StorageError.IO, "Archive verification failed; source retained")
        }
    }

    private suspend fun folder(target: StorageProvider, parent: NodeRef, name: String, path: String, names: ExtractionNames): NodeRef {
        registry.protectVaultBacking(parent)
        names.folders[path]?.let { ref ->
            registry.protectVaultBacking(ref)
            val entry = extractionEntry(target, ref)
            if (!entry.directory) throw StorageException(StorageError.CONFLICT, "Extracted folder changed: $path")
            return ref
        }
        validateName(name)
        val existing = extractionChild(target, parent, name, requireExactName = !names.keepBoth)
        val ref = if (existing != null && !names.keepBoth) {
            if (!existing.directory || existing.name != name) {
                throw StorageException(StorageError.CONFLICT, "Name collision: $path and ${existing.name}")
            }
            registry.protectVaultBacking(existing.ref)
            existing.ref
        } else {
            val outputName = if (existing != null) extractionName(target, parent, name, directory = true) else name
            ensureOperationActive()
            target.create(parent, outputName, directory = true).ref
        }
        names.folders[path] = ref
        return ref
    }

    private suspend fun extractionChild(provider: StorageProvider, parent: NodeRef, name: String, requireExactName: Boolean): Entry? {
        val found = provider.child(parent, name) ?: return null
        // Direct lookups can echo the requested spelling on case-insensitive storage.
        val stored = if (requireExactName) provider.list(parent, complete = true)
            .map { batch -> batch.firstOrNull { it.name == name } }.firstOrNull { it != null }
            ?: throw StorageException(StorageError.CONFLICT, "Name collision: $name") else found
        return extractionEntry(provider, stored.ref)
    }

    private suspend fun extractionEntry(provider: StorageProvider, ref: NodeRef): Entry =
        provider.stat(ref).also {
            if (it.link) throw StorageException(StorageError.UNSUPPORTED,
                "Cannot extract to a symbolic link: ${it.name}")
        }

    private suspend fun extractionName(provider: StorageProvider, parent: NodeRef, name: String, directory: Boolean): String {
        val dot = if (directory) -1 else name.lastIndexOf('.').takeIf { it > 0 } ?: -1
        val stem = if (dot > 0) name.substring(0, dot) else name
        val suffix = if (dot > 0) name.substring(dot) else ""
        var candidate = name
        var number = 1
        while (provider.child(parent, candidate) != null) {
            ensureOperationActive()
            candidate = "$stem (${number++})$suffix"
        }
        return candidate
    }

    private suspend fun copy(input: InputStream, sink: OutputStream, name: String = "", progress: MemberProgress? = null): Long {
        var written = 0L
        val buffer = ByteArray(128 * 1024)
        while (true) {
            ensureOperationActive()
            val read = input.read(buffer)
            ensureOperationActive()
            if (read < 0) break
            if (read == 0) continue
            sink.write(buffer, 0, read)
            written += read
            progress?.writing(name, written)
        }
        return written
    }

    private fun xzOptions(level: Int) = LZMA2Options(level.coerceIn(0, 9))
}

/** Flushes on close without closing the caller-owned stream. */
class NonClosing(private val sink: OutputStream) : OutputStream() {
    override fun write(b: Int) = sink.write(b)
    override fun write(b: ByteArray, off: Int, len: Int) = sink.write(b, off, len)
    override fun flush() = sink.flush()
    override fun close() = sink.flush()
}
