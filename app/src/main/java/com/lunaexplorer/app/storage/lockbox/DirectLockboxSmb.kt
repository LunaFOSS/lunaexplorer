package com.lunaexplorer.app.storage.lockbox

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.FileInformationClass
import com.hierynomus.msfscc.FileSystemInformationClass
import com.hierynomus.msfscc.fileinformation.FileInformationFactory
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2Packet
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mssmb2.messages.SMB2Close
import com.hierynomus.mssmb2.messages.SMB2QueryDirectoryRequest
import com.hierynomus.mssmb2.messages.SMB2QueryDirectoryRequest.SMB2QueryDirectoryFlags
import com.hierynomus.mssmb2.messages.SMB2QueryDirectoryResponse
import com.hierynomus.mssmb2.messages.SMB2QueryInfoRequest.SMB2QueryInfoType
import com.hierynomus.protocol.commons.buffer.Buffer
import com.hierynomus.protocol.commons.buffer.Endian
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.paths.PathResolver
import com.hierynomus.smbj.share.DiskEntry
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/** One direct, encrypted channel per vault. Never reuse a browsing session or follow referrals. */
internal class DirectLockboxShare(
    private val location: LockboxSmbLocation,
    private val username: String,
    password: String,
) : LockboxSmbShare {
    init {
        require(LockboxSmbLocation.validAccount(username) && password.isNotEmpty() &&
            '\u0000' !in password && password.toByteArray().also { it.fill(0) }.size <= 4096) { "Invalid SMB credentials" }
    }

    private val secret = password.toCharArray()
    private var channel: Channel? = null
    private var closed = false

    @Synchronized override fun begin() {
        if (closed) throw LockboxException(LockboxException.CLOSED)
        if (channel?.socket?.isClosed != false) channel = Channel(location)
    }

    @Synchronized override fun cancel() {
        // Break blocked connect, negotiation and IO without waiting for SMBJ client locks.
        val previous = channel
        channel = null
        try { previous?.socket?.close() } catch (_: IOException) { }
    }

    @Synchronized override fun close() {
        closed = true
        secret.fill('\u0000')
        cancel()
    }

    private fun disk(): DiskShare {
        val link: Channel
        val credentials: AuthenticationContext
        synchronized(this) {
            link = channel ?: throw LockboxException(LockboxException.CLOSED)
            link.disk?.let { return it }
            credentials = AuthenticationContext(username.substringAfter('\\'), secret, username.substringBefore('\\', ""))
        }
        try {
            val client = SMBClient(SmbConfig.builder()
                .withDialects(SMB2Dialect.SMB_3_1_1)
                .withSigningRequired(true)
                .withEncryptData(true)
                .withDfsEnabled(false)
                .withSocketFactory(link)
                .withTimeout(30, TimeUnit.SECONDS)
                .withSoTimeout(0, TimeUnit.MILLISECONDS)
                .build())
            val connection = client.connect(location.host, location.port)
            check(connection.negotiatedProtocol.dialect == SMB2Dialect.SMB_3_1_1)
            val session = connection.authenticate(credentials)
            check(!session.isGuest && !session.isAnonymous && session.shouldEncryptData())
            val disk = session.connectShare(location.share) as DiskShare
            check(!disk.treeConnect.isDfsShare)
            // Even with DFS disabled the default resolver can follow a server-provided symlink.
            return DiskShare(disk.smbPath, disk.treeConnect, PathResolver.LOCAL).also { link.disk = it }
        } catch (_: Exception) {
            cancel()
            throw LockboxException(LockboxException.UNAVAILABLE)
        } finally {
            credentials.password.fill('\u0000')
        }
    }

    override fun prepareFolder() {
        val disk = disk()
        fun open(disposition: SMB2CreateDisposition) = disk.openDirectory(
            location.folder, EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL, disposition,
            EnumSet.of(SMB2CreateOptions.FILE_DIRECTORY_FILE, SMB2CreateOptions.FILE_OPEN_REPARSE_POINT))
        val directory = try {
            open(SMB2CreateDisposition.FILE_OPEN)
        } catch (error: SMBApiException) {
            if (location.folder.isEmpty() || error.status != NtStatus.STATUS_OBJECT_NAME_NOT_FOUND) throw error
            open(SMB2CreateDisposition.FILE_CREATE)
        }
        try {
            directory.checkedLength()
            if (directory.any { it.fileName != "." && it.fileName != ".." }) throw LockboxException(LockboxException.CONFLICT)
        } finally {
            directory.confirmClose()
        }
    }

    override fun list(visit: (String, LockboxSmbIdentity) -> Unit) {
        val folder = disk().openDirectory(location.folder, EnumSet.of(AccessMask.GENERIC_READ), null,
            SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN,
            EnumSet.of(SMB2CreateOptions.FILE_DIRECTORY_FILE, SMB2CreateOptions.FILE_OPEN_REPARSE_POINT))
        try {
            folder.checkedLength()
            val volume = folder.volumeIdentity()
            val tree = folder.diskShare.treeConnect
            val session = tree.session
            var previous: ByteArray? = null
            // SMBJ's directory iterator treats repeated pages as EOF. Cleanup requires a confirmed end.
            while (true) {
                val flags = if (previous == null) EnumSet.of(SMB2QueryDirectoryFlags.SMB2_RESTART_SCANS)
                    else EnumSet.noneOf(SMB2QueryDirectoryFlags::class.java)
                val request = SMB2QueryDirectoryRequest(SMB2Dialect.SMB_3_1_1, session.sessionId, tree.treeId,
                    folder.fileId, FileInformationClass.FileIdFullDirectoryInformation, flags, 0L, "*", PAGE_SIZE)
                val response = session.send<SMB2Packet>(request).get(30, TimeUnit.SECONDS)
                val status = response.header.statusCode
                if (status == NtStatus.STATUS_NO_MORE_FILES.value && previous != null) break
                if (status != NtStatus.STATUS_SUCCESS.value || response !is SMB2QueryDirectoryResponse)
                    throw LockboxException(LockboxException.UNAVAILABLE)
                val page = response.outputBuffer
                if (page.contentEquals(previous)) throw LockboxException(LockboxException.CORRUPT)
                visitSmbObjects(page, volume, visit)
                previous = page
            }
        } finally {
            folder.confirmClose()
        }
    }

    override fun confirmRemoved(name: String) {
        val file = try {
            disk().openFile(location.path(name), EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE, SMB2CreateOptions.FILE_OPEN_REPARSE_POINT))
        } catch (error: SMBApiException) {
            if (error.status == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND) return
            throw LockboxException(LockboxException.UNAVAILABLE)
        }
        file.confirmClose()
        throw LockboxException(LockboxException.CONFLICT)
    }

    override fun open(name: String, create: Boolean, forRemoval: Boolean): LockboxSmbFile {
        require(!create || !forRemoval)
        val file = try {
            disk().openFile(
                location.path(name),
                when {
                    create -> EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE, AccessMask.DELETE)
                    forRemoval -> EnumSet.of(AccessMask.GENERIC_READ, AccessMask.DELETE)
                    else -> EnumSet.of(AccessMask.GENERIC_READ)
                },
                null,
                if (create || forRemoval) EnumSet.noneOf(SMB2ShareAccess::class.java) else SMB2ShareAccess.ALL,
                if (create) SMB2CreateDisposition.FILE_CREATE else SMB2CreateDisposition.FILE_OPEN,
                EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE, SMB2CreateOptions.FILE_OPEN_REPARSE_POINT),
            )
        } catch (error: SMBApiException) {
            throw LockboxException(when (error.status) {
                NtStatus.STATUS_OBJECT_NAME_COLLISION, NtStatus.STATUS_DELETE_PENDING -> LockboxException.CONFLICT
                NtStatus.STATUS_OBJECT_NAME_NOT_FOUND, NtStatus.STATUS_OBJECT_PATH_NOT_FOUND -> LockboxException.NOT_FOUND
                else -> LockboxException.UNAVAILABLE
            })
        }
        return DirectFile(file, location, name)
    }

    /** No implicit reconnect, alternate host or proxy, including during cancellation. */
    private class Channel(private val location: LockboxSmbLocation) : SocketFactory() {
        val socket = Socket(Proxy.NO_PROXY)
        var disk: DiskShare? = null

        override fun createSocket(host: String, port: Int): Socket {
            if (host != location.host || port != location.port || socket.isConnected || socket.isClosed) throw IOException()
            socket.connect(InetSocketAddress(host, port), 30_000)
            return socket
        }

        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = throw IOException()
        override fun createSocket(host: InetAddress, port: Int): Socket = throw IOException()
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = throw IOException()
    }
}

private class DirectFile(
    private val file: SmbFile,
    private val location: LockboxSmbLocation,
    private val name: String,
) : LockboxSmbFile {
    override val length: Long get() = file.checkedLength()

    override fun identity(): LockboxSmbIdentity {
        val information = file.fileInformation
        val basic = information.basicInformation
        val standard = information.standardInformation
        if (standard.numberOfLinks != 1L || standard.isDirectory || standard.isDeletePending ||
            information.nameInformation.substringAfterLast('\\') != name) throw LockboxException(LockboxException.CONFLICT)
        return LockboxSmbIdentity(file.volumeIdentity(), information.internalInformation.indexNumber, standard.endOfFile,
            basic.creationTime.windowsTimeStamp, basic.lastWriteTime.windowsTimeStamp, basic.changeTime.windowsTimeStamp,
            basic.fileAttributes)
    }

    override fun read(bytes: ByteArray, offset: Int, size: Int): Int = file.read(bytes, offset.toLong(), 0, size)

    override fun write(bytes: ByteArray) {
        if (file.write(bytes, 0L) != bytes.size.toLong()) throw LockboxException(LockboxException.UNAVAILABLE)
    }

    override fun flush() = file.flush()
    override fun discard() = file.deleteOnClose()
    override fun close() = file.confirmClose()

    override fun renameToHead(replace: Boolean) {
        try {
            file.rename(location.path(LOCKBOX_HEAD), replace)
        } catch (error: SMBApiException) {
            throw LockboxException(when (error.status) {
                NtStatus.STATUS_OBJECT_NAME_COLLISION -> LockboxException.CONFLICT
                NtStatus.STATUS_ACCESS_DENIED, NtStatus.STATUS_SHARING_VIOLATION -> LockboxException.UNAVAILABLE
                else -> LockboxException.COMMIT_UNCERTAIN
            })
        }
    }
}

private const val PAGE_SIZE = 64 * 1024

private fun DiskEntry.volumeIdentity(): ByteArray {
    val bytes = diskShare.queryInfo(fileId, SMB2QueryInfoType.SMB2_0_INFO_FILESYSTEM, null, null,
        FileSystemInformationClass.FileFsVolumeInformation).outputBuffer
    // FileFsVolumeInformation begins with the volume creation time and serial number.
    if (bytes.size < 18 || ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(12) !in 0..bytes.size - 18)
        throw LockboxException(LockboxException.CORRUPT)
    return bytes.copyOf(12)
}

internal fun visitSmbObjects(page: ByteArray, volume: ByteArray, visit: (String, LockboxSmbIdentity) -> Unit) {
    if (page.size !in 80..PAGE_SIZE) throw LockboxException(LockboxException.CORRUPT)
    val buffer = Buffer.PlainBuffer(page, Endian.LE)
    val data = ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN)
    while (true) {
        val start = buffer.rpos()
        val left = page.size - start
        // FILE_ID_FULL_DIR_INFORMATION has an 80-byte header and 8-byte record alignment.
        if (left < 80) throw LockboxException(LockboxException.CORRUPT)
        val next = data.getInt(start)
        val nameBytes = data.getInt(start + 60)
        if (nameBytes !in 2..left - 80 || nameBytes % 2 != 0) throw LockboxException(LockboxException.CORRUPT)
        val extent = if (next == 0) left else next
        if (extent !in (80 + nameBytes)..(87 + nameBytes) || next != 0 && (next % 8 != 0 || next > left - 80))
            throw LockboxException(LockboxException.CORRUPT)
        val entry = FileInformationFactory.parseFileIdFullDirectoryInformation(buffer)
        visit(entry.fileName, LockboxSmbIdentity(volume, entry.fileId, entry.endOfFile, entry.creationTime.windowsTimeStamp,
            entry.lastWriteTime.windowsTimeStamp, entry.changeTime.windowsTimeStamp, entry.fileAttributes))
        if (next == 0) return
        buffer.rpos(start + next)
    }
}

private fun DiskEntry.checkedLength(): Long {
    val info = fileInformation
    if (info.basicInformation.fileAttributes and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value != 0L)
        throw LockboxException(LockboxException.CORRUPT)
    return info.standardInformation.endOfFile
}

private fun DiskEntry.confirmClose() {
    // SMBJ's ordinary close accepts STATUS_FILE_CLOSED. Publication needs a positive acknowledgement.
    try {
        val tree = diskShare.treeConnect
        val session = tree.session
        val request = SMB2Close(SMB2Dialect.SMB_3_1_1, session.sessionId, tree.treeId, fileId)
        val response = session.send<SMB2Packet>(request).get(30, TimeUnit.SECONDS)
        check(response is SMB2Close && response.header.statusCode == NtStatus.STATUS_SUCCESS.value)
    } catch (_: Exception) {
        throw LockboxException(LockboxException.UNAVAILABLE)
    }
}
