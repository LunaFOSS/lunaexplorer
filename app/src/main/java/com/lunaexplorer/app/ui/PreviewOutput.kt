package com.lunaexplorer.app.ui

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream

internal class PreviewOutput(private val limit: Int, private val create: (() -> File)?) : ByteArrayOutputStream() {
    private var sink: OutputStream? = null
    private var retained = false
    private var finished = false
    var file: File? = null
        private set
    var failure: Exception? = null
        private set

    override fun write(value: Int) {
        val output = destination(1)
        if (output == null) super.write(value) else output.write(value)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        val output = destination(length)
        if (output == null) super.write(bytes, offset, length) else output.write(bytes, offset, length)
    }

    private fun destination(length: Int): OutputStream? {
        check(!finished)
        failure?.let { throw it }
        sink?.let { return it }
        if (length <= limit - count) return null
        try {
            val path = create?.invoke() ?: throw IOException("This image is too large to preview in memory")
            file = path
            val output = path.outputStream().buffered()
            sink = output
            writeTo(output)
            clearMemory()
            return output
        } catch (error: Exception) {
            // Bitmap.compress can replace a permission failure with its own error.
            failure = error
            throw error
        }
    }

    private fun clearMemory() {
        buf.fill(0)
        buf = ByteArray(0)
        reset()
    }

    fun finish() {
        failure?.let { throw it }
        finished = true
        sink?.close()
    }

    fun retainFile() {
        check(finished && file != null)
        retained = true
    }

    override fun close() {
        try {
            if (!finished) sink?.close()
        } finally {
            finished = true
            clearMemory()
            if (!retained) file?.delete()
        }
    }
}
