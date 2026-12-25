package com.lunaexplorer.app.storage

import com.lunaexplorer.core.CheckedDeletion
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageFailureDetail.Delete
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail

internal suspend fun checkVaultDeletion(vault: CheckedDeletion, root: NodeRef) {
    suspend fun blocked(entry: Entry, reason: Delete) {
        try {
            vault.deleteChecked(entry)
            fail("Expected a deletion conflict")
        } catch (failure: StorageException) {
            assertEquals(StorageError.CONFLICT, failure.reason)
            assertEquals(reason, failure.detail)
        }
    }

    val folder = vault.create(root, "nested", directory = true)
    val file = vault.create(folder.ref, "item", directory = false)
    vault.openWrite(file.ref).use {
        blocked(file, Delete.BUSY)
        it.write(1)
    }
    val seen = vault.stat(file.ref)
    val stage = vault.create(folder.ref, "stage", directory = false)
    vault.openWrite(stage.ref).use { it.write(2) }
    val replacement = vault.commit(stage.ref, folder.ref, file.name, seen)
    blocked(seen, Delete.CHANGED)
    blocked(folder, Delete.NOT_EMPTY)
    assertArrayEquals(byteArrayOf(2), vault.openRead(replacement.ref).use { it.readBytes() })

    vault.deleteChecked(replacement)
    vault.deleteChecked(folder)
    assertNull(vault.child(root, folder.name))
}
