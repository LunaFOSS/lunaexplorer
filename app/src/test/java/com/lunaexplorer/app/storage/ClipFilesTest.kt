package com.lunaexplorer.app.storage

import com.lunaexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.util.UUID

class ClipFilesTest : StorageProviderContract() {
    @get:Rule val temporary = TemporaryFolder()
    private val clips by lazy { ClipFiles(temporary.root, PathProbe.OF_FILESYSTEM) }
    override val provider get() = clips.local
    private var counter = 0

    override suspend fun freshRoot(): NodeRef =
        provider.create(provider.root("exports"), "root${counter++}", directory = true).ref

    @Test fun `queued clips survive a new store and deleting the caller's old path`() = runBlocking {
        val rendered = clips.create().apply { writeText("rendered video") }
        val (_, source) = clips.take(rendered)
        rendered.delete()
        val restarted = ClipFiles(temporary.root, PathProbe.OF_FILESYSTEM)
        assertTrue(restarted.provider.roots().isEmpty())
        val target = MemoryStorageProvider("target")
        val engine = OperationEngine(ProviderRegistry(listOf(restarted.provider, target)))
        val journal = mutableListOf<JournalPhase>()

        val result = engine.run(OperationRequest(type = OperationType.COPY, sources = listOf(source), verify = true,
            destination = target.root, name = "cut.mp4")) { event ->
            if (event is OperationEvent.Journal) journal += event.phase
        }

        assertTrue(result.successful)
        assertTrue(journal.indexOf(JournalPhase.VERIFIED) in 0 until journal.indexOf(JournalPhase.PUBLISHED))
        val saved = requireNotNull(target.child(target.root, "cut.mp4"))
        assertEquals("rendered video", target.openRead(saved.ref).use { it.readBytes().decodeToString() })
        restarted.discardFinished { setOf(source) }
        assertEquals("rendered video", restarted.provider.openRead(source).use { it.readBytes().decodeToString() })
        restarted.discardFinished { emptySet() }
        expect(StorageError.NOT_FOUND) { restarted.provider.stat(source) }
    }

    @Test fun `a conflicting destination leaves the generated clip available`() = runBlocking {
        val (_, source) = clips.take(clips.create().apply { writeText("new video") })
        val target = MemoryStorageProvider("target")
        val existing = target.file(target.root, "cut.mp4", "original video")
        val result = OperationEngine(ProviderRegistry(listOf(clips.provider, target))).run(
            OperationRequest(type = OperationType.COPY, sources = listOf(source), destination = target.root, name = "cut.mp4"),
        )

        assertEquals(ItemStatus.CONFLICT, result.outcomes.single().status)
        assertEquals("original video", target.openRead(existing).use { it.readBytes().decodeToString() })
        assertEquals("new video", clips.provider.openRead(source).use { it.readBytes().decodeToString() })
    }

    @Test fun `cleanup skips a pending handoff and releases a clip after a failed enqueue`() = runBlocking {
        val rendered = clips.create().apply { writeText("video") }
        lateinit var source: NodeRef
        val failure = IllegalStateException("Queue unavailable")
        val result = runCatching {
            clips.withQueuedClip<Unit>(rendered, { emptySet() }) { ref ->
                source = ref
                clips.discardFinished { emptySet() }
                assertEquals(5L, clips.provider.stat(source).size)
                throw failure
            }
        }
        assertSame(failure, result.exceptionOrNull())
        expect(StorageError.NOT_FOUND) { clips.provider.stat(source) }
    }

    @Test fun `the next export clears interrupted renders and keeps queued clips`() {
        val unfinished = clips.create().apply { writeText("unfinished") }
        val (queued, _) = clips.take(clips.create().apply { writeText("queued") })

        ClipFiles(temporary.root, PathProbe.OF_FILESYSTEM).create()

        assertFalse(unfinished.exists())
        assertEquals("queued", queued.readText())
    }

    @Test fun `restart removes only abandoned Luna clips and preserves user files folders and links`() = runBlocking {
        val abandoned = clips.create()
        val (queued, _) = clips.take(clips.create().apply { writeText("queued") })
        val userVideo = requireNotNull(queued.parentFile).resolve("${UUID.randomUUID()}.mp4").apply { writeText("video") }
        val userFolder = requireNotNull(abandoned.parentFile).resolve("album").apply { mkdir() }
        val userFile = userFolder.resolve(abandoned.name).apply { writeText("kept") }
        val link = clips.create().apply { delete() }
        Files.createSymbolicLink(link.toPath(), userFile.toPath())

        ClipFiles(temporary.root, PathProbe.OF_FILESYSTEM).discardFinished { emptySet() }

        assertFalse(abandoned.exists())
        assertFalse(queued.exists())
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals("kept", userFile.readText())
        assertEquals("video", userVideo.readText())
    }

    @Test fun `cleanup never follows a directory replaced by a link during the queue lookup`() = runBlocking {
        val (queued, _) = clips.take(clips.create().apply { writeText("saved") })
        val moved = temporary.root.resolve("moved")
        val folder = requireNotNull(queued.parentFile).toPath()
        clips.discardFinished {
            Files.move(folder, moved.toPath())
            Files.createSymbolicLink(folder, moved.toPath())
            emptySet()
        }
        assertEquals("saved", moved.resolve(queued.name).readText())
        val rendering = temporary.root.resolve("rendering")
        Files.delete(rendering.toPath())
        Files.createSymbolicLink(rendering.toPath(), moved.toPath())
        val restarted = ClipFiles(temporary.root, PathProbe.OF_FILESYSTEM)
        restarted.discardFinished { emptySet() }
        assertThrows(IllegalStateException::class.java) { restarted.create() }
        assertEquals("saved", moved.resolve(queued.name).readText())
    }
}
