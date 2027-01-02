package com.lunaexplorer.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import java.util.UUID
import java.io.File
import java.io.Writer
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteOpenHelper
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.ConflictRow
import com.lunaexplorer.app.model.OperationProgress
import com.lunaexplorer.app.model.QueueItem
import com.lunaexplorer.app.model.ProcedureRun
import com.lunaexplorer.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class JournalRecord(
    val detail: String,
    val artifacts: List<NodeRef> = emptyList(),
    val result: String? = null,
    val source: NodeRef? = null,
    val destination: NodeRef? = null,
)

class LunaDatabase(private val context: Context, databaseName: String = "luna.db") : SQLiteOpenHelper(context, databaseName, null, 5) {
    private val json = SessionCodec.json
    private fun ref(value: NodeRef): String = json.encodeToString(value)
    private fun nodeRef(text: String): NodeRef = json.decodeFromString(text)
    private fun refs(text: String): List<NodeRef> = json.decodeFromString(text)
    private val vaultRequests = mutableMapOf<String, OperationRequest>()
    private val vaultConflicts = mutableMapOf<String, List<ConflictRow>>()
    private val closedVaults = mutableSetOf<String>()

    private fun conflictRows(id: String, text: String): List<ConflictRow> = vaultConflicts[id] ?: json.decodeFromString(text)
    private val lock = Mutex()
    private var lastPublishedAt = 0L
    private val changedJournals = mutableSetOf<String>()
    private val _queue = MutableStateFlow<List<QueueItem>>(emptyList())
    val queue = _queue.asStateFlow()
    private var historyPageSize = HISTORY_PAGE_SIZE
    private var historyLimitLoaded = false
    private var historyLimit: Int? = null
    private val _moreOperationHistory = MutableStateFlow(false)
    val moreOperationHistory = _moreOperationHistory.asStateFlow()
    private val _procedureRuns = MutableStateFlow<List<ProcedureRun>>(emptyList())
    val procedureRuns = _procedureRuns.asStateFlow()
    private val _pausedProcedureSchedules = MutableStateFlow<Set<String>>(emptySet())
    val pausedProcedureSchedules = _pausedProcedureSchedules.asStateFlow()
    private val _trash = MutableStateFlow<List<TrashedItem>>(emptyList())
    val trash = _trash.asStateFlow()
    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE session (id INTEGER PRIMARY KEY CHECK(id=1), payload TEXT NOT NULL)")
        db.execSQL("CREATE TABLE operations (id TEXT PRIMARY KEY, created INTEGER NOT NULL, payload TEXT NOT NULL, title TEXT NOT NULL, status TEXT NOT NULL, detail TEXT NOT NULL DEFAULT '', bytes INTEGER NOT NULL DEFAULT 0, current_name TEXT NOT NULL DEFAULT '', conflicts TEXT NOT NULL DEFAULT '[]', cancelled INTEGER NOT NULL DEFAULT 0, procedure_id TEXT, interruption_dismissed INTEGER NOT NULL DEFAULT 0, finished INTEGER)")
        db.execSQL("CREATE INDEX operation_order ON operations(status, created)")
        db.execSQL("CREATE INDEX procedure_order ON operations(procedure_id, created)")
        db.execSQL("CREATE TABLE operation_events (sequence INTEGER PRIMARY KEY AUTOINCREMENT, operation_id TEXT NOT NULL REFERENCES operations(id), message TEXT NOT NULL, artifacts TEXT NOT NULL DEFAULT '[]', source TEXT, destination TEXT)")
        db.execSQL("CREATE INDEX event_order ON operation_events(operation_id, sequence)")
        db.execSQL(TRASH_TABLE)
        db.execSQL(OPEN_DEFAULTS_TABLE)
        createAnnotationTables(db)
        createOperationHistory(db)
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion !in 1..4 || newVersion != 5) {
            throw SQLiteException("Unsupported Luna database schema: $oldVersion (expected $newVersion)")
        }
        if (oldVersion == 1) {
            db.execSQL("ALTER TABLE operations ADD COLUMN procedure_id TEXT")
            db.execSQL("CREATE INDEX procedure_order ON operations(procedure_id, created)")
        }
        if (oldVersion < 3) db.execSQL("ALTER TABLE operations ADD COLUMN interruption_dismissed INTEGER NOT NULL DEFAULT 0")
        if (oldVersion < 4) createAnnotationTables(db)
        db.execSQL("ALTER TABLE operations ADD COLUMN finished INTEGER")
        createOperationHistory(db)
        db.execSQL("""
            INSERT INTO procedure_schedule_state(procedure_id,operation_id,status,scheduled_at)
            SELECT procedure_id,id,status,(
                SELECT CAST(substr(s.id,length('procedure:' || o.procedure_id || ':') + 1) AS INTEGER)
                FROM operations s WHERE s.procedure_id=o.procedure_id
                  AND substr(s.id,1,length('procedure:' || o.procedure_id || ':'))='procedure:' || o.procedure_id || ':'
                ORDER BY s.rowid DESC LIMIT 1
            ) FROM operations o WHERE o.procedure_id IS NOT NULL AND o.rowid=(
                SELECT rowid FROM operations WHERE procedure_id=o.procedure_id ORDER BY created DESC,rowid DESC LIMIT 1
            )
        """.trimIndent())
    }
    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { lock.withLock { block() } }

    private fun createOperationHistory(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX operation_history_order ON operations(COALESCE(finished,created))")
        db.execSQL("CREATE TABLE procedure_schedule_state (procedure_id TEXT PRIMARY KEY, operation_id TEXT NOT NULL, status TEXT NOT NULL, scheduled_at INTEGER)")
        db.execSQL("""
            CREATE TRIGGER operation_finished AFTER UPDATE OF status ON operations
            WHEN OLD.status IN ($PENDING_OPERATION_STATUSES) AND NEW.status NOT IN ($PENDING_OPERATION_STATUSES)
            BEGIN
                UPDATE operations SET finished=CAST((julianday('now')-2440587.5)*86400000 AS INTEGER) WHERE id=NEW.id;
            END
        """.trimIndent())
        db.execSQL("""
            CREATE TRIGGER procedure_status AFTER UPDATE OF status ON operations
            WHEN NEW.procedure_id IS NOT NULL AND NEW.status<>OLD.status
            BEGIN
                UPDATE procedure_schedule_state SET status=NEW.status WHERE procedure_id=NEW.procedure_id AND operation_id=NEW.id;
            END
        """.trimIndent())
    }

    private fun createAnnotationTables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE file_annotations (ref TEXT PRIMARY KEY NOT NULL, payload TEXT NOT NULL)")
        db.execSQL("CREATE TABLE file_annotation_ancestors (ancestor TEXT NOT NULL, item TEXT NOT NULL REFERENCES file_annotations(ref) ON DELETE CASCADE, PRIMARY KEY(ancestor, item))")
        db.execSQL("CREATE INDEX file_annotation_items ON file_annotation_ancestors(item)")
    }

    internal suspend fun fileAnnotations(): Map<NodeRef, StoredFileAnnotation> = io {
        readAnnotations("SELECT ref, payload FROM file_annotations", null)
    }

    internal suspend fun fileAnnotations(refs: Collection<NodeRef>): Map<NodeRef, StoredFileAnnotation> = io {
        buildMap {
            for (batch in refs.distinct().chunked(500)) {
                putAll(readAnnotations("SELECT ref, payload FROM file_annotations WHERE ref IN (${batch.joinToString(",") { "?" }})",
                    batch.map(::ref).toTypedArray()))
            }
        }
    }

    internal suspend fun annotationTree(root: NodeRef): Map<NodeRef, StoredFileAnnotation> = io {
        val key = ref(root)
        readAnnotations("SELECT ref, payload FROM file_annotations WHERE ref=? OR ref IN " +
            "(SELECT item FROM file_annotation_ancestors WHERE ancestor=?)", arrayOf(key, key))
    }

    private fun readAnnotations(sql: String, args: Array<String>?): Map<NodeRef, StoredFileAnnotation> =
        readableDatabase.rawQuery(sql, args).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) put(nodeRef(cursor.getString(0)), json.decodeFromString(cursor.getString(1)))
            }
        }

    internal suspend fun writeFileAnnotations(updates: Map<NodeRef, StoredFileAnnotation?>) = io {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for ((item, annotation) in updates) {
                val key = ref(item)
                db.delete("file_annotations", "ref=?", arrayOf(key))
                if (annotation != null) {
                    db.execSQL("INSERT INTO file_annotations(ref,payload) VALUES(?,?)", arrayOf(key, json.encodeToString(annotation)))
                    for (ancestor in annotation.ancestors) db.execSQL(
                        "INSERT INTO file_annotation_ancestors(ancestor,item) VALUES(?,?)", arrayOf(ref(ancestor.ref), key))
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    suspend fun openDefault(keys: List<String>): OpenDefault? = io {
        keys.firstNotNullOfOrNull { key ->
            readableDatabase.rawQuery(
                "SELECT target, mime, label FROM open_defaults WHERE \"key\"=?", arrayOf(key),
            ).use { if (it.moveToFirst()) OpenDefault(key, it.getString(0), it.getString(1), it.getString(2)) else null }
        }
    }

    suspend fun rememberOpenDefault(key: String, target: String, mime: String, label: String) = io {
        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO open_defaults(\"key\", target, mime, label) VALUES(?,?,?,?)",
            arrayOf(key, target, mime, label),
        )
    }

    suspend fun forgetOpenDefault(key: String) = io {
        writableDatabase.execSQL("DELETE FROM open_defaults WHERE \"key\"=?", arrayOf(key))
    }

    suspend fun openDefaults(): List<OpenDefault> = io {
        readableDatabase.rawQuery("SELECT \"key\", target, mime, label FROM open_defaults ORDER BY \"key\"", null).use {
            buildList { while (it.moveToNext()) add(OpenDefault(it.getString(0), it.getString(1), it.getString(2), it.getString(3))) }
        }
    }

    suspend fun forgetAllOpenDefaults() = io { writableDatabase.execSQL("DELETE FROM open_defaults") }

    internal fun isLiveDatabase(path: String): Boolean = path.endsWith(".db") &&
        File(path).canonicalFile.parentFile == context.getDatabasePath("luna.db").parentFile?.canonicalFile

    internal fun containsLiveDatabase(folder: String): Boolean =
        context.getDatabasePath("luna.db").canonicalFile.toPath().startsWith(File(folder).canonicalFile.toPath())

    // VACUUM INTO includes the WAL and requires SQLite 3.27+; never fall back to copying a live database file.
    suspend fun snapshot(path: String, name: String): File? = io {
        if (!isLiveDatabase(path)) return@io null
        val folder = File(context.cacheDir, "snapshot-${UUID.randomUUID()}")
        try {
            check(folder.mkdirs()) { "Could not create the snapshot folder" }
            val target = File(folder, name)
            SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY, DatabaseErrorHandler { /* never delete the file */ })
                .use { db -> db.execSQL("VACUUM INTO ?", arrayOf(target.absolutePath)) }
            target
        } catch (error: Exception) {
            folder.deleteRecursively()
            if (error is CancellationException) throw error
            throw StorageException(StorageError.IO, "Could not make a safe copy of Luna's live database", error)
        }
    }
    @Volatile private var verificationDefault: Boolean? = null
    @Volatile private var limits: TransferLimits? = null

    internal suspend fun transferLimits(): TransferLimits = limits ?: io {
        limits ?: readableDatabase.rawQuery("SELECT payload FROM session WHERE id=1", null).use {
            if (!it.moveToFirst()) TransferLimits() else try {
                SessionCodec.decode(it.getString(0)).preferences.transferLimits()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { TransferLimits(1, 1, 1, 1, multipart = false) }
        }.also { limits = it }
    }

    internal suspend fun verifyTransfers(): Boolean = verificationDefault ?: io {
        verificationDefault ?: readableDatabase.rawQuery("SELECT payload FROM session WHERE id=1", null).use {
            val enabled = it.moveToFirst() && runCatching {
                SessionCodec.decode(it.getString(0)).preferences.verifyTransfers
            }.getOrDefault(true)
            verificationDefault = enabled
            enabled
        }
    }

    suspend fun loadSession(): BrowserState? = io {
        readableDatabase.rawQuery("SELECT payload FROM session WHERE id=1", null).use {
            if (it.moveToFirst()) SessionCodec.decode(it.getString(0)) else null
        }
    }
    suspend fun saveSession(state: BrowserState): Unit = io {
        val db = writableDatabase
        val previousLimit = operationHistoryLimit()
        val limit = state.preferences.operationHistoryLimit
        val row = db.insertWithOnConflict("session", null, ContentValues().apply {
            put("id", 1); put("payload", SessionCodec.encode(state))
        }, SQLiteDatabase.CONFLICT_REPLACE)
        check(row != -1L) { "Session write failed" }
        verificationDefault = state.preferences.verifyTransfers
        limits = state.preferences.transferLimits()
        historyLimit = limit
        if (limit != previousLimit && pruneOperationHistory()) publish()
    }
    suspend fun refreshQueue() = io {
        pruneOperationHistory()
        publish()
    }

    internal suspend fun showOlderHistory(): Unit = io {
        if (_moreOperationHistory.value) {
            historyPageSize += HISTORY_PAGE_SIZE
            publish()
        }
    }

    internal suspend fun closeHistory(): Unit = io {
        if (historyPageSize != HISTORY_PAGE_SIZE) {
            historyPageSize = HISTORY_PAGE_SIZE
            publish()
        }
    }

    internal suspend fun deleteHistoryEntry(id: String): Unit = io {
        if (deleteOperationHistory("($HISTORY_OPERATIONS) AND id=?", arrayOf(id))) publish()
    }

    internal suspend fun clearHistory() = io {
        deleteOperationHistory(HISTORY_OPERATIONS, null)
        historyPageSize = HISTORY_PAGE_SIZE
        publish()
    }

    private fun operationHistoryLimit(): Int? {
        if (!historyLimitLoaded) {
            historyLimit = readableDatabase.rawQuery("SELECT payload FROM session WHERE id=1", null).use {
                if (it.moveToFirst()) runCatching { SessionCodec.decode(it.getString(0)).preferences.operationHistoryLimit }.getOrNull()
                else null
            }
            historyLimitLoaded = true
        }
        return historyLimit
    }

    private fun pruneOperationHistory(): Boolean {
        val limit = operationHistoryLimit() ?: return false
        return deleteOperationHistory("rowid IN (SELECT rowid FROM operations WHERE $RETAINABLE_HISTORY " +
            "ORDER BY $HISTORY_ORDER LIMIT -1 OFFSET ?)", arrayOf(limit.toString()))
    }

    private fun deleteOperationHistory(where: String, args: Array<String>?): Boolean {
        val db = writableDatabase
        var vaultIds: List<String> = emptyList()
        var deleted: Int
        db.beginTransaction()
        try {
            if (vaultRequests.isNotEmpty()) {
                vaultIds = db.rawQuery("SELECT id FROM operations WHERE ($where) AND payload LIKE '$VAULT_JOB%'", args).use {
                    buildList { while (it.moveToNext()) add(it.getString(0)) }
                }
            }
            db.delete("operation_events", "operation_id IN (SELECT id FROM operations WHERE $where)", args)
            deleted = db.delete("operations", where, args)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        for (id in vaultIds) {
            vaultRequests.remove(id)
            vaultConflicts.remove(id)
        }
        return deleted > 0
    }

    private fun publish(force: Boolean = true) {
        val now = System.nanoTime()
        if (!force && now - lastPublishedAt < 150_000_000L) return
        lastPublishedAt = now
        val previous = _queue.value.associateBy { it.id }
        _queue.value = readableDatabase.rawQuery(
            """
                SELECT id,title,status,detail,bytes,current_name,conflicts,interruption_dismissed,cancelled,
                    payload LIKE '$VAULT_JOB%' FROM operations
                WHERE NOT ($RETAINABLE_HISTORY)
                    OR id IN (SELECT id FROM operations WHERE $RETAINABLE_HISTORY ORDER BY $HISTORY_ORDER LIMIT ?)
                ORDER BY CASE
                    WHEN status='RUNNING' THEN 0
                    WHEN status='QUEUED' THEN 1
                    WHEN status='CONFLICT' THEN 2
                    WHEN status='INTERRUPTED' AND interruption_dismissed=0 THEN 3
                    ELSE 4
                END,$HISTORY_ORDER
            """.trimIndent(), arrayOf(historyPageSize.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val operationId = cursor.getString(0)
                    val status = cursor.getString(2)
                    val vault = cursor.getInt(9) != 0
                    val waiting = status == "CONFLICT"
                    val prior = previous[operationId]?.takeIf { it.status == status && operationId !in changedJournals }
                    val (messages, artifacts) = if (prior == null) operationEvents(operationId, vault) else prior.results to prior.artifacts
                    add(QueueItem(operationId, cursor.getString(1), status, cursor.getString(3), cursor.getLong(4), cursor.getString(5),
                        messages, artifacts, conflicts = when {
                            !waiting -> emptyList()
                            vault -> vaultConflicts[operationId].orEmpty()
                            else -> conflictRows(operationId, cursor.getString(6))
                        },
                        conflictVaults = if (waiting && vault) vaultRequests[operationId]?.vaultProviders.orEmpty() else emptySet(),
                        taggedImportConflict = waiting && vault && vaultRequests[operationId]?.taggedImport == true,
                        interruptionDismissed = cursor.getInt(7) != 0,
                        cancelRequested = status == "RUNNING" && cursor.getInt(8) != 0,
                        waitingFor = if (status == "QUEUED") previous[operationId]?.waitingFor else null,
                        progress = if (status == "RUNNING") previous[operationId]?.progress else null))
                }
            }
        }
        changedJournals.clear()
        _moreOperationHistory.value = readableDatabase.rawQuery(
            "SELECT 1 FROM operations WHERE $RETAINABLE_HISTORY ORDER BY $HISTORY_ORDER LIMIT 1 OFFSET ?",
            arrayOf(historyPageSize.toString()),
        ).use { it.moveToFirst() }
        _procedureRuns.value = readableDatabase.rawQuery(
            "SELECT id,procedure_id,title,status,detail,created FROM operations WHERE procedure_id IS NOT NULL AND " +
                "(status IN ('RUNNING','QUEUED') OR rowid IN (SELECT MAX(rowid) FROM operations WHERE procedure_id IS NOT NULL GROUP BY procedure_id) " +
                "OR id IN (SELECT id FROM operations WHERE procedure_id IS NOT NULL ORDER BY created DESC,rowid DESC LIMIT 100)) " +
                "ORDER BY created DESC,rowid DESC", null,
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(ProcedureRun(cursor.getString(0), cursor.getString(1),
                    cursor.getString(2), cursor.getString(3), cursor.getString(4), cursor.getLong(5)))
            }
        }
        _pausedProcedureSchedules.value = readableDatabase.rawQuery(
            "SELECT procedure_id FROM procedure_schedule_state WHERE status IN ('FAILED','PARTIAL','INTERRUPTED','CANCELLED','CONFLICT')", null,
        ).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }
    }

    private fun operationEvents(id: String, vault: Boolean): Pair<List<String>, List<NodeRef>> {
        val args = arrayOf(id)
        val events = readableDatabase.rawQuery("SELECT message,artifacts FROM operation_events WHERE operation_id=? ORDER BY sequence DESC LIMIT 100", args).use { cursor ->
            // Older versions recorded vault identifiers. Keep them out of the expanded history view too.
            buildList {
                while (cursor.moveToNext()) add(cursor.getString(0) to if (vault) emptyList() else refs(cursor.getString(1)))
            }.asReversed()
        }
        val count = readableDatabase.rawQuery("SELECT COUNT(*) FROM operation_events WHERE operation_id=?", args).use {
            it.moveToFirst(); it.getLong(0)
        }
        val messages = buildList {
            if (count > 100) add("Showing the latest 100 of $count events. Share the full report to view all results.")
            events.mapTo(this) { it.first }
        }.filter { it.isNotBlank() }
        return messages to events.flatMap { it.second }.distinct()
    }
    suspend fun enqueue(request: OperationRequest, title: String) = io {
        insertOperation(request, title)
        publish()
    }
    internal suspend fun recordDocumentFailure(request: OperationRequest, title: String, detail: String) = io {
        // Scheduling can fail after enqueue has committed. Leave the durable request alone in that case.
        if (readableDatabase.rawQuery("SELECT 1 FROM operations WHERE id=?", arrayOf(request.id)).use { it.moveToFirst() }) return@io
        insertOperation(request, title, detail)
        pruneOperationHistory()
        publish()
    }
    private fun insertOperation(request: OperationRequest, title: String, failure: String? = null) {
        val vault = request.involvesVault
        if (vault) check(request.vaultProviders.none { it in closedVaults }) { "Vault closed" }
        writableDatabase.insertOrThrow("operations", null, ContentValues().apply {
            put("id", request.id); put("created", System.currentTimeMillis()); put("payload", if (vault) VAULT_JOB + (if (request.overwriteSource) "overwrite/" else "") + request.id else json.encodeToString(request))
            put("title", if (vault) "Vault operation" else title)
            put("status", if (failure == null) "QUEUED" else "FAILED")
            if (failure != null) put("detail", failure)
            put("procedure_id", request.procedureId)
        })
        if (vault) vaultRequests[request.id] = request
    }
    suspend fun enqueueProcedure(request: OperationRequest, title: String, scheduled: Boolean = false): Boolean = io {
        require(request.type == OperationType.PROCEDURE && request.procedureId != null)
        val procedureId = requireNotNull(request.procedureId)
        val prefix = "procedure:$procedureId:"
        val due = request.id.takeIf { scheduled && it.startsWith(prefix) }?.removePrefix(prefix)?.toLongOrNull()
        val db = writableDatabase
        db.beginTransaction()
        try {
            val exists = db.rawQuery("SELECT 1 FROM operations WHERE id=?", arrayOf(request.id)).use { it.moveToFirst() }
            if (exists) return@io false
            val active = db.rawQuery("SELECT 1 FROM operations WHERE procedure_id=? AND status IN ('QUEUED','RUNNING') LIMIT 1",
                arrayOf(procedureId)).use { it.moveToFirst() }
            if (active) return@io false
            val previous = db.rawQuery("SELECT status,scheduled_at FROM procedure_schedule_state WHERE procedure_id=?",
                arrayOf(procedureId)).use { cursor ->
                if (!cursor.moveToFirst()) null else cursor.getString(0) to if (cursor.isNull(1)) null else cursor.getLong(1)
            }
            if (scheduled && previous != null && previous.first != "SUCCEEDED") return@io false
            val lastDue = previous?.second
            if (due != null && due == lastDue) return@io false
            insertOperation(request, title)
            db.replaceOrThrow("procedure_schedule_state", null, ContentValues().apply {
                put("procedure_id", procedureId); put("operation_id", request.id); put("status", "QUEUED")
                put("scheduled_at", due ?: lastDue)
            })
            db.setTransactionSuccessful()
            true
        } finally { db.endTransaction(); publish() }
    }
    suspend fun request(id: String): OperationRequest? = io {
        readableDatabase.rawQuery("SELECT payload FROM operations WHERE id=?", arrayOf(id)).use { if (it.moveToFirst()) decodeRequest(id, it.getString(0)) else null }
    }
    suspend fun saveConflicts(id: String, conflicts: List<ItemOutcome>, vault: Boolean = false) = io {
        val rows = conflicts.map { ConflictRow(it.source, it.sourceDirectory, it.conflictName.orEmpty(), it.canMerge) }
        if (id in vaultRequests) {
            if (rows.isEmpty() || readableDatabase.rawQuery("SELECT 1 FROM operations WHERE id=? AND cancelled=0",
                    arrayOf(id)).use { !it.moveToFirst() }) vaultConflicts.remove(id)
            else vaultConflicts[id] = rows
            return@io
        }
        if (vault) return@io
        writableDatabase.update("operations", ContentValues().apply { put("conflicts", json.encodeToString(rows)) },
            "id=? AND cancelled=0 AND payload NOT LIKE '$VAULT_JOB%'", arrayOf(id))
        Unit
    }
    // A replacement name retries only the first conflict with ASK; otherwise all waiting conflicts use the selected policy.
    suspend fun resolveConflict(id: String, policy: ConflictPolicy, name: String? = null,
        retryId: String = UUID.randomUUID().toString()): String? = io {
        val db = writableDatabase
        db.beginTransaction()
        val replacementId = try {
            val original = db.rawQuery("SELECT payload,title,conflicts FROM operations WHERE id=? AND status='CONFLICT' AND cancelled=0", arrayOf(id)).use { c ->
                if (!c.moveToFirst()) null else decodeRequest(id, c.getString(0))?.let { Triple(it, c.getString(1), conflictRows(id, c.getString(2))) }
            }
            if (original == null) return@io null
            val rows = original.third
            if (original.first.type != OperationType.CREATE_FOLDER && rows.none { it.ref != null }) return@io null
            val retried = if (name == null) rows else rows.take(1)
            val remaining = if (name == null) emptyList() else rows.drop(1)
            val sources = retried.mapNotNull { it.ref }
            val skipExtraction = original.first.type == OperationType.EXTRACT_ARCHIVE && policy == ConflictPolicy.SKIP && name == null
            val replacement = if (skipExtraction) null else original.first.copy(
                id = retryId,
                sources = sources,
                retryVaults = original.first.vaultProviders,
                name = name ?: original.first.name,
                conflictPolicy = if (name == null) policy else ConflictPolicy.ASK,
                expectedSources = original.first.expectedSources.filter { it.ref in sources },
            )
            if (replacement != null) insertOperation(replacement, "Resolve: ${original.second}")
            val vault = original.first.involvesVault
            if (vault) vaultConflicts[id] = remaining
            val detail = when {
                skipExtraction -> "Extraction skipped"
                name == null || vault -> "Conflicted items queued with the selected policy"
                else -> "Retried as $name" + if (remaining.isEmpty()) "" else "; ${remaining.size} still waiting"
            }
            if (remaining.isEmpty()) {
                db.execSQL("UPDATE operations SET status='RESOLVED',conflicts='[]',detail=? WHERE id=?", arrayOf(detail, id))
            } else {
                db.execSQL("UPDATE operations SET conflicts=?,detail=? WHERE id=?",
                    arrayOf(if (vault) "[]" else json.encodeToString(remaining), detail, id))
            }
            db.setTransactionSuccessful()
            replacement?.id ?: id
        } finally { db.endTransaction() }
        pruneOperationHistory()
        publish()
        replacementId
    }
    suspend fun hasQueued(): Boolean = io {
        readableDatabase.rawQuery("SELECT 1 FROM operations WHERE status='QUEUED' LIMIT 1", null).use { it.moveToFirst() }
    }
    internal suspend fun pendingSources(): Set<NodeRef> = io {
        readableDatabase.rawQuery("SELECT id,payload FROM operations WHERE status IN ('QUEUED','RUNNING','CONFLICT')",
            null).use { cursor ->
            buildSet { while (cursor.moveToNext()) decodeRequest(cursor.getString(0), cursor.getString(1))?.let { addAll(it.sources) } }
        }
    }
    // Under the execution lock, only the live Android transfer job can own a running row.
    suspend fun recoverInterrupted(activeTransfer: String? = null) = io {
        val stale = "status='RUNNING'" + if (activeTransfer == null) "" else " AND id<>?"
        val excluding = listOfNotNull(activeTransfer).toTypedArray()
        val interrupted = readableDatabase.rawQuery("SELECT id,payload FROM operations WHERE $stale", excluding).use { cursor ->
            buildList { while (cursor.moveToNext()) decodeRequest(cursor.getString(0), cursor.getString(1))?.let { add(it) } }
        }
        interruptMissingVaultRequests()
        writableDatabase.execSQL("UPDATE operations SET status='INTERRUPTED',detail=? WHERE $stale AND (payload LIKE ? OR payload LIKE ?)",
            arrayOf(INTERRUPTED_OVERWRITE, *excluding, "${VAULT_JOB}overwrite/%", "%\"overwriteSource\":true%"))
        writableDatabase.execSQL("UPDATE operations SET status='INTERRUPTED',detail=? WHERE $stale",
            arrayOf(INTERRUPTED_RUNNING, *excluding))
        publish()
        interrupted
    }
    internal suspend fun queuedRequests(): List<OperationRequest> = io {
        val requests = mutableListOf<OperationRequest>()
        val unreadable = mutableListOf<String>()
        readableDatabase.rawQuery("SELECT id,payload FROM operations WHERE status='QUEUED' AND cancelled=0 ORDER BY created, rowid", null)
            .use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val request = decodeRequest(id, cursor.getString(1))
                    if (request == null) unreadable.add(id) else requests.add(request)
                }
            }
        for (id in unreadable) {
            writableDatabase.execSQL("UPDATE operations SET status='INTERRUPTED',detail='Cannot read queued operation' WHERE id=? AND status='QUEUED'", arrayOf(id))
        }
        if (unreadable.isNotEmpty()) publish()
        requests
    }

    internal suspend fun waiting(reasons: Map<String, String>) = io {
        _queue.value = _queue.value.map { if (it.status == "QUEUED") it.copy(waitingFor = reasons[it.id]) else it }
    }

    suspend fun claimNext(id: String? = null): OperationRequest? = io {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val select = "SELECT id,payload FROM operations WHERE status='QUEUED' AND cancelled=0" +
                if (id == null) " ORDER BY created, rowid LIMIT 1" else " AND id=?"
            val next = db.rawQuery(select, id?.let { arrayOf(it) }).use {
                if (it.moveToFirst()) decodeRequest(it.getString(0), it.getString(1)) else null
            }
            if (next != null) db.execSQL("UPDATE operations SET status='RUNNING' WHERE id=?", arrayOf(next.id))
            db.setTransactionSuccessful()
            publish()
            next
        } finally { db.endTransaction() }
    }
    suspend fun cancel(id: String) = io {
        vaultConflicts.remove(id)
        writableDatabase.execSQL("UPDATE operations SET cancelled=1,status=CASE WHEN status='RUNNING' THEN status ELSE 'CANCELLED' END WHERE id=? AND status IN ('QUEUED','RUNNING','CONFLICT')", arrayOf(id))
        pruneOperationHistory()
        publish()
    }
    internal suspend fun dismissInterruption(id: String) = io {
        writableDatabase.execSQL("UPDATE operations SET interruption_dismissed=1 WHERE id=? AND status='INTERRUPTED'", arrayOf(id))
        pruneOperationHistory()
        publish()
    }
    suspend fun isCancelled(id: String): Boolean = io {
        readableDatabase.rawQuery("SELECT cancelled FROM operations WHERE id=?", arrayOf(id)).use { it.moveToFirst() && it.getInt(0) != 0 }
    }
    suspend fun deferQueued(detail: String) = io {
        writableDatabase.update("operations", ContentValues().apply { put("detail", detail) }, "status='QUEUED'", null)
        publish()
    }
    internal suspend fun progress(id: String, progress: OperationProgress) = io {
        val detail = progress.heading
        val updated = writableDatabase.update("operations", ContentValues().apply {
            put("bytes", progress.transferred)
            put("current_name", progress.name)
            put("detail", detail)
        }, if (progress.cleanup) "id=? AND status='RUNNING'" else "id=? AND status='RUNNING' AND cancelled=0", arrayOf(id))
        if (updated > 0) {
            _queue.value = _queue.value.map {
                if (it.id == id) it.copy(progress = progress, bytes = progress.transferred, currentName = progress.name, detail = detail)
                else it
            }
        }
        updated > 0
    }
    suspend fun journal(id: String, detail: String, artifacts: List<NodeRef>, result: String? = null,
        source: NodeRef? = null, destination: NodeRef? = null) =
        journal(id, listOf(JournalRecord(detail, artifacts, result, source, destination)))

    internal suspend fun journal(id: String, records: List<JournalRecord>) = io {
        if (records.isEmpty()) return@io
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (record in records) {
                val artifacts = if (record.artifacts.isEmpty()) "[]" else json.encodeToString(record.artifacts.distinct())
                // A late cleanup may outlive the mounted vault and its in-memory request.
                db.execSQL("INSERT INTO operation_events(operation_id,message,artifacts,source,destination) " +
                    "SELECT id,?,CASE WHEN payload LIKE '$VAULT_JOB%' THEN '[]' ELSE ? END," +
                    "CASE WHEN payload NOT LIKE '$VAULT_JOB%' THEN ? END," +
                    "CASE WHEN payload NOT LIKE '$VAULT_JOB%' THEN ? END FROM operations WHERE id=?",
                    arrayOf(record.result ?: record.detail, artifacts, record.source?.let(::ref), record.destination?.let(::ref), id))
            }
            db.update("operations", ContentValues().apply { put("detail", records.last().detail) },
                "id=? AND status!='INTERRUPTED'", arrayOf(id))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        changedJournals.add(id)
        publish(force = false)
    }
    suspend fun finish(id: String, status: String, detail: String, progress: OperationProgress? = null) = io {
        writableDatabase.execSQL("""UPDATE operations SET status=CASE WHEN cancelled=1 AND ?='CONFLICT' THEN 'CANCELLED' ELSE ? END,
            detail=?,bytes=COALESCE(?,bytes),current_name=COALESCE(?,current_name) WHERE id=? AND status!='INTERRUPTED'""",
            arrayOf<Any?>(status, status, detail, progress?.transferred, progress?.name, id))
        pruneOperationHistory()
        publish()
    }
    suspend fun exportReport(id: String, file: File) = withContext(Dispatchers.IO) {
        file.bufferedWriter().use { exportReport(id, it) }
    }

    internal suspend fun exportReport(id: String, writer: Writer) {
        val context = currentCoroutineContext()
        io {
            val vault = readableDatabase.rawQuery("SELECT title,status,detail,payload LIKE ? FROM operations WHERE id=?",
                arrayOf("$VAULT_JOB%", id)).use { c ->
                check(c.moveToFirst()) { "Operation no longer exists" }
                writer.appendLine("Luna Explorer — operation report").appendLine(c.getString(0))
                    .appendLine("Status: ${c.getString(1)}").appendLine(c.getString(2)).appendLine()
                c.getInt(3) != 0
            }
            readableDatabase.rawQuery("SELECT message,artifacts,source,destination FROM operation_events WHERE operation_id=? ORDER BY sequence", arrayOf(id)).use { c ->
                while (c.moveToNext()) {
                    context.ensureActive()
                    writer.appendLine(c.getString(0))
                    if (vault) continue
                    refs(c.getString(1)).forEach { writer.appendLine("  ${it.provider}: ${it.key}") }
                    if (!c.isNull(2)) writer.appendLine("  Source: ${c.getString(2)}")
                    if (!c.isNull(3)) writer.appendLine("  Destination: ${c.getString(3)}")
                }
            }
        }
    }
    /** Rows stay STAGED, and out of [trash], until [reconcileTrash] activates them. */
    suspend fun stageTrash(operationId: String, records: List<TrashedItem>) = io {
        val db = writableDatabase
        db.beginTransaction()
        try {
            records.forEach { record ->
                db.insertWithOnConflict("trash", null, ContentValues().apply {
                    put("id", record.id); put("operation_id", operationId); put("state", "STAGED")
                    put("name", record.name); put("ref", ref(record.ref))
                    put("source_ref", ref(record.ref))
                    put("original_parent", ref(record.originalParent))
                    put("original_name", record.originalName); put("original_path", record.originalPath)
                    put("directory", if (record.directory) 1 else 0); put("size", record.size)
                    put("deleted_at", record.deletedAt)
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        publishTrash()
    }

    suspend fun reconcileTrash(operationId: String, outcomes: List<ItemOutcome>) = io {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val staged = db.rawQuery("SELECT id, source_ref FROM trash WHERE operation_id=? AND state='STAGED'",
                arrayOf(operationId)).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) }
            }
            if (staged.isNotEmpty()) {
                val landed = outcomes.filter { it.status == ItemStatus.SUCCESS && it.source != null && it.destination != null }
                    .associate { ref(it.source!!) to it.destination!! }
                staged.forEach { (id, sourceRef) ->
                    val destination = landed[sourceRef]
                    if (destination == null) {
                        db.delete("trash", "id=?", arrayOf(id))
                    } else {
                        db.update("trash", ContentValues().apply {
                            put("state", "ACTIVE"); put("ref", ref(destination))
                        }, "id=?", arrayOf(id))
                    }
                }
            }
            outcomes.filter { it.status == ItemStatus.SUCCESS }.mapNotNull { it.source }.forEach { source ->
                db.delete("trash", "state='ACTIVE' AND ref=?", arrayOf(ref(source)))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        publishTrash()
    }

    suspend fun refreshTrash() = io { publishTrash() }

    suspend fun forgetTrash(ids: List<String>) = io {
        val db = writableDatabase
        db.beginTransaction()
        try {
            ids.forEach { db.delete("trash", "id=?", arrayOf(it)) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        publishTrash()
    }

    private fun publishTrash() {
        _trash.value = readableDatabase.rawQuery(
            "SELECT id,name,ref,original_parent,original_name,original_path,directory,size,deleted_at " +
                "FROM trash WHERE state='ACTIVE' ORDER BY deleted_at DESC", null,
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(TrashedItem(
                        id = cursor.getString(0), name = cursor.getString(1),
                        ref = nodeRef(cursor.getString(2)),
                        originalParent = nodeRef(cursor.getString(3)),
                        originalName = cursor.getString(4),
                        originalPath = if (cursor.isNull(5)) null else cursor.getString(5),
                        directory = cursor.getInt(6) != 0,
                        size = if (cursor.isNull(7)) null else cursor.getLong(7),
                        deletedAt = cursor.getLong(8),
                    ))
                }
            }
        }
    }

    suspend fun closeVault(providerId: String): List<String> = io {
        closedVaults += providerId
        val orphaned = interruptMissingVaultRequests()
        val ids = vaultRequests.values.filter { job ->
            providerId in job.vaultProviders
        }.map { it.id }
        val active = _queue.value.filter { it.id in ids && it.status in setOf("QUEUED", "RUNNING") }.map { it.id }
        for (id in ids) {
            val detail = if (vaultRequests[id]?.overwriteSource == true && _queue.value.any { it.id == id && it.status == "RUNNING" }) {
                "Vault closed. Originals may be partially overwritten; inspect any published copy."
            } else "Vault closed; inspect completed changes and staging objects"
            writableDatabase.execSQL("UPDATE operations SET cancelled=1,status='INTERRUPTED',detail=? WHERE id=? AND status IN ('QUEUED','CONFLICT','RUNNING')", arrayOf(detail, id))
            vaultRequests.remove(id)
            vaultConflicts.remove(id)
        }
        publish()
        active + orphaned
    }

    private fun interruptMissingVaultRequests(): List<String> {
        val active = mutableListOf<String>()
        readableDatabase.rawQuery("SELECT id,status,payload FROM operations WHERE status IN ('QUEUED','CONFLICT','RUNNING') AND payload LIKE ?",
            arrayOf("$VAULT_JOB%")).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                if (id in vaultRequests) continue
                val status = cursor.getString(1)
                if (status != "CONFLICT") active += id
                val detail = when {
                    status != "RUNNING" -> "Vault session ended"
                    cursor.getString(2).startsWith("${VAULT_JOB}overwrite/") -> INTERRUPTED_OVERWRITE
                    else -> INTERRUPTED_RUNNING
                }
                writableDatabase.execSQL("UPDATE operations SET status='INTERRUPTED',detail=? WHERE id=?", arrayOf(detail, id))
            }
        }
        return active
    }

    private fun decodeRequest(id: String, raw: String): OperationRequest? {
        val request = if (raw.startsWith(VAULT_JOB)) vaultRequests[raw.substringAfterLast('/')]
        else try { json.decodeFromString<OperationRequest>(raw) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: IllegalArgumentException) { null }
        return request?.takeIf { it.id == id }
    }

    private companion object {
        const val HISTORY_PAGE_SIZE = 100
        const val PENDING_OPERATION_STATUSES = "'RUNNING','QUEUED','CONFLICT'"
        const val HISTORY_OPERATIONS = "status NOT IN ($PENDING_OPERATION_STATUSES)"
        const val RETAINABLE_HISTORY = "$HISTORY_OPERATIONS AND (status!='INTERRUPTED' OR interruption_dismissed!=0)"
        const val HISTORY_ORDER = "COALESCE(finished,created) DESC,rowid DESC"
        const val VAULT_JOB = "vault-session/"
        const val INTERRUPTED_OVERWRITE = "Overwrite interrupted. Originals may be partially overwritten; inspect any published copy."
        const val INTERRUPTED_RUNNING = "Execution was interrupted. Inspect the recorded results and staging objects before starting a new operation. Sources may remain alongside completed copies."
        /** Keys are `ext:<extension>` or `mime:<type>/<subtype>`. */
        const val OPEN_DEFAULTS_TABLE = "CREATE TABLE open_defaults (" +
            "\"key\" TEXT PRIMARY KEY, target TEXT NOT NULL, mime TEXT NOT NULL DEFAULT '', label TEXT NOT NULL DEFAULT '')"

        const val TRASH_TABLE = "CREATE TABLE trash (" +
            "id TEXT PRIMARY KEY, operation_id TEXT NOT NULL, state TEXT NOT NULL, name TEXT NOT NULL, " +
            "ref TEXT NOT NULL, source_ref TEXT NOT NULL, original_parent TEXT NOT NULL, " +
            "original_name TEXT NOT NULL, original_path TEXT, directory INTEGER NOT NULL, " +
            "size INTEGER, deleted_at INTEGER NOT NULL)"
    }
}

data class OpenDefault(val key: String, val target: String, val mime: String, val label: String)
