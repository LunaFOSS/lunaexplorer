package com.lunaexplorer.app.storage

import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.PathAddressable
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.StorageRoot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

internal class ClipFiles(private val directory: File, probe: PathProbe = SystemProbe) {
    private val rendering = File(directory, "rendering")
    private val queued = File(directory, "queued")
    private val preparing = mutableSetOf<File>()
    private var prepared = false
    val local = LocalStorageProvider(
        listOf(LocalRoot("exports", "Video clips", queued, hidden = true)),
        probe = probe,
        id = "video-clips",
    )
    val provider: StorageProvider = object : StorageProvider by local, PathAddressable by local {
        override suspend fun roots(): List<StorageRoot> = emptyList()
    }

    // Luna's app data can also contain files the user placed here. Never recurse or follow links.
    private fun File.realFolder() = Files.isDirectory(toPath(), NOFOLLOW_LINKS)

    private fun prepareFolder(folder: File) {
        check((directory.realFolder() || directory.mkdirs()) && (folder.realFolder() || folder.mkdir())) {
            "Could not prepare the clip folder"
        }
    }

    private fun owned(file: File) = directory.realFolder() && file.parentFile?.realFolder() == true &&
        CLIP_NAME.matches(file.name) && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)

    private fun cleanupCandidates(folder: File): List<File> {
        if (!directory.realFolder() || !folder.realFolder()) return emptyList()
        return folder.listFiles().orEmpty().filter { it !in preparing && CLIP_NAME.matches(it.name) }
    }

    private fun clearAbandonedRenders() {
        if (!prepared) {
            // A dead viewer cannot finish a render; queued clips belong to the operation journal.
            cleanupCandidates(rendering).forEach { if (owned(it)) it.delete() }
            prepared = true
        }
    }

    @Synchronized fun create(): File {
        clearAbandonedRenders()
        prepareFolder(rendering)
        return Files.createFile(rendering.toPath().resolve(".luna-clip-${UUID.randomUUID()}.mp4")).toFile()
    }

    fun take(file: File): Pair<File, NodeRef> {
        require(file.parentFile == rendering && owned(file) && file.length() > 0) { "The clip is unavailable" }
        prepareFolder(queued)
        val destination = File(queued, file.name)
        // A cancelled caller can delete its rendering path after the queue takes ownership.
        Files.move(file.toPath(), destination.toPath())
        return destination to requireNotNull(local.referenceTo(destination.absolutePath))
    }

    suspend fun <T> withQueuedClip(file: File, pending: suspend () -> Set<NodeRef>, enqueue: suspend (NodeRef) -> T): T {
        val (queuedFile, ref) = synchronized(this) { take(file).also { preparing += it.first } }
        return try {
            enqueue(ref)
        } finally {
            withContext(NonCancellable) {
                synchronized(this@ClipFiles) { preparing.remove(queuedFile) }
                discardFinished(pending)
            }
        }
    }

    suspend fun discardFinished(pending: suspend () -> Set<NodeRef>) = withContext(Dispatchers.IO) {
        val candidates = synchronized(this@ClipFiles) {
            clearAbandonedRenders()
            cleanupCandidates(queued)
        }
        if (candidates.isNotEmpty()) {
            val retained = pending()
            for (file in candidates) {
                val ref = local.referenceTo(file.absolutePath) ?: continue
                if (ref !in retained && owned(file)) file.delete()
            }
        }
    }

    private companion object {
        val CLIP_NAME = Regex("""\.luna-clip-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\.mp4""")
    }
}
