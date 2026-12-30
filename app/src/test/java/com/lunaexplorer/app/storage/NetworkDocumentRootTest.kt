package com.lunaexplorer.app.storage

import android.app.Application
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.storage.b2.B2Account
import com.lunaexplorer.app.storage.smb.FakeSmbConnector
import com.lunaexplorer.app.storage.smb.SmbAccount
import com.lunaexplorer.app.storage.smb.SmbConnector
import com.lunaexplorer.app.storage.smb.SmbItem
import com.lunaexplorer.app.storage.smb.SmbServer
import com.lunaexplorer.app.storage.smb.SmbShare
import com.lunaexplorer.app.storage.smb.SmbStorageProvider
import com.lunaexplorer.app.storage.transfer.FakeTransferConnector
import com.lunaexplorer.app.storage.transfer.TransferAccount
import com.lunaexplorer.app.storage.transfer.TransferCredentials
import com.lunaexplorer.app.storage.transfer.TransferProtocol
import com.lunaexplorer.app.storage.transfer.TransferStorageProvider
import com.lunaexplorer.app.storage.webdav.WebDavAccount
import com.lunaexplorer.app.storage.webdav.scope
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageException
import java.io.FileNotFoundException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NetworkDocumentRootTest {
    @Test fun writesRequireAnExplicitlyWritableProtocol() {
        assertTrue(NetworkDocumentRoot.supportsWrites("sftp"))
        assertFalse(NetworkDocumentRoot.supportsWrites("webdav"))
        assertFalse(NetworkDocumentRoot.supportsWrites("unknown"))
        assertNull(NetworkDocumentRoot.scoped(NodeRef("unknown", "root"), emptyList(), false) { "" })
    }

    private val smb = SmbAccount(id = "nas", name = "NAS", host = "nas.local", username = "user")
    private val b2 = B2Account(id = "cloud", name = "Cloud", keyId = "identifier")
    private val sftp = TransferAccount(id = "ssh", host = "ssh.local", hostKeyFingerprint = "saved")
    private val ftp = TransferAccount(id = "ftp", host = "ftp.local", protocol = TransferProtocol.FTP, anonymous = true)
    private val dav = WebDavAccount(id = "dav", url = "https://storage.example/files/", username = "user")
    private val state = BrowserState(smbAccounts = listOf(smb), b2Accounts = listOf(b2),
        transferAccounts = listOf(ftp, sftp), webDavAccounts = listOf(dav))
    private val share = NodeRef("smb", "nas:media:")
    private val bucket = NodeRef("b2", "cloud:archive:")
    private val web = NodeRef("webdav", "dav:${dav.scope()}:")
    private fun resolve(ref: NodeRef, saved: BrowserState = state) =
        requireNotNull(NetworkDocumentRoot.resolve(saved, ref))

    @Test fun `tree grants exclude whole servers, sibling folders, other accounts and malformed IDs`() {
        assertNull(NetworkDocumentRoot.resolve(state, NodeRef("smb", "nas::")))
        assertNull(NetworkDocumentRoot.resolve(state, NodeRef("b2", "cloud::")))
        assertNull(NetworkDocumentRoot.resolve(state.copy(smbAccounts = listOf(smb.copy(share = "private"))), share))
        assertNull(NetworkDocumentRoot.resolve(state.copy(b2Accounts = listOf(b2.copy(bucket = "private"))), bucket))
        assertNull(NetworkDocumentRoot.resolve(state.copy(smbAccounts = emptyList()), share))
        assertNull(NetworkDocumentRoot.resolve(state, NodeRef("vault-ssh", "ssh:")))
        for (container in listOf(share, bucket, NodeRef("sftp", "ssh:"), NodeRef("ftp", "ftp:"), web)) {
            fun child(name: String) = container.copy(key = container.key + name)
            val folder = child("Shared")
            val root = resolve(folder)
            assertTrue(resolve(container).contains(folder))
            assertTrue(root.contains(folder))
            assertTrue(root.contains(child("Shared/A"), child("Shared/A/写真 1.jpg")))
            assertFalse(root.contains(child("Shared/A"), child("Shared/A2/file")))
            assertFalse(root.contains(container, folder))
            assertFalse(root.contains(container))
            assertFalse(root.contains(folder.copy(provider = "vault-test")))
            assertFalse(root.contains(folder.copy(key = "other:" + folder.key)))
            for (bad in listOf("Shared2/file", "Shared/..", "Shared//file", "Shared/./file",
                "Shared/file/", "Shared/..\\file", "Shared/../private", "Shared/file\u0000")) {
                assertFalse(bad, root.contains(child(bad)))
            }
        }
    }

    @Test fun `account labels and passwords do not affect grants but changing a connection invalidates them`() {
        val account = resolve(share)
        assertTrue(account.canWrite)
        assertTrue(account.needsCredentials)
        assertFalse(account.acceptsName("name:stream"))
        assertFalse(account.acceptsName(".. "))
        assertEquals(account.identity, resolve(share, state.copy(smbAccounts =
            listOf(smb.copy(name = "New label", password = "new")))).identity)
        assertNotEquals(account.identity, resolve(share, state.copy(smbAccounts = listOf(smb.copy(host = "elsewhere")))).identity)
        assertFalse(resolve(share, state.copy(smbAccounts = listOf(smb.copy(guest = true)))).needsCredentials)
        val transfer = NodeRef("sftp", "ssh:Shared")
        val changed = state.copy(transferAccounts = listOf(sftp.copy(rootPath = "/other")))
        assertNotEquals(resolve(transfer).identity, resolve(transfer, changed).identity)
        assertFalse(resolve(NodeRef("ftp", "ftp:")).needsCredentials)
        assertNull(NetworkDocumentRoot.resolve(state, NodeRef("ftp", "ftp:folder\r\nname")))
        assertFalse(resolve(web).canWrite)
        assertNull(NetworkDocumentRoot.resolve(state.copy(webDavAccounts = listOf(dav.copy(username = "other"))), web))
    }

    @Test fun `SMB rejects invalid IDs before connecting and checks reparse points above the served folder`() {
        val connector = FakeSmbConnector()
        val tree = connector.share
        tree.mkdir("photos")
        tree.mkdir("photos/shared")
        tree.createFile("photos/shared/test.jpg")
        var reparse: String? = null
        val checked = mutableListOf<String>()
        val provider = SmbStorageProvider({ listOf(smb) }, { it }, SmbConnector {
            val server = connector.connect(it)
            object : SmbServer by server {
                override fun open(share: String): SmbShare = object : SmbShare by server.open(share) {
                    override fun statNoFollow(path: String): SmbItem? {
                        checked += path
                        return tree.stat(path)?.copy(link = path == reparse)
                    }
                }
            }
        })
        val root = resolve(NodeRef("smb", "nas:media:photos/shared"))
        val file = NodeRef("smb", "nas:media:photos/shared/test.jpg")
        try {
            assertThrows(FileNotFoundException::class.java) {
                runBlocking { root.verify(provider, NodeRef("smb", "nas:media:photos/shared/../private")) }
            }
            assertEquals(0, connector.connections)
            reparse = "photos"
            assertThrows(StorageException::class.java) { runBlocking { root.verify(provider, file) } }
            assertEquals(listOf("photos"), checked)
            reparse = "photos/shared/test.jpg"
            assertThrows(FileNotFoundException::class.java) { runBlocking { root.verify(provider, file) } }
            reparse = null
            assertEquals(file, runBlocking { root.verify(provider, file) }.ref)
        } finally { provider.disconnect(smb.id) }
    }

    @Test fun `FTP and SFTP do not serve links or allow a grant through a link`() {
        for (account in state.transferAccounts) {
            val connector = FakeTransferConnector()
            connector.folder("public")
            connector.link("public/link")
            connector.put("public/link/private.txt", "secret")
            val provider = TransferStorageProvider(account.protocol.providerId, { listOf(account) },
                { TransferCredentials() }, connector)
            fun node(path: String) = NodeRef(provider.id, "${account.id}:$path")
            val root = resolve(node("public"))
            try {
                assertThrows(FileNotFoundException::class.java) { runBlocking { root.verify(provider, node("public/link")) } }
                assertThrows(StorageException::class.java) {
                    runBlocking { root.verify(provider, node("public/link/private.txt")) }
                }
                assertTrue(connector.readPaths.isEmpty())
            } finally { provider.disconnect(account.id) }
        }
    }
}
