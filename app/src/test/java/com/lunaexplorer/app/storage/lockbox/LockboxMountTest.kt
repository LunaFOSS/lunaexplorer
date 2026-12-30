package com.lunaexplorer.app.storage.lockbox

import com.lunaexplorer.app.storage.FileVaults
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.cryptomator.RemoteVaultConnection
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificateException
import com.lunaexplorer.app.storage.cryptomator.WebDavTlsServer
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageFailureDetail
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LockboxMountTest {
    @get:Rule val cache = TemporaryFolder()

    @Test fun lockingDuringADelayedUnlockStopsCreationBeforeAnyWrite() = runBlocking {
        assumeTrue(System.getProperty("os.name") == "Linux")
        val vaults = FileVaults(ProviderRegistry(emptyList()), { false }, {}, elapsedMillis = { 0 })
        val identity = com.lunaexplorer.app.storage.cryptomator.WebDavTlsIdentity()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        WebDavTlsServer(identity) { request ->
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            request.sendResponseHeaders(404, -1)
        }.use { server ->
            val certificate = com.lunaexplorer.app.storage.cryptomator.WebDavCertificate(server.origin, identity.certificate, "")
            val open = RemoteVaultConnection.Lockbox(VaultKind.LOCKBOX_WEBDAV, server.url, "", "",
                writable = true, approvedCertificate = certificate)
            val pending = async(Dispatchers.IO) {
                runCatching { vaults.openRemote(open, cache.root, "test-password".encodeToByteArray(), create = true) }
            }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                vaults.lock()
                assertTrue(kotlinx.coroutines.withTimeout(5_000) { pending.await().isFailure })
                assertTrue(vaults.unlocked.value.isEmpty())
                assertEquals(listOf("GET"), server.requests.map { it.first })
            } finally { release.countDown() }
        }
    }

    @Test fun anUncertainSaveRevokesTheMountAndCannotReplayEvenWithRememberedTls() = runBlocking {
        assumeTrue(System.getProperty("os.name") == "Linux")
        val objects = ConcurrentHashMap<String, ByteArray>()
        val commits = AtomicInteger()
        val registry = ProviderRegistry(emptyList())
        val cleared = mutableSetOf<String>()
        val vaults = FileVaults(registry, { false }, {}, elapsedMillis = { 0 }, clearThumbnails = { cleared += it })
        WebDavTlsServer { request ->
            val name = request.requestURI.path.removePrefix("/vault/")
            val old = objects[name]
            val tag = "\"" + old.contentHashCode() + "\""
            if (request.requestMethod == "GET") {
                if (old == null) request.sendResponseHeaders(404, -1)
                else {
                    request.responseHeaders.add("ETag", tag)
                    request.sendResponseHeaders(200, old.size.toLong())
                    request.responseBody.write(old)
                }
            } else {
                check(request.requestMethod == "PUT")
                val body = request.requestBody.readBytes()
                val headers = request.requestHeaders
                val permitted = if (old == null) headers.getFirst("If-None-Match") == "*"
                    else headers.getFirst("If-Match") == tag
                if (!permitted) request.sendResponseHeaders(412, -1)
                else {
                    objects[name] = body
                    // Commit the new catalog, then lose the second successful response.
                    val lost = name == LOCKBOX_HEAD && commits.incrementAndGet() == 2
                    request.sendResponseHeaders(if (lost) 500 else if (old == null) 201 else 204, -1)
                }
            }
        }.use { server ->
            fun login(write: Boolean) = RemoteVaultConnection.Lockbox(VaultKind.LOCKBOX_WEBDAV, server.url,
                "user", "test-server-password", writable = write)
            fun password() = "test-vault-password".encodeToByteArray()
            val secret = password()
            val failure = runCatching { vaults.openRemote(login(true), cache.root, secret, create = true) }.exceptionOrNull()
            val certificate = (failure as WebDavCertificateException).certificate
            assertTrue(secret.all { it == 0.toByte() })
            assertTrue(server.requests.isEmpty())
            val approval = mapOf(certificate.origin to certificate.base64Der)
            val open = login(true).withRememberedApproval(approval)
            val readOnly = login(false).withRememberedApproval(approval)
            val root = vaults.openRemote(open, cache.root, password(), create = true).root
            val id = root.ref.provider
            try {
                val provider = requireNotNull(vaults.lockbox(id))
                assertEquals(1, provider.catalog().formatVersion)
                vaults.allowScreenshots(id, true)
                assertTrue(runCatching {
                    vaults.openRemote(readOnly, cache.root, password(), create = false)
                }.exceptionOrNull() is IllegalStateException)
                val alias = RemoteVaultConnection.Lockbox(VaultKind.LOCKBOX_WEBDAV, server.url,
                    "another-user", "secret", writable = true).withRememberedApproval(approval)
                assertTrue(runCatching {
                    vaults.openRemote(alias, cache.root, password(), create = false)
                }.exceptionOrNull() is IllegalStateException)
                assertEquals(setOf(id), vaults.unlocked.value)
                val error = runCatching { provider.create(root.ref, "private.dat", false) }.exceptionOrNull()
                assertEquals(StorageFailureDetail.UncertainVaultCommit, (error as StorageException).detail)
                assertNull(vaults.lockbox(id))
                assertFalse(id in vaults.screenshotExceptions.value)
                assertTrue(id in cleared)
                assertTrue(registry.all.none { it.id == id })
                assertTrue(objects.keys.none { it.contains("private") })
                // A new, read-only session sees the one committed file.
                val fresh = FileVaults(registry, { false }, {}, elapsedMillis = { 0 })
                try {
                    val next = fresh.openRemote(readOnly, cache.root, password(), create = false).root
                    assertTrue(next.readOnly)
                    assertEquals(1, fresh.lockbox(next.ref.provider)?.catalog()?.formatVersion)
                    assertNotNull(fresh.lockbox(next.ref.provider)?.child(next.ref, "private.dat"))
                    assertEquals(2, commits.get())
                } finally { fresh.lock() }
            } finally { vaults.lock() }
        }
    }
}
