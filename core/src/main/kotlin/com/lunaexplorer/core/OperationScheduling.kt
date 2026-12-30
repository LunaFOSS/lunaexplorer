package com.lunaexplorer.core

import java.util.TreeMap
import kotlinx.coroutines.CancellationException

// Build a fresh plan in queue order. A blocked row still reserves its paths against later rows.
class OperationScheduling(private val registry: ProviderRegistry) {
    internal class Access(val storage: StorageConcurrency, val write: Boolean, val path: List<String>?)
    class Reservation internal constructor(internal val accesses: List<Access>?)
    private class Directory {
        private var reader = false
        private var writer = false
        private var readsBelow = false
        private var writesBelow = false
        private val children = TreeMap<String, Directory>(String.CASE_INSENSITIVE_ORDER)

        fun conflicts(path: List<String>, write: Boolean): Boolean {
            var node = this
            for (part in path) {
                if (node.writer || write && node.reader) return true
                node = node.children[part] ?: return false
            }
            return node.writesBelow || write && node.readsBelow
        }

        fun add(path: List<String>, write: Boolean) {
            var node = this
            for (part in path) {
                if (write) node.writesBelow = true else node.readsBelow = true
                node = node.children.getOrPut(part) { Directory() }
            }
            if (write) {
                node.writer = true
                node.writesBelow = true
            } else {
                node.reader = true
                node.readsBelow = true
            }
        }
    }

    private class Volume(val storage: StorageConcurrency) {
        val root = Directory()
        var exclusive = false
    }

    private val volumes = mutableMapOf<Pair<StorageKind, String>, Volume>()
    private val backingServers = mutableSetOf<String>()
    private var exclusive = false

    // Provider mappings can change while work is running. Keep the paths admitted at claim time.
    fun reservation(request: OperationRequest): Reservation {
        if (exclusive) return Reservation(null)
        val accesses = try { describe(request) } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
        return Reservation(accesses)
    }

    fun reserve(request: OperationRequest): Boolean = reserve(reservation(request))

    fun reserve(reservation: Reservation): Boolean {
        if (exclusive) return false
        val accesses = reservation.accesses
        if (accesses.isNullOrEmpty()) {
            exclusive = true
            return volumes.isEmpty()
        }
        val available = accesses.none { access ->
            val storage = access.storage
            val existing = volumes[storage.kind to storage.endpoint]
            val path = access.path
            existing != null && (existing.exclusive || path == null ||
                existing.storage.namespace != storage.namespace || existing.root.conflicts(path, access.write)) ||
                storage.kind == StorageKind.NETWORK && storage.endpoint in backingServers ||
                storage.server != null && (StorageKind.NETWORK to storage.server) in volumes
        }
        for (access in accesses) {
            val storage = access.storage
            storage.server?.let(backingServers::add)
            val volume = volumes.getOrPut(storage.kind to storage.endpoint) { Volume(storage) }
            val path = access.path
            if (path == null || volume.storage.namespace != storage.namespace) volume.exclusive = true
            else volume.root.add(path, access.write)
        }
        return available
    }

    private fun describe(request: OperationRequest): List<Access>? {
        val result = mutableListOf<Access>()
        fun locate(ref: NodeRef, write: Boolean): Access? {
            var current = ref
            val visited = mutableSetOf<NodeRef>()
            while (visited.add(current)) {
                val provider = registry.provider(current)
                if (provider is ContainerStorage) current = provider.sourceOf(current) ?: return null
                else {
                    val location = provider.concurrency(current) ?: return null
                    val storage = provider.schedulingLocation(current, location) ?: return null
                    // A member edit rewrites the backing archive.
                    val path = storage.path
                    // An explicitly selected staging file may still belong to a running
                    // operation whose reservation only names the final destination.
                    val temporary = path?.indexOfFirst { it.startsWith(".luna-", ignoreCase = true) } ?: -1
                    return Access(storage, write || ref != current, if (temporary < 0) path?.toList() else path?.take(temporary))
                }
            }
            return null
        }
        if (request.type == OperationType.PROCEDURE) {
            // Reserve all anchors for the full procedure, including steps planned from earlier output.
            for (step in request.steps) {
                for (source in step.sources) {
                    val access = locate(source.location.ref, true) ?: return null
                    result += if (step.type == OperationType.RENAME)
                        Access(access.storage, true, access.path?.dropLast(1)) else access
                }
                step.destination?.let { result += locate(it.ref, true) ?: return null }
            }
            return result
        }
        val modifying = request.type in setOf(OperationType.MOVE, OperationType.DELETE, OperationType.RENAME, OperationType.CATALOG_EDIT) ||
            request.deleteAfterArchive
        for (ref in request.sources) {
            val access = locate(ref, modifying) ?: return null
            result += access
            if (request.type == OperationType.RENAME && request.destination == null) {
                result += Access(access.storage, true, access.path?.dropLast(1))
            }
        }
        request.emptyFolderRoot?.let { result += locate(it, true) ?: return null }
        request.tagManifest?.let { result += locate(it.ref, false) ?: return null }
        request.destination?.let { target ->
            fun ambiguous(name: String?) = name.isNullOrBlank() || '/' in name || '\\' in name ||
                ':' in name || '~' in name || name.endsWith('.') || name.endsWith(' ') ||
                name.startsWith(".luna-", ignoreCase = true)
            val destination = locate(target, true) ?: return null
            val parent = destination.path
            if (parent == null || parent != destination.storage.path || registry.provider(target) is ContainerStorage ||
                request.conflictPolicy == ConflictPolicy.KEEP_BOTH || request.archiveKeepBoth ||
                request.type == OperationType.EXTRACT_ARCHIVE || request.folderCopyTargets.isNotEmpty() ||
                request.name != null && ambiguous(request.name)) {
                result += destination
            } else if (request.name != null) {
                result += Access(destination.storage, true, parent + request.name)
            } else {
                val names = result.map { if (it.storage.kind == StorageKind.PRIVATE) null else it.storage.inferredName }
                if (names.isEmpty() || names.any(::ambiguous) || request.sources.any { registry.provider(it) is ContainerStorage }) {
                    result += destination
                } else for (name in names) result += Access(destination.storage, true, parent + requireNotNull(name))
            }
        }
        return result
    }
}
