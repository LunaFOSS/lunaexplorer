package com.lunaexplorer.app.storage

import android.content.Context
import android.os.Handler
import android.os.ParcelFileDescriptor
import com.lunaexplorer.app.AppGraph
import com.lunaexplorer.app.debug.DebugLog
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.ConflictPolicy
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.ExpectedOperationSource
import com.lunaexplorer.core.ExpectedReplacement
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.isVaultEntry
import com.lunaexplorer.core.protectVaultBacking
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.channels.Channels
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object RemoteDocumentWrites {
    private val saves = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Recoverable replacement moves the previous file aside without opening it for writing.
    fun canWrite(entry: Entry): Boolean = !entry.ref.isVaultEntry && !entry.directory && !entry.link &&
        Capability.READ in entry.capabilities && (Capability.WRITE in entry.capabilities ||
        Capability.RENAME in entry.capabilities && Capability.DELETE in entry.capabilities)

    suspend fun approve(graph: AppGraph, provider: StorageProvider, batch: TemporaryCopyBatch) {
        val upload = (provider as? UploadCopies)?.uploadCopyPurpose
        val purpose = if (upload == null) QUEUED_COPY else "$QUEUED_COPY $upload"
        withContext(batch) { graph.temporaryCopies.requireCopy(purpose) }
        if (batch.answers[purpose] == true) {
            batch.answers[QUEUED_COPY] = true
            if (upload != null) batch.answers[upload] = true
        }
    }

    suspend fun open(context: Context, graph: AppGraph, entry: Entry, mode: String, documentRootId: String,
        handler: Handler, batch: TemporaryCopyBatch = TemporaryCopyBatch(), checkWritable: suspend () -> Unit): ParcelFileDescriptor {
        if (!canWrite(entry) || mode !in setOf("w", "wt", "wa", "rw", "rwt")) {
            throw FileNotFoundException("The document cannot be written")
        }
        // Save-as clients use "w" for replacement. Android's default for "w" varies by version.
        val access = ParcelFileDescriptor.parseMode(if (mode == "w") "wt" else mode)
        val handedOff = AtomicBoolean()
        var descriptor: ParcelFileDescriptor? = null
        var scratch: RandomAccessFile? = null
        try {
            val result = withContext(Dispatchers.IO) {
                checkWritable()
                val provider = graph.providers.provider(entry.ref)
                val parent = provider.replacementFolder(entry) ?: throw FileNotFoundException("Cannot replace this document safely")
                approve(graph, provider, batch)
                checkWritable()
                graph.providers.protectVaultBacking(entry.ref)
                val path = File.createTempFile("document-", ".tmp", context.cacheDir)
                val local: RandomAccessFile
                lateinit var request: OperationRequest
                val output = try {
                    local = RandomAccessFile(path, "rw").also { scratch = it }
                    if (mode == "wa") entry.size?.let(local::setLength)
                    ParcelFileDescriptor.open(path, access, handler) { error ->
                        if (handedOff.compareAndSet(true, false)) saves.launch(batch) {
                            save(graph, entry, request, local, error, checkWritable)
                        }
                    }.also { descriptor = it }
                } finally {
                    // The two file handles outlive the name. A process death leaves no editable copy behind.
                    Files.delete(path.toPath())
                }
                val keep = access and ParcelFileDescriptor.MODE_TRUNCATE == 0
                val (bytes, hash) = provider.openRead(entry.ref).use { input ->
                    input.copyAndHash(if (keep) Channels.newOutputStream(local.channel) else null)
                }
                val original = ExpectedReplacement(entry.ref, entry.modified, entry.version, bytes, requireNotNull(hash))
                val after = provider.stat(entry.ref)
                if (!original.matches(entry) || !original.matches(after) || after.name != entry.name || !canWrite(after)) {
                    throw FileNotFoundException("The document changed while it was opening")
                }
                val edit = OperationRequest(type = OperationType.COPY, destination = parent.ref, name = entry.name,
                    conflictPolicy = ConflictPolicy.REPLACE, expectedReplacement = original, documentRootId = documentRootId)
                request = if (provider is UploadCopies && batch.answers[provider.uploadCopyPurpose] == true)
                    edit.copy(documentUploadApprovalId = edit.id) else edit
                checkWritable()
                output
            }
            handedOff.set(true)
            return result
        } finally {
            // Cancellation can win while withContext is returning the prepared descriptor.
            if (!handedOff.get()) {
                try { descriptor?.close() } finally { scratch?.close() }
            }
        }
    }

    private suspend fun save(graph: AppGraph, entry: Entry, request: OperationRequest, local: RandomAccessFile,
        closeError: IOException?, checkWritable: suspend () -> Unit) {
        val title = "Save ${entry.name}"
        var failure = "The editing app did not finish writing the document"
        try {
            local.use {
                if (closeError != null) throw closeError
                failure = "The document is no longer shared for writing"
                checkWritable()
                failure = "Could not prepare the document for upload"
                local.channel.force(false)
                val length = local.length()
                local.seek(0)
                val verify = graph.queue.verifyByDefault()
                val original = requireNotNull(request.expectedReplacement)
                var sourceDigest: String? = null
                var changed = false
                graph.incoming.withGeneratedFile(entry.name, entry.mimeType, graph.database::pendingSources, enqueue = { source ->
                    if (changed) {
                        failure = "The document is no longer shared for writing"
                        checkWritable()
                        failure = "Could not queue the document for upload"
                        val expected = ExpectedOperationSource(graph.incoming.stat(source)).copy(sha256 = sourceDigest)
                        check(expected.size == length)
                        graph.queue.enqueue(request.copy(sources = listOf(source), expectedSources = listOf(expected),
                            verify = verify), title)
                    }
                }) { output ->
                    // A size change already proves the editor changed the file. Same-size edits need a digest.
                    val (bytes, hash) = Channels.newInputStream(local.channel).copyAndHash(output, verify || length == original.bytes)
                    check(bytes == length && local.length() == length)
                    changed = bytes != original.bytes || hash != original.sha256
                    if (verify) sourceDigest = requireNotNull(hash)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            try {
                graph.database.recordDocumentFailure(request, title, failure)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                DebugLog.w("Documents") { "Could not record a failed document save" }
            }
        }
    }

    private suspend fun InputStream.copyAndHash(output: OutputStream?, hash: Boolean = true): Pair<Long, String?> {
        val digest = if (hash) MessageDigest.getInstance("SHA-256") else null
        val buffer = ByteArray(128 * 1024)
        var bytes = 0L
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = read(buffer)
                if (count < 0) break
                if (count == 0) throw IOException("The document stopped returning bytes")
                digest?.update(buffer, 0, count)
                output?.write(buffer, 0, count)
                bytes += count
            }
        } finally {
            buffer.fill(0)
        }
        return bytes to digest?.digest()?.toHexString()
    }
}
