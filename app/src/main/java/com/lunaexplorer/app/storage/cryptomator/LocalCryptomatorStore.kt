package com.lunaexplorer.app.storage.cryptomator

import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageFailureDetail.Delete
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

internal object LocalVaultFd {
    init { System.loadLibrary("luna_vault") }
    external fun directory(parent: Int, name: ByteArray): Int
    external fun regularFile(parent: Int, name: ByteArray): Int
    external fun renameExclusive(from: Int, source: ByteArray, to: Int, dest: ByteArray): Int
    external fun close(fd: Int)
}

private fun checked(fd: Int): Int {
    if (fd >= 0) return fd
    val reason = when (-fd) {
        2, 20 -> StorageError.NOT_FOUND
        1, 13, 30 -> StorageError.PERMISSION
        17, 39 -> StorageError.CONFLICT
        22, 38, 95 -> StorageError.UNSUPPORTED
        28 -> StorageError.NO_SPACE
        else -> StorageError.IO
    }
    throw StorageException(reason, "Vault storage operation failed (${-fd})")
}

private fun fdPath(fd: Int): Path = File("/proc/self/fd/$fd").toPath()
private fun syncDirectory(fd: Int) { FileChannel.open(fdPath(fd)).use { it.force(true) } }
private fun String.bytes() = encodeToByteArray(throwOnInvalidSequence = true)

// Holding every parent by descriptor prevents a replaced ciphertext directory from redirecting a write.
internal class LocalCryptomatorStore(backing: File) : CryptomatorStore {
    private var root = checked(LocalVaultFd.directory(-100, backing.canonicalPath.bytes()))
    override val writable = backing.canWrite()
    override val parallelFiles = true
    override var movable = true
        private set
    // A mounted filesystem can reject RENAME_NOREPLACE even when the kernel implements it.
    override var stageWrappers = false
        private set

    @Synchronized private fun directory(path: String): Int {
        check(root >= 0) { "Vault locked" }
        var fd = checked(LocalVaultFd.directory(root, ".".bytes()))
        try {
            if (path.isNotEmpty()) for (name in path.split('/')) {
                checkName(name)
                val child = checked(LocalVaultFd.directory(fd, name.bytes()))
                LocalVaultFd.close(fd)
                fd = child
            }
            return fd
        } catch (error: Throwable) {
            LocalVaultFd.close(fd)
            throw error
        }
    }

    private fun checkName(name: String) {
        require(name.isNotEmpty() && name != "." && name != ".." && '\u0000' !in name && '/' !in name)
    }

    private inline fun <T> at(path: String, action: (Int, String) -> T): T {
        val name = path.substringAfterLast('/')
        checkName(name)
        val fd = directory(path.substringBeforeLast('/', ""))
        try { return action(fd, name) }
        catch (_: NoSuchFileException) { throw StorageException(StorageError.NOT_FOUND, "Vault item unavailable") }
        catch (_: FileAlreadyExistsException) { throw StorageException(StorageError.CONFLICT, "Vault item already exists") }
        catch (_: DirectoryNotEmptyException) { throw StorageException(StorageError.CONFLICT, "Vault folder is not empty") }
        finally { LocalVaultFd.close(fd) }
    }

    private val BasicFileAttributes.version get() = "${fileKey()}:${lastModifiedTime()}:${size()}"

    private fun attrs(file: Path): CipherEntry {
        val attrs = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attrs.isRegularFile && !attrs.isDirectory) throw StorageException(StorageError.UNSUPPORTED, "Unsupported vault storage entry")
        return CipherEntry(file.fileName.toString(), attrs.isDirectory, attrs.size().takeIf { attrs.isRegularFile }, attrs.lastModifiedTime().toMillis(),
            attrs.version)
    }

    override fun stat(path: String): CipherEntry? {
        if (path.isEmpty()) return CipherEntry("", true, null, null)
        return try { at(path) { fd, name -> attrs(fdPath(fd).resolve(name)) } }
        catch (error: StorageException) { if (error.reason == StorageError.NOT_FOUND) null else throw error }
    }

    override fun list(path: String): List<CipherEntry> {
        val fd = directory(path)
        try { return Files.newDirectoryStream(fdPath(fd)).use { entries -> entries.map(::attrs) } }
        finally { LocalVaultFd.close(fd) }
    }

    override fun listDeletionContents(path: String) = list(path)

    override fun read(path: String, offset: Long, length: Long?, expectedVersion: String?): InputStream = at(path) { fd, name ->
        val file = checked(LocalVaultFd.regularFile(fd, name.bytes()))
        try {
            val opened = fdPath(file)
            if (expectedVersion != null && Files.readAttributes(opened, BasicFileAttributes::class.java).version != expectedVersion)
                throw StorageException(StorageError.CONFLICT, "Vault file changed")
            val stream = FileInputStream(opened.toFile())
            try { stream.channel.position(offset); stream } catch (error: Throwable) { stream.close(); throw error }
        } finally { LocalVaultFd.close(file) }
    }

    override fun mkdir(path: String) {
        at(path) { fd, name ->
            Files.createDirectory(fdPath(fd).resolve(name))
            syncDirectory(fd)
        }
    }

    override fun delete(path: String, directory: Boolean, expectedVersion: String?) {
        at(path) { fd, name ->
            val target = fdPath(fd).resolve(name)
            val seen = attrs(target)
            if (seen.directory != directory || expectedVersion != null && seen.version != expectedVersion)
                deleteConflict(Delete.CHANGED)
            try { Files.delete(target) } catch (_: DirectoryNotEmptyException) { deleteConflict(Delete.NOT_EMPTY) }
            syncDirectory(fd)
        }
    }

    private fun exclusiveRename(sourceFd: Int, source: String, destFd: Int, dest: String): Int {
        val result = LocalVaultFd.renameExclusive(sourceFd, source.bytes(), destFd, dest.bytes())
        if (result == 0) stageWrappers = movable
        if (result in setOf(-22, -38, -95)) {
            stageWrappers = false
            movable = false
        }
        return result
    }

    override fun move(from: String, to: String, directory: Boolean) {
        at(from) { sourceFd, source -> at(to) { destFd, dest ->
            checked(exclusiveRename(sourceFd, source, destFd, dest))
            syncDirectory(destFd)
            syncDirectory(sourceFd)
        } }
    }

    override fun write(path: String, replace: Boolean, expectedVersion: String?): VaultOutputStream {
        val name = path.substringAfterLast('/')
        checkName(name)
        val fd = directory(path.substringBeforeLast('/', ""))
        val parent = fdPath(fd)
        val staged = parent.resolve(".luna-${UUID.randomUUID()}.partial")
        val channel = try { FileChannel.open(staged, CREATE_NEW, WRITE, NOFOLLOW_LINKS) }
        catch (error: Throwable) { LocalVaultFd.close(fd); throw error }
        return object : VaultOutputStream() {
            private val output = Channels.newOutputStream(channel)
            private var closed = false
            override fun write(b: Int) = output.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = output.write(b, off, len)
            override fun close() = finish(true)
            override fun abort() = finish(false)
            private fun finish(publish: Boolean) {
                if (closed) return
                closed = true
                try {
                    channel.use { if (publish) it.force(true) }
                    if (!publish) return
                    val target = parent.resolve(name)
                    if (replace) {
                        if (expectedVersion != null && attrs(target).version != expectedVersion)
                            throw StorageException(StorageError.CONFLICT, "Vault file changed before writing")
                        Files.move(staged, target, ATOMIC_MOVE, REPLACE_EXISTING)
                    } else {
                        val result = exclusiveRename(fd, staged.fileName.toString(), fd, name)
                        if (result in setOf(-22, -38, -95)) {
                            FileChannel.open(target, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { dest ->
                                Files.newInputStream(staged, NOFOLLOW_LINKS).use { it.copyTo(Channels.newOutputStream(dest)) }
                                dest.force(true)
                            }
                        } else checked(result)
                    }
                    syncDirectory(fd)
                } catch (_: FileAlreadyExistsException) { throw StorageException(StorageError.CONFLICT, "Vault item already exists") }
                finally { try { Files.deleteIfExists(staged) } finally { LocalVaultFd.close(fd) } }
            }
        }
    }

    @Synchronized override fun close() {
        if (root >= 0) LocalVaultFd.close(root)
        root = -1
    }
}

internal fun cryptomatorPasswordConfig(config: ByteArray, keyFileDigest: ByteArray): ByteArray =
    sha256(config) + keyFileDigest

internal fun cryptomatorPasswordDigest(backing: File): ByteArray = LocalCryptomatorStore(backing).use { store ->
    val config = store.metadata(VAULT_FILE, 65536)
    val masterkey = store.metadata(KEY_FILE, 65536)
    sha256(cryptomatorPasswordConfig(config, sha256(masterkey)))
}

internal fun cryptomatorSettingsId(backing: File): String = LocalCryptomatorStore(backing).use { store ->
    "cryptomator:" + sha256(store.metadata(VAULT_FILE, 65536)).toHexString()
}
