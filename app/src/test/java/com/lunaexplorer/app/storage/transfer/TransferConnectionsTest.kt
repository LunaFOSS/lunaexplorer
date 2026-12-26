package com.lunaexplorer.app.storage.transfer

import com.lunaexplorer.core.OperationControl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TransferConnectionsTest {
    @Test fun `cancelling idle validation interrupts its probe without connecting again`() = runBlocking {
        val connector = FakeTransferConnector()
        val started = CountDownLatch(1)
        val closed = CountDownLatch(1)
        connector.sessionClosed = closed
        val remote = TransferConnector { account, credentials ->
            object : TransferClient by connector.connect(account, credentials) {
                override fun checkAfterIdle(): Boolean {
                    started.countDown()
                    check(closed.await(5, TimeUnit.SECONDS))
                    return false
                }
            }
        }
        val account = TransferAccount(id = "test", name = "Server", host = "test.local")
        val connections = TransferConnections(remote, { TransferCredentials() }, validateAfterMillis = 0)
        connections.acquire(account, currentCoroutineContext()).close()
        val control = OperationControl()
        val lookup = async(Dispatchers.IO + control) {
            connections.acquire(account, currentCoroutineContext()).close()
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        control.cancel()
        assertTrue(closed.await(3, TimeUnit.SECONDS))
        try { lookup.await(); error("Expected cancellation") } catch (_: CancellationException) { }
        assertEquals(1, connector.sessionsOpened.get())
        assertEquals(1, connector.sessionsClosed.get())
    }

    @Test fun `idle sessions close without another provider operation`() = runBlocking {
        val connector = FakeTransferConnector()
        val closed = CountDownLatch(1)
        connector.sessionClosed = closed
        val account = TransferAccount(id = "test", name = "Server", host = "test.local")
        val connections = TransferConnections(connector, { TransferCredentials(password = "secret") }, idleMillis = 20)
        connections.acquire(account, currentCoroutineContext()).close()
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        connections.acquire(account, currentCoroutineContext()).use { assertTrue(it.stat("")!!.directory) }
        assertEquals(2, connector.sessionsOpened.get())
        connections.disconnect(account.id)
        assertEquals(2, connector.sessionsClosed.get())
    }
}
