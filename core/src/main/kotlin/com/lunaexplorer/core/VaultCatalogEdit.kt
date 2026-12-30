package com.lunaexplorer.core

enum class CatalogTagMode { ADD, REMOVE, REPLACE }

// Session-only. Never serialize a vault path or labels into the operation history.
class VaultCatalogEdit(
    val destination: String?,
    val flatten: Boolean,
    val mode: CatalogTagMode?,
    val tags: List<String>,
    val delete: Boolean,
) {
    // The queue can report a rejected selection back to its open dialog without retaining
    // provider exceptions, file names or destination details in the operation report.
    @Volatile var failure: StorageException? = null
        private set

    internal suspend fun applyTo(catalog: EditableVaultCatalog, sources: List<ExpectedOperationSource>) {
        failure = null
        try {
            catalog.editCatalog(sources, this)
        } catch (error: StorageException) {
            failure = when {
                error.detail == StorageFailureDetail.UncertainVaultCommit ->
                    StorageException(StorageError.IO, "Vault save unconfirmed", detail = error.detail)
                error.reason == StorageError.CONFLICT || error.reason == StorageError.INVALID_NAME ->
                    StorageException(error.reason, "Vault edit rejected")
                else -> null
            }
            throw error
        }
    }

    init {
        require(if (delete) destination == null && mode == null else destination != null || mode != null)
        require(!flatten || destination != null)
        require(mode != null || tags.isEmpty())
    }
}

interface EditableVaultCatalog {
    suspend fun editCatalog(sources: List<ExpectedOperationSource>, edit: VaultCatalogEdit)
}

class VaultTreeExport(val parent: ExpectedOperationSource, val generation: Long)

interface VaultTreeExporter {
    suspend fun extractTree(source: NodeRef, generation: Long, destination: String, verify: Boolean, progress: (Long) -> Unit)
}
