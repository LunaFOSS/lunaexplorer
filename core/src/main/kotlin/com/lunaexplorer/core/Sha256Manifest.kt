package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.last

enum class ChecksumStatus { MATCH, CHANGED, MISSING, UNREADABLE, INVALID }

data class ChecksumResult(val path: String, val status: ChecksumStatus)
data class ManifestChecksum(val path: String, val sha256: String)

class Sha256Manifest(private val registry: ProviderRegistry) {
    private val digests = DigestEngine(registry)

    suspend fun write(base: NodeRef, selected: List<Entry>?, output: OutputStream, destination: Pair<NodeRef, String>? = null) = coroutineScope {
        val provider = registry.provider(base)
        var bytes = 0
        var files = 0
        val seen = HashSet<String>()
        val ancestors = hashSetOf(base)
        val reads = OrderedReads<Pair<String, String>>(this) { (path, hash) ->
            val escaped = path.any { it == '\\' || it == '\n' || it == '\r' }
            val filename = if (escaped) path.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r") else path
            val row = "${if (escaped) "\\" else ""}$hash  $filename\n".encodeToByteArray(throwOnInvalidSequence = true)
            require(row.size <= MAX_BYTES - bytes) { "Checksum manifest is too large" }
            output.write(row)
            bytes += row.size
        }

        suspend fun visit(parent: NodeRef, entry: Entry, path: String) {
            currentCoroutineContext().ensureActive()
            if (!entry.directory && destination != null && parent == destination.first &&
                provider.namesEqual(entry.name, destination.second)) return
            require(validPath(path) && seen.add(path)) { "Cannot include $path" }
            require(!entry.link && entry.ref.provider == base.provider) { "Cannot include $path" }
            if (entry.directory) {
                require(ancestors.add(entry.ref)) { "Folder loop at $path" }
                provider.list(entry.ref, complete = true).collect { batch ->
                    for (child in batch) visit(entry.ref, child, "$path/${checkedName(child.name)}")
                }
                ancestors.remove(entry.ref)
            } else {
                require(files < MAX_ROWS) { "Checksum manifest has too many entries" }
                files++
                reads.submit(entry.ref) { path to hash(provider, entry.ref) }
            }
        }

        val folder = provider.stat(base)
        require(folder.directory && !folder.link && Capability.LIST in folder.capabilities) { "Choose a readable folder" }
        if (selected == null) {
            provider.list(base, complete = true).collect { batch ->
                for (entry in batch) visit(base, entry, checkedName(entry.name))
            }
        } else {
            for (entry in selected) {
                require(entry.ref.provider == base.provider && provider.parentOf(entry.ref) == base) { "Select items from one folder" }
                val current = provider.stat(entry.ref)
                visit(base, current, checkedName(current.name))
            }
        }
        reads.finish()
        require(bytes > 0) { "No files to include" }
    }

    suspend fun fileChecksums(manifest: NodeRef): List<ManifestChecksum> = readRows(manifest)
        .filter { it.parts.isNotEmpty() }.map { ManifestChecksum(it.path, it.hash) }.distinct()

    suspend fun verifyFile(file: NodeRef, expected: ManifestChecksum): ChecksumResult {
        val status = try {
            val actual = readWithSlot(file) { hash(registry.provider(file), file) }
            if (actual == expected.sha256) ChecksumStatus.MATCH else ChecksumStatus.CHANGED
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if ((failure as? StorageException)?.reason == StorageError.NOT_FOUND) ChecksumStatus.MISSING
            else ChecksumStatus.UNREADABLE
        }
        return ChecksumResult(expected.path, status)
    }

    private suspend fun readRows(manifest: NodeRef): List<ManifestRow> {
        val source = registry.provider(manifest)
        val context = currentCoroutineContext()
        val budget = ReadBudget(MAX_BYTES.toLong() + 1, context::ensureActive)
        val input = if (source is BudgetedReads) source.openRead(manifest, budget) else source.openRead(manifest)
        val listed = input.use { readText(it) }.lineSequence().mapIndexedNotNull { index, line ->
            context.ensureActive()
            if (line.isEmpty()) null else parse(line) ?: ManifestRow("Line ${index + 1}", emptyList(), "")
        }.take(MAX_ROWS + 1).toList()
        require(listed.isNotEmpty()) { "No checksums to verify" }
        require(listed.size <= MAX_ROWS) { "Checksum manifest has too many entries" }
        return listed
    }

    suspend fun verify(manifest: NodeRef, base: NodeRef): List<ChecksumResult> = coroutineScope {
        val listed = readRows(manifest)
        val context = currentCoroutineContext()
        val provider = registry.provider(base)
        val folder = provider.stat(base)
        require(folder.directory && !folder.link && Capability.LIST in folder.capabilities) { "Choose a readable folder" }
        val results = Array(listed.size) { index -> ChecksumResult(listed[index].path, ChecksumStatus.INVALID) }
        val reads = OrderedReads<Pair<List<Int>, String?>>(this) { (leaves, hash) ->
            for (index in leaves) {
                val status = when (hash) {
                    null -> ChecksumStatus.UNREADABLE
                    listed[index].hash -> ChecksumStatus.MATCH
                    else -> ChecksumStatus.CHANGED
                }
                results[index] = ChecksumResult(listed[index].path, status)
            }
        }

        fun mark(indices: List<Int>, status: ChecksumStatus) {
            for (index in indices) results[index] = ChecksumResult(listed[index].path, status)
        }

        suspend fun verifyFolder(parent: NodeRef, indices: List<Int>, depth: Int) {
            context.ensureActive()
            val grouped = indices.groupBy { listed[it].parts[depth] }
            val children = HashMap<String, Entry>()
            val ambiguous = HashSet<String>()
            try {
                provider.list(parent, complete = true).collect { batch ->
                    for (entry in batch) if (entry.name in grouped && children.put(entry.name, entry) != null) ambiguous += entry.name
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                context.ensureActive()
                mark(indices, ChecksumStatus.UNREADABLE)
                return
            }
            for ((name, rows) in grouped) {
                val child = children[name]
                when {
                    child == null -> mark(rows, ChecksumStatus.MISSING)
                    child.link || child.ref == manifest || child.ref.provider != base.provider || name in ambiguous ->
                        mark(rows, ChecksumStatus.UNREADABLE)
                    else -> {
                        val (leaves, descendants) = rows.partition { listed[it].parts.size == depth + 1 }
                        if (leaves.isNotEmpty()) {
                            if (child.directory) {
                                mark(leaves, ChecksumStatus.CHANGED)
                            } else reads.submit(child.ref) {
                                val hash = try {
                                    hash(provider, child.ref)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    currentCoroutineContext().ensureActive()
                                    null
                                }
                                leaves to hash
                            }
                        }
                        if (descendants.isNotEmpty()) {
                            if (child.directory) verifyFolder(child.ref, descendants, depth + 1)
                            else mark(descendants, ChecksumStatus.MISSING)
                        }
                    }
                }
            }
        }

        val valid = listed.indices.filter { listed[it].parts.isNotEmpty() }
        if (valid.isNotEmpty()) verifyFolder(base, valid, 0)
        reads.finish()
        results.asList()
    }

    private suspend fun hash(provider: StorageProvider, file: NodeRef): String {
        val before = provider.stat(file)
        require(!before.directory && !before.link && Capability.READ in before.capabilities) { "Cannot read ${before.name}" }
        val result = digests.compute(before.ref, listOf("SHA-256"), before.size).last()
        val after = provider.stat(file)
        require(before == after && (before.size == null || result.bytesRead == before.size)) { "${before.name} changed while reading" }
        return result.results.single().value
    }

    private suspend fun readText(input: InputStream): String {
        val buffer = ByteArray(32 * 1024)
        val output = ByteArrayOutputStream()
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer, 0, minOf(buffer.size, MAX_BYTES + 1 - output.size()))
            if (count < 0) break
            require(count <= MAX_BYTES - output.size()) { "Checksum manifest is too large" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray().decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
    }

    private fun parse(line: String): ManifestRow? {
        val escaped = line.startsWith('\\')
        val body = if (escaped) line.substring(1) else line
        if (body.length < 67 || body[64] != ' ' || body[65] !in " *") return null
        val hash = body.substring(0, 64).lowercase()
        if (hash.any { it !in "0123456789abcdef" }) return null
        val name = body.substring(66)
        val path = if (escaped) unescape(name) ?: return null else name
        val relative = path.removePrefix("./")
        if (!validPath(relative)) return ManifestRow(path.take(MAX_PATH), emptyList(), hash)
        return ManifestRow(path, relative.split('/'), hash)
    }

    private fun unescape(value: String): String? {
        val output = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val character = value[index++]
            if (character != '\\') {
                output.append(character)
                continue
            }
            if (index == value.length) return null
            output.append(when (value[index++]) {
                '\\' -> '\\'
                'n' -> '\n'
                'r' -> '\r'
                else -> return null
            })
        }
        return output.toString()
    }

    private fun checkedName(name: String): String {
        require('/' !in name && validPart(name)) { "Invalid file name in folder" }
        return name
    }

    private fun validPath(path: String): Boolean = path.length <= MAX_PATH &&
        path.count { it == '/' } < MAX_LEVELS && path.split('/').all(::validPart)

    private fun validPart(name: String): Boolean = name.isNotEmpty() && name != "." && name != ".." && '\u0000' !in name

    private data class ManifestRow(val path: String, val parts: List<String>, val hash: String)

    companion object {
        const val MAX_BYTES = 8 * 1024 * 1024
        private const val MAX_ROWS = 50_000
        private const val MAX_PATH = 4096
        private const val MAX_LEVELS = 256
    }
}
