package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.ProcedureSchedule
import com.lunaexplorer.app.model.StoredProcedure
import com.lunaexplorer.core.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Assert.*
import org.junit.Test

class ProcedureTransferTest {
    private val unitId = "procedures.saved"
    private val folder = ProcedureStep(OperationType.CREATE_FOLDER,
        destination = ProcedureLocation(NodeRef("b2", "opaque destination")), name = " {datetime} {{date}} ")
    private val step = ProcedureStep(OperationType.COPY,
        listOf(ProcedureSource(ProcedureLocation(NodeRef("local", "opaque source"), listOf(" folder {date} ")),
            pattern = " invoice {date} *.pdf", recursive = true)),
        destination = ProcedureLocation(NodeRef("b2", "opaque destination"), listOf(" invoices {time} ")),
        label = " File invoices ", createDestination = true, onFailure = ProcedureFailurePolicy.CONTINUE,
        ignoreMissingSources = true)
    private val stop = ProcedureStep(control = ProcedureControl.STOP, conditions = listOf(
        ProcedureCondition(step.id, ProcedureConditionTest.FAILED),
        ProcedureCondition(step.id, ProcedureConditionTest.NO_OUTPUT)),
        conditionMatch = ProcedureConditionMatch.ANY)
    private val procedure = StoredProcedure(name = " File invoices ", steps = listOf(folder, step, stop),
        schedule = ProcedureSchedule(enabled = true, hour = 7, minute = 30), notifyOnFailure = true)

    @Test fun `folder actions and filters round trip without being mistaken for less restrictive legacy steps`() {
        val here = ProcedureLocation.currentFolder()
        val fixed = ProcedureLocation(NodeRef("local", "opaque"))
        val source = ProcedureSource(fixed, pattern = "*", recursive = true)
        val rules = ProcedureFilters(ProcedureFilterMode.NONE, listOf(
            ProcedureRule(ProcedureField.RELATIVE_PATH, ProcedureOperator.STARTS_WITH, " Keep /"),
            ProcedureRule(ProcedureField.SIZE, ProcedureOperator.AT_MOST, "1024"),
        ), matchCase = true)
        val cleanup = ProcedureStep(OperationType.DELETE, listOf(ProcedureSource(fixed)), deleteEmptyFolders = true)
        val move = ProcedureStep(OperationType.MOVE,
            listOf(source.copy(location = here, kind = ProcedureEntryKind.MEDIA, filters = rules)),
            destination = ProcedureLocation.currentFolder(listOf(" collected ", "{date}")), createDestination = true)
        val cases = listOf(
            StoredProcedure(name = "Gather", steps = listOf(move, cleanup.copy(sources = listOf(ProcedureSource(here)))),
                showInFolderMenu = true),
            StoredProcedure(name = "Shortcut", steps = listOf(folder), showInFolderMenu = true),
            StoredProcedure(name = "Relative", steps = listOf(folder.copy(destination = here))),
            StoredProcedure(name = "Empty only", steps = listOf(cleanup)),
            StoredProcedure(name = "Media only", steps = listOf(step.copy(sources = listOf(source.copy(kind = ProcedureEntryKind.MEDIA))))),
            StoredProcedure(name = "Exceptions", steps = listOf(ProcedureStep(OperationType.DELETE,
                listOf(source.copy(filters = rules, tag = "Review"))))),
        )
        for (saved in cases) assertSafeTransfer(saved, "copyChanges", "tagAware")
    }

    @Test fun `verification overrides round trip without silently losing them in older readers`() {
        val explicit = listOf(step.copy(verify = true), step.copy(id = "other", verify = false))
        assertSafeTransfer(StoredProcedure(name = "Verify important files", steps = explicit),
            "scopedProcedures", "folderProcedures", "copyChanges", "tagAware")
    }

    @Test fun `older readers cannot broaden a restricted cleanup backup or file selection`() {
        val fixed = ProcedureSource(ProcedureLocation(NodeRef("local", "fixed")))
        val cases = listOf(
            ProcedureStep(OperationType.DELETE, listOf(fixed), deleteEmptyFolders = true, folderDepth = ProcedureDepth.TOP_LEVEL),
            ProcedureStep(OperationType.COPY, listOf(fixed), destination = folder.destination,
                copyChanges = ProcedureCopyChanges(), folderDepth = ProcedureDepth.SUBFOLDERS_ONLY),
            ProcedureStep(OperationType.DELETE, listOf(fixed.copy(pattern = "*", recursive = true, subfoldersOnly = true))),
        )
        for (action in cases) {
            assertSafeTransfer(StoredProcedure(name = action.type.name, steps = listOf(action)),
                "folderProcedures", "copyChanges", "tagAware")
        }
    }

    private fun assertSafeTransfer(saved: StoredProcedure, vararg legacyKeys: String) {
        val document = TransferCodec.export(TransferSource(procedures = listOf(saved)), setOf(unitId), "test", 0)
        val decoded = requireNotNull(TransferCodec.decode(TransferCodec.encode(document)))
        val before = TransferSource()
        val preview = SettingsPreviewer.of(decoded, before)
        assertEquals(saved.name, listOf(saved), SettingsPreviewer.apply(preview, before, setOf(unitId)).source.procedures)
        val payload = decoded.values.getValue(unitId)
        val legacy = if (payload is JsonObject) legacyKeys.firstNotNullOfOrNull { payload[it] } ?: payload else payload
        assertThrows(saved.name, SerializationException::class.java) {
            TransferCodec.json.decodeFromJsonElement(ListSerializer(StoredProcedure.serializer()), legacy)
        }
    }

    @Test fun `cleanup imported from before scope selection still runs recursively`() {
        val old = TransferCodec.json.parseToJsonElement("""
            {"folderProcedures":[{"id":"legacy","name":"Clean","steps":[{"id":"step","type":"DELETE",
                "deleteEmptyFolders":true,"sources":[{"location":{"ref":{"provider":"local","key":"fixed"}},
                "recursive":false}]}]}]}
        """)
        val before = TransferSource()
        val document = TransferCodec.export(before, emptySet(), "test", 0).copy(values = mapOf(unitId to old))
        val preview = SettingsPreviewer.of(document, before)
        val imported = SettingsPreviewer.apply(preview, before, setOf(unitId)).source.procedures.single()
        assertEquals(ProcedureDepth.ALL_LEVELS, imported.steps.single().folderDepth)
    }

    @Test fun `import refuses an enabled schedule depending on a folder chosen at run time`() {
        val invalid = procedure.copy(steps = listOf(folder.copy(destination = ProcedureLocation.currentFolder())))
        val before = TransferSource(procedures = listOf(procedure))
        val document = TransferCodec.export(TransferSource(procedures = listOf(invalid)), setOf(unitId), "test", 0)
        val preview = SettingsPreviewer.of(document, before)
        assertEquals(TransferVerdict.UNREADABLE, preview.rows.single().verdict)
        assertEquals(before, SettingsPreviewer.apply(preview, before, setOf(unitId)).source)
    }

    @Test fun `procedures export every action and schedule but import schedules disabled`() {
        val source = TransferSource(procedures = listOf(procedure))
        val document = TransferCodec.export(source, setOf(unitId), "test", 0)
        val read = requireNotNull(TransferCodec.decode(TransferCodec.encode(document)))
        val before = TransferSource()
        val preview = SettingsPreviewer.of(read, before)
        assertTrue(preview.rows.single().items.single().detail.isNotEmpty())
        val after = SettingsPreviewer.apply(preview, before, setOf(unitId)).source
        assertEquals(listOf(procedure.copy(schedule = procedure.schedule!!.copy(enabled = false))), after.procedures)
    }

    @Test fun `only selected procedures replace matching definitions and other schedules stay enabled`() {
        val second = procedure.copy(id = "second", name = "Second")
        val before = TransferSource(procedures = listOf(procedure, second))
        val incoming = before.copy(procedures = listOf(procedure.copy(name = "Changed"), second.copy(name = "Other")))
        val document = TransferCodec.export(incoming, setOf(unitId), "test", 0)
        val preview = SettingsPreviewer.of(document, before)
        val after = SettingsPreviewer.apply(preview, before, setOf(unitId), mapOf(unitId to setOf(procedure.id))).source
        assertEquals(listOf(procedure.copy(name = "Changed", schedule = procedure.schedule!!.copy(enabled = false)), second),
            after.procedures)
    }

    @Test fun `invalid procedure definitions are refused without erasing current definitions`() {
        val before = TransferSource(procedures = listOf(procedure))
        val invalid = before.copy(procedures = listOf(procedure.copy(steps = emptyList())))
        val document = TransferCodec.export(invalid, setOf(unitId), "test", 0)
        val preview = SettingsPreviewer.of(document, before)
        assertEquals(TransferVerdict.UNREADABLE, preview.rows.single().verdict)
        assertEquals(before, SettingsPreviewer.apply(preview, before, setOf(unitId)).source)

        val malformed = document.copy(values = mapOf(unitId to JsonPrimitive("invalid")))
        assertEquals(TransferVerdict.UNREADABLE, SettingsPreviewer.of(malformed, before).rows.single().verdict)

        val badName = before.copy(procedures = listOf(procedure.copy(steps = listOf(step.copy(name = "/")))))
        val badNameDocument = TransferCodec.export(badName, setOf(unitId), "test", 0)
        assertEquals(TransferVerdict.UNREADABLE, SettingsPreviewer.of(badNameDocument, before).rows.single().verdict)

        val forwardReference = before.copy(procedures = listOf(procedure.copy(steps = listOf(stop, step))))
        val invalidBranches = TransferCodec.export(forwardReference, setOf(unitId), "test", 0)
        val invalidPreview = SettingsPreviewer.of(invalidBranches, before)
        assertEquals(TransferVerdict.UNREADABLE, invalidPreview.rows.single().verdict)
        assertEquals(before, SettingsPreviewer.apply(invalidPreview, before, setOf(unitId)).source)
    }

    @Test fun `legacy steps can gain conditions and retain their references through export`() {
        val legacy = Json.decodeFromString<StoredProcedure>("""
            {"id":"legacy","name":"Clean","steps":[{"type":"DELETE","sources":[
                {"location":{"ref":{"provider":"local","key":"opaque"}}}]}]}
        """)
        legacy.validate()
        val updated = legacy.copy(steps = legacy.steps + ProcedureStep(control = ProcedureControl.STOP,
            conditions = listOf(ProcedureCondition(legacy.steps.single().id, ProcedureConditionTest.NO_OUTPUT))))
        val document = TransferCodec.export(TransferSource(procedures = listOf(updated)), setOf(unitId), "test", 0)
        val decoded = requireNotNull(TransferCodec.decode(TransferCodec.encode(document)))
        val before = TransferSource()
        val preview = SettingsPreviewer.of(decoded, before)

        assertEquals(listOf(updated), SettingsPreviewer.apply(preview, before, setOf(unitId)).source.procedures)
    }

    @Test fun `tag aware procedures round trip and older readers cannot silently discard their filters`() {
        val copy = step.copy(sources = step.sources.map { it.copy(tag = "To archive") })
        val clear = ProcedureStep(tagAction = ProcedureTagAction(ProcedureTagChange.REMOVE, "To archive", copy.id))
        val updated = procedure.copy(steps = listOf(copy, clear), schedule = null)
        val document = TransferCodec.export(TransferSource(procedures = listOf(updated)), setOf(unitId), "test", 0)
        val decoded = requireNotNull(TransferCodec.decode(TransferCodec.encode(document)))
        val before = TransferSource()
        val preview = SettingsPreviewer.of(decoded, before)

        assertEquals(listOf(updated), SettingsPreviewer.apply(preview, before, setOf(unitId)).source.procedures)
        assertThrows(SerializationException::class.java) {
            TransferCodec.json.decodeFromJsonElement(ListSerializer(StoredProcedure.serializer()), decoded.values.getValue(unitId))
        }
    }

    @Test fun `copy changes procedures round trip and older readers cannot turn them into regular copies`() {
        val backup = ProcedureStep(
            sources = listOf(ProcedureSource(ProcedureLocation(NodeRef("local", "source")))),
            destination = ProcedureLocation(NodeRef("b2", "destination")),
            copyChanges = ProcedureCopyChanges(listOf(" *.tmp ", "cache/files"), verifyContents = true),
        )
        val updated = procedure.copy(steps = listOf(backup), schedule = null)
        val document = TransferCodec.export(TransferSource(procedures = listOf(updated)), setOf(unitId), "test", 0)
        val decoded = requireNotNull(TransferCodec.decode(TransferCodec.encode(document)))
        val before = TransferSource()
        val preview = SettingsPreviewer.of(decoded, before)

        assertEquals(listOf(updated), SettingsPreviewer.apply(preview, before, setOf(unitId)).source.procedures)
        assertThrows(SerializationException::class.java) {
            TransferCodec.json.decodeFromJsonElement(ListSerializer(StoredProcedure.serializer()), decoded.values.getValue(unitId))
        }
    }
}
