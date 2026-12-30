package com.lunaexplorer.core

import org.junit.Assert.*
import org.junit.Test

class VaultTransferTest {
    private val local = NodeRef("local", "file")
    private val vault = NodeRef("vault-one", "opaque")
    private val other = NodeRef("vault-two", "opaque")

    @Test fun operationBoundariesMatchTransferDirection() {
        fun check(expected: VaultTransfer?, destination: NodeRef?, vararg sources: NodeRef) {
            val request = OperationRequest(type = OperationType.COPY, sources = sources.toList(), destination = destination)
            assertEquals(expected, request.vaultTransfer)
            assertEquals(expected != null, request.crossesVault)
        }
        check(null, vault)
        check(null, vault, vault)
        check(null, local, local)
        check(null, null, vault)
        check(VaultTransfer.INTO, vault, local)
        check(VaultTransfer.INTO, vault, local, vault)
        check(VaultTransfer.BETWEEN, vault, local, vault, other)
        check(VaultTransfer.OUT, local, vault, other)
    }

    @Test fun generatedOutputAndImplicitSourcesUseTheSameBoundaries() {
        assertNull(vaultTransfer(emptyList(), local, generated = true))
        assertEquals(VaultTransfer.INTO, vaultTransfer(emptyList(), vault, generated = true))
        assertNull(vaultTransfer(emptyList(), vault, setOf(vault.provider), generated = true))
        assertEquals(VaultTransfer.OUT, vaultTransfer(emptyList(), local, setOf(vault.provider), generated = true))
        assertEquals(VaultTransfer.BETWEEN, vaultTransfer(listOf(local), vault, setOf(other.provider), generated = true))
    }
}
