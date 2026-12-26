package com.lunaexplorer.app.storage.b2

import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.AbortableOutput
import com.lunaexplorer.core.OperationControl
import java.io.File
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

// Each in-flight part keeps its own replayable input until the SDK finishes with it.
internal class B2UploadStream(
    private val staging: File,
    private val partSize: Long,
    private val key: String,
    private val contentType: String,
    privateSource: Boolean,
    /** Resolved when bytes are first sent, not when the stream is opened. */
    private val bucket: () -> B2Bucket,
    private val onPublished: (B2Item) -> Unit,
    private val extraPart: () -> AutoCloseable? = { null },
) : OutputStream(), AbortableOutput {
    private val operation = OperationControl.current
    private var held = File.createTempFile("up-", ".part", staging.apply { mkdirs() })
    private val random = if (privateSource) SecureRandom() else null
    private val spoolKey = random?.let { ByteArray(32).apply(it::nextBytes) }
    private val digest = if (privateSource) MessageDigest.getInstance("SHA-1") else null
    private var iv = ByteArray(16)
    private var out: OutputStream? = partOutput()
    private var heldBytes = 0L
    private var largeFileId: String? = null
    private val parts = ArrayList<CompletableFuture<String>>()
    private val partFailure = AtomicReference<Throwable>()
    // Only this file owns these SDK requests. Failure on either the caller's lane
    // or a background sender must wake its peers before we wait for their spools.
    private val control = OperationControl()
    private val cancellation = operation?.onCancel(control::cancel)
    private var closed = false

    private fun cipher(mode: Int, partIv: ByteArray): Cipher =
        Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(mode, SecretKeySpec(requireNotNull(spoolKey), "AES"), IvParameterSpec(partIv))
        }

    private fun partOutput(): OutputStream {
        if (spoolKey == null) return held.outputStream()
        iv = ByteArray(16).apply(requireNotNull(random)::nextBytes)
        val encrypt = cipher(Cipher.ENCRYPT_MODE, iv)
        return DigestOutputStream(CipherOutputStream(held.outputStream(), encrypt), digest)
    }

    // B2 verifies the SHA-1 of the plaintext. Retries reopen the same ciphertext with this part's IV.
    private fun partSource(): B2UploadSource {
        val file = held
        if (spoolKey == null) return B2UploadSource(heldBytes, null, control) { file.inputStream() }
        val partIv = iv
        val checksum = requireNotNull(digest).digest().joinToString("") { "%02x".format(it) }
        return B2UploadSource(heldBytes, checksum, control) {
            val decrypt = cipher(Cipher.DECRYPT_MODE, partIv)
            CipherInputStream(file.inputStream(), decrypt)
        }
    }

    override fun flush() = guarded { out?.flush() }

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) = guarded {
        if (closed) throw IOException("The upload is already closed")
        var from = off
        var left = len
        while (left > 0) {
            checkSending()
            // A full part is only sent once more bytes arrive, so a stream of exactly one part stays a plain upload.
            if (heldBytes == partSize) sendPart()
            val n = minOf(left.toLong(), partSize - heldBytes).toInt()
            requireNotNull(out).write(b, from, n)
            heldBytes += n; from += n; left -= n
        }
    }

    private fun checkSending() {
        partFailure.get()?.let { throw it }
        if (control.cancelled) throw CancellationException("Upload cancelled")
    }

    @android.annotation.SuppressLint("UsableSpace") // Never evict caches just to upload an optional extra part.
    private fun sendPart() {
        requireNotNull(out).close(); out = null
        val target = bucket()
        val id = largeFileId ?: target.startLarge(key, null, contentType).also { largeFileId = it }
        val number = parts.size + 1
        val file = held
        val source = partSource()
        checkSending()
        val permit = if (staging.usableSpace > 2 * partSize) extraPart() else null
        if (permit == null) {
            parts += CompletableFuture.completedFuture(target.uploadPart(id, number, source))
        } else {
            try {
                parts += CompletableFuture.supplyAsync({
                    try {
                        checkSending()
                        target.uploadPart(id, number, source)
                    } catch (error: Throwable) {
                        if (partFailure.compareAndSet(null, error)) control.cancel()
                        throw error
                    } finally {
                        try { file.delete() } finally { permit.close() }
                    }
                }, senders)
            } catch (error: Throwable) {
                permit.close()
                throw error
            }
            held = File.createTempFile("up-", ".part", staging)
        }
        out = partOutput()
        heldBytes = 0
    }

    override fun close() {
        if (closed) return
        try {
            guarded {
                out?.close(); out = null
                checkSending()
                val target = bucket()
                val id = largeFileId
                val published = if (id == null) target.upload(key, partSource(), null, contentType) else {
                    val last = target.uploadPart(id, parts.size + 1, partSource())
                    val ordered = parts.map { it.join() } + last
                    checkSending()
                    target.finishLarge(id, ordered)
                }
                largeFileId = null
                onPublished(published)
            }
        } finally {
            abort()
        }
    }

    override fun abort() {
        if (closed) return
        closed = true
        cancellation?.close()
        control.cancel()
        runCatching { out?.close() }
        out = null
        // Never discard a vault spool key or cancel the remote file while a sender is using it.
        parts.forEach { runCatching { it.join() } }
        spoolKey?.fill(0)
        held.delete()
        largeFileId?.let { id -> runCatching { bucket().cancelLarge(id) } }
        largeFileId = null
    }

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (error: Throwable) {
            val cause = if (error is CompletionException) error.cause ?: error else error
            val failure = if (cause is CancellationException && operation?.cancelled != true)
                partFailure.get() ?: cause else cause
            abort()
            throw when (failure) {
                is B2Failure -> StorageException(failure.reason, failure.message ?: "The upload failed", failure)
                is CancellationException, is IOException -> failure
                is Exception -> IOException(failure.message ?: "The upload failed", failure)
                else -> failure
            }
        }
    }

    private companion object {
        val senders = Executors.newFixedThreadPool(4) { task ->
            Thread(task, "B2 upload").apply { isDaemon = true }
        }
    }
}
