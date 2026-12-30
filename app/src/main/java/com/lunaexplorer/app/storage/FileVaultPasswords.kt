package com.lunaexplorer.app.storage

import com.lunaexplorer.app.storage.cryptomator.cryptomatorPasswordDigest
import com.lunaexplorer.app.storage.gocryptfs.gocryptfsConfigDigest
import com.lunaexplorer.app.storage.lockbox.lockboxPasswordConfig
import kotlinx.serialization.Serializable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import javax.crypto.Cipher

private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

internal fun vaultPasswordFolderId(canonicalPath: String): String? = vaultPasswordId(canonicalPath, containerFile = false)

internal fun vaultPasswordId(canonicalPath: String, containerFile: Boolean): String? =
    vaultPasswordId(canonicalPath, if (containerFile) VaultKind.LUNACRYPT else VaultKind.GOCRYPTFS)

internal fun vaultPasswordId(canonicalPath: String, kind: VaultKind): String? = try {
    val identity = when (kind) {
        VaultKind.GOCRYPTFS, VaultKind.CRYPTOMATOR -> canonicalPath
        VaultKind.LUNACRYPT -> "luna.filevault.lunacrypt.path.v1\u0000$canonicalPath"
        VaultKind.LOCKBOX_LOCAL -> "luna.filevault.lunalockbox.path.v1\u0000$canonicalPath"
        else -> throw IllegalArgumentException("Expected a local vault")
    }
    sha256(identity.encodeToByteArray(throwOnInvalidSequence = true)).toHexString()
} catch (_: CharacterCodingException) { null }

private fun legacyFolderKind(folder: File): VaultKind =
    if (!Files.isRegularFile(folder.resolve("gocryptfs.conf").toPath(), NOFOLLOW_LINKS) &&
        Files.isRegularFile(folder.resolve("vault.cryptomator").toPath(), NOFOLLOW_LINKS)) VaultKind.CRYPTOMATOR else VaultKind.GOCRYPTFS

internal fun File.vaultPasswordBacking(kind: VaultKind): File {
    if (kind != VaultKind.LOCKBOX_LOCAL) return canonicalFile
    val direct = try { isAbsolute && canonicalFile == this } catch (_: IOException) { false } catch (_: SecurityException) { false }
    if (!direct) throw IOException("Choose a directly accessible LunaLockbox folder without links")
    return this
}

internal fun folderPasswordDigest(folder: File, kind: VaultKind): ByteArray = when (kind) {
    VaultKind.GOCRYPTFS -> gocryptfsConfigDigest(folder)
    VaultKind.CRYPTOMATOR -> cryptomatorPasswordDigest(folder)
    VaultKind.LOCKBOX_LOCAL -> lockboxPasswordConfig(folder).let { config ->
        try { sha256(config) } finally { config.fill(0) }
    }
    else -> throw IllegalArgumentException("Expected a local vault folder")
}

internal const val CRYPTOMATOR_PASSWORD_FORMAT = "cryptomator"
internal const val GOCRYPTFS_PASSWORD_FORMAT = "gocryptfs"
internal const val LUNACRYPT_PASSWORD_FORMAT = "lunacrypt"
internal const val LOCKBOX_PASSWORD_FORMAT = "lunalockbox"
internal val VaultKind.localPasswordFormat get() = when (this) {
    VaultKind.GOCRYPTFS -> GOCRYPTFS_PASSWORD_FORMAT
    VaultKind.CRYPTOMATOR -> CRYPTOMATOR_PASSWORD_FORMAT
    VaultKind.LUNACRYPT -> LUNACRYPT_PASSWORD_FORMAT
    VaultKind.LOCKBOX_LOCAL -> LOCKBOX_PASSWORD_FORMAT
    else -> null
}

private const val MAX_PASSWORD = 1 shl 20
private const val MAX_NATIVE_PASSWORD = 4096
private val DIGEST_HEX = Regex("[0-9a-f]{64}")

private fun maxPassword(format: String) = when (format) {
    LUNACRYPT_PASSWORD_FORMAT, LOCKBOX_PASSWORD_FORMAT -> MAX_NATIVE_PASSWORD
    GOCRYPTFS_PASSWORD_FORMAT, CRYPTOMATOR_PASSWORD_FORMAT -> MAX_PASSWORD
    else -> 0
}

@Serializable
data class VaultPasswordTransfer(val format: String, val folderId: String, val configDigest: String, val password: String) {
    fun valid(): Boolean {
        val max = maxPassword(format)
        if (!DIGEST_HEX.matches(folderId) || !DIGEST_HEX.matches(configDigest) || password.length !in 1..max) return false
        val bytes = try { password.encodeToByteArray(throwOnInvalidSequence = true) }
        catch (_: CharacterCodingException) { return false }
        return try { bytes.size <= max } finally { bytes.fill(0) }
    }

    override fun toString(): String = "VaultPasswordTransfer"
}

internal class VaultPasswordImportException(val imported: Int, cause: IOException) :
    IOException("Imported $imported vault passwords before the write failed", cause)

internal class SavedFileVaultPassword(val password: ByteArray, val configDigest: ByteArray, val format: String = GOCRYPTFS_PASSWORD_FORMAT) {
    fun matchesConfig(contents: ByteArray): Boolean = MessageDigest.isEqual(configDigest, sha256(contents))
}

internal class FileVaultPasswords(
    private val directory: File,
    private val keys: VaultKeys,
    private val currentConfig: ((File) -> ByteArray)? = null,
) {
    private fun record(canonicalPath: String, kind: VaultKind): File = File(directory,
        requireNotNull(vaultPasswordId(canonicalPath, kind)) { if (kind == VaultKind.LUNACRYPT) "Invalid vault path" else "Invalid vault folder" })

    fun hasSaved(backing: File, containerFile: Boolean = false): Boolean =
        hasSaved(backing, if (containerFile) VaultKind.LUNACRYPT else VaultKind.GOCRYPTFS)

    fun hasSaved(backing: File, kind: VaultKind): Boolean = hasSavedAt(backing.vaultPasswordBacking(kind).path, kind)

    @Synchronized fun hasSavedAt(canonicalPath: String, kind: VaultKind = VaultKind.GOCRYPTFS): Boolean =
        Files.isRegularFile(record(canonicalPath, kind).toPath(), NOFOLLOW_LINKS)

    @Synchronized fun hasAny(includeStaged: Boolean = true): Boolean = directory.list()?.any {
        if (includeStaged) recordId(it) != null else DIGEST_HEX.matches(it)
    } == true

    @Synchronized fun save(backing: File, configContents: ByteArray, password: ByteArray, kind: VaultKind = legacyFolderKind(backing)) {
        require(kind != VaultKind.LUNACRYPT && !kind.remote) { "Expected a local vault folder" }
        val format = requireNotNull(kind.localPasswordFormat)
        require(password.size in 1..maxPassword(format)) { "Password cannot be saved at this size" }
        val folder = backing.vaultPasswordBacking(kind)
        val config = sha256(configContents)
        checkConfig(folder, config, kind)
        saveRecord(record(folder.path, kind), config, password, format)
    }

    @Synchronized fun saveLunaCrypt(backing: File, configDigest: ByteArray, password: ByteArray) {
        require(backing.isAbsolute && '\u0000' !in backing.path && configDigest.size == DIGEST_BYTES) { "Invalid vault identity" }
        require(password.size in 1..MAX_NATIVE_PASSWORD) { "Password cannot be saved at this size" }
        // The mounted vault already resolved this path before opening it.
        saveRecord(record(backing.path, VaultKind.LUNACRYPT), configDigest, password, LUNACRYPT_PASSWORD_FORMAT)
    }

    private fun saveRecord(file: File, config: ByteArray, password: ByteArray, format: String) {
        val staging = stage(file, config, password, format)
        try { publish(staging, file) } finally { Files.deleteIfExists(staging) }
    }

    private fun stage(file: File, config: ByteArray, password: ByteArray, format: String): Path {
        val bytes = withCipher(Cipher.ENCRYPT_MODE, null, file, config, format) { cipher ->
            val iv = cipher.iv
            check(iv.size == IV_BYTES) { "Invalid vault cipher" }
            val type: Byte = when (format) {
                GOCRYPTFS_PASSWORD_FORMAT -> 1
                CRYPTOMATOR_PASSWORD_FORMAT -> 2
                LUNACRYPT_PASSWORD_FORMAT -> 3
                LOCKBOX_PASSWORD_FORMAT -> 4
                else -> error("Invalid vault password format")
            }
            byteArrayOf(type) + config + iv + cipher.doFinal(password)
        }
        Files.createDirectories(directory.toPath())
        val staging = Files.createTempFile(directory.toPath(), file.name + "-", ".writing")
        var ready = false
        try {
            FileChannel.open(staging, StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { channel ->
                Channels.newOutputStream(channel).write(bytes)
                channel.force(true)
            }
            ready = true
            return staging
        } finally {
            if (!ready) Files.deleteIfExists(staging)
        }
    }

    private fun publish(staging: Path, destination: File) {
        Files.move(staging, destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    @Synchronized fun read(backing: File, kind: VaultKind = legacyFolderKind(backing)): SavedFileVaultPassword {
        require(kind != VaultKind.LUNACRYPT && !kind.remote) { "Expected a local vault folder" }
        val folder = backing.vaultPasswordBacking(kind)
        return readRecord(record(folder.path, kind), kind, folder)
    }

    // The native unlock checks the digest on the same descriptor it uses for the password.
    @Synchronized fun readLunaCrypt(canonicalPath: String): SavedFileVaultPassword =
        readRecord(record(canonicalPath, VaultKind.LUNACRYPT), VaultKind.LUNACRYPT)

    private fun readRecord(file: File, kind: VaultKind? = null, backing: File? = null): SavedFileVaultPassword {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) throw IOException("No saved vault password")
        Files.newByteChannel(file.toPath(), StandardOpenOption.READ, NOFOLLOW_LINKS).use { channel ->
            val input = DataInputStream(Channels.newInputStream(channel))
            val length = channel.size()
            val format = when (input.read()) {
                1 -> GOCRYPTFS_PASSWORD_FORMAT
                2 -> CRYPTOMATOR_PASSWORD_FORMAT
                3 -> LUNACRYPT_PASSWORD_FORMAT
                4 -> LOCKBOX_PASSWORD_FORMAT
                else -> throw IOException("Invalid saved vault password")
            }
            if (length !in (HEADER + TAG_BYTES + 1L)..(HEADER + TAG_BYTES + maxPassword(format).toLong()) ||
                kind != null && kind.localPasswordFormat != format)
                throw IOException("Invalid saved vault password")
            val config = ByteArray(DIGEST_BYTES).also(input::readFully)
            if (backing != null) checkConfig(backing, config, requireNotNull(kind))
            val iv = ByteArray(IV_BYTES).also(input::readFully)
            val ciphertext = ByteArray(length.toInt() - HEADER).also(input::readFully)
            if (input.read() != -1) throw IOException("Invalid saved vault password")
            return SavedFileVaultPassword(withCipher(Cipher.DECRYPT_MODE, iv, file, config, format) { it.doFinal(ciphertext) }, config, format)
        }
    }

    @Synchronized fun exportCredentials(locations: List<RememberedVault>? = null): List<VaultPasswordTransfer> {
        if (!directory.exists()) return emptyList()
        val files = directory.listFiles() ?: throw IOException("Cannot read saved vault passwords")
        val included = locations?.filter { it.hasLocalPasswordIdentity }?.groupBy { it.localPasswordId }
        return files.filter { DIGEST_HEX.matches(it.name) && (included == null || it.name in included) }.sortedBy { it.name }.mapNotNull { file ->
            val saved = readRecord(file)
            try {
                VaultPasswordTransfer(saved.format, file.name, saved.configDigest.toHexString(),
                    saved.password.decodeToString(throwOnInvalidSequence = true)).takeIf { transfer ->
                    included == null || included[file.name].orEmpty().any { it.matches(transfer) }
                }
            } finally { saved.password.fill(0) }
        }
    }

    @Synchronized fun importCredentials(records: List<VaultPasswordTransfer>) {
        val seen = mutableSetOf<String>()
        require(records.all { it.valid() && seen.add(it.folderId) }) { "Invalid saved vault credentials" }
        val staged = mutableListOf<Pair<Path, File>>()
        var imported = 0
        try {
            for (record in records) {
                val file = File(directory, record.folderId)
                val password = record.password.encodeToByteArray(throwOnInvalidSequence = true)
                try { staged.add(stage(file, record.configDigest.hexToByteArray(), password, record.format) to file) }
                finally { password.fill(0) }
            }
            for ((staging, file) in staged) {
                publish(staging, file)
                imported++
            }
        } catch (error: IOException) {
            throw VaultPasswordImportException(imported, error)
        } finally {
            for ((staging, _) in staged) Files.deleteIfExists(staging)
        }
    }

    private fun checkConfig(folder: File, config: ByteArray, kind: VaultKind) {
        val current = currentConfig?.invoke(folder) ?: folderPasswordDigest(folder, kind)
        if (!MessageDigest.isEqual(config, current)) throw IOException("Vault configuration changed. Enter the vault password.")
    }

    private fun <T> withCipher(mode: Int, iv: ByteArray?, file: File, config: ByteArray, format: String, block: (Cipher) -> T): T = try {
        val cipher = keys.cipher(mode, locked = true, iv = iv)
        val domain = when (format) {
            GOCRYPTFS_PASSWORD_FORMAT -> DOMAIN
            CRYPTOMATOR_PASSWORD_FORMAT -> CRYPTOMATOR_DOMAIN
            LUNACRYPT_PASSWORD_FORMAT -> LUNACRYPT_DOMAIN
            LOCKBOX_PASSWORD_FORMAT -> LOCKBOX_DOMAIN
            else -> error("Invalid vault password format")
        }
        cipher.updateAAD(domain + file.name.toByteArray(Charsets.US_ASCII) + config)
        block(cipher)
    } catch (error: Exception) {
        if (keys.needsPerson(error)) throw VaultLocked()
        throw VaultUnreadable("Saved vault password is unavailable", error)
    }

    fun forget(backing: File, kind: VaultKind = VaultKind.GOCRYPTFS) =
        forgetAt(backing.vaultPasswordBacking(kind).path, kind)

    @Synchronized fun snapshot(canonicalPath: String, kind: VaultKind): () -> Unit {
        val file = VaultRecordFile(record(canonicalPath, kind))
        val previous = file.read()
        return {
            synchronized(this) {
                if (!previous.contentEquals(file.read())) {
                    if (previous == null) file.delete() else file.write(previous)
                }
            }
        }
    }

    @Synchronized fun forgetAt(canonicalPath: String, kind: VaultKind) =
        removeRecords(record(canonicalPath, kind).name)

    @Synchronized fun forgetAll() = removeRecords(null)

    private fun removeRecords(id: String?) {
        if (!directory.exists()) return
        val files = directory.listFiles() ?: throw IOException("Cannot read saved vault passwords")
        for (file in files) {
            val owner = recordId(file.name) ?: continue
            if (id == null || id == owner) Files.deleteIfExists(file.toPath())
        }
    }

    private fun recordId(name: String): String? =
        (if (name.endsWith(".writing")) name.substringBefore('-') else name).takeIf(DIGEST_HEX::matches)

    private companion object {
        val DOMAIN = "luna.filevault.password.v1".toByteArray(Charsets.US_ASCII)
        val CRYPTOMATOR_DOMAIN = "luna.filevault.cryptomator.password.v1".toByteArray(Charsets.US_ASCII)
        val LUNACRYPT_DOMAIN = "luna.filevault.lunacrypt.password.v1".toByteArray(Charsets.US_ASCII)
        val LOCKBOX_DOMAIN = "luna.filevault.lunalockbox.password.v1".toByteArray(Charsets.US_ASCII)
        const val DIGEST_BYTES = 32
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
        const val HEADER = 1 + DIGEST_BYTES + IV_BYTES
    }
}
