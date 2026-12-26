package com.lunaexplorer.app.storage.transfer

import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.OperationControl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import java.io.Closeable
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

// The lease cannot interrupt a peer that has not finished its handshake yet. Stop watching
// before handing the session to the pool, so a late cancellation can't close a new borrower's socket.
internal fun openTransferConnection(
    interrupt: () -> Unit, cleanup: () -> Unit = interrupt, open: () -> TransferClient,
): TransferClient {
    val control = OperationControl.current
    val opening = AtomicBoolean(true)
    val registration = control?.onCancelIo { if (opening.compareAndSet(true, false)) interrupt() }
    try {
        if (control?.cancelled == true) throw CancellationException("Connection cancelled")
        val client = open()
        opening.set(false)
        if (control?.cancelled == true) throw CancellationException("Connection cancelled")
        return client
    } catch (error: Exception) {
        try { cleanup() } catch (closing: Exception) { if (closing !== error) error.addSuppressed(closing) }
        if (control?.cancelled == true) throw CancellationException("Connection cancelled")
        throw error
    } finally {
        opening.set(false)
        registration?.close()
    }
}

// A probe or lookup can share its lease with later mutations. Even callbacks already
// dispatched to an I/O worker must become harmless before the next command starts.
internal inline fun <T> transferLookup(crossinline interrupt: () -> Unit, read: () -> T): T {
    val control = OperationControl.current ?: return read()
    if (control.cancelled) throw CancellationException("Lookup cancelled")
    val pending = AtomicBoolean(true)
    val registration = control.onCancelIo { if (pending.compareAndSet(true, false)) interrupt() }
    val result = try {
        read()
    } catch (error: Exception) {
        if (control.cancelled) throw CancellationException("Lookup cancelled")
        throw error
    } finally {
        pending.set(false)
        registration.close()
    }
    if (control.cancelled) throw CancellationException("Lookup cancelled")
    return result
}

internal class TransferConnections(
    private val connector: TransferConnector,
    private val credentials: (TransferAccount) -> TransferCredentials,
    private val idleMillis: Long = 60_000,
    private val validateAfterMillis: Long = 2_000,
) {
    private val lock = Any()
    private val sessions = mutableSetOf<Session>()
    private val idle = ArrayDeque<Session>()
    private val generations = mutableMapOf<String, Int>()

    fun acquire(account: TransferAccount, caller: CoroutineContext): Lease {
        val generation = synchronized(lock) { generations[account.id] ?: 0 }
        val login = credentials(account)
        while (true) {
            val session = synchronized(lock) {
                idle.firstOrNull { it.account == account }?.also {
                    idle.remove(it)
                    it.expiry?.cancel(false)
                    it.expiry = null
                }
            } ?: break
            val ready = try {
                if (System.nanoTime() - session.idleSince < TimeUnit.MILLISECONDS.toNanos(validateAfterMillis))
                    healthy(session)
                else transferLookup({ close(session, abort = true) }) { healthy(session, afterIdle = true) }
            } catch (cancelled: CancellationException) {
                close(session, abort = true)
                throw cancelled
            }
            if (ready) {
                val accepted = synchronized(lock) {
                    session in sessions && (generations[account.id] ?: 0) == generation
                }
                if (accepted) return Lease(session, caller)
            }
            close(session)
        }
        val session = Session(account, connector.connect(account, login))
        val accepted = synchronized(lock) {
            if ((generations[account.id] ?: 0) != generation) false else { sessions.add(session); true }
        }
        if (!accepted) {
            closeClient(session.client)
            throw StorageException(StorageError.DISCONNECTED, "The server connection was closed")
        }
        return Lease(session, caller)
    }

    fun disconnect(accountId: String) {
        val closing = synchronized(lock) {
            generations[accountId] = (generations[accountId] ?: 0) + 1
            sessions.filter { it.account.id == accountId }.onEach { remove(it) }
        }
        closing.forEach { closeClient(it.client) }
    }

    private fun release(session: Session) {
        if (!healthy(session)) { close(session); return }
        val retained = synchronized(lock) {
            if (session !in sessions || idle.size >= 4) false else {
                idle.addLast(session)
                session.idleSince = System.nanoTime()
                val epoch = ++session.idleEpoch
                session.expiry = reaper.schedule({ expire(session, epoch) }, idleMillis, TimeUnit.MILLISECONDS)
                true
            }
        }
        if (!retained) close(session)
    }

    private fun expire(session: Session, epoch: Long) {
        val removed = synchronized(lock) { if (session in idle && session.idleEpoch == epoch) remove(session) else false }
        if (removed) closeClient(session.client)
    }

    private fun close(session: Session, abort: Boolean = false) {
        val removed = synchronized(lock) { remove(session) }
        if (removed) closeClient(session.client, abort)
    }

    private fun remove(session: Session): Boolean {
        idle.remove(session)
        session.expiry?.cancel(false)
        session.expiry = null
        return sessions.remove(session)
    }

    private fun healthy(session: Session, afterIdle: Boolean = false) = try {
        if (afterIdle) session.client.checkAfterIdle() else session.client.alive()
    } catch (cancelled: CancellationException) {
        close(session)
        throw cancelled
    } catch (_: Exception) {
        false
    }

    internal class Session(val account: TransferAccount, val client: TransferClient) {
        var expiry: ScheduledFuture<*>? = null
        var idleSince = 0L
        var idleEpoch = 0L
    }

    inner class Lease internal constructor(private val session: Session, private val caller: CoroutineContext) : TransferClient by session.client {
        private val returned = AtomicBoolean()
        private var cancellation: AutoCloseable? = null

        fun cancelWithTransfer() {
            cancellation = OperationControl.current?.onCancelIo { discard() }
            if (returned.get()) cancellation?.close()
        }

        fun discard() {
            if (returned.compareAndSet(false, true)) {
                cancellation?.close()
                close(session, abort = true)
            }
        }

        fun closeAfter(resource: Closeable) {
            try { resource.close() } catch (error: Throwable) {
                discard()
                throw error
            } finally { close() }
        }

        override fun close() {
            if (returned.compareAndSet(false, true)) {
                cancellation?.close()
                if (caller.isActive && caller[OperationControl]?.cancelled != true) release(session)
                else close(session, abort = true)
            }
        }
    }

    private companion object {
        val reaper = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "Transfer idle connections").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        fun closeClient(client: TransferClient, abort: Boolean = false) {
            try { if (abort) client.abort() else client.close() }
            catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
        }
    }
}
