package com.lunaexplorer.app.storage

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import android.webkit.MimeTypeMap
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.ExpectedOperationSource
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.RetainedObjects
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.StorageConcurrency
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLConnection
import java.security.MessageDigest
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID
import kotlin.coroutines.resume

// Sender grants can be pipes. Bound concurrent readers, preserve selection order and join
// all readers before the caller can release grants or discard incomplete inputs.
internal suspend fun <T> mapInputs(size: Int, parallelism: Int, block: suspend (Int) -> T): List<T> = coroutineScope {
    val results = ArrayList<T>(size)
    val width = parallelism.coerceIn(1, 4)
    for (start in 0 until size step width) {
        ensureActive()
        val end = minOf(start + width, size)
        if (end == start + 1) results.add(block(start))
        else results.addAll((start until end).map { async(Dispatchers.IO) { block(it) } }.awaitAll())
    }
    results
}

// Incoming URI grants last only as long as the task, so their references must not be persisted.
class IncomingStorageProvider(context: Context) : StorageProvider, ContentAddressable {
    override val id = "incoming"
    override fun concurrency(ref: NodeRef) = queuedFile(ref)?.let {
        localConcurrency(it.absolutePath, direct = true, writable = false)
    }
    override fun schedulingLocation(ref: NodeRef, location: StorageConcurrency) = queuedFile(ref)?.let {
        localConcurrency(it.canonicalPath, direct = true, writable = false)
    }
    override val features = setOf(Feature.RANGE_READ)
    private val resolver = context.applicationContext.contentResolver
    private val application = context.applicationContext
    private val streamAuthority = "${application.packageName}.stream"
    private val ownAuthorities by lazy {
        application.packageManager.getPackageInfo(application.packageName, PackageManager.GET_PROVIDERS or PackageManager.MATCH_DISABLED_COMPONENTS)
            .providers.orEmpty().flatMap { it.authority.orEmpty().split(';') }.toSet()
    }
    private val queued = File(application.noBackupFilesDir, "incoming-saves")
    private val copyLock = Mutex()
    private val preparing = mutableSetOf<File>()

    /** MIME type declared by the delivering intent, by URI, for senders whose provider reports none. */
    private val declaredTypes = ConcurrentHashMap<String, String>()

    fun referenceTo(uri: Uri, declaredType: String? = null): NodeRef {
        checkExternal(uri)
        val key = uri.toString()
        val declared = declaredType?.takeIf { specific(it) }
        if (declared == null) declaredTypes.remove(key) else declaredTypes[key] = declared
        return NodeRef(id, key)
    }

    private fun uriOf(ref: NodeRef): Uri {
        if (ref.provider != id) fail(StorageError.NOT_FOUND, "Not a file handed over by another app")
        return Uri.parse(ref.key).also(::checkExternal)
    }

    private fun checkExternal(uri: Uri) {
        when (uri.scheme) {
            ContentResolver.SCHEME_FILE -> {
                allowedFile(uri)
            }
            ContentResolver.SCHEME_CONTENT -> {
                val authority = uri.authority?.substringAfterLast('@')
                if (authority == streamAuthority && uri.pathSegments.size == 1)
                    fail(StorageError.UNSUPPORTED, "Open this file from its vault")
                if (authority in ownAuthorities) {
                    fail(StorageError.PERMISSION, "Open this file from inside Luna")
                }
            }
            else -> fail(StorageError.UNSUPPORTED, "Unsupported file link")
        }
    }

    private fun allowedFile(uri: Uri): File {
        val supplied = File(uri.path ?: fail(StorageError.NOT_FOUND, "This file has no path"))
        if (!supplied.isAbsolute) fail(StorageError.NOT_FOUND, "This file has no path")
        val file = supplied.canonicalFile
        val roots = listOf(application.dataDir, application.createDeviceProtectedStorageContext().dataDir,
            File("/proc"), File("/data/misc"), File("/sys"), File("/dev")) + application.getExternalFilesDirs(null).mapNotNull { it?.parentFile }
        if (roots.any { supplied.toPath().normalize().startsWith(it.toPath()) || file.toPath().startsWith(it.canonicalFile.toPath()) }) {
            fail(StorageError.PERMISSION, "Open this file from inside Luna")
        }
        return file
    }

    private fun fileStream(uri: Uri): ParcelFileDescriptor.AutoCloseInputStream {
        val file = allowedFile(uri)
        if (!file.isFile) fail(StorageError.NOT_FOUND, "This file is no longer there")
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            // Recheck the opened file's identity in case a path component changed during open.
            val opened = Os.fstat(descriptor.fileDescriptor)
            val named = Os.lstat(allowedFile(uri).path)
            if (OsConstants.S_ISLNK(named.st_mode) || opened.st_dev != named.st_dev || opened.st_ino != named.st_ino)
                fail(StorageError.PERMISSION, "The shared file changed")
            return ParcelFileDescriptor.AutoCloseInputStream(descriptor)
        } catch (failure: Throwable) {
            descriptor.close()
            throw failure
        }
    }

    /** Null for file: URIs; those are shared through Luna's stream provider instead. */
    override fun contentUri(ref: NodeRef): Uri? =
        if (queuedFile(ref) != null) null else uriOf(ref).takeIf { it.scheme == ContentResolver.SCHEME_CONTENT }

    override suspend fun stat(ref: NodeRef): Entry = metadata(ref, checkReadable = true)

    internal suspend fun metadata(ref: NodeRef, checkReadable: Boolean): Entry = withContext(Dispatchers.IO) {
        queuedFile(ref)?.let { file ->
            if (!file.isFile) fail(StorageError.NOT_FOUND, "The saved input is unavailable")
            val details = ref.key.substringAfter('/')
            val suppliedName = details.substringAfter('#', "").takeIf { it.isNotEmpty() }?.let(Uri::decode)
            val name = when {
                ref.key.startsWith(SUBTITLE) -> "Subtitles"
                ref.key.startsWith(IMAGE) -> suppliedName ?: "Edited image"
                ref.key.startsWith(PDF) -> "Edited PDF"
                ref.key.startsWith(PACKAGE) -> "App package"
                ref.key.startsWith(CHECKSUM_MANIFEST) -> "Checksum manifest"
                else -> suppliedName ?: "Shared file"
            }
            return@withContext entry(ref, name, file.length(), file.lastModified(), details.substringBefore('#'))
        }
        val uri = uriOf(ref)
        if (uri.scheme == ContentResolver.SCHEME_FILE) fileEntry(ref, uri) else contentEntry(ref, uri, checkReadable)
    }

    private fun queuedFile(ref: NodeRef): File? {
        if (ref.provider != id || !(ref.key.startsWith(SAVED) || ref.key.startsWith(SUBTITLE) || ref.key.startsWith(IMAGE) ||
                ref.key.startsWith(PDF) || ref.key.startsWith(PACKAGE) || ref.key.startsWith(CHECKSUM_MANIFEST))) return null
        val token = ref.key.substringAfter(':').substringBefore('/')
        if (!validToken(token)) fail(StorageError.NOT_FOUND, "The saved input is unavailable")
        return File(queued, "$FILE_PREFIX$token")
    }

    private fun validToken(token: String): Boolean = runCatching { UUID.fromString(token).toString() }.getOrNull() == token

    // A sender's grant can expire while the copy is queued or waiting for a conflict decision.
    internal suspend fun withQueuedCopies(entries: List<Entry>, pending: suspend () -> Set<NodeRef>,
        verify: Boolean = false, parallelism: Int = 1, enqueue: suspend (List<ExpectedOperationSource>) -> Unit) {
        require(entries.isNotEmpty() && entries.all { !it.directory && it.ref.provider == id && queuedFile(it.ref) == null })
        val types = MimeTypeMap.getSingleton()
        val inputs = entries.map { entry ->
            val extension = types.getExtensionFromMimeType(entry.mimeType.substringBefore(';').lowercase())
            val mime = extension?.let(types::getMimeTypeFromExtension) ?: "application/octet-stream"
            QueuedInput(SAVED, mime, entry.name)
        }
        val readers = if (entries.distinctBy { it.ref }.size == entries.size) parallelism else 1
        withStagedInputs(inputs, pending, enqueue, readers) { index, file ->
            val entry = entries[index]
            prepareInput(entry.size, verify, { openRead(entry.ref) }, file::outputStream, file::length)
        }
    }

    internal suspend fun withQueuedSubtitle(text: String, pending: suspend () -> Set<NodeRef>, verify: Boolean,
        enqueue: suspend (ExpectedOperationSource) -> Unit) =
        withContext(Dispatchers.IO) {
            val bytes = text.encodeToByteArray()
            withStagedInputs(listOf(QueuedInput(SUBTITLE, "text/plain")), pending, { enqueue(it.single()) }) { _, file ->
                prepareInput(bytes.size.toLong(), verify, { bytes.inputStream() }, file::outputStream, file::length)
            }
        }

    internal suspend fun withGeneratedImage(mime: String, pending: suspend () -> Set<NodeRef>, enqueue: suspend (NodeRef) -> Unit,
        encode: suspend (OutputStream) -> Unit) = withInputFile(IMAGE, mime, pending, enqueue) { file ->
        file.outputStream().buffered().use { encode(it) }
        check(file.length() > 0) { "This image could not be encoded" }
    }

    internal suspend fun withGeneratedImages(images: List<Pair<String, String>>, pending: suspend () -> Set<NodeRef>,
        enqueue: suspend (List<NodeRef>) -> Unit, parallelism: Int = 1, encode: suspend (Int, OutputStream) -> Unit) {
        withInputFiles(images.map { (name, mime) -> QueuedInput(IMAGE, mime, name) }, pending, enqueue, parallelism) { index, file ->
            file.outputStream().buffered().use { encode(index, it) }
            check(file.length() > 0) { "This image could not be encoded" }
        }
    }

    internal suspend fun withGeneratedFile(name: String, mime: String, pending: suspend () -> Set<NodeRef>,
        enqueue: suspend (NodeRef) -> Unit, write: suspend (OutputStream) -> Unit) {
        withInputFiles(listOf(QueuedInput(SAVED, mime, name)), pending, { enqueue(it.single()) }) { _, file ->
            file.outputStream().buffered().use { write(it) }
        }
    }

    internal suspend fun withGeneratedFileChannel(name: String, mime: String, pending: suspend () -> Set<NodeRef>,
        enqueue: suspend (NodeRef) -> Unit, write: suspend (SeekableByteChannel) -> Unit) {
        withInputFiles(listOf(QueuedInput(SAVED, mime, name)), pending, { enqueue(it.single()) }) { _, file ->
            Files.newByteChannel(file.toPath(), StandardOpenOption.WRITE).use { write(it) }
        }
    }

    internal suspend fun withGeneratedPdf(pending: suspend () -> Set<NodeRef>, enqueue: suspend (NodeRef) -> Unit,
        encode: suspend (ParcelFileDescriptor) -> Unit) = withInputFile(PDF, EDIT_PDF_MIME, pending, enqueue) { file ->
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).use { encode(it) }
        check(file.length() > 0) { "The PDF could not be written" }
    }

    internal suspend fun withGeneratedPackage(mime: String, pending: suspend () -> Set<NodeRef>, enqueue: suspend (NodeRef) -> Unit,
        write: (OutputStream) -> Unit) = withInputFile(PACKAGE, mime, pending, enqueue) { file ->
        file.outputStream().buffered().use(write)
        check(file.length() > 0) { "The app package could not be written" }
    }

    internal suspend fun withGeneratedChecksumManifest(pending: suspend () -> Set<NodeRef>, enqueue: suspend (NodeRef) -> Unit,
        write: suspend (OutputStream) -> Unit) = withInputFile(CHECKSUM_MANIFEST, "text/plain", pending, enqueue) { file ->
        file.outputStream().buffered().use { write(it) }
    }

    // Compare the sender's digest during the final copy, without rereading the temporary file here.
    private suspend fun withStagedInputs(inputs: List<QueuedInput>, pending: suspend () -> Set<NodeRef>,
        enqueue: suspend (List<ExpectedOperationSource>) -> Unit, parallelism: Int = 1,
        prepare: suspend (Int, File) -> String?) {
        val digests = arrayOfNulls<String>(inputs.size)
        withInputFiles(inputs, pending, { refs ->
            enqueue(refs.mapIndexed { index, ref -> ExpectedOperationSource(stat(ref)).copy(sha256 = digests[index]) })
        }, parallelism) { index, file -> digests[index] = prepare(index, file) }
    }

    internal suspend fun prepareInput(size: Long?, verify: Boolean, open: suspend () -> InputStream,
        write: () -> OutputStream, length: () -> Long): String? {
        val digest = if (verify) MessageDigest.getInstance("SHA-256") else null
        val count = open().use { input ->
            write().use { output -> input.copyInput(digest, output) }
        }
        check((size == null || size == count) && length() == count) { "The shared file changed size" }
        return digest?.digest()?.toHexString()
    }

    private data class QueuedInput(val prefix: String, val mime: String, val name: String? = null)

    private suspend fun withInputFile(prefix: String, mime: String, pending: suspend () -> Set<NodeRef>,
        enqueue: suspend (NodeRef) -> Unit, prepare: suspend (File) -> Unit) =
        withInputFiles(listOf(QueuedInput(prefix, mime)), pending, { enqueue(it.single()) }) { _, file -> prepare(file) }

    private suspend fun withInputFiles(inputs: List<QueuedInput>, pending: suspend () -> Set<NodeRef>,
        enqueue: suspend (List<NodeRef>) -> Unit, parallelism: Int = 1,
        prepare: suspend (Int, File) -> Unit) = withContext(Dispatchers.IO) {
        val files = mutableSetOf<File>()
        try {
            val refs = mapInputs(inputs.size, parallelism) { index ->
                val input = inputs[index]
                val token = UUID.randomUUID().toString()
                val file = File(queued, "$FILE_PREFIX$token")
                copyLock.withLock {
                    check(queued.isDirectory || queued.mkdirs()) { "Could not prepare the shared file" }
                    check(file.createNewFile()) { "Could not prepare the shared file" }
                    files += file
                    preparing += file
                }
                prepare(index, file)
                val name = input.name?.let { "#${Uri.encode(it)}" }.orEmpty()
                NodeRef(id, "${input.prefix}$token/${input.mime}$name")
            }
            currentCoroutineContext().ensureActive()
            enqueue(refs)
        } finally {
            withContext(NonCancellable) {
                copyLock.withLock { preparing.removeAll(files) }
                discardFinishedCopies(pending)
            }
        }
    }

    private suspend fun InputStream.copyInput(digest: MessageDigest?, output: OutputStream): Long = suspendCancellableCoroutine { continuation ->
        // Closing a pipe wakes a read blocked on a sender that has stopped writing.
        continuation.invokeOnCancellation { runCatching { close() } }
        val buffer = ByteArray(128 * 1024)
        try {
            var copied = 0L
            while (continuation.isActive) {
                val count = read(buffer)
                if (count < 0) break
                digest?.update(buffer, 0, count)
                output.write(buffer, 0, count)
                copied += count
            }
            continuation.resume(copied)
        } catch (error: Exception) { continuation.resumeWith(Result.failure(error)) }
        finally { buffer.fill(0) }
    }

    internal suspend fun discardFinishedCopies(pending: suspend () -> Set<NodeRef>) = withContext(Dispatchers.IO) {
        copyLock.withLock {
            val candidates = queued.listFiles().orEmpty().filter {
                it !in preparing && it.name.startsWith(FILE_PREFIX) && validToken(it.name.removePrefix(FILE_PREFIX))
            }
            if (candidates.isNotEmpty()) {
                val retained = pending().mapNotNull(::queuedFile).toSet()
                candidates.filterNot { it in retained }.forEach { it.delete() }
            }
        }
    }

    internal fun ownsDirectory(path: String): Boolean = File(path).canonicalFile.toPath().startsWith(queued.canonicalFile.toPath())

    private fun fileEntry(ref: NodeRef, uri: Uri): Entry {
        val file = File(uri.path ?: fail(StorageError.NOT_FOUND, "This file has no path"))
        if (!file.isFile) fail(StorageError.NOT_FOUND, "This file is no longer there")
        if (!file.canRead()) fail(StorageError.PERMISSION, "Android does not let Luna read this file")
        return entry(ref, file.name, file.length(), file.lastModified(), mimeFor(file.name, null))
    }

    private fun contentEntry(ref: NodeRef, uri: Uri, checkReadable: Boolean): Entry {
        var name: String? = null
        var size: Long? = null
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameColumn >= 0 && !cursor.isNull(nameColumn)) name = cursor.getString(nameColumn)
                    val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn).takeIf { it >= 0 }
                }
            }
        }
        // Open once now so a refused grant fails here, before a viewer is chosen.
        if (checkReadable) access { resolver.openInputStream(uri)?.close() ?: fail(StorageError.DISCONNECTED, NOT_OPENED) }
        val displayName = name?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "Shared file"
        val reported = runCatching { resolver.getType(uri) }.getOrNull()?.takeIf { specific(it) }
        return entry(ref, displayName, size, null, reported ?: mimeFor(displayName, declaredTypes[ref.key]))
    }

    private fun entry(ref: NodeRef, name: String, size: Long?, modified: Long?, mimeType: String) = Entry(
        ref, name, directory = false, size = size, modified = modified, mimeType = mimeType,
        capabilities = setOf(Capability.READ), hidden = false,
    )

    private fun mimeFor(name: String, declared: String?): String {
        if (declared != null) return declared
        val extension = name.substringAfterLast('.', "").lowercase()
        return URLConnection.guessContentTypeFromName(name)
            ?: extension.takeIf { it.isNotEmpty() }?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }
            ?: "application/octet-stream"
    }

    private fun specific(type: String): Boolean =
        type.contains('/') && !type.endsWith("/*") && type != "application/octet-stream"

    override fun list(parent: NodeRef, complete: Boolean): Flow<List<Entry>> = flow {
        fail(StorageError.UNSUPPORTED, "A file handed over by another app has nothing to list")
    }

    @SuppressLint("Recycle") // The caller closes the stream.
    override suspend fun openRead(ref: NodeRef): InputStream = openStorageHandle {
        queuedFile(ref)?.let { return@openStorageHandle access { it.inputStream() } }
        val uri = uriOf(ref)
        if (uri.scheme == ContentResolver.SCHEME_FILE) return@openStorageHandle access { fileStream(uri) }
        access { resolver.openInputStream(uri) } ?: fail(StorageError.DISCONNECTED, NOT_OPENED)
    }

    /** Null when the descriptor is not seekable, e.g. a sender that streams through a pipe. */
    override suspend fun openChannel(ref: NodeRef): SeekableByteChannel? = openStorageHandle {
        queuedFile(ref)?.let { return@openStorageHandle access { it.inputStream().channel } }
        val uri = uriOf(ref)
        if (uri.scheme == ContentResolver.SCHEME_FILE) return@openStorageHandle access { fileStream(uri).channel }
        val descriptor = try {
            resolver.openFileDescriptor(uri, "r")
        } catch (_: FileNotFoundException) {
            null
        } catch (denied: SecurityException) {
            fail(StorageError.PERMISSION, NO_GRANT, denied)
        } ?: return@openStorageHandle null
        val channel = ParcelFileDescriptor.AutoCloseInputStream(descriptor).channel
        if (runCatching { channel.position() }.isSuccess) channel.cancellableReadChannel() else { runCatching { channel.close() }; null }
    }

    override suspend fun isDescendant(candidate: NodeRef, ancestor: NodeRef): Boolean = false

    override suspend fun create(parent: NodeRef, name: String, directory: Boolean, mimeType: String): Entry = readOnly()
    override suspend fun rename(ref: NodeRef, name: String): Entry = readOnly()
    override suspend fun delete(ref: NodeRef) { readOnly() }
    override suspend fun openWrite(ref: NodeRef): OutputStream = readOnly()
    override suspend fun commit(staged: NodeRef, parent: NodeRef, name: String, replace: Entry?, onRetained: RetainedObjects?): Entry =
        readOnly()

    private fun readOnly(): Nothing = fail(StorageError.UNSUPPORTED, "Files handed over by other apps are read-only")

    private inline fun <T> access(block: () -> T): T = try {
        block()
    } catch (denied: SecurityException) {
        fail(StorageError.PERMISSION, NO_GRANT, denied)
    } catch (missing: FileNotFoundException) {
        fail(StorageError.NOT_FOUND, "This file is no longer there", missing)
    }

    private fun fail(reason: StorageError, message: String, cause: Throwable? = null): Nothing =
        throw StorageException(reason, message, cause)

    private companion object {
        const val SAVED = "saved:"
        const val SUBTITLE = "subtitle:"
        const val IMAGE = "image:"
        const val CHECKSUM_MANIFEST = "sha256:"
        const val PDF = "pdf:"
        const val PACKAGE = "package:"
        const val FILE_PREFIX = "luna-input-"
        const val NO_GRANT = "Luna was not given access to this file"
        const val NOT_OPENED = "The app that shared this file could not open it"
    }
}
