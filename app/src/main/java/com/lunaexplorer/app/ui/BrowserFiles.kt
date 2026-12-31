package com.lunaexplorer.app.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.net.Uri
import androidx.core.content.FileProvider
import com.lunaexplorer.app.AppGraph
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.Crumb
import com.lunaexplorer.app.model.Location
import com.lunaexplorer.app.model.View
import com.lunaexplorer.app.model.canReceiveFiles
import com.lunaexplorer.app.storage.ContentAddressable
import com.lunaexplorer.app.storage.EDIT_PDF_MIME
import com.lunaexplorer.app.storage.EncodedAudioFormat
import com.lunaexplorer.app.storage.FileFacts
import com.lunaexplorer.app.storage.MediaMetadataFormat
import com.lunaexplorer.app.storage.MemoryOperationInputs
import com.lunaexplorer.app.storage.MetadataMemoryChannel
import com.lunaexplorer.app.storage.PDF_EDIT_FILE_LIMIT
import com.lunaexplorer.app.storage.PDF_EDIT_MEMORY_LIMIT
import com.lunaexplorer.app.storage.PdfEditOutput
import com.lunaexplorer.app.storage.PdfEditPlan
import com.lunaexplorer.app.storage.PdfEditSource
import com.lunaexplorer.app.storage.PreparedMetadataShare
import com.lunaexplorer.app.storage.PrivateAudioOutput
import com.lunaexplorer.app.storage.ShareStream
import com.lunaexplorer.app.storage.SqlInput
import com.lunaexplorer.app.storage.SqlPage
import com.lunaexplorer.app.storage.SqliteBrowser
import com.lunaexplorer.app.storage.withConversionStream
import com.lunaexplorer.app.storage.ViewerFiles
import com.lunaexplorer.app.storage.TemporaryCopyBatch
import com.lunaexplorer.app.storage.ViewerInput
import com.lunaexplorer.app.storage.openViewerChannel
import com.lunaexplorer.app.storage.bufferedForNetworkReads
import com.lunaexplorer.app.storage.anonymousPdfEditFile
import com.lunaexplorer.app.storage.convertEncodedAudio
import com.lunaexplorer.app.storage.fileShareChooser
import com.lunaexplorer.app.storage.metadataFormat
import com.lunaexplorer.app.storage.readAnonymousPdf
import com.lunaexplorer.app.storage.replacementFolder
import com.lunaexplorer.app.storage.pdfworker.PDF_MERGER
import com.lunaexplorer.app.storage.pdfworker.WorkerPdfEditReader
import com.lunaexplorer.app.storage.pdfworker.WorkerPdfMerger
import com.lunaexplorer.app.storage.pdfworker.openPdfWorker
import com.lunaexplorer.app.playback.PlaybackSource
import com.lunaexplorer.app.work.TransferVerification
import com.lunaexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class BrowserFiles internal constructor(
    private val application: Application,
    private val graph: AppGraph,
    private val scope: CoroutineScope,
    private val _state: MutableStateFlow<BrowserState>,
    private val resolver: PathResolver,
    private val onChanged: (ref: NodeRef?, preserveSelection: Boolean) -> Unit,
    private val showMessage: (String) -> Unit,
) {
    internal suspend fun <T> parallelReads(block: suspend (OperationControl) -> T): T =
        OperationControl(graph.providers, _state.value.preferences.transferLimits(), graph.queue.transfers)
            .runCancellable(block)

    fun measure(refs: List<NodeRef>): Flow<FolderTotals> = channelFlow {
        parallelReads { graph.sizer.measure(refs).collect { send(it) } }
    }

    // Clipboard reads can arrive long after the handoff, when Luna can no longer start its streaming service.
    fun copyToClipboard(entries: List<Entry>) {
        if (entries.isEmpty()) return
        scope.launch {
            val uris = withContext(Dispatchers.IO) {
                entries.map { entry -> runCatching { clipboardUri(entry.ref) }.getOrNull() }
            }
            if (uris.any { it == null }) {
                showMessage("Only files Android can open by itself go on the clipboard. Share these instead.")
                return@launch
            }
            val types = entries.map { it.mimeType }.distinct().toTypedArray()
            val clip = ClipData(ClipDescription(entries.first().name, types), ClipData.Item(uris.first()))
            uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
            try {
                application.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                showMessage(if (entries.size == 1) "Copied ${entries.first().name} to the clipboard" else "Copied ${entries.size} files to the clipboard")
            } catch (error: Exception) {
                showMessage("The clipboard would not take them: ${error.message ?: error.javaClass.simpleName}")
            }
        }
    }

    internal suspend fun canCopyToClipboard(entries: List<Entry>): Boolean = withContext(Dispatchers.IO) {
        entries.isNotEmpty() && entries.all { entry ->
            ensureActive()
            try {
                !entry.directory && Capability.READ in entry.capabilities && clipboardUri(entry.ref) != null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                false
            }
        }
    }

    suspend fun commonFolders(): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        buildList {
            for (root in _state.value.roots) {
                val path = resolver.pathOf(root.ref) ?: continue
                add(root.title to path)
                if (root.kind != RootKind.INTERNAL) continue
                USUAL_FOLDERS.forEach { name -> if (File(path, name).isDirectory) add(name to "${path.trimEnd('/')}/$name") }
            }
        }
    }

    suspend fun pathRoots(): List<StorageRoot> = withContext(Dispatchers.IO) {
        _state.value.roots.filter { resolver.shownPathOf(it.ref) != null }
    }

    fun destinationRoots(): List<StorageRoot> = _state.value.roots.filter { !it.hidden && !it.readOnly }

    suspend fun folderForSaving(ref: NodeRef): Entry? = withContext(Dispatchers.IO) {
        graph.providers.provider(ref).stat(ref).takeIf { it.canReceiveFiles }
    }

    internal suspend fun sameDestinationFolder(sources: List<NodeRef>, explicitFolder: NodeRef?): Location? =
        withContext(Dispatchers.IO) {
            if (sources.isEmpty() && explicitFolder == null) return@withContext null
            val state = _state.value
            val listing = state.view as? View.Folder
            val cachedView = state.view as? View.VirtualFolder
            val paths = listOfNotNull(listing?.listingLocation, state.location)
            val listingsHere = listing?.let { view -> view.listingLocation?.takeIf { it.ref == view.listingRef } }
            try {
                val parent = explicitFolder ?: sources.map { ref ->
                    graph.providers.provider(ref).parentOf(ref) ?: cachedView?.matches?.get(ref)?.parent
                        ?: listingsHere?.ref?.takeIf { state.entries.any { entry -> entry.ref == ref } }
                        ?: return@withContext null
                }.distinct().singleOrNull() ?: return@withContext null
                if (parent.isVaultEntry && !graph.fileVaults.allowsAccess(parent.provider)) return@withContext null
                for (location in paths) {
                    val index = location.crumbs.indexOfFirst { it.ref == parent }
                    if (index >= 0) return@withContext Location(location.crumbs.take(index + 1))
                }
                val provider = graph.providers.provider(parent)
                val root = state.roots.firstOrNull { it.ref == parent }
                val crumb = Crumb(parent, root?.title ?: provider.stat(parent).name)
                if (root == null) resolver.crumbsTo(parent)?.let { return@withContext Location(it.crumbs + crumb) }
                Location(listOf(crumb))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                null
            }
        }

    internal suspend fun originalReplacementFolder(entry: Entry, parent: NodeRef? = null): Entry? =
        withContext(Dispatchers.IO) {
            try {
                val provider = graph.providers.provider(entry.ref)
                val live = provider.stat(entry.ref)
                if (live.name != entry.name || !ExpectedOperationSource(entry).matches(live)) return@withContext null
                provider.replacementFolder(live, parent)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                null
            }
        }

    internal suspend fun currentEntry(ref: NodeRef): Entry = withContext(Dispatchers.IO) {
        graph.providers.provider(ref).stat(ref)
    }

    internal suspend fun captureOriginalReplacement(entry: Entry, snapshot: (() -> InputStream)? = null): ExpectedReplacement =
        withContext(Dispatchers.IO) {
            graph.providers.protectVaultBacking(entry.ref)
            val provider = graph.providers.provider(entry.ref)
            val before = provider.stat(entry.ref)
            if (before.directory || before.link || before.name != entry.name || !ExpectedOperationSource(entry).matches(before)) {
                throw StorageException(StorageError.CONFLICT, "The original file changed while it was open. Save a copy or reopen it.")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(128 * 1024)
            var bytes = 0L
            try {
                (snapshot?.invoke() ?: provider.openRead(before.ref)).use { input ->
                    while (true) {
                        ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) throw IOException("The original file stopped returning bytes")
                        digest.update(buffer, 0, count)
                        bytes += count
                    }
                }
            } finally {
                if (entry.ref.isVaultEntry) buffer.fill(0)
            }
            val expected = ExpectedReplacement(before.ref, before.modified, before.version, bytes, digest.digest().toHexString())
            val after = provider.stat(entry.ref)
            if (after.name != before.name || !expected.matches(after)) {
                throw StorageException(StorageError.CONFLICT, "The original file changed while it was open. Save a copy or reopen it.")
            }
            expected
        }

    internal suspend fun createPickerFolder(parent: NodeRef, name: String): Entry = withContext(Dispatchers.IO) {
        validateName(name)
        val provider = graph.providers.provider(parent)
        val collision = "An item named $name already exists here"
        require(provider.child(parent, name) == null) { collision }
        val request = OperationRequest(type = OperationType.CREATE_FOLDER, destination = parent, name = name,
            conflictPolicy = ConflictPolicy.SKIP)
        graph.queue.enqueue(request, "Create folder $name")
        val rows = graph.database.queue.first { items ->
            items.none { it.id == request.id && (it.status == "QUEUED" || it.status == "RUNNING") }
        }
        val result = checkNotNull(rows.find { it.id == request.id }) { "Folder creation result is unavailable" }
        check(result.status == "SUCCEEDED") {
            if (result.status == "FAILED") result.results.lastOrNull() ?: result.detail else result.detail
        }
        // CREATE_FOLDER journals the new directory as its only artifact. A skipped collision has none.
        val created = checkNotNull(result.artifacts.singleOrNull()) { collision }
        provider.stat(created)
    }

    suspend fun createClipFile(): File {
        requireTemporaryCopy("The video clip is rendered locally before it is saved.")
        var created: File? = null
        try {
            return withContext(Dispatchers.IO) { graph.clipFiles.create().also { created = it } }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { created?.delete() }
            throw error
        }
    }

    suspend fun saveClip(file: File, destination: NodeRef, name: String, vaultConfirmed: Boolean = false,
        expectedReplacement: ExpectedReplacement? = null,
        verify: Boolean = _state.value.preferences.verifyTransfers): String = withContext(Dispatchers.IO) {
        checkSaveDestination(destination, name, null, vaultConfirmed)
        if (expectedReplacement != null) {
            val existing = graph.providers.provider(destination).child(destination, name)
            if (existing == null || !expectedReplacement.matches(existing)) {
                throw StorageException(StorageError.CONFLICT, "The original file changed while it was open. Save a copy or reopen it.")
            }
        }
        ensureActive()
        graph.clipFiles.withQueuedClip(file, graph.database::pendingSources) { source ->
            val request = OperationRequest(type = OperationType.COPY, sources = listOf(source), destination = destination,
                name = name, verify = verify, vaultConfirmed = vaultConfirmed, expectedReplacement = expectedReplacement,
                conflictPolicy = if (expectedReplacement == null) ConflictPolicy.ASK else ConflictPolicy.REPLACE)
            enqueueCopy(request, "Save clip $name")
            request.id
        }
    }

    internal suspend fun saveSubtitle(text: String, destination: NodeRef, name: String, sourceVault: String?,
        vaultConfirmed: Boolean): String = withContext(Dispatchers.IO) {
        checkSaveDestination(destination, name, sourceVault, vaultConfirmed)
        val privateVault = sourceVault ?: destination.provider.takeIf { destination.isVaultEntry }
        val id = UUID.randomUUID().toString()
        val verify = currentCoroutineContext()[TransferVerification]?.enabled ?: _state.value.preferences.verifyTransfers
        suspend fun enqueue(source: NodeRef, expected: List<ExpectedOperationSource> = emptyList()) {
            // Keep vault-bound subtitle data in memory and revoke it on lock.
            enqueueCopy(OperationRequest(id = id, type = OperationType.COPY, sources = listOf(source), destination = destination,
                name = name, vaultConfirmed = vaultConfirmed || privateVault != null, retryVaults = setOfNotNull(privateVault),
                verify = verify, expectedSources = expected))
        }
        if (privateVault == null) {
            graph.incoming.withQueuedSubtitle(text, graph.database::pendingSources, verify) { enqueue(it.ref, listOf(it)) }
        } else {
            graph.vaultSubtitleInputs.withQueuedSubtitle(privateVault, text, graph.database::pendingSources) { enqueue(it) }
        }
        id
    }

    internal suspend fun saveSubtitleFile(entry: Entry, destination: NodeRef, name: String,
        vaultConfirmed: Boolean): String = withContext(Dispatchers.IO) {
        require(entry.ref.provider != graph.incoming.id && !entry.directory && Capability.READ in entry.capabilities)
        val sourceVault = entry.ref.provider.takeIf { entry.ref.isVaultEntry }
        checkSaveDestination(destination, name, sourceVault, vaultConfirmed)
        val request = OperationRequest(type = OperationType.COPY, sources = listOf(entry.ref), destination = destination,
            name = name, vaultConfirmed = vaultConfirmed)
        enqueueCopy(request)
        request.id
    }

    internal suspend fun saveOperationReport(operationId: String, destination: NodeRef, name: String,
        vaultConfirmed: Boolean): String = withContext(Dispatchers.IO) {
        checkSaveDestination(destination, name, null, vaultConfirmed)
        val destinationVault = destination.provider.takeIf { destination.isVaultEntry }
        val id = UUID.randomUUID().toString()
        val enqueue: suspend (NodeRef) -> Unit = { source ->
            enqueueCopy(OperationRequest(id = id, type = OperationType.COPY, sources = listOf(source),
                destination = destination, name = name, vaultConfirmed = vaultConfirmed,
                retryVaults = setOfNotNull(destinationVault)))
        }
        val write: suspend (OutputStream) -> Unit = { output ->
            val writer = output.bufferedWriter(Charsets.UTF_8)
            graph.database.exportReport(operationId, writer)
            writer.flush()
        }
        if (destinationVault == null) graph.incoming.withGeneratedFile(name, "text/plain", graph.database::pendingSources, enqueue, write)
        else withGeneratedVaultInput(name, "text/plain", destinationVault, enqueue, write)
        id
    }

    internal suspend fun checksumManifestBase(entries: List<Entry>): NodeRef = withContext(Dispatchers.IO) {
        val first = entries.first()
        if (entries.size == 1 && first.directory) return@withContext first.ref
        require(entries.all { it.ref.provider == first.ref.provider }) { "Select items from one folder" }
        val provider = graph.providers.provider(first.ref)
        val parent = requireNotNull(provider.parentOf(first.ref)) { "Choose items in a folder" }
        require(entries.drop(1).all { provider.parentOf(it.ref) == parent }) { "Select items from one folder" }
        parent
    }

    internal suspend fun saveChecksumManifest(entries: List<Entry>, base: NodeRef, destination: NodeRef, name: String,
        confirmed: Boolean): String {
        require(isChecksumManifest(name)) { "Use a .sha256 file name" }
        return queueEditedCopy(entries.first(), destination, name, confirmed, askOnExisting = true) { privateVault, enqueue ->
            val selected = entries.takeUnless { it.singleOrNull()?.directory == true }
            val manifests = Sha256Manifest(graph.providers)
            if (privateVault == null) {
                graph.incoming.withGeneratedChecksumManifest(graph.database::pendingSources, enqueue) { output ->
                    parallelReads { manifests.write(base, selected, output, destination to name) }
                }
            } else {
                val buffer = VaultImageBuffer(Sha256Manifest.MAX_BYTES, "Checksum manifest is too large")
                val bytes = try {
                    parallelReads { manifests.write(base, selected, buffer, destination to name) }
                    currentCoroutineContext().ensureActive()
                    buffer.toByteArray()
                } finally {
                    buffer.clear()
                }
                graph.vaultChecksumInputs.withQueuedInput(name, "text/plain", bytes, graph.database::pendingSources,
                    privateVault, enqueue)
            }
        }
    }

    internal suspend fun checksumManifestParent(entry: Entry): NodeRef? = withContext(Dispatchers.IO) {
        graph.providers.provider(entry.ref).parentOf(entry.ref)
    }

    internal suspend fun verifyChecksumManifest(entry: Entry, base: NodeRef): List<ChecksumResult> = withContext(Dispatchers.IO) {
        parallelReads { Sha256Manifest(graph.providers).verify(entry.ref, base) }
    }

    internal suspend fun manifestFileChecksums(entry: Entry): List<ManifestChecksum> = withContext(Dispatchers.IO) {
        parallelReads { Sha256Manifest(graph.providers).fileChecksums(entry.ref) }
    }

    internal suspend fun verifyManifestFile(file: NodeRef, expected: ManifestChecksum): ChecksumResult = withContext(Dispatchers.IO) {
        parallelReads { Sha256Manifest(graph.providers).verifyFile(file, expected) }
    }

    internal suspend fun saveEditedPhoto(source: Entry, destination: NodeRef, name: String, mimeType: String,
        confirmed: Boolean, expectedReplacement: ExpectedReplacement? = null,
        encode: suspend (OutputStream, checkCancelled: () -> Unit) -> Unit): String =
        queueEditedCopy(source, destination, name, confirmed, expectedReplacement) { privateVault, enqueue ->
            val context = currentCoroutineContext()
            if (privateVault == null) {
                graph.incoming.withGeneratedImage(mimeType, graph.database::pendingSources, enqueue) {
                    encode(it, context::ensureActive)
                }
            } else {
                withGeneratedVaultInput(name, mimeType, privateVault, enqueue) { encode(it, context::ensureActive) }
            }
        }

    private suspend fun withGeneratedVaultInput(name: String, mimeType: String, vault: String, enqueue: suspend (NodeRef) -> Unit,
        encode: suspend (OutputStream) -> Unit) {
        val buffer = VaultImageBuffer()
        val bytes = try {
            encode(buffer)
            currentCoroutineContext().ensureActive()
            buffer.toByteArray()
        } finally {
            buffer.clear()
        }
        graph.vaultImageInputs.withQueuedInput(name, mimeType, bytes, graph.database::pendingSources, vault, enqueue)
    }

    internal suspend fun withImageConversionSource(entry: Entry,
        use: suspend (ImageConversionSource, verify: suspend () -> Unit) -> Unit) {
        val provider = graph.providers.provider(entry.ref)
        var staged: ViewerInput? = null
        var memory: ByteArray? = null
        var opened: ImageConversionSource? = null
        val active = AtomicBoolean(true)
        try {
            val original = withContext(Dispatchers.IO) { provider.stat(entry.ref) }
            require(!original.directory && Capability.READ in original.capabilities) { "Choose a readable image" }
            suspend fun verify() = withContext(Dispatchers.IO) {
                check(active.get()) { "Open the image again" }
                staged?.checkUnchanged()
                val current = provider.stat(entry.ref)
                if (current.size != original.size || current.modified != original.modified || current.version != original.version) {
                    throw StorageException(StorageError.CONFLICT, "This file changed while it was open")
                }
            }
            val source = withContext(Dispatchers.IO) {
                val cancel = currentCoroutineContext()::ensureActive
                if (entry.ref.isVaultEntry) {
                    val bytes = readBytes(original, MAX_PHOTO_BYTES, budgetNetwork = true).getOrThrow()
                    memory = bytes
                    verifyConversionLength(original, bytes.size.toLong())
                    openImageConversion(bytes, cancel)
                } else {
                    val input = photoInput(original)
                    staged = input
                    val file = input.file
                    verifyConversionLength(original, file.length())
                    openImageConversion(file, cancel)
                }.also { opened = it; verify() }
            }
            use(source, ::verify)
        } finally {
            active.set(false)
            withContext(NonCancellable + Dispatchers.IO) {
                fun discard() { memory?.fill(0); staged?.close() }
                val source = opened
                if (source == null) discard() else source.access.withLock { discard() }
            }
        }
    }

    private fun verifyConversionLength(original: Entry, size: Long) {
        if (original.size?.let { it != size } == true) {
            throw StorageException(StorageError.CONFLICT, "This file changed while it was open")
        }
    }

    internal suspend fun previewImageConversion(entry: Entry, source: ImageConversionSource, plan: ImageConversionPlan,
        verify: suspend () -> Unit): ImageConversionPreview {
        var prepared: ImageConversionPreview? = null
        try {
            return withContext(Dispatchers.IO) {
                val cancel = currentCoroutineContext()::ensureActive
                val scale = minOf(1.0, 768.0 / maxOf(plan.width, plan.height))
                val maxPixels = (plan.width * scale).toLong().coerceAtLeast(1) * (plan.height * scale).toLong().coerceAtLeast(1)
                source.access.withLock {
                    verify()
                    val vault = entry.ref.isVaultEntry
                    val job = currentCoroutineContext().job
                    val spill: (() -> File)? = if (vault) null else ({
                        // Android encoders write synchronously on this IO thread.
                        runBlocking(job + source.previewCopies) {
                            requireTemporaryCopy("This large preview needs local storage while you adjust the image.")
                        }
                        cancel()
                        val directory = File(application.cacheDir, "viewers")
                        check(directory.isDirectory || directory.mkdirs()) { "Could not open the preview cache" }
                        File.createTempFile("image-preview-", ".${plan.format.extension}", directory)
                    })
                    val preview = PreviewOutput(if (vault) VAULT_MEDIA_BYTES else PREVIEW_MEMORY_BYTES, spill).use { buffer ->
                        try {
                            source.encode(plan, buffer, cancel)
                        } catch (error: IOException) {
                            cancel()
                            throw buffer.failure ?: error
                        }
                        buffer.finish()
                        verify()
                        val file = buffer.file
                        if (file != null) {
                            ImageConversionPreview(file.length(), openPhotoSource(file, maxPixels)) { file.delete() }
                                .also { buffer.retainFile() }
                        } else {
                            val bytes = buffer.toByteArray()
                            var holdsBytes = false
                            try {
                                val photo = openPhotoSource(bytes, maxPixels, retainDetail = true)
                                holdsBytes = photo.holdsEncodedBytes
                                ImageConversionPreview(bytes.size.toLong(), photo)
                            } finally { if (!holdsBytes) bytes.fill(0) }
                        }
                    }
                    prepared = preview
                    cancel()
                    preview
                }
            }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                prepared?.let { preview ->
                    try { preview.close() } finally { preview.source.preview.recycle() }
                }
            }
            throw error
        }
    }

    internal suspend fun saveImageConversion(entry: Entry, source: ImageConversionSource, plan: ImageConversionPlan,
        destination: NodeRef, name: String, confirmed: Boolean, verify: suspend () -> Unit): String =
        saveEditedPhoto(entry, destination, name, plan.format.mimeType, confirmed) { output, cancel ->
            source.access.withLock {
                verify()
                source.encode(plan, output, cancel)
                verify()
            }
        }

    internal suspend fun saveTableConversion(entry: Entry, input: TableConversionFormat, output: TableConversionFormat,
        destination: NodeRef, name: String, confirmed: Boolean): String =
        saveStreamConversion(entry, destination, name, output.mimeType, confirmed, TABLE_CONVERSION_BYTES) { source, target, cancel ->
            convertTable(source, input, output, target, cancel)
        }

    internal suspend fun saveAudioConversion(entry: Entry, input: AudioConversionFormat, output: AudioConversionFormat,
        destination: NodeRef, name: String, confirmed: Boolean): String =
        saveFileConversion(entry, destination, name, output.mimeType, confirmed, AUDIO_CONVERSION_BYTES) { source, target, cancel ->
            convertAudio(source, input, output, target, cancel)
        }

    internal suspend fun saveEncodedAudio(entry: Entry, output: EncodedAudioFormat, destination: NodeRef,
        name: String, confirmed: Boolean): String = queueEditedCopy(entry, destination, name, confirmed) { privateVault, enqueue ->
        val cancel = currentCoroutineContext()::ensureActive
        val write: suspend (SeekableByteChannel) -> Unit = { target ->
            withVerifiedFileChannel(entry, AUDIO_CONVERSION_BYTES) { source, _, verify ->
                verify()
                convertEncodedAudio(source, target, output, cancel)
                verify()
            }
        }
        if (privateVault == null) {
            graph.incoming.withGeneratedFileChannel(name, output.mimeType, graph.database::pendingSources, enqueue, write)
        } else {
            val bytes = PrivateAudioOutput(VAULT_MEDIA_BYTES).use {
                write(it)
                it.bytes(cancel)
            }
            graph.vaultImageInputs.withQueuedInput(name, output.mimeType, bytes, graph.database::pendingSources, privateVault, enqueue)
        }
    }

    internal suspend fun saveSubtitleConversion(entry: Entry, input: SubtitleConversionFormat, output: SubtitleConversionFormat,
        destination: NodeRef, name: String, confirmed: Boolean): String =
        saveStreamConversion(entry, destination, name, output.mimeType, confirmed, SUBTITLE_CONVERSION_BYTES) { source, target, cancel ->
            convertSubtitle(source, input, output, target, cancel)
        }

    internal suspend fun saveJsonFormat(entry: Entry, pretty: Boolean, destination: NodeRef, name: String,
        confirmed: Boolean): String =
        saveFileConversion(entry, destination, name, "application/json", confirmed, JsonTreeDocument.MAX_BYTES) { source, target, cancel ->
            JsonFormatting.write(source, target, pretty, cancel)
        }

    internal suspend fun queueJsonValueEdit(target: JsonEditTarget, node: JsonTreeNode, original: String, replacement: String): String =
        withContext(Dispatchers.IO) {
            val entry = target.entry
            JsonValueEdit.validate(replacement, currentCoroutineContext()::ensureActive)
            graph.providers.protectVaultBacking(entry.ref)
            saveFileConversion(entry, target.destination, entry.name, entry.mimeType, confirmed = false,
                limit = JsonTreeDocument.MAX_BYTES, expectedReplacement = target.revision) { source, output, cancel ->
                if (JsonValueEdit.write(source, output, node, original, replacement, cancel) != target.revision.sha256) {
                    throw StorageException(StorageError.CONFLICT, "The JSON file changed while it was open")
                }
            }
        }

    internal suspend fun awaitJsonValueEdit(target: JsonEditTarget, id: String): Entry = withContext(Dispatchers.IO) {
        val result = graph.database.queue.map { items -> items.find { it.id == id } }
            .first { it == null || it.status != "QUEUED" && it.status != "RUNNING" }
        checkNotNull(result) { "The save result is unavailable" }
        check(result.status == "SUCCEEDED") { result.results.lastOrNull() ?: result.detail }
        val provider = graph.providers.provider(target.destination)
        val saved = provider.child(target.destination, target.entry.name)
            ?: throw IOException("The JSON was saved, but the updated file could not be opened")
        provider.stat(saved.ref)
    }

    private fun SeekableByteChannel.conversionStream(): InputStream = object : FilterInputStream(Channels.newInputStream(this)) {
        override fun close() = Unit
    }

    private suspend fun saveFileConversion(entry: Entry, destination: NodeRef, name: String, mimeType: String,
        confirmed: Boolean, limit: Long, expectedReplacement: ExpectedReplacement? = null,
        convert: (SeekableByteChannel, OutputStream, () -> Unit) -> Unit): String =
        queueConversion(entry, destination, name, mimeType, confirmed, expectedReplacement) { target ->
            val cancel = currentCoroutineContext()::ensureActive
            withVerifiedFileChannel(entry, limit) { channel, _, verify ->
                verify()
                convert(channel, target, cancel)
                verify()
            }
        }

    private suspend fun saveStreamConversion(entry: Entry, destination: NodeRef, name: String, mimeType: String,
        confirmed: Boolean, limit: Long, convert: (InputStream, OutputStream, () -> Unit) -> Unit): String =
        queueConversion(entry, destination, name, mimeType, confirmed, null) { target ->
            val cancel = currentCoroutineContext()::ensureActive
            if (entry.ref.isVaultEntry) {
                withVerifiedFileChannel(entry, limit) { channel, _, verify ->
                    verify()
                    convert(channel.conversionStream(), target, cancel)
                    verify()
                }
            } else {
                val network = graph.thumbnails.networkOf(entry.ref) != null
                graph.providers.provider(entry.ref).withConversionStream(entry.ref, limit, remote = network) {
                    convert(it, target, cancel)
                }
            }
        }

    private suspend fun queueConversion(entry: Entry, destination: NodeRef, name: String, mimeType: String,
        confirmed: Boolean, expectedReplacement: ExpectedReplacement?, write: suspend (OutputStream) -> Unit): String =
        queueEditedCopy(entry, destination, name, confirmed, expectedReplacement) { privateVault, enqueue ->
            if (privateVault == null) graph.incoming.withGeneratedFile(name, mimeType, graph.database::pendingSources, enqueue, write)
            else withGeneratedVaultInput(name, mimeType, privateVault, enqueue, write)
        }

    internal suspend fun saveEditedPhotos(entries: List<Entry>, destination: NodeRef, names: List<String>,
        changes: PhotoMetadataChanges, confirmed: Boolean): String = withContext(Dispatchers.IO + TemporaryCopyBatch()) {
        require(entries.isNotEmpty() && entries.size == names.size)
        names.forEach(::validateName)
        val formats = entries.map { requireNotNull(metadataFormat(it)?.takeIf { format -> format.photo != null }) }
        val sourceVaults = entries.map { entry -> entry.ref.takeIf { it.isVaultEntry }?.provider }
        val destinationVault = destination.provider.takeIf { destination.isVaultEntry }
        val vaults = (sourceVaults + destinationVault).filterNotNull().toSet()
        require(confirmed || vaultTransfer(entries.map { it.ref }, destination) == null) { "Confirm the vault transfer" }
        check(vaults.all(graph.fileVaults::allowsAccess)) { "Vault locked" }
        checkSaveFolder(destination)
        require(vaults.isEmpty() || destination.provider != graph.insideArchives.id) { "Choose a folder outside the archive" }

        val id = UUID.randomUUID().toString()
        val cancel = currentCoroutineContext()::ensureActive
        val enqueue: suspend (List<NodeRef>) -> Unit = { inputs ->
            cancel()
            check(vaults.all(graph.fileVaults::allowsAccess)) { "Vault locked" }
            enqueueCopy(OperationRequest(id = id, type = OperationType.COPY, sources = inputs, destination = destination,
                vaultConfirmed = vaults.isNotEmpty(), retryVaults = vaults), "Save ${names.size} files")
        }
        val encode: suspend (Int, OutputStream) -> Unit = { index, output ->
            val entry = entries[index]
            try {
                writeMediaMetadata(entry, formats[index], changes, output, currentCoroutineContext()::ensureActive,
                    protectedBatch = vaults.isNotEmpty())
            } catch (error: Exception) {
                cancel()
                throw IOException("${entry.name}: ${error.message ?: "Metadata could not be saved"}", error)
            } catch (error: OutOfMemoryError) {
                cancel()
                throw IOException("${entry.name} is too large to prepare", error)
            }
        }
        if (vaults.isEmpty()) {
            parallelReads { control ->
                // Limit the memory used by two simultaneous metadata parsers. Vault batches
                // below have a single shared plaintext budget and stay ordered.
                val width = if (entries.all { it.size?.let { n -> n in 0L..4_194_304L } == true &&
                        control.readParallelism(it.ref) >= 2 }) minOf(2, control.limits.local) else 1
                graph.incoming.withGeneratedImages(names.zip(formats.map { it.mimeType }), graph.database::pendingSources,
                    enqueue, width) { index, output ->
                    control.file { control.transfer(entries[index].ref) { encode(index, output) } }
                }
            }
        } else {
            val inputs = ArrayList<MemoryOperationInputs.Input>(entries.size)
            var bytesLeft = VAULT_MEDIA_BYTES
            var handedOver = false
            try {
                for (index in entries.indices) {
                    cancel()
                    val buffer = VaultImageBuffer(bytesLeft, "The selected photos are too large to save in memory")
                    try {
                        encode(index, buffer)
                        val bytes = buffer.toByteArray()
                        inputs += MemoryOperationInputs.Input(names[index], formats[index].mimeType, bytes,
                            sourceVaults[index] ?: destinationVault ?: vaults.first())
                        bytesLeft -= bytes.size
                    } finally {
                        buffer.clear()
                    }
                }
                handedOver = true
                graph.vaultImageInputs.withQueuedInputs(inputs, graph.database::pendingSources, enqueue)
            } finally {
                if (!handedOver) inputs.forEach { it.bytes.fill(0) }
            }
        }
        id
    }

    internal suspend fun saveEditedPdf(source: PdfEditSource, reader: WorkerPdfEditReader, destination: NodeRef,
        name: String, plan: PdfEditPlan, confirmed: Boolean = false, replaceOriginal: Boolean = false): String {
        val expected = if (replaceOriginal) {
            require(destination == source.replacementFolder && name == source.entry.name) { "Choose Save a copy" }
            source.revision
        } else null
        return queueGeneratedPdf(source.entry, destination, name, confirmed, expected) { output, cancel ->
            reader.writeTo(output, plan, cancel)
        }
    }

    internal suspend fun saveMergedPdf(entries: List<Entry>, destination: NodeRef, name: String, confirmed: Boolean): String {
        require(canMergePdfs(entries)) { "Select two or more readable PDFs from at most one vault." }
        require(confirmed || vaultTransfer(entries.map { it.ref }, destination) == null) { "Confirm the vault transfer" }
        val source = entries.firstOrNull { it.ref.isVaultEntry } ?: entries.first()
        return queueGeneratedPdf(source, destination, name, confirmed) { output, cancel ->
            val limit = if (source.ref.isVaultEntry || destination.isVaultEntry) PDF_EDIT_MEMORY_LIMIT else PDF_EDIT_FILE_LIMIT
            WorkerPdfMerger(openPdfWorker(application, PDF_MERGER)).use { merger ->
                var totalSize = 0L
                for (entry in entries) {
                    cancel()
                    try {
                        withPdfEditingSource(entry) { prepared ->
                            totalSize += prepared.size
                            require(totalSize <= limit) { "The PDFs are too large to merge." }
                            merger.append(prepared.openDescriptor(), cancel)
                        }
                    } catch (error: Exception) {
                        cancel()
                        throw IOException("${entry.name}: ${error.message ?: "Could not read this PDF"}", error)
                    }
                }
                merger.writeTo(output, cancel)
            }
        }
    }

    internal suspend fun queueGeneratedPdf(source: Entry, destination: NodeRef, name: String, confirmed: Boolean,
        expected: ExpectedReplacement? = null, write: suspend (PdfEditOutput, () -> Unit) -> Unit): String = try {
        queueEditedCopy(source, destination, name, confirmed, expected) { privateVault, enqueue ->
            val cancel = currentCoroutineContext()::ensureActive
            if (privateVault == null) {
                graph.incoming.withGeneratedPdf(graph.database::pendingSources, enqueue) { file ->
                    write(PdfEditOutput(file, PDF_EDIT_FILE_LIMIT), cancel)
                }
            } else {
                val bytes = anonymousPdfEditFile().use { file ->
                    write(PdfEditOutput(file, PDF_EDIT_MEMORY_LIMIT), cancel)
                    readAnonymousPdf(file, cancel)
                }
                graph.vaultImageInputs.withQueuedInput(name, EDIT_PDF_MIME, bytes, graph.database::pendingSources, privateVault, enqueue)
            }
        }
    } catch (error: LinkageError) {
        currentCoroutineContext().ensureActive()
        throw IOException("The PDF engine is unavailable.", error)
    } catch (error: OutOfMemoryError) {
        currentCoroutineContext().ensureActive()
        throw IOException("The PDF is too large to process.", error)
    }

    internal suspend fun withPhotoMetadata(entry: Entry,
        use: suspend (Entry, PhotoMetadataDocument, verifySource: suspend () -> Unit, revision: suspend () -> ExpectedReplacement) -> Unit) {
        val format = requireNotNull(metadataFormat(entry)?.photo)
        withVerifiedFileChannel(entry, directRemote = true) { channel, original, verify ->
            val cancel = currentCoroutineContext()::ensureActive
            val document = withContext(Dispatchers.IO) {
                PhotoMetadataDocument.read(format, channel, cancel).also { it.values }
            }
            withContext(Dispatchers.IO) { verify() }
            use(original, document, verify) {
                withContext(Dispatchers.IO) {
                    verify()
                    val position = channel.position()
                    try {
                        channel.position(0)
                        captureOriginalReplacement(original) {
                            object : FilterInputStream(Channels.newInputStream(channel)) {
                                override fun close() = Unit
                            }
                        }
                    } finally {
                        try {
                            if (channel.isOpen) channel.position(position)
                        } catch (error: IOException) {
                            currentCoroutineContext().ensureActive()
                            throw error
                        }
                    }
                }
            }
        }
    }

    internal suspend fun saveCleanMedia(entry: Entry, destination: NodeRef, name: String, confirmed: Boolean,
        expectedReplacement: ExpectedReplacement? = null): String {
        val format = requireNotNull(metadataFormat(entry))
        return saveEditedPhoto(entry, destination, name, format.mimeType, confirmed, expectedReplacement) { output, cancel ->
            writeMediaMetadata(entry, format, PhotoMetadataChanges(clearAll = true, clearColorProfile = true), output, cancel,
                protectedBatch = destination.isVaultEntry)
        }
    }

    internal suspend fun prepareMetadataShare(entries: List<Entry>, photoChanges: PhotoMetadataChanges?,
        removeVideoTags: Boolean): PreparedMetadataShare {
        require(entries.isNotEmpty())
        val formats = entries.map { requireNotNull(metadataFormat(it)) { "Choose media that Luna can clean" } }
        val removePhotoTags = photoChanges != null && photoChanges.fields.isEmpty() && with(photoChanges) {
            clearAll || clearLocation || clearExif || clearXmp || clearIptc || clearComments || clearColorProfile
        }
        require(formats.all { if (it.photo == null) removeVideoTags else removePhotoTags }) { "Choose metadata to remove" }
        var directory: File? = null
        val vaultUris = mutableListOf<Uri>()
        val vaultChannels = mutableMapOf<Int, MetadataMemoryChannel>()
        val mounts = entries.filter { it.ref.isVaultEntry }.distinctBy { it.ref.provider }
            .associateWith { graph.providers.provider(it.ref) }
        val discard = {
            vaultChannels.values.forEach(MetadataMemoryChannel::close)
            vaultUris.forEach(graph.vaultShares::revoke)
            directory?.deleteRecursively()
            Unit
        }
        try {
            return withContext(Dispatchers.IO + TemporaryCopyBatch()) {
                val cancel = currentCoroutineContext()::ensureActive
                if (mounts.isEmpty()) {
                    requireTemporaryCopy("Cleaned files are kept locally for sharing. Cleanup is scheduled after 24 hours.")
                    directory = graph.metadataShares.create()
                }
                var vaultBytesLeft = VAULT_MEDIA_BYTES
                val diskStreams = entries.mapIndexed { index, entry ->
                    cancel()
                    val format = formats[index]
                    val exportedEntry = entry.copy(mimeType = format.mimeType)
                    if (mounts.isNotEmpty()) {
                        val buffer = VaultImageBuffer(vaultBytesLeft, "The selected files are too large to share in memory")
                        val bytes = try {
                            writeMediaMetadata(entry, format, photoChanges, buffer, cancel, protectedBatch = true)
                            cancel()
                            buffer.toByteArray()
                        } finally { buffer.clear() }
                        vaultBytesLeft -= bytes.size
                        vaultChannels[index] = MetadataMemoryChannel(bytes)
                        null
                    } else {
                        val file = File(requireNotNull(directory), "$index.${format.extension}")
                        file.outputStream().buffered().use { writeMediaMetadata(entry, format, photoChanges, it, cancel) }
                        graph.metadataShares.stream(exportedEntry, file)
                    }
                }
                cancel()
                check(entries.none { it.ref.isVaultEntry && !graph.fileVaults.allowsAccess(it.ref.provider) }) { "Vault locked" }
                val streams = diskStreams.mapIndexed { index, stream ->
                    stream ?: run {
                        cancel()
                        val exportedEntry = entries[index].copy(mimeType = formats[index].mimeType)
                        val uri = graph.vaultShares.createPrepared(exportedEntry, vaultChannels.getValue(index), mounts)
                        vaultUris += uri
                        vaultChannels.remove(index)
                        ShareStream(exportedEntry, uri)
                    }
                }
                directory?.let(graph.metadataShares::expire)
                PreparedMetadataShare(fileShareChooser(streams), discard)
            }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { discard() }
            throw error
        }
    }

    private suspend fun writeMediaMetadata(entry: Entry, format: MediaMetadataFormat, photoChanges: PhotoMetadataChanges?,
        output: OutputStream, cancel: () -> Unit, protectedBatch: Boolean = false) {
        withVerifiedFileChannel(entry, directRemote = true, protectedBatch = protectedBatch) { source, _, verify ->
            verify()
            val photo = format.photo
            if (photo != null) {
                PhotoMetadataDocument.read(photo, source, cancel).write(output, requireNotNull(photoChanges), cancel)
            } else {
                IsoVideoMetadata.strip(source, output, cancel)
            }
            verify()
        }
    }

    private suspend fun <T> withVerifiedFileChannel(entry: Entry, limit: Long? = null, directRemote: Boolean = false,
        protectedBatch: Boolean = false, use: suspend (SeekableByteChannel, Entry, verify: suspend () -> Unit) -> T): T {
        val provider = graph.providers.provider(entry.ref)
        val context = currentCoroutineContext()
        val stageLimit = limit ?: MEDIA_STAGE_BYTES
        var staged: File? = null
        var channel: SeekableByteChannel? = null
        try {
            val before = withContext(Dispatchers.IO) {
                val current = provider.stat(entry.ref)
                require(!current.directory && Capability.READ in current.capabilities) { "Choose a readable file" }
                require(limit == null || current.size?.let { it <= limit } != false) { "This file is too large to prepare" }
                val remote = graph.thumbnails.networkOf(entry.ref) != null
                val budget = when {
                    !remote -> null
                    directRemote && !entry.ref.isVaultEntry -> ReadBudget.wholeFile(stageLimit + 1, context::ensureActive)
                    else -> ReadBudget(stageLimit + 1, context::ensureActive)
                }
                channel = when {
                    budget == null -> provider.openChannel(entry.ref)
                    entry.ref.isVaultEntry -> (provider as? BudgetedReads)?.openChannel(entry.ref, budget)
                    !directRemote -> null
                    current.size?.let { it in 1..MEDIA_MEMORY_BYTES } == true ->
                        MetadataMemoryChannel(readBytes(current, MEDIA_MEMORY_BYTES, budgetNetwork = true).getOrThrow())
                    // JPEG validation, hashing and export can each read the full source.
                    !protectedBatch && metadataFormat(current)?.photo == PhotoMetadataFormat.JPEG &&
                        current.size?.let { it > MEDIA_MEMORY_BYTES && it <= Int.MAX_VALUE &&
                            it < application.cacheDir.usableSpace / 2 } == true &&
                        graph.temporaryCopies.allowsOptionalCopy() -> null
                    else -> (provider as? BudgetedReads)?.openChannel(entry.ref, budget)?.bufferedForNetworkReads(budget)
                }
                if (channel == null && (entry.ref.isVaultEntry || protectedBatch)) {
                    channel = MetadataMemoryChannel(readBytes(current, minOf(stageLimit, VAULT_MEDIA_BYTES.toLong()),
                        budgetNetwork = true).getOrThrow())
                } else if (channel == null) {
                    val copy = ViewerFiles.stage(application.cacheDir, provider, current, stageLimit,
                        "This file is too large to prepare", budget) {
                        requireTemporaryCopy("This file needs a seekable local copy while Luna reads it.")
                    }.getOrThrow()
                    staged = copy
                    channel = Files.newByteChannel(copy.toPath())
                }
                current
            }
            val source = requireNotNull(channel)
            val length = withContext(Dispatchers.IO) { source.size() }
            require(limit == null || length <= limit) { "This file is too large to prepare" }
            suspend fun verify() {
                val after = provider.stat(entry.ref)
                if (before.size != after.size || before.modified != after.modified || before.version != after.version ||
                    source.size() != length || before.size?.let { it != length } == true) {
                    throw StorageException(StorageError.CONFLICT, "This file changed while it was open")
                }
            }
            return use(source, before, ::verify)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                try { channel?.close() } finally { staged?.delete() }
            }
        }
    }

    private suspend fun queueEditedCopy(source: Entry, destination: NodeRef, name: String, confirmed: Boolean,
        expectedReplacement: ExpectedReplacement? = null, askOnExisting: Boolean = false,
        prepare: suspend (String?, suspend (NodeRef) -> Unit) -> Unit): String = withContext(Dispatchers.IO) {
        val sourceVault = source.ref.provider.takeIf { source.ref.isVaultEntry }
        val destinationVault = destination.provider.takeIf { destination.isVaultEntry }
        val privateVault = sourceVault ?: destinationVault
        checkSaveDestination(destination, name, sourceVault, confirmed)
        require(privateVault == null || destination.provider != graph.insideArchives.id) {
            "Choose a folder outside the archive"
        }
        if (!askOnExisting || expectedReplacement != null) {
            val existing = graph.providers.provider(destination).child(destination, name)
            if (expectedReplacement == null) {
                require(existing == null) { "An item named $name already exists here" }
            } else if (existing == null || !expectedReplacement.matches(existing)) {
                throw StorageException(StorageError.CONFLICT, "The original file changed while it was open. Save a copy or reopen it.")
            }
        }
        val id = UUID.randomUUID().toString()
        prepare(privateVault) { input ->
            enqueueCopy(OperationRequest(id = id, type = OperationType.COPY, sources = listOf(input),
                destination = destination, name = name, vaultConfirmed = privateVault != null,
                retryVaults = setOfNotNull(privateVault), expectedReplacement = expectedReplacement,
                conflictPolicy = if (expectedReplacement == null) ConflictPolicy.ASK else ConflictPolicy.REPLACE))
        }
        id
    }

    private suspend fun checkSaveDestination(destination: NodeRef, name: String, sourceVault: String?, vaultConfirmed: Boolean) {
        validateName(name)
        checkSaveDestination(destination, sourceVault, vaultConfirmed)
    }

    internal suspend fun checkSaveDestination(destination: NodeRef, sourceVault: String?, vaultConfirmed: Boolean) {
        require(vaultConfirmed || vaultTransfer(emptyList(), destination, setOfNotNull(sourceVault), generated = true) == null) {
            "Confirm the vault transfer"
        }
        check(sourceVault == null || graph.fileVaults.allowsAccess(sourceVault)) { "Vault locked" }
        checkSaveFolder(destination)
    }

    private suspend fun checkSaveFolder(destination: NodeRef) {
        requireNotNull(folderForSaving(destination)) { "This folder is read-only" }
        val path = (graph.providers.provider(destination) as? PathAddressable)?.pathOf(destination)
        require(path == null || !graph.incoming.ownsDirectory(path)) { "Choose a folder outside Luna’s temporary files" }
    }

    private suspend fun enqueueCopy(request: OperationRequest, title: String = "Save ${request.name}") {
        try {
            graph.queue.enqueue(request, title)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (graph.database.request(request.id) == null) throw error
        }
    }

    internal suspend fun chooserEntries(ref: NodeRef, hidden: Boolean, includeFiles: Boolean): List<Entry> = withContext(Dispatchers.IO) {
        val found = ArrayList<Entry>()
        graph.providers.provider(ref).list(ref).collect { batch ->
            batch.filterTo(found) { (includeFiles || it.directory) && (hidden || !it.hidden) }
        }
        found.sortedWith(NaturalOrder)
    }

    suspend fun shownPathOf(ref: NodeRef): String? = withContext(Dispatchers.IO) { resolver.shownPathOf(ref) }

    private fun clipboardUri(ref: NodeRef): Uri? {
        if (ref.isVaultEntry) return null
        val provider = graph.providers.provider(ref)
        (provider as? PathAddressable)?.pathOf(ref)?.let { path ->
            return FileProvider.getUriForFile(application, "${application.packageName}.files", File(path))
        }
        return (provider as? ContentAddressable)?.contentUri(ref)
    }

    internal suspend fun requireTemporaryCopy(purpose: String) = graph.temporaryCopies.requireCopy(purpose)

    internal suspend fun viewerInput(entry: Entry, limit: Long,
        tooLarge: String = ViewerFiles.TOO_LARGE): Result<ViewerInput> {
        val provider = graph.providers.provider(entry.ref)
        val direct = withContext(Dispatchers.IO) { ViewerInput.direct(provider, entry, limit, tooLarge) }
        if (direct != null) return Result.success(direct)
        return stageForViewer(entry, limit, tooLarge).map(ViewerInput::owned)
    }

    suspend fun stageForViewer(entry: Entry, limit: Long, tooLarge: String = ViewerFiles.TOO_LARGE): Result<File> {
        val context = currentCoroutineContext()
        val budget = if (graph.thumbnails.networkOf(entry.ref) != null) ReadBudget(limit + 1) { context.ensureActive() } else null
        return ViewerFiles.stage(application.cacheDir, graph.providers.provider(entry.ref), entry, limit, tooLarge, budget) {
            requireTemporaryCopy("The viewer needs a local copy until you close the file.")
        }
    }

    internal suspend fun photoInput(entry: Entry): ViewerInput =
        viewerInput(entry, 1024L * 1024 * 1024, "This photo is too large to open").getOrThrow()

    internal suspend fun withPsdDocument(entry: Entry,
        use: suspend (PsdDocument, prepareComposite: suspend () -> Unit, verifyUnchanged: suspend () -> Unit,
            captureReplacement: suspend () -> ExpectedReplacement) -> Unit) = coroutineScope {
        val limit = Int.MAX_VALUE.toLong()
        val memoryLimit = 64L * 1024 * 1024
        val tooLarge = "This PSD is too large to open"
        val session = currentCoroutineContext()
        val provider = graph.providers.provider(entry.ref)
        val changed = "This PSD changed while it was open"
        var staged: File? = null
        var channel: SeekableByteChannel? = null
        var memory: ByteArray? = null
        lateinit var original: Entry
        var openedEntry: Entry? = null
        var openedLength: Long? = null
        var composite: SeekableByteChannel? = null
        var preparation: Deferred<Unit>? = null
        fun checkSize(size: Long) {
            if (size > limit) throw StorageException(StorageError.UNSUPPORTED, tooLarge)
        }
        suspend fun verifyUnchanged() {
            val before = openedEntry ?: return
            val after = provider.stat(entry.ref)
            if (before.version != after.version || before.size != after.size || before.modified != after.modified ||
                openedLength != channel?.size()) {
                throw StorageException(StorageError.CONFLICT, changed)
            }
        }
        try {
            val document = withContext(Dispatchers.IO) {
                entry.size?.let(::checkSize)
                val vault = entry.ref.isVaultEntry
                val remote = graph.thumbnails.networkOf(entry.ref) != null
                val budget = if (remote) ReadBudget(limit + 1, session::ensureActive) else null
                original = provider.stat(entry.ref)
                openedEntry = original
                // Non-vault network sources are copied once to avoid a request for each decoded row.
                channel = when {
                    budget == null -> provider.openChannel(entry.ref)
                    vault -> (provider as? BudgetedReads)?.openChannel(entry.ref, budget)
                    else -> null
                }
                val opened = channel
                if (opened != null) {
                    val size = opened.size()
                    if (size == 0L) {
                        opened.close()
                        channel = null
                    } else {
                        checkSize(size)
                        openedLength = size
                    }
                }
                if (channel == null && !vault) {
                    val copy = ViewerFiles.stage(application.cacheDir, provider, entry, limit, tooLarge, budget) {
                        requireTemporaryCopy("The layer viewer needs a working copy until you close this document.")
                    }.getOrThrow()
                    staged = copy
                    verifyUnchanged()
                    openedEntry = null
                    channel = Files.newByteChannel(copy.toPath())
                }
                val checkCancelled = currentCoroutineContext()::ensureActive
                val source = channel
                if (source == null) {
                    val bytes = readBytes(entry, memoryLimit, budgetNetwork = true).getOrThrow()
                    memory = bytes
                    verifyUnchanged()
                    openedEntry = null
                    PsdDocument.read(bytes, checkCancelled)
                } else {
                    val parsed = PsdDocument.read(source, checkCancelled)
                    verifyUnchanged()
                    if (!parsed.editable || staged != null) return@withContext parsed
                    val length = source.size()
                    if (length > memoryLimit) return@withContext parsed
                    val bytes = ByteArray(length.toInt())
                    memory = bytes
                    source.position(0)
                    val buffer = ByteBuffer.wrap(bytes)
                    while (buffer.position() < bytes.size) {
                        checkCancelled()
                        buffer.limit(minOf(buffer.position() + 128 * 1024, bytes.size))
                        if (source.read(buffer) <= 0) throw StorageException(StorageError.CONFLICT, changed)
                    }
                    verifyUnchanged()
                    source.close()
                    channel = null
                    openedEntry = null
                    PsdDocument.read(bytes, checkCancelled)
                }
            }
            if (!entry.ref.isVaultEntry && graph.temporaryCopies.allowsOptionalCopy()) {
                preparation = async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    var scratch: File? = null
                    var candidate: SeekableByteChannel? = null
                    try {
                        if (!document.benefitsFromCompositeCache) return@async
                        val file = File.createTempFile("psd-composite-", ".tmp", application.cacheDir)
                        scratch = file
                        val output = Files.newByteChannel(file.toPath(), StandardOpenOption.READ,
                            StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE)
                        candidate = output
                        if (document.prepareCompositeCache(output, currentCoroutineContext()::ensureActive)) {
                            composite = output
                            candidate = null
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        ensureActive()
                    } finally {
                        try {
                            candidate?.close()
                        } catch (_: IOException) {
                        } finally {
                            scratch?.delete()
                        }
                    }
                }
            }
            use(document, { preparation?.await() }, ::verifyUnchanged) {
                withContext(Dispatchers.IO) {
                    verifyUnchanged()
                    val snapshot = staged?.let { file -> { file.inputStream() } }
                        ?: memory?.let { bytes -> { bytes.inputStream() } }
                    captureOriginalReplacement(original, snapshot).also { verifyUnchanged() }
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                preparation?.cancelAndJoin()
                try {
                    composite?.close()
                } finally {
                    try {
                        channel?.close()
                    } finally {
                        staged?.delete()
                        memory?.fill(0)
                    }
                }
            }
        }
    }

    /** Null where this storage only streams [entry]. The caller closes the channel. */
    suspend fun openChannel(entry: Entry): SeekableByteChannel? = graph.providers.provider(entry.ref).openViewerChannel(entry.ref)

    internal suspend fun vaultPdf(entry: Entry) = ViewerFiles.vaultPdf(graph.providers.provider(entry.ref), entry)

    internal suspend fun withJsonDocument(entry: Entry, use: suspend (JsonTreeDocument, JsonEditTarget?) -> Unit) =
        withVerifiedFileChannel(entry, JsonTreeDocument.MAX_BYTES) { source, original, verify ->
            val (document, target) = withContext(Dispatchers.IO) {
                val parsed = JsonTreeDocument.open(source, currentCoroutineContext()::ensureActive)
                verify()
                val folder = if (original.ref.isVaultEntry && parsed.byteCount > VAULT_MEDIA_BYTES) null
                    else graph.providers.provider(original.ref).replacementFolder(original)
                val target = folder?.let {
                    JsonEditTarget(original, it.ref, ExpectedReplacement(original.ref, original.modified, original.version,
                        parsed.byteCount, parsed.sha256))
                }
                parsed to target
            }
            use(document, target)
        }

    internal suspend fun <T> withPdfEditingSource(entry: Entry, use: suspend (PdfEditSource) -> T): T {
        var staged: PdfEditSource? = null
        try {
            val ready = withContext(Dispatchers.IO) {
                val limit = if (entry.ref.isVaultEntry) PDF_EDIT_MEMORY_LIMIT else PDF_EDIT_FILE_LIMIT
                val cancel = currentCoroutineContext()::ensureActive
                val budget = if (graph.thumbnails.networkOf(entry.ref) != null) ReadBudget(limit + 1, cancel) else null
                if (!entry.ref.isVaultEntry) requireTemporaryCopy("The PDF editor needs a working copy while editing.")
                PdfEditSource.stage(application.cacheDir, graph.providers.provider(entry.ref), entry.ref, budget).also { staged = it }
            }
            return use(ready)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { staged?.close() }
        }
    }

    fun overNetwork(entry: Entry): Boolean = Feature.NETWORK in graph.providers.provider(entry.ref).features

    internal fun overNetwork(ref: NodeRef): Boolean = graph.providers.all.any { it.id == ref.provider && Feature.NETWORK in it.features }

    internal fun viewerVaultMount(ref: NodeRef): StorageProvider? {
        if (!ref.isVaultEntry || !graph.fileVaults.allowsAccess(ref.provider)) return null
        return try { graph.providers.provider(ref) } catch (_: StorageException) { null }
    }

    suspend fun readBytes(entry: Entry, limit: Long, budgetNetwork: Boolean = false,
        networkBudget: ReadBudget? = null): Result<ByteArray> {
        val vault = entry.ref.isVaultEntry
        var pending: ByteArray? = null
        return try {
            val provider = graph.providers.provider(entry.ref)
            val bytes = withContext(Dispatchers.IO) {
                val size = entry.size
                if (size != null && size > limit) {
                    throw StorageException(StorageError.UNSUPPORTED,
                        "This file is ${formatSize(size)}, too large to open here. Open it with another app instead.")
                }
                val context = currentCoroutineContext()
                val stream = if ((budgetNetwork || networkBudget != null) && graph.thumbnails.networkOf(entry.ref) != null) {
                    val reader = provider as? BudgetedReads
                        ?: throw StorageException(StorageError.UNSUPPORTED, "This storage cannot limit preview downloads")
                    val readLimit = limit + if (limit < Long.MAX_VALUE) 1 else 0
                    reader.openRead(entry.ref, networkBudget ?: ReadBudget(readLimit) { context.ensureActive() })
                } else provider.openRead(entry.ref)
                stream.use {
                    it.readFileBytes(size, limit, vault, context::ensureActive).also { bytes ->
                        if (vault) pending = bytes
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (vault && viewerVaultMount(entry.ref) !== provider)
                throw StorageException(StorageError.DISCONNECTED, "Vault locked")
            pending = null
            Result.success(bytes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: OutOfMemoryError) {
            currentCoroutineContext().ensureActive()
            Result.failure(StorageException(StorageError.UNSUPPORTED, "Not enough memory to open this file"))
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            Result.failure(error)
        } finally {
            // Cancellation can discard the result between closing the stream and resuming the viewer.
            pending?.let { withContext(NonCancellable + Dispatchers.Default) { it.fill(0) } }
        }
    }

    /** Stages text in a sibling file before replacing the original to avoid truncation on write failure. */
    fun writeText(entry: Entry, content: String, onResult: (Result<Entry>) -> Unit) {
        scope.launch {
            val result = try {
                val saved = withContext(Dispatchers.IO) {
                    graph.providers.protectVaultBacking(entry.ref)
                    val provider = graph.providers.provider(entry.ref)
                    val parent = provider.parentOf(entry.ref)
                        ?: throw StorageException(StorageError.UNSUPPORTED, "This storage does not expose the containing folder")
                    // Same staging-name pattern as file operations. SAF providers may append a MIME
                    // extension, which only a staging name can tolerate.
                    val staging = ".luna-${UUID.randomUUID().toString().take(12)}-${UUID.randomUUID()}.partial"
                    val staged = provider.create(parent, staging, directory = false, mimeType = entry.mimeType)
                    var owned = staged
                    try {
                        provider.openWrite(staged.ref).useForWrite { it.write(content.toByteArray(Charsets.UTF_8)) }
                        owned = provider.stat(staged.ref)
                        if (owned.ref != staged.ref || owned.name != staged.name || owned.directory || owned.link) {
                            throw StorageException(StorageError.CONFLICT, "The staging item changed")
                        }
                        provider.commit(staged.ref, parent, entry.name, entry)
                    } catch (error: Throwable) {
                        withContext(NonCancellable) {
                            // A provider can keep the same document ID after publishing and then lose its reply.
                            runCatching {
                                val current = provider.stat(staged.ref)
                                if (current.name == staged.name && !current.directory && !current.link &&
                                    ExpectedOperationSource(owned).matches(current)) {
                                    if (provider is CheckedDeletion) provider.deleteStaged(current) else provider.delete(current.ref)
                                }
                            }
                        }
                        throw error
                    }
                }
                Result.success(saved)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            // The commit can change the file's ref and version, so the caller must keep the returned entry.
            // onResult runs outside the try: a throwing callback is not a write failure.
            onResult(result)
            if (result.isSuccess) onChanged(result.getOrThrow().ref, true)
        }
    }

    fun createTextFile(name: String, content: String = "") {
        if (_state.value.view is com.lunaexplorer.app.model.View.VirtualFolder) return
        val destination = _state.value.location?.ref ?: return
        scope.launch {
            try {
                val ref = withContext(Dispatchers.IO) {
                    graph.providers.protectVaultBacking(destination)
                    val provider = graph.providers.provider(destination)
                    val created = provider.create(destination, name, directory = false,
                        mimeType = "text/plain")
                    if (content.isNotEmpty()) {
                        provider.openWrite(created.ref).use { it.write(content.toByteArray(Charsets.UTF_8)) }
                    }
                    created.ref
                }
                onChanged(ref, false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                showMessage(error.message ?: "The file could not be created")
            }
        }
    }

    internal fun playbackSource(entry: Entry): PlaybackSource = PlaybackSource.create(application, graph.providers, entry)

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KiB", "MiB", "GiB")
        var value = bytes.toDouble() / 1024
        var index = 0
        while (value >= 1024 && index < units.lastIndex) { value /= 1024; index++ }
        return "%.1f %s".format(value, units[index])
    }

    suspend fun facts(entry: Entry): FileFacts = graph.inspector.inspect(entry)

    fun digestsFor(entry: Entry): Flow<DigestProgress> = graph.digests.compute(entry.ref, totalBytes = entry.size)

    fun setModified(entry: Entry, epochMillis: Long, onResult: (String) -> Unit) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { graph.providers.protectVaultBacking(entry.ref) }
                val stored = graph.inspector.setModified(entry.ref, epochMillis)
                onResult(if (stored == epochMillis) "Modification time updated"
                    else "Stored as ${DateFormat.getDateTimeInstance().format(Date(stored))}; " +
                        "this filesystem rounds timestamps")
                onChanged(entry.ref, true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                onResult(error.message ?: "The modification time could not be changed")
            }
        }
    }

    suspend fun currentCapabilities(entry: Entry): Set<Capability> = withContext(Dispatchers.IO) {
        try {
            graph.providers.provider(entry.ref).stat(entry.ref).capabilities
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ensureActive()
            entry.capabilities
        }
    }

    fun absolutePathOf(entry: Entry): String? = resolver.pathOf(entry.ref)

    suspend fun openSqliteForEditing(browser: SqliteBrowser, entry: Entry, path: String): SqliteBrowser.Handle {
        var opened: SqliteBrowser.Handle? = null
        try {
            withContext(Dispatchers.IO) { graph.providers.protectVaultBacking(entry.ref) }
            return sqliteMutation(mayWrite = true, ref = entry.ref) {
                browser.open(path, forWriting = true).also { opened = it }
            }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { opened?.close() }
            throw error
        }
    }

    suspend fun updateSqliteCell(
        browser: SqliteBrowser,
        handle: SqliteBrowser.Handle,
        table: String,
        column: String,
        identity: String,
        value: String?,
        type: Int,
    ): Result<Unit> = sqliteMutation(handle.writable, resolver.refFor(handle.path)) {
        browser.updateCell(handle, table, column, identity, value, type)
    }

    suspend fun insertSqliteRow(
        browser: SqliteBrowser,
        handle: SqliteBrowser.Handle,
        table: String,
        values: Map<String, SqlInput>,
    ): Result<Unit> = sqliteMutation(handle.writable, resolver.refFor(handle.path)) {
        browser.insertRow(handle, table, values)
    }

    suspend fun deleteSqliteRow(
        browser: SqliteBrowser,
        handle: SqliteBrowser.Handle,
        table: String,
        identity: String,
    ): Result<Unit> = sqliteMutation(handle.writable, resolver.refFor(handle.path)) {
        browser.deleteRow(handle, table, identity)
    }

    suspend fun executeSqlite(browser: SqliteBrowser, handle: SqliteBrowser.Handle, sql: String): Result<SqlPage> =
        sqliteMutation(handle.writable, resolver.refFor(handle.path)) { browser.execute(handle, sql) }

    private suspend fun <T> sqliteMutation(mayWrite: Boolean, ref: NodeRef?, block: suspend () -> T): T {
        try {
            return block()
        } finally {
            // SQLite may commit changes before an error or cancellation reaches the caller.
            if (mayWrite) withContext(NonCancellable + Dispatchers.Main.immediate) { onChanged(ref, true) }
        }
    }

    fun canEditTags(entry: Entry) = graph.inspector.canEditTags(entry)
    suspend fun readTags(entry: Entry): List<EditableTag> = graph.inspector.readTags(entry)

    fun writeTags(entry: Entry, values: Map<String, String>, onDone: () -> Unit) {
        scope.launch {
            val result = graph.inspector.writeTags(entry, values)
            when {
                result == null -> showMessage("Tags can only be written to a real file")
                result.isSuccess -> { showMessage("Tags saved"); onChanged(entry.ref, false) }
                else -> showMessage("Could not save tags: ${result.exceptionOrNull()?.message}")
            }
            onDone()
        }
    }

    private companion object {
        val USUAL_FOLDERS = listOf("Download", "Documents", "DCIM", "Pictures", "Music", "Movies")
    }
}

internal data class JsonEditTarget(val entry: Entry, val destination: NodeRef, val revision: ExpectedReplacement)

private const val PREVIEW_MEMORY_BYTES = 8 * 1024 * 1024
private const val VAULT_MEDIA_BYTES = 64 * 1024 * 1024
private const val MEDIA_MEMORY_BYTES = 16L * 1024 * 1024
private const val MEDIA_STAGE_BYTES = 16L * 1024 * 1024 * 1024
private const val TABLE_CONVERSION_BYTES = 256L * 1024 * 1024
private const val AUDIO_CONVERSION_BYTES = 4L * 1024 * 1024 * 1024
private const val SUBTITLE_CONVERSION_BYTES = 16L * 1024 * 1024

private fun InputStream.readFileBytes(size: Long?, limit: Long, vault: Boolean, checkActive: () -> Unit): ByteArray {
    val max = minOf(limit, Int.MAX_VALUE.toLong())
    val expected = size?.takeIf { it in 1..max }?.toInt()
    val blockSize = 128 * 1024
    val blocks = ArrayList<ByteArray>()
    var total = 0
    try {
        // Fill the result directly when the listing is accurate. A stale size still needs an EOF check.
        read@ while (true) {
            checkActive()
            val length = when {
                total == 0 && expected != null -> expected
                total == expected -> 1
                else -> minOf(max - total + 1, blockSize.toLong()).toInt()
            }
            val block = ByteArray(length)
            blocks += block
            var offset = 0
            while (offset < length) {
                checkActive()
                val count = read(block, offset, minOf(blockSize, length - offset))
                if (count < 0) break@read
                if (count == 0) throw StorageException(StorageError.IO, "The file stopped returning bytes")
                if (count > max - total) throw StorageException(StorageError.UNSUPPORTED, "This file is too large to open here")
                total += count
                offset += count
            }
        }
        checkActive()
        if (total == blocks.first().size) return blocks.removeAt(0)
        val bytes = ByteArray(total)
        var at = 0
        for (block in blocks) {
            val count = minOf(block.size, total - at)
            block.copyInto(bytes, at, 0, count)
            at += count
        }
        return bytes
    } finally {
        if (vault) blocks.forEach { it.fill(0) }
    }
}

private class VaultImageBuffer(private val limit: Int = VAULT_MEDIA_BYTES,
    private val tooLarge: String = "This image is too large to save in memory") : ByteArrayOutputStream() {
    override fun write(value: Int) {
        checkRoom(1)
        super.write(value)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        checkRoom(length)
        super.write(bytes, offset, length)
    }

    fun clear() = buf.fill(0)

    private fun checkRoom(length: Int) {
        if (length > limit - size()) throw IOException(tooLarge)
    }
}
