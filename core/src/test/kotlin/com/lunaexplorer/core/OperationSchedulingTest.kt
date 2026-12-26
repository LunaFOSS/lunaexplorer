package com.lunaexplorer.core

import org.junit.Assert.*
import org.junit.Test

class OperationSchedulingTest {
    private val storage = MemoryStorageProvider("files")
    private val known = object : StorageProvider by storage {
        override fun concurrency(ref: NodeRef) =
            StorageConcurrency("disk", StorageKind.LOCAL, ref.key.split('/'), read = true, write = true)
    }
    private val registry = ProviderRegistry(listOf(known, MemoryStorageProvider("unknown")))
    private fun ref(path: String) = NodeRef("files", path)
    private fun move(from: String, to: String) = OperationRequest(type = OperationType.MOVE,
        sources = listOf(ref(from)), destination = ref(to))
    private fun delete(path: String) = OperationRequest(type = OperationType.DELETE, sources = listOf(ref(path)))

    @Test fun aVaultTransferReservesEveryBackingServer() {
        val endpoints = object : StorageProvider by storage {
            override fun concurrency(ref: NodeRef) = when (ref.key) {
                "a", "b" -> StorageConcurrency("vault", StorageKind.VAULT, null, server = ref.key)
                else -> StorageConcurrency(ref.key.removePrefix("server-"), StorageKind.NETWORK, null)
            }
        }
        val plan = OperationScheduling(ProviderRegistry(listOf(endpoints)))
        assertTrue(plan.reserve(move("a", "b")))
        assertFalse(plan.reserve(delete("server-b")))
        assertFalse(plan.reserve(delete("server-a")))
        assertTrue(plan.reserve(delete("server-c")))
    }

    @Test fun runningJobsKeepTheirOriginalPathsAcrossQueueUpdates() {
        var base = "original"
        val mutable = object : StorageProvider by storage {
            override fun concurrency(ref: NodeRef) = StorageConcurrency("disk", StorageKind.LOCAL,
                if (ref.key == "alias") listOf(base, "file") else ref.key.split('/'))
        }
        val providers = ProviderRegistry(listOf(mutable))
        val first = OperationScheduling(providers)
        val reservation = first.reservation(delete("alias"))
        assertTrue(first.reserve(reservation))
        base = "elsewhere"
        val next = OperationScheduling(providers)
        assertTrue(next.reserve(reservation))
        assertFalse(next.reserve(delete("original")))
        assertTrue(next.reserve(delete("independent")))
    }

    @Test fun nestedMembersReserveTheBackingFileAndChargeItsVolume() = kotlinx.coroutines.runBlocking {
        val nested = object : StorageProvider by MemoryStorageProvider("nested"), ContainerStorage {
            override fun sourceOf(ref: NodeRef): NodeRef? = when (ref.key) {
                "member" -> NodeRef(id, "child")
                "child" -> NodeRef("files", "folder/data.zip")
                else -> null
            }
        }
        registry.register(nested)
        val member = NodeRef("nested", "member")
        val plan = OperationScheduling(registry)
        assertTrue(plan.reserve(delete("unused").copy(sources = listOf(member))))
        assertFalse(plan.reserve(delete("folder/data.zip")))
        assertTrue(plan.reserve(delete("folder/another.zip")))
        val control = OperationControl(registry, TransferLimits(local = 1))
        control.transfer(member) { assertNull(control.tryExtra(ref("folder/data.zip"))) }
    }

    @Test fun unknownDisplayNamesAndAmbiguousPathsReserveTheDestinationFolder() {
        val alias = object : StorageProvider by storage {
            override fun concurrency(ref: NodeRef) = StorageConcurrency("local", StorageKind.LOCAL,
                ref.key.split('/'), inferredName = null)
        }
        for (name in listOf(null, "..", "sub\\other")) {
            val plan = OperationScheduling(ProviderRegistry(listOf(alias)))
            assertTrue(plan.reserve(move("source", "out").copy(name = name)))
            assertFalse(plan.reserve(delete("out/child")))
            assertTrue(plan.reserve(delete("outside")))
        }
    }

    @Test fun laterJobsMayPassOnlyIndependentWaitingJobs() {
        val moving = move("DCIM/album", "backup")
        val blocked = move("backup/Album", "elsewhere")
        val dependent = delete("ELSEWHERE/album/file")
        val other = delete("DCIM/album2")
        val plan = OperationScheduling(registry)
        plan.reserve(moving)
        assertFalse(plan.reserve(blocked))
        assertFalse(plan.reserve(dependent))
        assertTrue(plan.reserve(other))
        assertFalse(plan.reserve(delete("DCIM")))
    }

    @Test fun distinctTargetNamesCanOverlapWhileRenamesAndUnknownStorageWait() {
        val plan = OperationScheduling(registry)
        assertTrue(plan.reserve(move("a/one", "out")))
        assertTrue(plan.reserve(move("a/two", "out")))
        assertFalse(plan.reserve(move("b/ONE", "out")))
        assertFalse(plan.reserve(OperationRequest(type = OperationType.RENAME,
            sources = listOf(ref("out/three")), name = "one")))
        assertFalse(plan.reserve(OperationRequest(type = OperationType.DELETE,
            sources = listOf(NodeRef("unknown", "x")))))
    }

    @Test fun readOnlySourcesCanBeSharedButDeletesMustWait() {
        val plan = OperationScheduling(registry)
        assertTrue(plan.reserve(move("album", "first").copy(type = OperationType.COPY)))
        assertTrue(plan.reserve(move("album", "second").copy(type = OperationType.COPY)))
        assertFalse(plan.reserve(delete("album/x")))
    }

    @Test fun stagingFilesCannotBeSelectedWhileTheirParentHasAnActiveWriter() {
        val plan = OperationScheduling(registry)
        assertTrue(plan.reserve(move("src/file", "out")))
        assertFalse(plan.reserve(delete("out/.luna-operation.partial/sub/file")))
        val nested = OperationScheduling(registry)
        assertTrue(nested.reserve(move("src/file", "out")))
        assertFalse(nested.reserve(move("src/other", "out/.luna-operation.partial/sub")))
    }
}
