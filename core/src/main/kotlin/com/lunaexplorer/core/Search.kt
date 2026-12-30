package com.lunaexplorer.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import java.io.InputStream
import java.io.InputStreamReader

enum class SearchType { ANY, FILES, FOLDERS }

data class SearchFilter(
    val query: String = "",
    val type: SearchType = SearchType.ANY,
    val minSize: Long? = null,
    val maxSize: Long? = null,
    val modifiedAfter: Long? = null,
    val modifiedBefore: Long? = null,
    val includeHidden: Boolean = false,
    val maxResults: Int = 5_000,
    val regex: Boolean = false,
    val caseSensitive: Boolean = false,
    /** Text a file must hold, read as UTF-8. A pattern when [regex] is set, matched a line at a time. Only files can match. */
    val text: String = "",
    val tag: String = "",
    val comment: String = "",
) {
    /** Compiled once. An invalid pattern throws from the constructor. */
    private val nameFilter = compiled(query)
    private val textPattern = if (regex) compiled(text)?.pattern else null
    private val commentFilter = compiled(comment)
    private val minimum = minSize?.let { NumberFilter(FilterOperator.AT_LEAST, it) }
    private val maximum = maxSize?.let { NumberFilter(FilterOperator.AT_MOST, it) }
    private val after = modifiedAfter?.let { NumberFilter(FilterOperator.AT_LEAST, it) }
    private val before = modifiedBefore?.let { NumberFilter(FilterOperator.AT_MOST, it) }

    val usesAnnotations: Boolean get() = tag.isNotEmpty() || comment.isNotEmpty()

    private fun compiled(source: String): TextFilter? = if (source.isEmpty()) null else try {
        TextFilter(if (regex) FilterOperator.REGEX else FilterOperator.CONTAINS, source, caseSensitive)
    } catch (failure: IllegalArgumentException) {
        throw StorageException(StorageError.INVALID_NAME, "That is not a valid pattern: ${failure.message}")
    }

    init {
        require(maxResults > 0) { "Result limit must be positive" }
        require(minSize == null || minSize >= 0) { "Minimum size cannot be negative" }
        require(maxSize == null || maxSize >= 0) { "Maximum size cannot be negative" }
        require(minSize == null || maxSize == null || minSize <= maxSize) { "Minimum size must not exceed maximum size" }
        require(modifiedAfter == null || modifiedBefore == null || modifiedAfter <= modifiedBefore) { "Start date must not follow end date" }
    }

    /** Everything but [text], which takes reading the file. */
    fun matches(entry: Entry, annotation: FileAnnotation? = null): Boolean =
        (includeHidden || !entry.hidden) && nameFilter?.matches(entry.name) != false &&
        (type == SearchType.ANY || (type == SearchType.FOLDERS) == entry.directory) &&
        (minimum == null || entry.size?.let(minimum::matches) == true) &&
        (maximum == null || entry.size?.let(maximum::matches) == true) &&
        (after == null || entry.modified?.let(after::matches) == true) &&
        (before == null || entry.modified?.let(before::matches) == true) &&
        (tag.isEmpty() || annotation.hasTag(tag)) &&
        (commentFilter == null || annotation?.comment?.let(commentFilter::matches) == true)

    /** Whether the bytes of [input] hold [text]. [stillWanted] is called between blocks and throws to give up. */
    fun textIn(input: InputStream, stillWanted: () -> Unit): Boolean =
        TextScan.holds(input, text, textPattern, ignoreCase = !caseSensitive, stillWanted)
}

/** Looks for text in a stream of any length in bounded memory. */
internal object TextScan {
    private const val BLOCK = 64 * 1024
    /** A longer line is matched in pieces of this length. */
    private const val LONGEST_LINE = 1 shl 20

    fun holds(input: InputStream, literal: String, pattern: Regex?, ignoreCase: Boolean, stillWanted: () -> Unit): Boolean {
        val stream = if (input.markSupported()) input else input.buffered(BLOCK)
        stream.mark(BINARY_PROBE)
        val head = ByteArray(BINARY_PROBE)
        var probed = 0
        while (probed < head.size) { val n = stream.read(head, probed, head.size - probed); if (n < 0) break; probed += n }
        // A NUL this early means it is not text, as grep takes it.
        for (index in 0 until probed) if (head[index] == 0.toByte()) return false
        stream.reset()
        val reader = InputStreamReader(stream, Charsets.UTF_8)
        return if (pattern == null) literalIn(reader, literal, ignoreCase, stillWanted) else lineIn(reader, pattern, stillWanted)
    }

    private fun literalIn(reader: InputStreamReader, literal: String, ignoreCase: Boolean, stillWanted: () -> Unit): Boolean {
        val block = CharArray(BLOCK)
        // The end of the last block, long enough to hold a match that straddles two.
        var carried = ""
        while (true) {
            stillWanted()
            val read = reader.read(block)
            if (read < 0) return false
            val window = carried + String(block, 0, read)
            if (window.contains(literal, ignoreCase)) return true
            carried = window.takeLast(literal.length - 1)
        }
    }

    private fun lineIn(reader: InputStreamReader, pattern: Regex, stillWanted: () -> Unit): Boolean {
        val block = CharArray(BLOCK)
        val line = StringBuilder()
        while (true) {
            stillWanted()
            val read = reader.read(block)
            if (read < 0) return line.isNotEmpty() && pattern.containsMatchIn(line)
            for (index in 0 until read) {
                val char = block[index]
                if (char == '\n' || line.length >= LONGEST_LINE) {
                    if (pattern.containsMatchIn(line)) return true
                    line.setLength(0)
                }
                if (char != '\n' && char != '\r') line.append(char)
            }
        }
    }

    private const val BINARY_PROBE = 8 * 1024
}

sealed interface SearchEvent {
    data class Batch(val entries: List<Entry>) : SearchEvent
    data class Issue(val location: NodeRef, val message: String, val reason: StorageError) : SearchEvent
    /** [truncated]: the result limit was reached, so more matches may exist. */
    data class Complete(val visited: Long, val matches: Int, val truncated: Boolean) : SearchEvent
}

/**
 * Walks provider listings; there is no index. A folder that fails is reported as a [SearchEvent.Issue]
 * and the walk continues. A provider with [DeepListing] is asked for the whole tree at once instead.
 */
class SearchEngine(private val registry: ProviderRegistry) {
    fun search(
        root: NodeRef, filter: SearchFilter, annotations: Map<NodeRef, FileAnnotation> = emptyMap(),
    ): Flow<SearchEvent> = flow {
        val pending = ArrayDeque<NodeRef>()
        val seen = HashSet<NodeRef>()
        var batch = ArrayList<Entry>(64)
        var visited = 0L
        var matches = 0
        var truncated = false
        val provider = registry.provider(root)

        suspend fun found(entry: Entry) {
            batch.add(entry)
            matches++
            if (batch.size == 64 || matches == filter.maxResults) {
                emit(SearchEvent.Batch(batch))
                batch = ArrayList(64)
            }
            if (matches == filter.maxResults) throw ResultLimitReached()
        }

        suspend fun consider(entries: List<Entry>, deep: Boolean) = coroutineScope {
            val reads = OrderedReads<Pair<Entry, Result<Boolean>>>(this) { (entry, result) ->
                val error = result.exceptionOrNull()
                if (error != null) emit(SearchEvent.Issue(entry.ref, error.message ?: "This file could not be read",
                    (error as? StorageException)?.reason ?: StorageError.IO))
                else if (result.getOrThrow()) found(entry)
            }
            for (entry in entries) {
                currentCoroutineContext().ensureActive()
                visited++
                if (!deep) {
                    if (!filter.includeHidden && entry.hidden) continue
                    // Links are not followed: the same subtree under another ref would get past the seen set.
                    if (entry.directory && !entry.link) {
                        if (Capability.LIST in entry.capabilities) pending.add(entry.ref)
                        else {
                            reads.finish()
                            emit(SearchEvent.Issue(entry.ref, "This folder cannot be searched with the current access", StorageError.UNSUPPORTED))
                        }
                    }
                }
                if (!filter.matches(entry, annotations[entry.ref])) continue
                if (filter.text.isEmpty()) found(entry)
                else if (!entry.directory && Capability.READ in entry.capabilities) {
                    reads.submit(entry.ref) {
                        val job = currentCoroutineContext().job
                        try {
                            val hit = registry.provider(entry.ref).openRead(entry.ref).use { filter.textIn(it) { job.ensureActive() } }
                            entry to Result.success(hit)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            job.ensureActive()
                            entry to Result.failure(error)
                        }
                    }
                    // Pending files could all match. Do not open more until we know.
                    if (reads.queued >= filter.maxResults - matches) reads.finish()
                }
            }
            reads.finish()
            if (batch.isNotEmpty()) { emit(SearchEvent.Batch(batch)); batch = ArrayList(64) }
        }

        try {
            if (filter.text.isNotEmpty() && Feature.NETWORK in provider.features) {
                // Every file would have to come down the wire to be read.
                emit(SearchEvent.Issue(root, "Text inside files is searched on this device only", StorageError.UNSUPPORTED))
            } else if (provider is DeepListing) {
                try {
                    provider.listDeep(root, filter.includeHidden).collect { entries ->
                        consider(entries, deep = true)
                    }
                } catch (error: CancellationException) { throw error }
                catch (error: Exception) {
                    emit(SearchEvent.Issue(root, error.message ?: "This folder could not be searched",
                        (error as? StorageException)?.reason ?: StorageError.IO))
                }
            } else {
                pending.add(root)
                while (pending.isNotEmpty()) {
                    currentCoroutineContext().ensureActive()
                    val folder = pending.removeFirst()
                    if (!seen.add(folder)) continue
                    try {
                        registry.provider(folder).list(folder).collect { entries ->
                            consider(entries, deep = false)
                        }
                    } catch (error: CancellationException) { throw error }
                    catch (error: Exception) {
                        emit(SearchEvent.Issue(folder, error.message ?: "This folder could not be searched",
                            (error as? StorageException)?.reason ?: StorageError.IO))
                    }
                }
            }
        } catch (_: ResultLimitReached) { truncated = true }
        if (batch.isNotEmpty()) emit(SearchEvent.Batch(batch))
        emit(SearchEvent.Complete(visited, matches, truncated))
    }.flowOn(Dispatchers.IO)

    private class ResultLimitReached : CancellationException()
}
