package com.lunaexplorer.app.storage

import com.lunaexplorer.core.BudgetedReads
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.ExpectedOperationSource
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.ReadBudget
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.isVaultEntry
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// Forward-only converters must consume a complete, stable source before the output can be queued.
internal suspend fun StorageProvider.withConversionStream(ref: NodeRef, limit: Long,
    remote: Boolean = Feature.NETWORK in features, convert: (InputStream) -> Unit) = withContext(Dispatchers.IO) {
    require(!ref.isVaultEntry && limit in 1 until Long.MAX_VALUE)
    val entry = stat(ref)
    require(!entry.directory && Capability.READ in entry.capabilities) { "Choose a readable file" }
    val tooLarge = "This file is too large to prepare"
    require((entry.size ?: 0L) <= limit) { tooLarge }
    val budget = ReadBudget(limit + 1) { ensureActive() }
    val input = if (!remote) openRead(ref) else (this@withConversionStream as? BudgetedReads)?.openRead(ref, budget)
        ?: throw StorageException(StorageError.UNSUPPORTED, "This storage cannot limit downloads")
    var count = 0L
    input.use {
        val source = object : InputStream() {
            private val one = ByteArray(1)
            override fun read(): Int = if (read(one) < 0) -1 else one[0].toInt() and 255
            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                ensureActive()
                if (len == 0) return 0
                val n = input.read(bytes, off, minOf(len.toLong(), limit - count + 1).toInt())
                if (n == 0) throw StorageException(StorageError.IO, "The file stopped returning bytes")
                if (n > 0) count += n
                require(count <= limit) { tooLarge }
                return n
            }
        }
        convert(source)
        ensureActive()
        if (source.read() != -1 || entry.size?.let { it != count } == true ||
            ExpectedOperationSource(entry) != ExpectedOperationSource(stat(ref))) {
            throw StorageException(StorageError.CONFLICT, "This file changed while it was open")
        }
    }
}
