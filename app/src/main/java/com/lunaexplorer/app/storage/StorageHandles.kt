package com.lunaexplorer.app.storage

import com.lunaexplorer.core.AbortableOutput
import com.lunaexplorer.core.OperationControl
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.SeekableByteChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// A dispatcher switch can discard an opened descriptor when the caller cancels before delivery.
internal suspend fun <T : Closeable?> openStorageHandle(open: suspend () -> T): T {
    var pending: Closeable? = null
    try {
        val result = withContext(Dispatchers.IO) { open().also { pending = it } }
        currentCoroutineContext().ensureActive()
        return result
    } catch (failure: Throwable) {
        pending?.let { handle ->
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    if (handle is AbortableOutput) handle.abort() else handle.close()
                } catch (secondary: Throwable) {
                    if (secondary !== failure) failure.addSuppressed(secondary)
                }
            }
        }
        throw failure
    }
}

internal fun SeekableByteChannel.cancellableReadChannel(): SeekableByteChannel {
    val control = OperationControl.current ?: return this
    val channel = this
    val registration = control.onCancelIo(channel::close)
    return object : SeekableByteChannel by channel {
        override fun isOpen() = !control.cancelled && channel.isOpen
        override fun read(dst: ByteBuffer): Int {
            if (!isOpen) throw ClosedChannelException()
            return channel.read(dst)
        }
        override fun position(newPosition: Long): SeekableByteChannel {
            if (!isOpen) throw ClosedChannelException()
            channel.position(newPosition)
            return this
        }
        override fun close() {
            registration.close()
            channel.close()
        }
    }
}
