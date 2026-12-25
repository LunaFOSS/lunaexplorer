package com.lunaexplorer.app.storage.lunacrypt

import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class LunaCryptWriteBuffer(directory: File) : AutoCloseable {
    private val key = ByteArray(32).apply(random::nextBytes)
    private var plaintext = EMPTY
    private var ciphertext = EMPTY
    private val channel = try { scratch(directory) } catch (failure: Exception) { key.fill(0); throw failure }
    private var used = 0
    private var records = 0L
    var size = 0L
        private set

    private fun acquireBuffers() {
        if (plaintext.isEmpty()) {
            plaintext = ByteArray(BLOCK_BYTES)
            ciphertext = ByteArray(BLOCK_BYTES + TAG_BYTES)
        }
    }

    private fun releaseBuffers() {
        plaintext.fill(0)
        ciphertext.fill(0)
        plaintext = EMPTY
        ciphertext = EMPTY
    }

    fun write(bytes: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
        if (length > 0) acquireBuffers()
        val end = offset + length
        var at = offset
        while (at < end) {
            val count = minOf(end - at, BLOCK_BYTES - used)
            if (size > Long.MAX_VALUE - count) throw IOException("Vault file is too large")
            bytes.copyInto(plaintext, used, at, at + count)
            used += count
            size += count
            at += count
            if (used == BLOCK_BYTES) saveRecord()
        }
    }

    private fun saveRecord() {
        val count = cipher(Cipher.ENCRYPT_MODE, records++).doFinal(plaintext, 0, used, ciphertext)
        plaintext.fill(0)
        used = 0
        val bytes = ByteBuffer.wrap(ciphertext, 0, count)
        while (bytes.hasRemaining()) {
            if (channel.write(bytes) <= 0) throw IOException("Cannot write vault staging data")
        }
    }

    // Queued inputs can sit idle for a long time before the first read.
    fun finishWriting() {
        if (used > 0) saveRecord()
        releaseBuffers()
    }

    fun input(checkActive: () -> Unit): InputStream {
        if (used > 0) saveRecord()
        channel.position(0)
        return object : InputStream() {
            private var closed = false
            private var remaining = size
            private var record = 0L
            private var at = 0
            private var available = 0
            private val one = ByteArray(1)

            override fun read(): Int = try {
                if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xff
            } finally { one.fill(0) }

            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
                if (closed) throw IOException("Vault staging reader is closed")
                checkActive()
                if (length == 0) return 0
                if (remaining == 0L) return -1
                if (at == available) {
                    acquireBuffers()
                    val count = minOf(remaining, BLOCK_BYTES.toLong()).toInt()
                    val encoded = ByteBuffer.wrap(ciphertext, 0, count + TAG_BYTES)
                    while (encoded.hasRemaining()) {
                        if (channel.read(encoded) <= 0) throw EOFException("Cannot read vault staging data")
                    }
                    try {
                        available = cipher(Cipher.DECRYPT_MODE, record++).doFinal(ciphertext, 0, encoded.limit(), plaintext)
                    } catch (failure: java.security.GeneralSecurityException) {
                        throw IOException("Cannot authenticate vault staging data", failure)
                    }
                    at = 0
                }
                val count = minOf(length, available - at)
                plaintext.copyInto(bytes, offset, at, at + count)
                plaintext.fill(0, at, at + count)
                at += count
                remaining -= count
                return count
            }

            override fun close() {
                if (closed) return
                closed = true
                releaseBuffers()
            }
        }
    }

    private fun cipher(mode: Int, record: Long): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        val nonce = ByteBuffer.allocate(12).putLong(4, record).array()
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
    }

    override fun close() {
        key.fill(0)
        releaseBuffers()
        channel.close()
    }

    private companion object {
        val EMPTY = ByteArray(0)
        const val BLOCK_BYTES = 64 * 1024
        const val TAG_BYTES = 16
        val random = SecureRandom()

        fun scratch(directory: File): FileChannel {
            val folder = Files.createDirectories(directory.toPath())
            val path = folder.resolve("vault-${UUID.randomUUID()}.part")
            val channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
                StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE)
            try {
                Files.deleteIfExists(path)
                return channel
            } catch (failure: Exception) {
                try { channel.close() } catch (closing: Exception) { failure.addSuppressed(closing) }
                throw failure
            }
        }
    }
}
