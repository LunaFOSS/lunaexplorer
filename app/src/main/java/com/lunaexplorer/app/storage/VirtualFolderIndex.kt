package com.lunaexplorer.app.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import com.lunaexplorer.app.model.VirtualFolder
import com.lunaexplorer.app.model.VirtualFolderRule
import com.lunaexplorer.app.model.VirtualFolderSource
import com.lunaexplorer.app.model.VirtualRuleField
import com.lunaexplorer.app.model.VirtualRuleMode
import com.lunaexplorer.app.model.entryComparator
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.FileAnnotation
import com.lunaexplorer.core.LocalPathComparison
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.NumberFilter
import com.lunaexplorer.core.PathAddressable
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.SearchFilter
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageFailureDetail
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.TextFilter
import com.lunaexplorer.core.hasTag
import com.lunaexplorer.core.isVaultEntry
import com.lunaexplorer.core.storageFailureDetail
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParserException

enum class VirtualSourcePhase { NEW, SCANNING, READY, PARTIAL, UNAVAILABLE }

data class VirtualSourceStatus(
    val ref: NodeRef,
    val phase: VirtualSourcePhase,
    val lastScanned: Long?,
    val indexed: Int,
    val pending: Int,
    val failures: Int,
    val stale: Boolean = false,
)

enum class VirtualIndexFailureStage(val label: String) {
    OPEN_SOURCE("Open source"), LIST_FOLDER("List folder"), MEDIA_DETAILS("Read media details"),
    CONTENTS("Read contents"), OCR("Recognize text"),
}

data class VirtualIndexFailure(val ref: NodeRef, val path: String, val stage: VirtualIndexFailureStage, val reason: String)

data class VirtualFolderMatch(
    val entry: Entry,
    val parent: NodeRef,
    val location: String,
    val snippet: String? = null,
    val page: Int? = null,
)

internal data class VirtualFolderResults(
    val matches: List<VirtualFolderMatch>,
    val sources: List<VirtualSourceStatus>,
    val limited: Boolean,
)

internal class VirtualFolderIndex(context: Context, private val registry: ProviderRegistry) {
    private val helper = VirtualIndexHelper(context)
    private val disk by lazy { VirtualIndexDatabase(helper.writableDatabase) }
    private val application = context.applicationContext
    private val indexDirectory by lazy { application.getDatabasePath(VIRTUAL_INDEX_DATABASE_NAME).parentFile?.canonicalFile }
    private val mutations = Mutex()
    private val activeScans = ConcurrentHashMap.newKeySet<NodeRef>()
    private val vaults = mutableMapOf<String, VaultIndex>()
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()

    private data class VaultIndex(val provider: StorageProvider, val index: VirtualIndexDatabase)

    fun requiresExplicitRefresh(ref: NodeRef): Boolean = requiresExplicitRefresh(ref, provider(ref))

    fun isIndexFile(path: File): Boolean = path.name in indexNames &&
        runCatching { path.canonicalFile.parentFile == indexDirectory }.getOrDefault(false)

    suspend fun needsReconfigure(source: VirtualFolderSource): Boolean = withContext(Dispatchers.IO) {
        if (!source.ref.isVaultEntry && !application.getDatabasePath(VIRTUAL_INDEX_DATABASE_NAME).exists()) return@withContext false
        val provider = provider(source.ref)
        val index = database(source.ref, provider) ?: return@withContext false
        try { index.scope(source.ref)?.let { it.flags != flagsOf(source, provider) } == true }
        catch (failure: Exception) {
            checkActive(failure)
            if (availableVault(source.ref, provider)) throw failure
            false
        }
    }

    suspend fun cleanupSources(keep: () -> Set<NodeRef>) = withContext(Dispatchers.IO) {
        if (!application.getDatabasePath(VIRTUAL_INDEX_DATABASE_NAME).exists()) return@withContext
        mutations.withLock {
            if (disk.removeMissing(keep())) publish()
        }
    }

    suspend fun scan(source: VirtualFolderSource, explicit: Boolean = false) = withContext(Dispatchers.IO) {
        mutations.withLock {
            val provider = provider(source.ref)
            if (requiresExplicitRefresh(source.ref, provider) && !explicit) return@withLock
            val index = database(source.ref, provider, create = true) ?: return@withLock
            activeScans.add(source.ref)
            try {
                val scope = index.begin(source, flagsOf(source, provider), preferAffected = !explicit)
                publish()
                val inaccessible = sourceProblem(provider, source.ref)
                if (inaccessible != null) {
                    val failure = VirtualIndexFailure(source.ref, "", VirtualIndexFailureStage.OPEN_SOURCE, inaccessible)
                    index.finishDirectory(scope, VirtualIndexDirectory(source.ref.key, ""), listOf(failure), inaccessible = true)
                    index.finishScope(source.ref, scope)
                } else runScan(source, requireNotNull(provider), index, scope)
            } catch (failure: Exception) {
                checkActive(failure)
                if (availableVault(source.ref, provider)) throw failure
            } finally {
                activeScans.remove(source.ref)
                publish()
            }
        }
    }

    suspend fun refreshAffected(sources: List<VirtualFolderSource>, folders: Set<NodeRef>) = withContext(Dispatchers.IO) {
        if (folders.isEmpty()) return@withContext
        markChanged(folders)
        mutations.withLock {
            for (source in sources) {
                val provider = provider(source.ref) ?: continue
                if (requiresExplicitRefresh(source.ref, provider)) continue
                val index = database(source.ref, provider) ?: continue
                try {
                    val scope = index.beginAffected(source.ref) ?: continue
                    publish()
                    runScan(source, provider, index, scope)
                }
                catch (failure: Exception) {
                    checkActive(failure)
                    if (availableVault(source.ref, provider)) throw failure
                } finally { publish() }
            }
        }
    }

    suspend fun markChanged(refs: Set<NodeRef>) = withContext(Dispatchers.IO) {
        var changed = false
        val hasPersistentIndex = application.getDatabasePath(VIRTUAL_INDEX_DATABASE_NAME).exists()
        for (group in refs.groupBy { it.provider }.values) {
            val ref = group.first()
            if (!ref.isVaultEntry && !hasPersistentIndex) continue
            val provider = provider(ref)
            val index = database(ref, provider) ?: continue
            try { if (index.markChanged(group)) changed = true }
            catch (failure: Exception) {
                checkActive(failure)
                if (availableVault(ref, provider)) throw failure
            }
        }
        if (changed) publish()
    }

    suspend fun statuses(sources: List<VirtualFolderSource>): List<VirtualSourceStatus> = withContext(Dispatchers.IO) {
        sources.map { status(it.ref) }
    }

    suspend fun failures(ref: NodeRef): List<VirtualIndexFailure> = withContext(Dispatchers.IO) {
        val provider = provider(ref)
        val index = database(ref, provider) ?: return@withContext emptyList()
        try {
            val details = index.failures(ref, currentCoroutineContext().job::ensureActive)
            if (currentVaultIndex(ref, provider?.let { VaultIndex(it, index) })) details else emptyList()
        } catch (failure: Exception) {
            checkActive(failure)
            if (availableVault(ref, provider)) throw failure
            emptyList()
        }
    }

    suspend fun indexedSearch(
        sources: List<VirtualFolderSource>, root: NodeRef, filter: SearchFilter, annotations: Map<NodeRef, FileAnnotation> = emptyMap(),
    ): List<Entry>? =
        withContext(Dispatchers.IO) {
            if (filter.text.isNotEmpty() || requiresExplicitRefresh(root)) return@withContext null
            val source = sources.firstOrNull { it.ref == root } ?: return@withContext null
            val provider = provider(root) ?: return@withContext null
            val index = database(root, provider) ?: return@withContext null
            val active = currentCoroutineContext().job::ensureActive
            try {
                val status = status(root)
                if (status.phase != VirtualSourcePhase.READY || status.stale) return@withContext null
                val seen = HashSet<NodeRef>()
                buildList {
                    index.rows(source, emptySet(), includeHidden = filter.includeHidden) { row ->
                        active()
                        val entry = row.match.entry
                        if (filter.matches(entry, annotations[entry.ref]) && seen.add(entry.ref)) add(entry)
                        size < filter.maxResults
                    }
                }.takeIf { currentVaultIndex(root, VaultIndex(provider, index)) }
            } catch (failure: Exception) {
                checkActive(failure)
                if (availableVault(root, provider)) throw failure
                null
            }
        }

    suspend fun query(
        sources: List<VirtualFolderSource>, folder: VirtualFolder, includeHidden: Boolean = false,
        annotations: Map<NodeRef, FileAnnotation> = emptyMap(),
    ): VirtualFolderResults = withContext(Dispatchers.IO) {
        val known = sources.associateBy { it.ref }
        val included = folder.roots.mapNotNull(known::get)
        val order = matchOrder(folder)
        val best = PriorityQueue(MAX_RESULTS, order.reversed())
        val seen = HashSet<NodeRef>()
        val exclusions = folder.exclusions.toHashSet()
        val now = System.currentTimeMillis()
        val active = currentCoroutineContext().job::ensureActive
        val openedVaults = mutableMapOf<String, VaultIndex>()
        val textHits = mutableMapOf<Triple<VirtualIndexDatabase, String, Int>, Map<Long, VirtualTextHit>>()
        for (source in included) {
            val ref = source.ref
            val provider = provider(ref)
            val index = database(ref, provider) ?: continue
            if (ref.isVaultEntry && provider != null) {
                val opened = VaultIndex(provider, index)
                val previous = openedVaults.putIfAbsent(provider.id, opened)
                if (previous != null && previous != opened) continue
            }
            val flags = flagsOf(source, provider)
            try {
                val matcher = VirtualRuleMatcher(folder.rule, now, flags, annotations) { phrase ->
                    textHits.getOrPut(Triple(index, phrase, flags and TEXT_MASK)) { index.textHits(phrase, flags, active) }
                }
                index.rows(source, exclusions, includeHidden) { row ->
                    active()
                    val outcome = matcher.match(row)
                    if (outcome.matches != true || !seen.add(row.match.entry.ref)) return@rows true
                    val result = row.match.copy(snippet = outcome.hit?.snippet, page = outcome.hit?.page)
                    if (best.size < MAX_RESULTS) best.add(result)
                    else if (order.compare(result, best.peek()) < 0) {
                        best.remove()
                        best.add(result)
                    }
                    true
                }
            } catch (failure: Exception) {
                checkActive(failure)
                if (availableVault(ref, provider)) throw failure
            }
        }
        val statuses = included.map { status(it.ref) }
        val results = best.sortedWith(order).filter { currentVaultIndex(it.entry.ref, openedVaults[it.entry.ref.provider]) }
        VirtualFolderResults(results, statuses, seen.size > MAX_RESULTS)
    }

    suspend fun remove(ref: NodeRef) = withContext(Dispatchers.IO) {
        mutations.withLock {
            try { database(ref, provider(ref))?.remove(ref) }
            catch (failure: Exception) {
                checkActive(failure)
                if (!ref.isVaultEntry) throw failure
            }
            publish()
        }
    }

    fun lockVault(providerId: String) {
        synchronized(vaults) { vaults.remove(providerId)?.index?.close() }
        publish()
    }

    private suspend fun runScan(
        source: VirtualFolderSource, provider: StorageProvider, index: VirtualIndexDatabase, scope: VirtualIndexScope,
    ): Unit = VirtualIndexContent(application).use { content ->
        val revisionTimer = RevisionTimer()
        while (availableVault(source.ref, provider)) {
            currentCoroutineContext().ensureActive()
            val directory = index.next(scope) ?: break
            val ref = NodeRef(source.ref.provider, directory.node)
            val entries = try {
                val entries = ArrayList<Entry>()
                provider.list(ref, complete = true).collect { batch ->
                    currentCoroutineContext().ensureActive()
                    entries.addAll(batch.filter { it.ref.provider == ref.provider && it.ref != ref && !isIndexEntry(provider, it) })
                }
                entries
            } catch (failure: Exception) {
                checkActive(failure)
                if (availableVault(source.ref, provider)) {
                    val stage = VirtualIndexFailureStage.LIST_FOLDER
                    val detail = VirtualIndexFailure(ref, directory.path, stage, failure.indexReason(stage))
                    index.finishDirectory(scope, directory, listOf(detail), inaccessible = true)
                    revisionTimer.publish()
                }
                continue
            }
            if (!availableVault(source.ref, provider)) return
            index.replaceListing(scope, directory, entries, recurse = scope.full)
            val failures = derive(provider, index, scope, directory, content)
            index.finishDirectory(scope, directory, failures)
            revisionTimer.publish()
        }
        if (availableVault(source.ref, provider)) index.finishScope(source.ref, scope)
    }

    private suspend fun derive(
        provider: StorageProvider, index: VirtualIndexDatabase, scope: VirtualIndexScope, directory: VirtualIndexDirectory,
        content: VirtualIndexContent,
    ): List<VirtualIndexFailure> {
        if (scope.flags == 0) return emptyList()
        val failures = mutableListOf<VirtualIndexFailure>()
        for ((entry, id, have) in index.derivations(scope, directory)) {
            currentCoroutineContext().ensureActive()
            if (!availableVault(entry.ref, provider)) break
            val wanted = scope.flags and have.inv()
            var done = 0
            var media: VirtualIndexMedia? = null
            if (wanted and VIRTUAL_MEDIA != 0) {
                try {
                    media = content.media(provider, entry)
                    done = done or VIRTUAL_MEDIA
                } catch (failure: Exception) {
                    checkActive(failure)
                    failures += failure.indexFailure(entry, directory, VirtualIndexFailureStage.MEDIA_DETAILS)
                }
            }
            for (kind in listOf(VIRTUAL_TEXT, VIRTUAL_OCR)) {
                if (wanted and kind == 0) continue
                try {
                    val chunks = content.text(provider, entry, fullText = kind == VIRTUAL_TEXT, ocr = kind == VIRTUAL_OCR)
                    if (chunks.isEmpty()) done = done or kind
                    else index.storeDerived(id, kind, null, kind, chunks)
                } catch (failure: Exception) {
                    checkActive(failure)
                    val stage = if (kind == VIRTUAL_TEXT) VirtualIndexFailureStage.CONTENTS else VirtualIndexFailureStage.OCR
                    failures += failure.indexFailure(entry, directory, stage)
                }
            }
            if (done != 0) index.storeDerived(id, done, media, 0, emptyList())
        }
        return failures
    }

    private suspend fun sourceProblem(provider: StorageProvider?, ref: NodeRef): String? {
        if (provider == null) return "Storage is unavailable"
        return try {
            val entry = provider.stat(ref)
            when {
                !entry.directory -> "The source is no longer a folder"
                entry.link -> "The source is a linked folder"
                else -> null
            }
        } catch (failure: Exception) {
            checkActive(failure)
            failure.indexReason(VirtualIndexFailureStage.OPEN_SOURCE)
        }
    }

    private suspend fun status(ref: NodeRef): VirtualSourceStatus {
        val provider = provider(ref)
        return try {
            val stored = database(ref, provider)?.status(ref) ?: VirtualSourceStatus(ref, VirtualSourcePhase.NEW, null, 0, 0, 0)
            when {
                provider == null || provider is PathAddressable && provider.shownPathOf(ref) == null ->
                    stored.copy(phase = VirtualSourcePhase.UNAVAILABLE)
                stored.phase == VirtualSourcePhase.SCANNING && ref !in activeScans && requiresExplicitRefresh(ref, provider) ->
                    stored.copy(phase = VirtualSourcePhase.PARTIAL, stale = true)
                else -> stored
            }
        } catch (failure: Exception) {
            checkActive(failure)
            if (availableVault(ref, provider)) throw failure
            VirtualSourceStatus(ref, VirtualSourcePhase.UNAVAILABLE, null, 0, 0, 0)
        }
    }

    private fun database(ref: NodeRef, provider: StorageProvider?, create: Boolean = false): VirtualIndexDatabase? {
        if (!ref.isVaultEntry) return disk
        if (provider == null) return null
        return synchronized(vaults) {
            if (!availableVault(ref, provider)) return@synchronized null
            val existing = vaults[provider.id]
            if (existing?.provider === provider) return@synchronized existing.index
            if (!create) return@synchronized null
            existing?.index?.close()
            val database = SQLiteDatabase.create(null)
            try {
                database.execSQL("PRAGMA temp_store=MEMORY")
                VirtualIndexDatabase.create(database)
                val index = VirtualIndexDatabase(database)
                vaults[provider.id] = VaultIndex(provider, index)
                index
            } catch (failure: Throwable) {
                database.close()
                throw failure
            }
        }
    }

    private fun provider(ref: NodeRef): StorageProvider? = registry.all.firstOrNull { it.id == ref.provider }

    private fun availableVault(ref: NodeRef, provider: StorageProvider?): Boolean =
        !ref.isVaultEntry || provider != null && this.provider(ref) === provider &&
            (provider as? MountedFileVault)?.accessAllowed?.invoke() != false

    private fun currentVaultIndex(ref: NodeRef, opened: VaultIndex?): Boolean =
        !ref.isVaultEntry || opened != null && synchronized(vaults) {
            availableVault(ref, opened.provider) && vaults[ref.provider] == opened
        }

    private fun flagsOf(source: VirtualFolderSource, provider: StorageProvider?): Int =
        if (provider == null || requiresExplicitRefresh(source.ref, provider)) 0
        else VIRTUAL_MEDIA or (if (source.fullText) VIRTUAL_TEXT else 0) or (if (source.ocr) VIRTUAL_OCR else 0)

    private fun requiresExplicitRefresh(ref: NodeRef, provider: StorageProvider?): Boolean =
        Feature.NETWORK in provider?.features.orEmpty() ||
            (ref.provider == "saf" && Uri.parse(ref.key).authority != "com.android.externalstorage.documents")

    private fun isIndexEntry(provider: StorageProvider, entry: Entry): Boolean {
        if (entry.directory || entry.name !in indexNames || Feature.NETWORK in provider.features) return false
        val path = when (provider) {
            is PathAddressable -> provider.shownPathOf(entry.ref)?.let(::File)
            is LocalPathComparison -> provider.localPathForComparison(entry.ref)
            else -> null
        }
        return path?.let(::isIndexFile) == true
    }

    private fun publish() { changes.update { it + 1 } }

    private inner class RevisionTimer {
        private var last = System.nanoTime()
        fun publish() {
            val now = System.nanoTime()
            if (now - last >= 300_000_000L) {
                last = now
                this@VirtualFolderIndex.publish()
            }
        }
    }

    private companion object {
        const val MAX_RESULTS = 5000
        val indexNames = listOf("", "-journal", "-wal", "-shm").mapTo(HashSet()) { VIRTUAL_INDEX_DATABASE_NAME + it }
    }
}

private suspend fun checkActive(failure: Exception) {
    currentCoroutineContext().ensureActive()
    if (failure is CancellationException) throw failure
}

private fun Exception.indexFailure(entry: Entry, directory: VirtualIndexDirectory, stage: VirtualIndexFailureStage): VirtualIndexFailure {
    val path = if (directory.path.isEmpty()) entry.name else "${directory.path}/${entry.name}"
    return VirtualIndexFailure(entry.ref, path, stage, indexReason(stage))
}

private fun Exception.indexReason(stage: VirtualIndexFailureStage): String {
    val causes = generateSequence<Throwable>(this) { it.cause }.take(8).toList()
    val reason = causes.firstNotNullOfOrNull { cause ->
        when (cause) {
            is StorageException -> cause.reason.takeUnless { it == StorageError.IO }
            is RemoteFailure -> cause.reason.takeUnless { it == StorageError.IO }
            is SecurityException, is AccessDeniedException -> StorageError.PERMISSION
            is FileNotFoundException, is NoSuchFileException -> StorageError.NOT_FOUND
            is SocketTimeoutException -> StorageError.TIMEOUT
            is UnknownHostException, is ConnectException, is NoRouteToHostException -> StorageError.OFFLINE
            else -> null
        }
    }
    val http = storageFailureDetail as? StorageFailureDetail.Http
    if (http != null) {
        val status = "${http.method.name} HTTP ${http.status}"
        return reason?.let { "${it.indexLabel()} ($status)" } ?: status
    }
    if (reason != null) return reason.indexLabel()
    causes.filterIsInstance<VirtualIndexContentFailure>().firstOrNull()?.message?.let { return it }
    if (causes.any { it is ZipException || it is XmlPullParserException }) return "Document data is malformed"
    if (stage == VirtualIndexFailureStage.MEDIA_DETAILS) {
        val code = causes.firstNotNullOfOrNull { cause ->
            cause.message?.let { mediaStatus.matchEntire(it)?.groupValues?.get(1) }
        }
        if (code != null) return "Android's media reader could not open this file (error $code)"
    }
    if (causes.any { it is IOException }) return "Storage read failed"
    return when (stage) {
        VirtualIndexFailureStage.OPEN_SOURCE -> "Could not open the source"
        VirtualIndexFailureStage.LIST_FOLDER -> "Could not list this folder"
        VirtualIndexFailureStage.MEDIA_DETAILS -> "Android could not read this file's media details"
        VirtualIndexFailureStage.CONTENTS -> "Could not read this file's contents"
        VirtualIndexFailureStage.OCR -> "Could not recognize text in this file"
    }
}

private fun StorageError.indexLabel(): String = when (this) {
    StorageError.PERMISSION -> "Access denied"
    StorageError.NOT_FOUND -> "Item no longer exists"
    StorageError.DISCONNECTED -> "Storage disconnected"
    StorageError.NO_SPACE -> "Storage is full"
    StorageError.CONFLICT -> "Storage reported a conflict"
    StorageError.UNSUPPORTED -> "Storage does not support this read"
    StorageError.INVALID_NAME -> "Storage rejected the item name"
    StorageError.IO -> "Storage read failed"
    StorageError.AUTH -> "Authentication required or rejected"
    StorageError.OFFLINE -> "Storage could not be reached"
    StorageError.TIMEOUT -> "Storage timed out"
    StorageError.RATE_LIMITED -> "Storage limited requests"
}

private val mediaStatus = Regex("setDataSource failed: status = (-?(?:0x[0-9A-Fa-f]{1,8}|[0-9]{1,10}))")

private const val TEXT_MASK = VIRTUAL_TEXT or VIRTUAL_OCR

private data class VirtualRuleOutcome(val matches: Boolean?, val hit: VirtualTextHit? = null)

private class VirtualRuleMatcher(
    rule: VirtualFolderRule, private val now: Long, private val flags: Int,
    private val annotations: Map<NodeRef, FileAnnotation>, private val hits: (String) -> Map<Long, VirtualTextHit>,
) {
    private val compiled = compile(rule)

    fun match(row: VirtualIndexRow): VirtualRuleOutcome = compiled(row)

    private fun compile(rule: VirtualFolderRule): (VirtualIndexRow) -> VirtualRuleOutcome = when (rule) {
        is VirtualFolderRule.Group -> {
            val rules = rule.rules.map(::compile)
            val evaluate: (VirtualIndexRow) -> VirtualRuleOutcome = { row ->
                val outcomes = rules.map { it(row) }
                val match = rule.mode.evaluate(outcomes) { it.matches }
                VirtualRuleOutcome(match, outcomes.firstNotNullOfOrNull { it.hit }.takeIf { match == true && rule.mode != VirtualRuleMode.NONE })
            }
            evaluate
        }
        is VirtualFolderRule.Predicate -> compilePredicate(rule)
    }

    private fun compilePredicate(rule: VirtualFolderRule.Predicate): (VirtualIndexRow) -> VirtualRuleOutcome {
        if (rule.field == VirtualRuleField.TAG) return { row ->
            VirtualRuleOutcome(annotations[row.match.entry.ref].hasTag(rule.value))
        }
        if (rule.field == VirtualRuleField.CONTENT) {
            val matches = hits(rule.value)
            return { row ->
                val hit = matches[row.id]
                val indexed = flags and TEXT_MASK and row.flags
                VirtualRuleOutcome(when {
                    hit != null -> true
                    row.match.entry.directory -> false
                    indexed == (flags and TEXT_MASK) && indexed != 0 -> false
                    else -> null
                }, hit)
            }
        }
        val number: ((VirtualIndexRow) -> Long?)? = when (rule.field) {
            VirtualRuleField.SIZE -> { row -> row.match.entry.size }
            VirtualRuleField.MODIFIED -> { row -> row.match.entry.modified }
            VirtualRuleField.WIDTH -> { row -> row.media.width }
            VirtualRuleField.HEIGHT -> { row -> row.media.height }
            VirtualRuleField.DURATION -> { row -> row.media.duration?.div(1000) }
            VirtualRuleField.CAPTURED -> { row -> row.media.captured }
            else -> null
        }
        if (number != null) {
            val value = rule.value.toLongOrNull() ?: return { VirtualRuleOutcome(null) }
            val filter = NumberFilter(rule.operator, value, now)
            return { row -> VirtualRuleOutcome(number(row)?.let(filter::matches)) }
        }
        val filter = TextFilter(rule.operator, rule.value)
        return { row ->
            val entry = row.match.entry
            val text = when (rule.field) {
                VirtualRuleField.NAME -> entry.name
                VirtualRuleField.EXTENSION -> entry.name.substringAfterLast('.', "")
                VirtualRuleField.MIME_TYPE -> entry.mimeType
                VirtualRuleField.KIND -> if (entry.directory) "folder" else "file"
                else -> error("Invalid text field")
            }
            VirtualRuleOutcome(filter.matches(text))
        }
    }
}

private fun matchOrder(folder: VirtualFolder): Comparator<VirtualFolderMatch> {
    val order = folder.sort.entryComparator(folder.descending)
    return Comparator<VirtualFolderMatch> { left, right -> order.compare(left.entry, right.entry) }
        .thenBy { it.location }.thenBy { it.entry.ref.provider }.thenBy { it.entry.ref.key }
}
