package com.lunaexplorer.app.storage.lockbox

import android.os.Environment
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import java.io.File
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class LocalLockboxInstrumentedTest {
    @Suppress("DEPRECATION")
    @Test fun publicDownloadsVaultCanPublishTaggedFilesAndReopenReadOnly() {
        // App-specific external storage can bypass the shared-storage FUSE mount.
        assumeTrue(Environment.isExternalStorageManager())
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        assumeTrue(downloads.isDirectory && downloads.canWrite())
        val folder = downloads.resolve("luna-lockbox-test-${UUID.randomUUID()}")
        check(folder.mkdir())
        val original = folder.identity()
        val created = mutableMapOf<File, Pair<Long, Long>>()
        val cleanup = AutoCloseable {
            if (folder.identity() == original) {
                for ((file, identity) in created) {
                    if (file.exists() && file.identity() == identity) check(file.delete())
                }
                check(folder.delete())
            }
        }
        cleanup.use {
            val local = LocalLockboxStore(folder, writable = true)
            val tracked = object : LockboxStore by local {
                override fun create(name: String, bytes: ByteArray) {
                    local.create(name, bytes)
                    val file = folder.resolve(name)
                    created[file] = file.identity()
                }

                override fun publish(expected: ByteArray?, bytes: ByteArray): ByteArray {
                    val lock = folder.resolve(".publish.lock")
                    val newLock = !lock.exists()
                    try {
                        val revision = local.publish(expected, bytes)
                        val head = folder.resolve(LOCKBOX_HEAD)
                        created[head] = head.identity()
                        return revision
                    } finally {
                        if (newLock && lock.isFile) created[lock] = lock.identity()
                    }
                }
            }
            val path = "album/photo.bin"
            val content = ByteArray(4096) { it.toByte() }
            fun password() = "synthetic test password".encodeToByteArray()
            NativeLockbox(tracked).use { vault ->
                vault.open(password(), create = true)
                vault.add(path, content.size.toLong(), content.inputStream(), listOf("winter"))
                vault.setTags(path, listOf("winter", "portrait_(series)", "blue sky"))
            }
            NativeLockbox(LocalLockboxStore(folder, writable = false)).use { vault ->
                vault.open(password(), create = false)
                assertEquals(1, vault.formatVersion())
                assertEquals(path, vault.search("winter tag=\"portrait_(series)\" tag=\"blue sky\"").single().path)
                val result = ByteArray(content.size)
                assertEquals(content.size, vault.read(path, 0L, result, 0, result.size))
                assertArrayEquals(content, result)
                val failure = runCatching { vault.setTags(path, emptyList()) }.exceptionOrNull()
                assertEquals(LockboxException.READ_ONLY, (failure as? LockboxException)?.code)
            }
        }
    }

    private fun File.identity() = Os.lstat(path).let { it.st_dev to it.st_ino }
}
