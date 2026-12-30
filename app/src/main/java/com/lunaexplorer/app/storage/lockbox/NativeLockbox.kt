package com.lunaexplorer.app.storage.lockbox

import com.lunaexplorer.app.storage.cryptomator.WebDavCertificateException
import com.lunaexplorer.core.TagImportOptions
import com.lunaexplorer.core.TagImportReport
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException

internal class LockboxEntry(val path: String, val size: Long, val modified: Long? = null)
internal typealias LockboxTagMode = com.lunaexplorer.core.CatalogTagMode
internal data class LockboxCleanup(val objects: Int, val bytes: Long, val deferred: Int, private val inventory: String) {
    fun confirmation() = "$objects,$bytes,$deferred,$inventory"
    override fun toString() = "LockboxCleanup"
}

internal class LockboxManifestException(val line: Int?, val missing: Boolean, val tooLarge: Boolean = false) :
    IOException("Invalid LunaLockbox tag manifest")

internal object LockboxBridge {
    init { System.loadLibrary("luna_vault") }

    external fun invoke(callbacks: Any, handle: Long, command: Int, args: CharArray, number: Long,
        password: ByteArray?, input: InputStream?, buffer: ByteArray?, offset: Int, length: Int): Long
}

internal class NativeLockbox(val store: LockboxStore) : AutoCloseable {
    private var handle = 0L
    private var closed = false
    private var active = false
    private var config: ByteArray? = null
    private var headDigest: ByteArray? = null
    private var headLimit = 0
    private var cleanupPublished = false
    private var receiver: ((String, Long) -> Unit)? = null

    @Suppress("unused")
    private fun emit(path: String, size: Long) {
        checkNotNull(receiver).invoke(path, size)
    }

    private fun digest(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)

    private fun recordHead(bytes: ByteArray, limit: Int) {
        if (bytes.size > limit) throw LockboxException(LockboxException.CORRUPT)
        if (config == null) config = lockboxPasswordConfig(bytes)
        headLimit = limit
        headDigest = digest(bytes)
    }

    @Suppress("unused")
    private fun exchange(action: Int, name: String, expected: ByteArray?, bytes: ByteArray?, limit: Int): Array<ByteArray> {
        if (action != READ && action != HEAD && action != LIST_OBJECTS && !store.writable) throw LockboxException(LockboxException.READ_ONLY)
        when (action) {
            LIST_OBJECTS -> return arrayOf(store.listObjects(limit))
            PREPARE_CLEANUP -> store.prepareCleanup()
            DELETE_OBJECT -> store.deleteObject(name, requireNotNull(bytes))
            PREPARE_CREATE -> store.prepareCreate()
            PREPARE_UPDATE -> store.prepareUpdate()
            READ -> return arrayOf(store.read(name, limit))
            HEAD -> {
                val head = store.head(limit)
                if (head.size != 2 || head[1].isNotEmpty() != store.writable) throw LockboxException(LockboxException.READ_ONLY)
                if (handle == 0L) recordHead(head[0], limit)
                return head
            }
            CREATE -> store.create(name, requireNotNull(bytes))
            PUBLISH -> {
                val revision = store.publish(expected, requireNotNull(bytes))
                if (revision.isEmpty()) throw LockboxException(LockboxException.COMMIT_UNCERTAIN)
                cleanupPublished = true
                recordHead(bytes, limit)
                return arrayOf(revision)
            }
            else -> throw LockboxException(LockboxException.INVALID)
        }
        return emptyArray()
    }

    private fun call(command: Int, fields: List<String> = emptyList(), number: Long = 0, password: ByteArray? = null,
        input: InputStream? = null, buffer: ByteArray? = null, offset: Int = 0, length: Int = 0): Long {
        if (closed || active || (handle == 0L) != (command == OPEN)) throw LockboxException(LockboxException.CLOSED)
        val count = fields.sumOf { it.length.toLong() + 1 }
        if (count > Int.MAX_VALUE) throw LockboxException(LockboxException.TOO_LARGE)
        val args = CharArray(count.toInt())
        active = true
        try {
            var at = 0
            for (field in fields) {
                if ('\u0000' in field) throw LockboxException(LockboxException.INVALID)
                field.toCharArray(args, at)
                at += field.length + 1
            }
            val result = LockboxBridge.invoke(this, handle, command, args, number, password, input, buffer, offset, length)
            if (result < 0) throw LockboxException((-result).toInt())
            return result
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: LockboxException) {
            throw failure
        } catch (failure: WebDavCertificateException) {
            if (command == OPEN) throw failure
            throw LockboxException(LockboxException.UNAVAILABLE)
        } catch (_: Exception) {
            throw LockboxException(LockboxException.UNAVAILABLE)
        } finally {
            active = false
            args.fill('\u0000')
        }
    }

    @Synchronized fun open(password: ByteArray, create: Boolean, cipher: Int = 1, checkpoint: String? = null) {
        if (create && !store.writable) throw LockboxException(LockboxException.READ_ONLY)
        if ((create && checkpoint != null) || cipher !in 1..3 || password.size !in 1..4096) throw LockboxException(LockboxException.INVALID)
        handle = call(OPEN, listOfNotNull(checkpoint), if (create) cipher.toLong() else 0L, password)
    }

    @Synchronized fun checkOpen() { call(CIPHER) }
    @Synchronized fun formatVersion() = call(FORMAT_VERSION).toInt()
    @Synchronized fun cipher() = call(CIPHER).toInt()
    @Synchronized fun chunkOverhead() = if (cipher() == 3) 56 else 40
    @Synchronized fun passwordConfig(): ByteArray {
        checkOpen()
        return checkNotNull(config).clone()
    }

    @Synchronized fun checkCurrent() {
        checkOpen()
        val current = store.head(headLimit)
        if (current.size != 2 || !digest(current[0]).contentEquals(headDigest)) throw LockboxException(LockboxException.CONFLICT)
    }

    private fun rows(command: Int, fields: List<String>, number: Long = 0, password: ByteArray? = null,
        receive: (String, Long) -> Unit): Long {
        check(receiver == null)
        receiver = receive
        return try { call(command, fields, number, password) } finally { receiver = null }
    }

    private fun collect(command: Int, fields: List<String>): List<LockboxEntry> = buildList {
        rows(command, fields) { name, value -> add(LockboxEntry(name, value)) }
    }

    // With a null query, return the tagged-file total and counts without
    // exporting paths. A blank search lists every file within the tag bounds.
    @Synchronized fun scan(query: String?, minTags: Int, maxTags: Int?, counts: MutableMap<String, Int>,
        check: () -> Unit, file: (String) -> Unit): Int {
        val maximum = maxTags ?: Int.MAX_VALUE
        if (minTags < 0 || maximum < minTags) throw LockboxException(LockboxException.INVALID)
        val bounds = (minTags.toLong() shl 32) or maximum.toLong()
        val fields = if (query == null) emptyList() else listOf(query.ifBlank { "" })
        return rows(if (query == null) CATALOG else BROWSE, fields, bounds) { text, count ->
            check()
            if (count > 0) {
                counts[text] = count.toInt()
            } else {
                var start = 0
                while (start < text.length) {
                    val end = text.indexOf('\u0000', start)
                    if (end <= start) throw LockboxException(LockboxException.CORRUPT)
                    file(text.substring(start, end))
                    start = end + 1
                }
            }
        }.toInt()
    }

    @Synchronized fun files(): Array<LockboxEntry> {
        val result = ArrayList<LockboxEntry>()
        var modified: Long? = null
        rows(FILES, emptyList()) { text, size ->
            if (text.startsWith("\u0000T")) modified = text.substring(2).toLongOrNull()
            else {
                result.add(LockboxEntry(text, size, modified))
                modified = null
            }
        }
        return result.toTypedArray()
    }
    @Synchronized fun search(query: String) = collect(SEARCH, listOf(query)).toTypedArray()
    @Synchronized fun tags(path: String) = collect(TAGS, listOf(path)).map { it.path }
    @Synchronized fun setTags(path: String, tags: List<String>) { call(SET_TAGS, listOf(path) + tags) }

    @Synchronized fun read(path: String, position: Long, buffer: ByteArray, offset: Int, length: Int): Int =
        call(READ_FILE, listOf(path), position, buffer = buffer, offset = offset, length = length).toInt()

    @Synchronized fun add(path: String, size: Long, input: InputStream, tags: List<String> = emptyList(),
        modified: Long? = null) {
        call(ADD, listOf(path, modified?.toString().orEmpty()) + tags, size, input = input)
    }

    @Synchronized fun importTagged(source: String?, manifest: String?, prefix: String, finalPrefix: String,
        options: TagImportOptions, dryRun: Boolean, verify: Boolean, check: () -> Unit,
        progress: (Int, Long) -> Unit = { _, _ -> },
        onFile: (String, Long, Long?, ByteArray?) -> Unit = { _, _, _, _ -> }): TagImportReport {
        var line: Int? = null
        var report: TagImportReport? = null
        var modified: Long? = null
        val fields = if (source == null) listOf(requireNotNull(manifest), prefix)
            else listOf(source, manifest.orEmpty(), prefix, finalPrefix) + options.sharedTags
        var flags = when (options.mode) {
            LockboxTagMode.ADD -> 0L
            LockboxTagMode.REMOVE -> 32L
            LockboxTagMode.REPLACE -> 64L
        }
        if (verify) flags = flags or 1L
        if (dryRun) flags = flags or 2L
        if (options.strict) flags = flags or 4L
        if (options.listedOnly) flags = flags or 8L
        if (options.excludeHidden) flags = flags or 16L
        if (options.singleFile) flags = flags or 128L
        try {
            rows(if (source == null) IMPORT_TAGS else IMPORT_TAGGED, fields, flags) { text, value ->
                check()
                val separator = text.indexOf('\u0000')
                when {
                    text.isEmpty() -> line = value.toInt().takeIf { it > 0 }
                    text.startsWith("\u0000R") -> {
                        val n = text.substring(2).split(',')
                        report = TagImportReport(n[0].toInt(), n[1].toInt(), n[2].toInt(), n[3].toInt(),
                            n[4].toLong(), n[5].toInt(), n[6].toInt())
                    }
                    text.startsWith("\u0000T") -> modified = text.substring(2).toLongOrNull()
                    separator == 0 -> progress(text.substring(1).toInt(), value)
                    else -> {
                        val digest = if (separator < 0) null else ByteArray(32) { text[separator + 1 + it].code.toByte() }
                        onFile(if (separator < 0) text else text.substring(0, separator), value, modified, digest)
                        modified = null
                    }
                }
            }
            return checkNotNull(report)
        } catch (failure: LockboxException) {
            when (failure.code) {
                INVALID_MANIFEST -> throw LockboxManifestException(line, missing = false)
                MISSING_ENTRIES -> throw LockboxManifestException(null, missing = true)
                PLAN_TOO_LARGE -> throw LockboxManifestException(null, missing = false, tooLarge = true)
                else -> throw failure
            }
        }
    }

    @Synchronized fun exportTags(destination: String, check: () -> Unit) =
        rows(EXPORT_TAGS, listOf(destination)) { _, _ -> check() }.toInt()

    @Synchronized fun editFiles(paths: Map<String, String?>, mode: LockboxTagMode?, tags: List<String>, delete: Boolean) {
        val fields = buildList {
            add(if (delete) "DELETE" else mode?.name ?: "MOVE")
            addAll(tags)
            for ((path, destination) in paths) {
                add(path)
                add(destination.orEmpty())
            }
        }
        call(EDIT_FILES, fields, tags.size.toLong())
    }

    @Synchronized fun extractTree(source: String, destination: String, verify: Boolean, check: () -> Unit, progress: (Long) -> Unit) {
        val fields = if (verify) listOf(source, destination, "verify") else listOf(source, destination)
        var last = -1L
        rows(EXTRACT_TREE, fields) { _, bytes ->
            check()
            if (bytes > last) {
                last = bytes
                progress(bytes)
            }
        }
    }

    @Synchronized fun verify() { call(VERIFY) }
    @Synchronized fun checkpoint(destination: String? = null) = call(CHECKPOINT, listOfNotNull(destination))

    @Synchronized fun changePassword(current: ByteArray, replacement: ByteArray) {
        if (current.size !in 1..4096 || replacement.size !in 1..4096) throw LockboxException(LockboxException.INVALID)
        val pair = current + replacement
        try {
            call(CHANGE_PASSWORD, number = current.size.toLong(), password = pair)
        } finally { pair.fill(0) }
    }

    @Synchronized fun prune(directory: String?, password: ByteArray?, pin: String?, confirmed: LockboxCleanup?,
        check: () -> Unit, identity: String = ""): LockboxCleanup {
        var plan: LockboxCleanup? = null
        cleanupPublished = false
        try {
            rows(PRUNE, listOf(directory.orEmpty(), pin.orEmpty(), confirmed?.confirmation().orEmpty(), identity),
                password = password) { text, _ ->
                check()
                if (text.isNotEmpty()) {
                    val parts = text.split(',')
                    plan = LockboxCleanup(parts[0].toInt(), parts[1].toLong(), parts[2].toInt(), parts[3])
                }
            }
            return checkNotNull(plan)
        } catch (error: Exception) {
            if (cleanupPublished && (error as? LockboxException)?.code != LockboxException.COMMIT_UNCERTAIN)
                throw LockboxException(LockboxException.CLEANUP)
            throw error
        } finally { cleanupPublished = false }
    }

    @Synchronized fun edit(changes: Map<String, String?>) {
        val fields = buildList {
            for ((from, to) in changes) {
                if (to != null && to.isEmpty()) throw LockboxException(LockboxException.INVALID)
                add(from)
                add(to.orEmpty())
            }
        }
        call(EDIT, fields)
    }

    @Synchronized override fun close() {
        if (closed) return
        check(!active)
        try {
            if (handle != 0L) call(CLOSE)
        } finally {
            closed = true
            handle = 0L
            config?.fill(0)
            headDigest?.fill(0)
            store.close()
        }
    }

    companion object {
        private const val OPEN = 1
        private const val CLOSE = 2
        private const val CIPHER = 3
        private const val FILES = 4
        private const val SEARCH = 5
        private const val TAGS = 6
        private const val SET_TAGS = 7
        private const val ADD = 8
        private const val EDIT = 9
        private const val READ_FILE = 10
        private const val CATALOG = 11
        private const val BROWSE = 12
        private const val IMPORT_TAGGED = 13
        private const val FORMAT_VERSION = 14
        private const val IMPORT_TAGS = 15
        private const val EXPORT_TAGS = 16
        private const val EDIT_FILES = 17
        private const val VERIFY = 18
        private const val CHANGE_PASSWORD = 19
        private const val CHECKPOINT = 20
        private const val PRUNE = 21
        private const val EXTRACT_TREE = 22

        private const val INVALID_MANIFEST = 17
        private const val MISSING_ENTRIES = 18
        private const val PLAN_TOO_LARGE = 19


        private const val PREPARE_CREATE = 1
        private const val PREPARE_UPDATE = 2
        private const val READ = 3
        private const val HEAD = 4
        private const val CREATE = 5
        private const val PUBLISH = 6
        private const val LIST_OBJECTS = 7
        private const val PREPARE_CLEANUP = 8
        private const val DELETE_OBJECT = 9
    }
}
