package com.lunaexplorer.app.storage

import android.content.Intent
import android.content.pm.ProviderInfo
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationControl
import com.lunaexplorer.core.useForWrite
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageProviderContract
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SafStorageProviderContractTest : StorageProviderContract() {
    @get:Rule val temporary = TemporaryFolder()

    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    override lateinit var provider: SafStorageProvider
    private lateinit var tree: Uri
    private var counter = 0

    @Before fun grant() {
        FakeDocumentsProvider.base = temporary.root
        FakeDocumentsProvider.reset()
        val info = ProviderInfo().apply {
            authority = FakeDocumentsProvider.AUTHORITY
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(FakeDocumentsProvider::class.java).create(info)
        tree = DocumentsContract.buildTreeDocumentUri(FakeDocumentsProvider.AUTHORITY, FakeDocumentsProvider.ROOT)
        context.contentResolver.takePersistableUriPermission(tree,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        provider = SafStorageProvider(context)
    }

    override suspend fun freshRoot(): NodeRef =
        provider.create(provider.rootForTree(tree).ref, "root${counter++}", directory = true).ref

    private fun idOf(ref: NodeRef) = DocumentsContract.getDocumentId(Uri.parse(ref.key))

    @Test fun `cancelling one queued document stream does not revoke its tree or a sibling`() = runBlocking {
        val root = freshRoot()
        val file = provider.create(root, "document", false).ref
        OperationControl().runCancellable {
            provider.openWrite(file).useForWrite { it.write("contents".toByteArray()) }
        }
        val first = OperationControl()
        first.runCancellable {
            provider.openRead(file).use { reader ->
                OperationControl().runCancellable {
                    provider.openRead(file).use { sibling ->
                        first.cancel()
                        assertTrue(runCatching { reader.read() }.isFailure)
                        assertEquals("contents", sibling.readBytes().decodeToString())
                    }
                }
            }
        }
        assertEquals(listOf("document"), names(root))
    }
    private suspend fun names(ref: NodeRef, complete: Boolean = false) = provider.list(ref, complete).toList().flatten().map { it.name }

    @Test fun `a changed document with the same id cannot be replaced by a staged copy`() = runBlocking {
        val root = freshRoot()
        val destination = provider.create(root, "original", false)
        val staged = provider.create(root, "stage", false)
        provider.openWrite(staged.ref).use { it.write("incoming".toByteArray()) }
        provider.openWrite(destination.ref).use { it.write("later edit".toByteArray()) }
        expect(StorageError.CONFLICT) { provider.commit(staged.ref, root, destination.name, destination) }
        assertEquals("later edit", provider.openRead(destination.ref).use { it.readBytes().decodeToString() })
        assertEquals("incoming", provider.openRead(staged.ref).use { it.readBytes().decodeToString() })
    }

    @Test fun `a cancelled document channel stops reading without revoking the grant`() = runBlocking {
        val root = freshRoot()
        val file = provider.create(root, "channel", false).ref
        provider.openWrite(file).use { it.write("bytes".toByteArray()) }
        OperationControl().runCancellable { control ->
            requireNotNull(provider.openChannel(file)).use { channel ->
                control.cancel()
                assertTrue(runCatching { channel.read(java.nio.ByteBuffer.allocate(1)) }.isFailure)
            }
        }
        assertEquals("bytes", provider.openRead(file).use { it.readBytes().decodeToString() })
    }

    @Test fun `checked delete protects changed documents and nonempty folders after a provider restart`() = runBlocking {
        val root = freshRoot()
        val file = provider.create(root, "child", false)
        provider.openWrite(file.ref).use { it.write("changed".toByteArray()) }
        val folder = provider.stat(root)
        val reopened = SafStorageProvider(context)
        expect(StorageError.CONFLICT) { reopened.deleteChecked(file) }
        expect(StorageError.CONFLICT) { reopened.deleteChecked(folder) }
        assertEquals(listOf("child"), names(root))
        reopened.deleteChecked(reopened.stat(file.ref))
        reopened.deleteChecked(folder)
        assertTrue(names(reopened.rootForTree(tree).ref).isEmpty())
    }

    @Test fun `a rename that changes the document id yields the reference a listing gives, and retires the old one`() = runBlocking {
        val root = freshRoot()
        val before = provider.create(root, "a.txt", directory = false)
        val after = provider.rename(before.ref, "b.txt")
        assertNotEquals(idOf(before.ref), idOf(after.ref))
        assertEquals(after.ref, provider.list(root).toList().flatten().single().ref)
        assertEquals(root, provider.parentOf(after.ref))
        expect(StorageError.NOT_FOUND) { provider.stat(before.ref) }
    }

    @Test fun `a folder still loading is streamed, then completed when the provider notifies`() = runBlocking {
        val root = freshRoot()
        listOf("one", "two", "three").forEach { provider.create(root, it, directory = false) }
        FakeDocumentsProvider.stillLoading += idOf(root)
        assertEquals("Everything arrives once the provider has notified", setOf("one", "two", "three"), names(root).toSet())
        FakeDocumentsProvider.reset(); FakeDocumentsProvider.stillLoading += idOf(root)
        assertEquals("A whole-folder caller gets the whole folder", setOf("one", "two", "three"), names(root, complete = true).toSet())
    }

    @Test fun `a provider that never settles is bounded, and cannot answer for a whole folder`() = runBlocking {
        val root = freshRoot()
        listOf("one", "two", "three").forEach { provider.create(root, it, directory = false) }
        FakeDocumentsProvider.neverSettles += idOf(root)
        assertEquals("What it did serve is shown rather than nothing", listOf("one"), names(root))
        expect(StorageError.IO) { names(root, complete = true) }
    }

    @Test fun `a released grant is a permission failure, not a disconnection`() = runBlocking {
        val root = freshRoot()
        provider.forgetRoot(provider.rootForTree(tree))
        expect(StorageError.PERMISSION) { provider.stat(root) }
        assertTrue(provider.roots().isEmpty())
    }

    @Test fun `relocate moves within the provider in one step`() = runBlocking {
        val root = freshRoot()
        val from = provider.create(root, "from", directory = true).ref
        val to = provider.create(root, "to", directory = true).ref
        val file = provider.create(from, "moving.txt", directory = false).ref
        provider.openWrite(file).use { it.write("payload".toByteArray()) }
        val moved = requireNotNull(provider.relocate(file, to, "moved.txt"))
        assertEquals("moved.txt", moved.name)
        assertEquals(to, provider.parentOf(moved.ref))
        assertEquals("payload", provider.openRead(moved.ref).use { it.readBytes().decodeToString() })
        assertTrue(names(from).isEmpty())
    }
}
