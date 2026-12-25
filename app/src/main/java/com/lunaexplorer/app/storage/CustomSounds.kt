package com.lunaexplorer.app.storage

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaScannerConnection
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.coroutines.resume

internal fun soundDirectory(type: Int): String = when {
    type and RingtoneManager.TYPE_RINGTONE != 0 -> Environment.DIRECTORY_RINGTONES
    type and RingtoneManager.TYPE_NOTIFICATION != 0 -> Environment.DIRECTORY_NOTIFICATIONS
    else -> Environment.DIRECTORY_ALARMS
}

internal class CustomSounds(context: Context) {
    private val application = context.applicationContext
    private val resolver = application.contentResolver

    suspend fun describe(uri: Uri): String = withContext(Dispatchers.IO) { soundInfo(uri).name }

    suspend fun install(uri: Uri, type: Int, verify: Boolean = false): Uri = withContext(Dispatchers.IO) {
        val sound = soundInfo(uri)
        val directory = soundDirectory(type)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) installToMediaStore(uri, sound, directory, verify)
        else installToPublicDirectory(uri, sound, directory, verify)
    }

    private data class SoundInfo(val name: String, val mimeType: String, val size: Long?)

    private fun soundInfo(uri: Uri): SoundInfo {
        val packageName = application.packageName
        val authority = uri.authority?.substringAfterLast('@')
        require(uri.scheme == ContentResolver.SCHEME_CONTENT && authority != null &&
            !authority.startsWith("$packageName.")) { "Choose an audio file" }

        var name: String? = null
        var size: Long? = null
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameColumn >= 0) name = cursor.getString(nameColumn)
                val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn).takeIf { it >= 0 }
            }
        }
        val types = MimeTypeMap.getSingleton()
        val extension = name?.substringAfterLast('.', "")?.lowercase()
        val mime = audioMime(resolver.getType(uri)) ?: audioMime(extension?.let(types::getMimeTypeFromExtension))
            ?: throw IllegalArgumentException("Choose an audio file")
        val filename = name?.takeIf { candidate ->
            candidate.isNotBlank() && !candidate.startsWith('.') && candidate.length <= 255 &&
                candidate.none { it in "/\\\"*:<>?|\u007f" || it.code < 32 }
        } ?: "Sound"
        val suffix = types.getExtensionFromMimeType(mime)
        val savedName = if (suffix == null || filename.substringAfterLast('.', "").isNotEmpty()) filename else "$filename.$suffix"
        return SoundInfo(savedName, mime, size)
    }

    private fun audioMime(mime: String?): String? = when {
        mime == "application/ogg" -> "audio/ogg"
        mime?.startsWith("audio/") == true && mime.length > 6 && '*' !in mime -> mime
        else -> null
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun installToMediaStore(uri: Uri, sound: SoundInfo, directory: String, verify: Boolean): Uri {
        val pending = resolver.insert(
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, sound.name)
                put(MediaStore.Audio.Media.MIME_TYPE, sound.mimeType)
                put(MediaStore.Audio.Media.RELATIVE_PATH, "$directory/")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            },
        ) ?: throw IOException("Could not create the sound")
        var published = false
        try {
            val expected = outputStream(pending).use { copy(uri, sound, it, verify) }
            if (expected != null) verifyCopy(expected, inputStream(pending))
            validateAudio { setDataSource(application, pending, null) }
            currentCoroutineContext().ensureActive()
            if (resolver.update(pending, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) },
                    null, null) != 1) throw IOException("Could not save the sound")
            published = true
            return canonical(pending)
        } finally {
            if (!published) runCatching { resolver.delete(pending, null, null) }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun installToPublicDirectory(uri: Uri, sound: SoundInfo, directory: String, verify: Boolean): Uri {
        val folder = Environment.getExternalStoragePublicDirectory(directory)
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Could not open the sound folder")
        val staged = File.createTempFile(".luna-sound-", ".partial", folder)
        var target: File? = null
        var published = false
        try {
            val expected = staged.outputStream().use { copy(uri, sound, it, verify) }
            if (expected != null) verifyCopy(expected, staged.inputStream())
            staged.inputStream().use { input -> validateAudio { setDataSource(input.fd) } }
            currentCoroutineContext().ensureActive()
            val destination = publish(staged, folder, sound.name)
            target = destination
            val scanned = withTimeoutOrNull(30_000) {
                suspendCancellableCoroutine<Uri?> { continuation ->
                    MediaScannerConnection.scanFile(application, arrayOf(destination.path), arrayOf(sound.mimeType)) { _, result ->
                        continuation.resume(result)
                    }
                }
            } ?: throw IOException("Android could not register the sound")
            currentCoroutineContext().ensureActive()
            published = true
            return canonical(scanned)
        } finally {
            staged.delete()
            if (!published) target?.delete()
        }
    }

    private fun publish(staged: File, folder: File, name: String): File {
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val extension = if (dot > 0) name.substring(dot) else ""
        var candidate = name
        var count = 1
        while (true) {
            val target = File(folder, candidate)
            try {
                Files.move(staged.toPath(), target.toPath())
                return target
            } catch (_: FileAlreadyExistsException) {
                candidate = "$base (${count++})$extension"
            }
        }
    }

    private fun canonical(uri: Uri): Uri = runCatching { resolver.canonicalize(uri) }.getOrNull() ?: uri

    private fun inputStream(uri: Uri): InputStream =
        resolver.openInputStream(uri) ?: throw IOException("Could not read the audio file")

    private fun outputStream(uri: Uri): OutputStream =
        resolver.openOutputStream(uri, "w") ?: throw IOException("Could not write the sound")

    private suspend fun copy(uri: Uri, sound: SoundInfo, output: OutputStream, verify: Boolean): ByteArray? {
        val digest = if (verify) MessageDigest.getInstance("SHA-256") else null
        val count = inputStream(uri).use { it.transfer(digest, output) }
        if (count == 0L || sound.size?.let { it != count } == true) throw IOException("Could not read the complete audio file")
        return digest?.digest()
    }

    private suspend fun verifyCopy(expected: ByteArray, input: InputStream) = input.use {
        val digest = MessageDigest.getInstance("SHA-256")
        it.transfer(digest)
        if (!digest.digest().contentEquals(expected)) throw IOException("Could not verify the saved sound")
    }

    private suspend fun InputStream.transfer(digest: MessageDigest?, output: OutputStream? = null): Long =
        suspendCancellableCoroutine { continuation ->
            // Closing an incoming document pipe lets cancellation stop a blocked read.
            continuation.invokeOnCancellation { runCatching { close() } }
            val buffer = ByteArray(128 * 1024)
            var length = 0L
            try {
                while (continuation.isActive) {
                    val count = read(buffer)
                    if (count < 0) break
                    digest?.update(buffer, 0, count)
                    output?.write(buffer, 0, count)
                    length += count
                }
                continuation.resume(length)
            } catch (error: Exception) {
                continuation.resumeWith(Result.failure(error))
            }
        }

    private fun validateAudio(load: MediaExtractor.() -> Unit) {
        val extractor = MediaExtractor()
        try {
            extractor.load()
            if ((0 until extractor.trackCount).none { audioMime(extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)) != null }) {
                throw IOException("Android could not read this audio format")
            }
        } catch (error: IOException) {
            throw IOException("Android could not read this audio format", error)
        } finally {
            extractor.release()
        }
    }
}
