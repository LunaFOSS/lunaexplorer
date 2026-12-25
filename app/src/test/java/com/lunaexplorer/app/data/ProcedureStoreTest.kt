package com.lunaexplorer.app.data

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.lunaexplorer.app.model.ProcedureSchedule
import com.lunaexplorer.app.model.ProcedureScheduleKind
import com.lunaexplorer.app.model.StoredProcedure
import com.lunaexplorer.core.CopyChangesScope
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.ProcedureLocation
import com.lunaexplorer.core.ProcedureSource
import com.lunaexplorer.core.ProcedureStep
import com.lunaexplorer.core.ProcedureCondition
import com.lunaexplorer.core.ProcedureConditionTest
import com.lunaexplorer.core.ProcedureControl
import com.lunaexplorer.core.MemoryStorageProvider
import com.lunaexplorer.core.OperationEngine
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.ProcedureCopyChanges
import com.lunaexplorer.core.ProcedureExecution
import com.lunaexplorer.core.ProcedureField
import com.lunaexplorer.core.ProcedureFilters
import com.lunaexplorer.core.ProcedureRule
import com.lunaexplorer.core.ProcedurePlanner
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.inFolder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.Instant
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProcedureStoreTest {
    private lateinit var context: Context
    private lateinit var store: ProcedureStore
    private lateinit var databaseName: String
    private var now = Instant.parse("2026-09-21T10:00:00Z")
    private val step = ProcedureStep(OperationType.DELETE,
        listOf(ProcedureSource(ProcedureLocation(NodeRef("test", "opaque-ref"), listOf("{date}")),
            pattern = "{time}-*.tmp")), ignoreMissingSources = true)
    private val schedule = ProcedureSchedule(enabled = true, kind = ProcedureScheduleKind.INTERVAL,
        intervalMinutes = 15)

    @Before fun createStore() {
        context = ApplicationProvider.getApplicationContext()
        databaseName = "procedures-test-${UUID.randomUUID()}.db"
        store = ProcedureStore(context, databaseName) { now }
    }

    @After fun removeStore() {
        store.close()
        context.deleteDatabase(databaseName)
    }

    private fun reopen() {
        store.close()
        store = ProcedureStore(context, databaseName) { now }
    }

    @Test fun `a scheduled shortcut needs fixed locations and a manual shortcut stays reusable after reopening`() = runBlocking {
        val fixed = StoredProcedure(name = "Clean", steps = listOf(step), showInFolderMenu = true, schedule = schedule)
        store.save(fixed)
        val source = step.sources.single().copy(location = ProcedureLocation.currentFolder(listOf(" inbox ")),
            filters = ProcedureFilters(rules = listOf(ProcedureRule(ProcedureField.COMMENT, value = "expired"))))
        val dynamic = fixed.copy(steps = listOf(step.copy(sources = listOf(source))))
        assertThrows(IllegalArgumentException::class.java) { runBlocking { store.save(dynamic) } }
        assertEquals(fixed, store.get(fixed.id))
        assertTrue(store.hasScheduled())

        val manual = dynamic.copy(schedule = schedule.copy(enabled = false))
        store.save(manual)
        reopen()
        val restored = store.list().single()
        assertEquals(manual, restored)
        assertFalse(store.hasScheduled())
        for (target in listOf(NodeRef("local", "first"), NodeRef("sftp", "second"))) {
            val bound = restored.steps.inFolder(target).single().sources.single()
            assertEquals(target, bound.location.ref)
            assertEquals(source.location.children, bound.location.children)
            assertEquals(source.filters, bound.filters)
        }
    }

    @Test fun `editing a procedure preserves its place and scheduled occurrence after reopening`() = runBlocking {
        val stop = ProcedureStep(control = ProcedureControl.STOP, conditions = listOf(
            ProcedureCondition(step.id, ProcedureConditionTest.NO_OUTPUT)))
        val first = StoredProcedure(name = " First ", steps = listOf(step, stop), schedule = schedule,
            notifyOnFailure = true)
        val second = StoredProcedure(name = "Second", steps = listOf(step))
        store.save(first)
        store.save(second)
        val due = now.plusSeconds(15 * 60)
        now = now.plusSeconds(5 * 60)
        val edited = first.copy(name = " Edited ", notifyOnSuccess = true)
        store.save(edited)
        reopen()
        store.refresh()
        assertEquals(listOf(edited, second), store.procedures.value)
        assertEquals(edited, store.get(first.id))

        val runs = mutableListOf<Pair<StoredProcedure, Long>>()
        store.dispatchDue(due.minusSeconds(1)) { procedure, at -> runs += procedure to at }
        assertTrue(runs.isEmpty())
        store.dispatchDue(due) { procedure, at -> runs += procedure to at }
        assertEquals(listOf(edited to due.toEpochMilli()), runs)
    }

    @Test fun `a delayed scan runs once and advances beyond missed intervals`() = runBlocking {
        val procedure = StoredProcedure(name = "Clean", steps = listOf(step), schedule = schedule)
        store.save(procedure)
        val firstDue = now.plusSeconds(15 * 60)
        now = now.plusSeconds(4 * 60 * 60)
        val runs = mutableListOf<Long>()
        store.dispatchDue(now) { _, at -> runs += at }
        reopen()
        store.dispatchDue(now) { _, at -> runs += at }
        assertEquals(listOf(firstDue.toEpochMilli()), runs)

        store.dispatchDue(now.plusSeconds(15 * 60)) { _, at -> runs += at }
        assertEquals(listOf(firstDue.toEpochMilli(), now.plusSeconds(15 * 60).toEpochMilli()), runs)
    }

    @Test fun `an enqueue failure retains the occurrence for an idempotent retry`() = runBlocking {
        store.save(StoredProcedure(name = "Clean", steps = listOf(step), schedule = schedule))
        now = now.plusSeconds(15 * 60)
        var attempted = 0L
        assertThrows(IOException::class.java) {
            runBlocking {
                store.dispatchDue(now) { _, at -> attempted = at; throw IOException("Unavailable queue") }
            }
        }
        reopen()
        val runs = mutableListOf<Long>()
        store.dispatchDue(now) { _, at -> runs += at }
        assertEquals(listOf(attempted), runs)
    }

    @Test fun `replacing unrelated definitions preserves deadlines and disabling prevents dispatch`() = runBlocking {
        val first = StoredProcedure(name = "First", steps = listOf(step), schedule = schedule)
        val second = StoredProcedure(name = "Second", steps = listOf(step), schedule = schedule)
        store.replace(listOf(first, second))
        val due = now.plusSeconds(15 * 60)
        now = now.plusSeconds(5 * 60)
        store.replace(listOf(first.copy(name = "Changed"), second.copy(schedule = schedule.copy(enabled = false))))
        val runs = mutableListOf<String>()
        store.dispatchDue(due) { procedure, _ -> runs += procedure.id }
        assertEquals(listOf(first.id), runs)

        store.remove(first.id)
        reopen()
        assertNull(store.get(first.id))
        assertEquals(listOf(second.id), store.list().map { it.id })
    }

    @Test fun `a one-time occurrence remains completed after saving and reopening`() = runBlocking {
        val once = StoredProcedure(name = "Once", steps = listOf(step), schedule = ProcedureSchedule(
            enabled = true, kind = ProcedureScheduleKind.ONCE, atMillis = now.plusSeconds(60).toEpochMilli()))
        store.save(once)
        assertTrue(store.hasScheduled())
        now = now.plusSeconds(60)
        val runs = mutableListOf<Long>()
        store.dispatchDue(now) { _, at -> runs += at }
        store.save(once.copy(name = "Renamed"))
        reopen()
        store.dispatchDue(now.plusSeconds(60)) { _, at -> runs += at }
        assertEquals(listOf(now.toEpochMilli()), runs)
        assertFalse(store.hasScheduled())
    }

    @Test fun `an upgraded store keeps existing procedures and remembers verified backups across runs`() = runBlocking {
        val legacy = StoredProcedure(name = "Legacy", steps = listOf(step))
        store.close()
        object : SQLiteOpenHelper(context, databaseName, null, 1) {
            override fun onCreate(db: SQLiteDatabase) {
                db.execSQL("CREATE TABLE procedures (id TEXT PRIMARY KEY, payload TEXT NOT NULL, next_run INTEGER)")
            }
            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unexpected upgrade")
        }.use { old ->
            old.writableDatabase.execSQL("INSERT INTO procedures(id,payload) VALUES(?,?)",
                arrayOf(legacy.id, Json.encodeToString(legacy)))
        }
        reopen()
        assertEquals(legacy, store.get(legacy.id))

        val storage = MemoryStorageProvider("test")
        val registry = ProviderRegistry(listOf(storage))
        val source = storage.folder(storage.root, "Source")
        val destination = storage.folder(storage.root, "Backup")
        val file = storage.file(source, "data.txt", "original")
        val backup = ProcedureStep(sources = listOf(ProcedureSource(ProcedureLocation(source))),
            destination = ProcedureLocation(destination), copyChanges = ProcedureCopyChanges())
        val procedure = StoredProcedure(name = "Backup", steps = listOf(backup))
        store.save(procedure)

        val scope = CopyChangesScope(procedure.id, backup.id, source, destination)
        suspend fun run(verify: Boolean = false) = ProcedureExecution(ProcedurePlanner(registry, copyHistory = store), OperationEngine(registry))
            .run(OperationRequest(type = OperationType.PROCEDURE, procedureId = procedure.id, steps = procedure.steps, verify = verify),
                onStep = { _, _ -> }, onEvent = {})
        assertTrue(run().successful)
        store.replace(listOf(requireNotNull(store.get(legacy.id)), procedure.copy(name = "Renamed")))
        reopen()
        assertFalse(store.readCopies(scope).values.single().verified)
        assertTrue(run(verify = true).successful)
        reopen()
        assertTrue(store.readCopies(scope).values.single().verified)
        storage.setText(file, "changed")

        assertTrue(run().successful)
        assertEquals("changed", storage.text(requireNotNull(storage.childRef(destination, "data.txt"))))
    }
}
