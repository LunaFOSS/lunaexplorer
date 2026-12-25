package com.lunaexplorer.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.model.PdfPageLayout
import com.lunaexplorer.app.storage.PDF_REPLACEMENT_MAX_CHARS
import com.lunaexplorer.app.storage.PdfEditAnnotation
import com.lunaexplorer.app.storage.PdfEditBounds
import com.lunaexplorer.app.storage.PdfEditReader
import com.lunaexplorer.app.storage.PdfEditField
import com.lunaexplorer.app.storage.PdfEditFieldKind
import com.lunaexplorer.app.storage.PdfEditItemKey
import com.lunaexplorer.app.storage.PdfEditKind
import com.lunaexplorer.app.storage.PdfEditMarkChanges
import com.lunaexplorer.app.storage.PdfEditPlan
import com.lunaexplorer.app.storage.PdfEditPoint
import com.lunaexplorer.app.storage.editPageInfo
import com.lunaexplorer.app.storage.replacementTextSize
import com.lunaexplorer.app.storage.pdfFormChangesForPage
import com.lunaexplorer.app.storage.pdfFormFieldValues
import com.lunaexplorer.app.storage.supportsMarkComment
import com.lunaexplorer.app.storage.updatePdfFormValue
import com.lunaexplorer.app.work.TransferVerification
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.ExpectedReplacement
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

private enum class PdfEditorDiscard { TEXT, WORKSPACE }

private enum class PdfColorTarget(val title: String) {
    ANNOTATION("Annotation color"), CHECK_MARK("Check mark color"), SIGNATURE("Signature color"),
    TEXT_BOX("Text box color"), DRAFT_TEXT("Text box color"), MARK("Mark color"),
}

private data class PdfTextDraft(
    val mark: PdfEditAnnotation? = null,
    val addedIndex: Int? = null,
    val existing: PdfEditItemKey? = null,
    val text: String,
    val error: String? = null,
    val comment: Boolean = false,
    val field: PdfEditField? = null,
    val color: Int? = null,
)

private data class PdfSaveRequest(val plan: PdfEditPlan, val fileName: String, val countsAsSave: Boolean = true, val replace: Boolean = false)
private data class PdfPendingSave(val request: PdfSaveRequest, val snapshot: PdfEditPlan, val operationId: String)

@Composable
internal fun PdfEditor(
    entry: Entry,
    source: PdfEditReader,
    initialPage: Int,
    viewModel: BrowserViewModel,
    replacement: ExpectedReplacement?,
    onSaveCopy: suspend (PdfEditPlan, NodeRef, String, Boolean) -> String,
    onReplace: suspend (PdfEditPlan) -> String,
    onMakeSearchable: suspend (NodeRef, String, Boolean, ExpectedReplacement?, (Int, Int) -> Unit) -> String,
    onClose: (reload: Boolean) -> Unit,
) {
    val info = source.info
    val history = remember(source) { PdfEditHistory(info.pages.size) }
    val plan = history.current
    var saved by remember(source) { mutableStateOf(history.original) }
    var index by remember(source) { mutableIntStateOf(initialPage.coerceIn(plan.pages.indices)) }
    val pageIndex = index.coerceIn(plan.pages.indices)
    val page = plan.pages[pageIndex]
    var tab by remember(source) { mutableStateOf(PdfWorkspaceTab.ANNOTATE) }
    var fullScreen by remember(source) { mutableStateOf(false) }
    var kind by remember(source) { mutableStateOf<PdfEditKind?>(null) }
    var markupMode by remember(source) { mutableStateOf(PdfMarkupMode.TEXT) }
    var moveMode by remember(source) { mutableStateOf(false) }
    var markSelection by remember(source) { mutableStateOf(emptySet<PdfMarkRef>()) }
    var multiSelect by remember(source) { mutableStateOf(false) }
    var markProperties by remember(source) { mutableStateOf(false) }
    var color by remember(source) { mutableIntStateOf(0xff205eea.toInt()) }
    var colorTouched by remember(source) { mutableStateOf(false) }
    val replacementTextColor = if (colorTouched) color else 0xff202124.toInt()
    var colorTarget by remember(source) { mutableStateOf<PdfColorTarget?>(null) }
    var checkMarkColor by remember(source) { mutableIntStateOf(color) }
    var signatureColor by remember(source) { mutableIntStateOf(0xff202124.toInt()) }
    var textBoxColor by remember(source) { mutableIntStateOf(color) }
    var width by remember(source) { mutableFloatStateOf(2f) }
    var textSize by remember(source) { mutableFloatStateOf(12f) }
    var draft by remember(source) { mutableStateOf<PdfTextDraft?>(null) }
    var fillTool by remember(source) { mutableStateOf(if (info.pages.any { it.fields.isNotEmpty() }) PdfFillTool.FIELD else PdfFillTool.TEXT) }
    var activeField by remember(source) { mutableStateOf<PdfEditItemKey?>(null) }
    var fieldChoices by remember(source) { mutableStateOf<PdfEditField?>(null) }
    var fieldList by remember(source) { mutableStateOf(false) }
    var jumpPage by remember(source) { mutableStateOf(false) }
    var revealBounds by remember(source) { mutableStateOf<PdfEditBounds?>(null) }
    var choosingDate by remember(source) { mutableStateOf(false) }
    var signingPad by remember(source) { mutableStateOf(false) }
    var signature by remember(source) { mutableStateOf<PdfHandwrittenSignature?>(null) }
    var placingSignature by remember(source) { mutableStateOf(false) }
    var spotlight by remember(source) { mutableStateOf<PdfEditBounds?>(null) }
    var warning by remember(source) { mutableStateOf<String?>(null) }
    var discard by remember(source) { mutableStateOf<PdfEditorDiscard?>(null) }
    var saveMenu by remember(source) { mutableStateOf(false) }
    var saveCopy by remember(source) { mutableStateOf<PdfSaveRequest?>(null) }
    var confirmSave by remember(source) { mutableStateOf<PdfSaveRequest?>(null) }
    var pending by remember(source) { mutableStateOf<PdfPendingSave?>(null) }
    var saving by remember(source) { mutableStateOf(false) }
    var flatten by remember(source) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val measurer = rememberTextMeasurer()
    val browser by viewModel.state.collectAsState()
    val viewport = remember(source, page, browser.preferences.pdfDirection) {
        PdfViewportState(listOf(pdfEditorPageSize(source, page)), browser.preferences.pdfDirection, PdfPageLayout.SINGLE)
    }
    val busy = pending != null || saving
    val pageInfo = source.editPageInfo(page)
    val markTargets = remember(plan, page) { pdfMarksOnPage(plan, page.sourceIndex, pageInfo.annotations) }
    val selectedMarks = markTargets.filter { it.id in markSelection }
    val fields = remember(plan.pages) {
        plan.pages.flatMapIndexed { position, item -> source.editPageInfo(item).fields.map { position + 1 to it } }
    }
    val fieldValues = remember(plan.fields) { info.pdfFormFieldValues(plan.fields) }
    val fieldIndex = fields.indexOfFirst { (_, field) -> field.key == activeField }
    val currentField = fields.getOrNull(fieldIndex)?.second
    LaunchedEffect(viewport, revealBounds) {
        val region = revealBounds ?: return@LaunchedEffect
        snapshotFlow { viewport.bounds(0) }.first { !it.isEmpty }
        if (viewport.zoom < 1.55f) viewport.zoomBy(1.55f / viewport.zoom)
        val pageSize = pdfEditorPageSize(source, page)
        val rotated = region.rotatePdfBounds(page.quarterTurns)
        viewport.revealMatch(0, Rect(rotated.left * pageSize.width, rotated.top * pageSize.height,
            rotated.right * pageSize.width, rotated.bottom * pageSize.height))
        revealBounds = null
    }
    val sourceVault = entry.ref.provider.takeIf { entry.ref.isVaultEntry }
    SystemBars(shown = !fullScreen || draft != null || colorTarget != null)
    KeepPdfPageSizeWhileTyping(draft != null || colorTarget != null)
    val baseName = entry.name.takeIf { it.endsWith(".pdf", ignoreCase = true) }?.dropLast(4) ?: entry.name
    val operationStatus = pending?.let { current -> browser.operations.firstOrNull { it.id == current.operationId }?.status }
    LaunchedEffect(operationStatus) {
        val finished = pending ?: return@LaunchedEffect
        when (operationStatus) {
            null, "QUEUED", "RUNNING" -> Unit
            "SUCCEEDED" -> {
                if (finished.request.countsAsSave) saved = finished.snapshot
                pending = null
                if (finished.request.replace) onClose(true)
            }
            else -> {
                pending = null
                warning = when (operationStatus) {
                    "CONFLICT" -> "PDF save conflict"
                    "INTERRUPTED" -> "Save interrupted"
                    "CANCELLED" -> "Save cancelled"
                    else -> "Could not save the PDF"
                }
            }
        }
    }

    fun clearDraft() {
        focus.clearFocus()
        choosingDate = false
        draft = null
    }
    fun draftMarkTarget(editing: PdfTextDraft): PdfMarkTarget? {
        val id = editing.addedIndex?.let { PdfMarkRef.Added(it) } ?: editing.existing?.let { PdfMarkRef.Existing(it) }
        return markTargets.firstOrNull { it.id == id }
    }
    fun draftBaseColor(editing: PdfTextDraft): Int? {
        if (editing.comment || editing.field != null) return null
        return editing.mark?.takeIf { it.kind.isEditablePdfText }?.color
            ?: draftMarkTarget(editing)?.takeIf { it.kind.isEditablePdfText && it.canRecolor && !it.locked }?.color
    }
    fun clearSelection() {
        markSelection = emptySet()
        multiSelect = false
        markProperties = false
    }
    fun navigate(target: Int) {
        clearDraft()
        clearSelection()
        spotlight = null
        activeField = null
        revealBounds = null
        index = target.coerceIn(history.current.pages.indices)
    }
    fun leaveDraft() {
        val editing = draft ?: return
        val current = history.current
        val original = when {
            editing.field != null -> fieldValues[editing.field.key] ?: editing.field.value
            editing.addedIndex != null -> current.annotations.getOrNull(editing.addedIndex)?.let {
                if (editing.comment && it.kind != PdfEditKind.NOTE) it.comment else it.text
            }
            editing.existing != null -> {
                val mark = info.pages[editing.existing.page].annotations.firstOrNull { it.key == editing.existing }
                if (editing.comment) current.annotationProperties[editing.existing]?.comment ?: mark?.comment
                else current.annotationText[editing.existing] ?: mark?.text
            }
            else -> editing.mark?.text
        }.orEmpty()
        if (editing.text != original || editing.color != null) discard = PdfEditorDiscard.TEXT else clearDraft()
    }
    fun close() {
        when {
            colorTarget != null -> colorTarget = null
            draft != null -> leaveDraft()
            signingPad -> signingPad = false
            placingSignature -> placingSignature = false
            fullScreen -> fullScreen = false
            tab != PdfWorkspaceTab.ANNOTATE -> { tab = PdfWorkspaceTab.ANNOTATE; clearSelection(); spotlight = null }
            busy -> Unit
            history.current != saved -> discard = PdfEditorDiscard.WORKSPACE
            else -> onClose(false)
        }
    }
    BackHandler(onBack = ::close)
    fun commit(next: PdfEditPlan) {
        warning = null
        history.commit(next)
    }
    fun changeField(field: PdfEditField, value: String) {
        val current = history.current
        commit(current.copy(fields = info.updatePdfFormValue(current.fields, field.key, value)))
    }
    fun focusField(field: PdfEditField) {
        val target = history.current.pages.indexOfFirst { it.sourceIndex == field.key.page }
        if (target < 0) return
        if (target != pageIndex) navigate(target)
        fillTool = PdfFillTool.FIELD
        activeField = field.key
        spotlight = field.bounds
        revealBounds = field.bounds
    }
    fun activateField(field: PdfEditField) {
        activeField = field.key
        spotlight = field.bounds
        if (!info.canFillForms || field.readOnly) return
        val value = fieldValues[field.key] ?: field.value
        when (field.kind) {
            PdfEditFieldKind.TEXT -> draft = PdfTextDraft(text = value, field = field)
            PdfEditFieldKind.CHECKBOX -> changeField(field, (value != "true").toString())
            PdfEditFieldKind.RADIO -> { if (value != "true") changeField(field, "true") }
            PdfEditFieldKind.CHOICE -> { if (field.options.isNotEmpty()) fieldChoices = field }
            PdfEditFieldKind.OTHER -> Unit
        }
    }
    fun startSignature() {
        kind = null
        moveMode = false
        clearSelection()
        if (signature == null) signingPad = true else placingSignature = true
    }
    fun addMark(mark: PdfEditAnnotation) {
        val captured = signature
        if (placingSignature && captured != null) {
            val current = history.current
            val strokes = captured.place(page, PdfEditPoint(mark.bounds.left, mark.bounds.top), pdfEditorPageSize(source, page), signatureColor)
            commit(current.copy(annotations = current.annotations + strokes))
            placingSignature = false
            return
        }
        val current = history.current
        if (mark.kind == PdfEditKind.REPLACE_TEXT) {
            val overlap = current.annotations.indexOfFirst { existing ->
                existing.page == mark.page && existing.kind == PdfEditKind.REPLACE_TEXT &&
                    existing.quads.any { old -> mark.quads.any(old::overlaps) }
            }
            if (overlap >= 0) {
                val existing = current.annotations[overlap]
                if (existing.locked) warning = "Mark is locked"
                else if (existing.quads == mark.quads) {
                    spotlight = existing.bounds
                    draft = PdfTextDraft(addedIndex = overlap, text = existing.text)
                } else warning = "Selection overlaps another text change"
                return
            }
        }
        if (mark.kind == PdfEditKind.FREE_TEXT || mark.kind == PdfEditKind.NOTE || mark.kind == PdfEditKind.REPLACE_TEXT) {
            draft = PdfTextDraft(mark = mark, text = mark.text)
            return
        }
        commit(current.copy(annotations = current.annotations + mark))
    }
    fun selectMark(id: PdfMarkRef?) {
        if (id != null) {
            moveMode = true
            spotlight = null
        }
        val group = id?.let { pdfMarkGroup(markTargets, it) }.orEmpty()
        markSelection = when {
            !multiSelect -> group
            markSelection.containsAll(group) -> markSelection - group
            else -> markSelection + group
        }
    }
    fun moveMarks(ids: Set<PdfMarkRef>, delta: PdfEditPoint) {
        markSelection = ids
        commit(history.current.movePdfMarks(ids, delta))
    }
    fun groupMarks(group: String?) {
        commit(history.current.groupPdfMarks(markSelection, group).cleanPdfMarkChanges(selectedMarks))
        multiSelect = false
    }
    fun lockMarks(locked: Boolean) {
        commit(history.current.changePdfMarks(markSelection, { it.copy(locked = locked) }, { it.copy(locked = locked) })
            .cleanPdfMarkChanges(selectedMarks))
    }
    fun changeMarkProperties(opacity: Float?, comment: String?) {
        commit(history.current.changePdfMarks(markSelection, { mark ->
            mark.copy(opacity = opacity ?: mark.opacity, comment = comment ?: mark.comment,
                text = if (comment != null && mark.kind == PdfEditKind.NOTE) comment else mark.text)
        }, { edit -> edit.copy(opacity = opacity ?: edit.opacity, comment = comment ?: edit.comment) })
            .cleanPdfMarkChanges(selectedMarks))
        markProperties = false
    }
    fun editMark(id: PdfMarkRef) {
        val current = history.current
        when (id) {
            is PdfMarkRef.Added -> {
                val mark = current.annotations.getOrNull(id.index) ?: return
                val comment = mark.kind.supportsMarkComment
                spotlight = mark.bounds
                draft = PdfTextDraft(addedIndex = id.index,
                    text = if (comment && mark.kind != PdfEditKind.NOTE) mark.comment else mark.text, comment = comment)
            }
            is PdfMarkRef.Existing -> {
                val mark = info.pages[id.key.page].annotations.firstOrNull { it.key == id.key } ?: return
                val change = current.annotationProperties[id.key]
                val comment = mark.kind?.supportsMarkComment == true
                spotlight = change?.textBounds ?: change?.move?.let { mark.bounds.translated(it) } ?: mark.bounds
                val text = if (comment) change?.comment ?: mark.comment else current.annotationText[id.key] ?: mark.text
                draft = PdfTextDraft(existing = id.key, text = text, comment = comment)
            }
        }
    }
    fun removeMarks(ids: Set<PdfMarkRef>) {
        val current = history.current
        val existing = ids.filterIsInstance<PdfMarkRef.Existing>().mapTo(hashSetOf()) { it.key }
        commit(current.copy(annotations = current.annotations.filterIndexed { i, _ -> PdfMarkRef.Added(i) !in ids },
            removeAnnotations = current.removeAnnotations + existing, annotationText = current.annotationText - existing,
            annotationProperties = current.annotationProperties - existing))
        clearSelection()
    }
    fun duplicateMarks() {
        val current = history.current
        val chosen = markSelection.filterIsInstance<PdfMarkRef.Added>().sortedBy { it.index }.map { current.annotations[it.index] }
        val added = copyPdfMarks(chosen, 12f / pageInfo.width, 12f / pageInfo.height, UUID.randomUUID().toString())
        commit(current.copy(annotations = current.annotations + added))
        markSelection = added.indices.mapTo(linkedSetOf()) { PdfMarkRef.Added(current.annotations.size + it) }
        multiSelect = false
    }
    fun editSavedText(current: PdfEditPlan, key: PdfEditItemKey, text: String): PdfEditPlan {
        val pageInfo = info.pages[key.page]
        val existing = pageInfo.annotations.first { it.key == key }
        if (text == (current.annotationText[key] ?: existing.text)) return current
        val change = current.annotationProperties[key]
        val newText = if (text == existing.text) current.annotationText - key else current.annotationText + (key to text)
        val result = current.copy(annotationText = newText)
        val size = existing.textSize ?: return result
        if (text.isBlank()) return result
        val bounds = change?.textBounds ?: change?.move?.let { existing.bounds.translated(it) } ?: existing.bounds
        val fitted = PdfEditAnnotation(key.page, PdfEditKind.FREE_TEXT, bounds, width = size, text = text)
            .fitPdfTextBox(pageInfo, measurer, editing = true)
        return result.changePdfMarks(setOf(PdfMarkRef.Existing(key)), { it }) { it.copy(textBounds = fitted.bounds) }
    }
    fun applyText(editing: PdfTextDraft, current: PdfEditPlan, mark: PdfEditAnnotation?) {
        val next = when {
            editing.addedIndex != null && mark != null -> current.copy(annotations = current.annotations.mapIndexed { i, old ->
                if (i == editing.addedIndex) mark else old
            })
            editing.existing != null && editing.comment -> {
                val existing = info.pages[editing.existing.page].annotations.first { it.key == editing.existing }
                val old = current.annotationProperties[editing.existing] ?: PdfEditMarkChanges()
                val updated = old.copy(comment = editing.text.takeUnless { it == existing.comment })
                current.copy(annotationProperties = if (updated.isEmpty) current.annotationProperties - editing.existing
                    else current.annotationProperties + (editing.existing to updated))
            }
            editing.existing != null -> {
                val updated = editSavedText(current, editing.existing, editing.text)
                if (editing.color == null) updated else updated.recolorPdfMarks(listOfNotNull(draftMarkTarget(editing)), editing.color)
            }
            mark != null -> current.copy(annotations = current.annotations + mark)
            else -> return
        }
        commit(next)
        clearDraft()
    }
    fun submitText() {
        val editing = draft ?: return
        val current = history.current
        editing.field?.let { field ->
            changeField(field, editing.text)
            clearDraft()
            return
        }
        if (editing.mark?.kind == PdfEditKind.REPLACE_TEXT && editing.text == editing.mark.text && editing.color == null) {
            clearDraft()
            return
        }
        val mark = (editing.mark ?: editing.addedIndex?.let(current.annotations::getOrNull))?.let {
            if (editing.comment) it.copy(comment = editing.text, text = if (it.kind == PdfEditKind.NOTE) editing.text else it.text)
            else it.copy(text = editing.text, color = editing.color ?: it.color)
        }
        if (mark?.kind != PdfEditKind.REPLACE_TEXT) {
            val fitted = mark?.takeIf { it.kind == PdfEditKind.FREE_TEXT }?.fitPdfTextBox(pageInfo, measurer,
                editing = editing.addedIndex != null)
            applyText(editing, current, fitted ?: mark)
            return
        }
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val context = currentCoroutineContext()
                    val original = info.pages[mark.page]
                    mark.replacementTextSize(original.width, original.height) { context.ensureActive() }
                }
                if (draft === editing && history.current === current) applyText(editing, current, mark)
            } catch (error: IllegalArgumentException) {
                ensureActive()
                if (draft === editing) draft = editing.copy(error = error.message ?: "Could not replace text")
            }
        }
    }
    fun acceptSave(request: PdfSaveRequest, verify: Boolean = browser.preferences.verifyTransfers) {
        if (!request.replace) {
            saveCopy = request
            return
        }
        saving = true
        val snapshot = history.current
        scope.launch(TransferVerification(verify)) {
            try {
                pending = PdfPendingSave(request, snapshot, onReplace(request.plan))
            } catch (error: Exception) {
                ensureActive()
                warning = error.message ?: "Could not replace the original PDF"
            } finally { saving = false }
        }
    }
    fun requestSave(request: PdfSaveRequest) {
        val kept = request.plan.pages.mapTo(hashSetOf()) { it.sourceIndex }
        val redact = request.plan.annotations.any {
            it.page in kept && (it.kind == PdfEditKind.REDACTION || it.kind == PdfEditKind.REPLACE_TEXT)
        }
        val ready = request.copy(plan = request.plan.copy(applyRedactions = redact))
        if (ready.replace || redact) confirmSave = ready else acceptSave(ready)
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)
            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.displayCutout)
                .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))) {
            if (!fullScreen) ViewerBar(entry.name, ::close, subtitle = "Edit PDF") {
                ToolIcon(Icons.AutoMirrored.Outlined.Undo, "Undo", enabled = history.canUndo && !busy && draft == null) {
                    clearSelection()
                    history.undo()
                }
                ToolIcon(Icons.AutoMirrored.Outlined.Redo, "Redo", enabled = history.canRedo && !busy && draft == null) {
                    clearSelection()
                    history.redo()
                }
                Box {
                    ToolIcon(Icons.Outlined.Save, "Save PDF",
                        enabled = info.blockedReason == null && !busy && draft == null && !signingPad) { saveMenu = true }
                    FastDropdownMenu(saveMenu, onDismissRequest = { saveMenu = false }) {
                        DropdownMenuItem(text = { Text("Save a copy") }, onClick = {
                            saveMenu = false
                            requestSave(PdfSaveRequest(plan, "$baseName-edited.pdf"))
                        })
                        if (replacement != null) DropdownMenuItem(text = { Text("Save to original") },
                            enabled = plan != history.original, onClick = {
                                saveMenu = false
                                requestSave(PdfSaveRequest(plan, entry.name, replace = true))
                            })
                        if (info.canFlatten) DropdownMenuItem(text = { Text("Save flattened copy") }, onClick = {
                            saveMenu = false
                            flatten = true
                        })
                    }
                }
                if (tab.onPage) ToolIcon(Icons.Outlined.Fullscreen, "Full screen",
                    enabled = !busy && draft == null && !signingPad && !placingSignature) { fullScreen = true }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            (warning ?: info.blockedReason)?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 5.dp),
                    style = MaterialTheme.typography.bodySmall)
            }
            when (tab) {
                PdfWorkspaceTab.ANNOTATE, PdfWorkspaceTab.TEXT, PdfWorkspaceTab.FORMS -> {
                    val selected = when (tab) {
                        PdfWorkspaceTab.ANNOTATE -> kind
                        PdfWorkspaceTab.TEXT -> PdfEditKind.REPLACE_TEXT.takeIf { page.blank == null && info.canRedact }
                        PdfWorkspaceTab.FORMS -> PdfEditKind.FREE_TEXT.takeIf { fillTool == PdfFillTool.TEXT && info.canAnnotate }
                        else -> null
                    }
                    val editing = draft
                    val canTouch = !busy && editing == null && !signingPad
                    val brush = if (!canTouch) null else if (placingSignature) PdfEditorBrush(PdfEditKind.NOTE, signatureColor, width)
                    else selected?.let {
                        val chosenColor = when {
                            it == PdfEditKind.FREE_TEXT -> textBoxColor
                            it == PdfEditKind.REPLACE_TEXT -> replacementTextColor
                            it == PdfEditKind.HIGHLIGHT && !colorTouched -> 0xffffd64c.toInt()
                            else -> color
                        }
                        val size = if (it == PdfEditKind.FREE_TEXT || it == PdfEditKind.REPLACE_TEXT) textSize else width
                        PdfEditorBrush(it, chosenColor, size, markupMode)
                    }
                    val marks = remember(plan.annotations, page, editing) {
                        buildMap {
                            plan.annotations.forEachIndexed { index, mark ->
                                if (mark.page == page.sourceIndex) put(PdfMarkRef.Added(index),
                                    if (editing?.addedIndex == index && !editing.comment) mark.copy(text = editing.text,
                                        color = editing.color ?: mark.color) else mark)
                            }
                            editing?.mark?.takeIf { it.page == page.sourceIndex }?.let { mark ->
                                if (mark.kind != PdfEditKind.REPLACE_TEXT || mark.text != editing.text || editing.color != null) {
                                    put(PdfMarkRef.Added(plan.annotations.size), mark.copy(text = editing.text,
                                        color = editing.color ?: mark.color))
                                }
                            }
                        }
                    }
                    val original = page.sourceIndex
                    val currentPageEdits = remember(plan, original) {
                        PdfPageEdits(plan.removeAnnotations.filterTo(hashSetOf()) { it.page == original },
                            plan.annotationText.filterKeys { it.page == original },
                            if (page.blank == null) info.pdfFormChangesForPage(original, plan.fields) else emptyMap(),
                            plan.annotationProperties.filter { (key, change) -> key.page == original &&
                                (change.move != null || change.opacity != null || change.comment != null || change.textBounds != null || change.color != null) })
                    }
                    val formInteraction = if (tab == PdfWorkspaceTab.FORMS && !placingSignature && !busy && !signingPad &&
                        (fillTool == PdfFillTool.FIELD || fillTool == PdfFillTool.CHECK)) {
                        val shown = if (fillTool == PdfFillTool.FIELD) pageInfo.fields.filter { it.kind != PdfEditFieldKind.OTHER } else emptyList()
                        PdfPageInteraction(shown) { point, x, y ->
                            when {
                                draft != null -> false
                                fillTool == PdfFillTool.CHECK && info.canAnnotate -> {
                                    addMark(pdfCheckMark(page.sourceIndex, pageInfo, point, checkMarkColor))
                                    true
                                }
                                else -> pdfFieldAt(shown, point, x, y)?.let { activateField(it); true } ?: false
                            }
                        }
                    } else null
                    PdfEditorPreview(source, page, pageIndex + 1, viewport, marks, currentPageEdits, brush,
                        editing?.mark?.bounds ?: spotlight,
                        Modifier.weight(1f).fillMaxWidth(), ::addMark,
                        marks = if (tab == PdfWorkspaceTab.ANNOTATE && canTouch && !placingSignature && (moveMode || brush == null)) {
                            PdfMarkInteraction(markTargets, markSelection, multiSelect, ::selectMark, ::moveMarks,
                                allowDrag = moveMode && (info.canAnnotate || info.canRedact))
                        } else null, pageInteraction = formInteraction)
                    if (!fullScreen && editing == null) {
                        PdfEditorPageBar(pageIndex, plan.pages.size, viewport, { jumpPage = true }, ::navigate)
                        if (tab == PdfWorkspaceTab.ANNOTATE && moveMode && !busy && (info.canAnnotate || info.canRedact)) PdfMarkActions(selectedMarks, multiSelect,
                            onMulti = { multiSelect = !multiSelect }, onLock = ::lockMarks,
                            onGroup = { groupMarks(UUID.randomUUID().toString()) }, onUngroup = { groupMarks(null) },
                            onProperties = { markProperties = true }, onColor = { colorTarget = PdfColorTarget.MARK },
                            onEdit = { editMark(it.id) },
                            onDuplicate = if (selectedMarks.all { it.id is PdfMarkRef.Added && it.kind != PdfEditKind.REPLACE_TEXT }) ::duplicateMarks else null,
                            onDelete = { removeMarks(markSelection) })
                    }
                    if (signingPad) PdfSignaturePad(signatureColor, onPickColor = { colorTarget = PdfColorTarget.SIGNATURE },
                        onCancel = { signingPad = false }, onReady = {
                            signature = it
                            signingPad = false
                            placingSignature = true
                        })
                    else if (editing == null && placingSignature) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Tap the page to place the signature", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        PdfInkColorButton(signatureColor, "Signature color") { colorTarget = PdfColorTarget.SIGNATURE }
                        TextButton(onClick = { placingSignature = false; signingPad = true }) { Text("Redraw") }
                        TextButton(onClick = { placingSignature = false }) { Text("Cancel") }
                    }
                    else if (editing == null && !fullScreen && !busy) when (tab) {
                        PdfWorkspaceTab.ANNOTATE -> PdfAnnotationTools(kind, if (kind == PdfEditKind.FREE_TEXT) textBoxColor else color,
                            colorTouched, width, textSize, info.canAnnotate,
                            info.canRedact, onTool = { kind = it; moveMode = false; spotlight = null; clearSelection() },
                            onSize = { if (kind == PdfEditKind.FREE_TEXT) textSize = it else width = it }, onSign = ::startSignature,
                            markupMode = markupMode, onMarkupMode = { markupMode = it }, moveMode = moveMode,
                            onMoveMode = { kind = null; moveMode = !moveMode; spotlight = null; clearSelection() },
                            onCustomColor = { colorTarget = if (kind == PdfEditKind.FREE_TEXT) PdfColorTarget.TEXT_BOX else PdfColorTarget.ANNOTATION })
                        PdfWorkspaceTab.TEXT -> Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(if (page.blank == null) "Touch and hold text" else "Blank page", Modifier.weight(1f),
                                style = MaterialTheme.typography.labelLarge)
                            PdfInkColorButton(replacementTextColor, "Replacement text color", enabled = page.blank == null) {
                                colorTarget = PdfColorTarget.ANNOTATION
                            }
                        }
                        PdfWorkspaceTab.FORMS -> {
                            if (fillTool == PdfFillTool.FIELD && fields.isNotEmpty()) PdfFieldBar(currentField, fieldIndex, fields.size,
                                onShow = { fieldList = true }, onMove = { focusField(fields[it].second) })
                            val inkColor = when (fillTool) {
                                PdfFillTool.CHECK -> checkMarkColor
                                PdfFillTool.TEXT -> textBoxColor
                                PdfFillTool.FIELD -> null
                            }
                            PdfFillTools(fillTool, fields.isNotEmpty(), info.canAnnotate, inkColor, onTool = {
                                fillTool = it
                                spotlight = null
                            }, onSign = ::startSignature, onPickColor = {
                                colorTarget = if (fillTool == PdfFillTool.CHECK) PdfColorTarget.CHECK_MARK else PdfColorTarget.TEXT_BOX
                            })
                        }
                        else -> Unit
                    }
                }
                PdfWorkspaceTab.PAGES -> PdfPageOrganizer(source, plan, pageIndex, info.canAssemble && !busy,
                    modifier = Modifier.weight(1f),
                    onOpen = { navigate(it); tab = PdfWorkspaceTab.ANNOTATE },
                    onChange = { next, movedTo -> commit(plan.copy(pages = next)); navigate(movedTo) },
                    onExtract = { pages ->
                        requestSave(PdfSaveRequest(plan.copy(pages = pages), "$baseName-pages.pdf", countsAsSave = false))
                    })
                PdfWorkspaceTab.COMMENTS -> PdfCommentsPanel(info, plan, Modifier.weight(1f),
                    canAnnotate = info.canAnnotate && !busy,
                    onOpen = { original, bounds, id ->
                        navigate(plan.pages.indexOfFirst { it.sourceIndex == original })
                        spotlight = bounds
                        kind = null
                        moveMode = info.canAnnotate || info.canRedact
                        markSelection = pdfMarkGroup(pdfMarksOnPage(plan, original, info.pages.getOrNull(original)?.annotations.orEmpty()), id)
                        revealBounds = bounds
                        tab = PdfWorkspaceTab.ANNOTATE
                    }, onEditAdded = { markIndex ->
                        val mark = plan.annotations[markIndex]
                        navigate(plan.pages.indexOfFirst { it.sourceIndex == mark.page })
                        editMark(PdfMarkRef.Added(markIndex))
                        tab = PdfWorkspaceTab.ANNOTATE
                    }, onEditExisting = { existing ->
                        navigate(plan.pages.indexOfFirst { it.sourceIndex == existing.key.page })
                        editMark(PdfMarkRef.Existing(existing.key))
                        tab = PdfWorkspaceTab.ANNOTATE
                    }, onRemoveAdded = { markIndex ->
                        removeMarks(setOf(PdfMarkRef.Added(markIndex)))
                    }, onRemoveExisting = { existing ->
                        removeMarks(setOf(PdfMarkRef.Existing(existing)))
                    })
                PdfWorkspaceTab.DOCUMENT -> PdfDocumentTools(source, plan, pageIndex, info.blockedReason == null && !busy,
                    Modifier.weight(1f), onOpenPage = { navigate(it); tab = PdfWorkspaceTab.ANNOTATE },
                    onChange = { commit(history.current.copy(documentEdits = it)) })
                PdfWorkspaceTab.OCR -> PdfOcrPanel(entry, source, page.sourceIndex.takeIf { page.blank == null }, pageIndex, plan.pages.size, viewModel,
                    canSaveSearchable = !busy && info.canRedact && plan == history.original, modifier = Modifier.weight(1f),
                    replacement = replacement, onNavigate = ::navigate, onReplaced = { onClose(true) }, onSave = onMakeSearchable)
            }
            if (!fullScreen && draft == null && !signingPad && !placingSignature) {
                PdfWorkspaceDock(tab, canEditText = info.canRedact, hasForms = fields.isNotEmpty() || info.canAnnotate, onTab = {
                    clearSelection()
                    spotlight = null
                    tab = it
                })
            }
        }
        if (fullScreen && draft == null && colorTarget == null) FilledTonalIconButton(onClick = { fullScreen = false },
            modifier = Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.safeDrawing
                .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).padding(8.dp)) {
            Icon(Icons.Outlined.FullscreenExit, "Exit full screen")
        }
        draft?.let { editing ->
            val editKind = editing.mark?.kind ?: editing.addedIndex?.let { plan.annotations.getOrNull(it)?.kind }
                ?: editing.existing?.let { key -> info.pages[key.page].annotations.firstOrNull { it.key == key }?.kind }
            val label = editing.field?.displayLabel ?: if (editing.comment) "Comment" else editKind?.label ?: "Text box"
            val singleLine = editing.field?.let { !it.multiLine } == true
            val ink = editing.color ?: draftBaseColor(editing)
            PdfTextComposer(editing.text, { draft = editing.copy(text = it, error = null) }, label,
                ::leaveDraft, ::submitText, allowBlank = editing.mark == null || editKind == PdfEditKind.REPLACE_TEXT,
                modifier = Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
                singleLine = singleLine, error = editing.error,
                onPickDate = if (editKind == PdfEditKind.FREE_TEXT || editing.field != null) { { keyboard?.hide(); choosingDate = true } } else null,
                maxLength = if (editKind == PdfEditKind.REPLACE_TEXT) PDF_REPLACEMENT_MAX_CHARS else if (singleLine) 1_000 else 12_000,
                canClear = editKind == PdfEditKind.REPLACE_TEXT,
                leadingAction = ink?.let { selected -> {
                    PdfInkColorButton(selected, if (editKind == PdfEditKind.REPLACE_TEXT) "Replacement text color" else "Text box color") {
                        keyboard?.hide()
                        colorTarget = PdfColorTarget.DRAFT_TEXT
                    }
                } })
            if (choosingDate) PdfDatePickerDialog(editing.text, editing.field?.datePattern, onDismiss = { choosingDate = false }, onApply = { date ->
                choosingDate = false
                draft = editing.copy(text = date, error = null)
            })
        }
        colorTarget?.let { target ->
            val initial = when (target) {
                PdfColorTarget.CHECK_MARK -> checkMarkColor
                PdfColorTarget.SIGNATURE -> signatureColor
                PdfColorTarget.TEXT_BOX -> textBoxColor
                PdfColorTarget.DRAFT_TEXT -> draft?.let { it.color ?: draftBaseColor(it) } ?: textBoxColor
                PdfColorTarget.MARK -> selectedMarks.firstOrNull()?.color ?: color
                PdfColorTarget.ANNOTATION -> when {
                    tab == PdfWorkspaceTab.TEXT -> replacementTextColor
                    !colorTouched && kind == PdfEditKind.HIGHLIGHT -> 0xffffd64c.toInt()
                    else -> color
                }
            }
            val draftKind = draft?.let { it.mark?.kind ?: draftMarkTarget(it)?.kind }
            val title = if (target == PdfColorTarget.DRAFT_TEXT && draftKind == PdfEditKind.REPLACE_TEXT) "Replacement text color" else target.title
            PdfColorPicker(initial, title = title, onApply = { selected ->
                when (target) {
                    PdfColorTarget.CHECK_MARK -> checkMarkColor = selected
                    PdfColorTarget.SIGNATURE -> signatureColor = selected
                    PdfColorTarget.TEXT_BOX -> textBoxColor = selected
                    PdfColorTarget.DRAFT_TEXT -> draft?.let { editing ->
                        draft = editing.copy(color = selected.takeUnless { it == draftBaseColor(editing) })
                    }
                    PdfColorTarget.MARK -> commit(history.current.recolorPdfMarks(selectedMarks, selected))
                    PdfColorTarget.ANNOTATION -> { color = selected; colorTouched = true }
                }
                colorTarget = null
            }, onDismiss = { colorTarget = null })
        }
    }

    if (jumpPage) PdfEditorJumpDialog(pageIndex, plan.pages.size, onDismiss = { jumpPage = false }, onJump = {
        jumpPage = false
        navigate(it)
    })
    if (fieldList) PdfFieldList(fields, fieldValues, activeField, onDismiss = { fieldList = false }, onOpen = {
        fieldList = false
        focusField(it)
    })
    fieldChoices?.let { field ->
        PdfFieldChoices(field, fieldValues[field.key] ?: field.value, onDismiss = { fieldChoices = null }, onPick = {
            changeField(field, it)
            fieldChoices = null
        })
    }

    if (markProperties && selectedMarks.isNotEmpty()) {
        PdfMarkPropertiesDialog(selectedMarks, onDismiss = { markProperties = false }, onApply = ::changeMarkProperties)
    }

    discard?.let { request ->
        AlertDialog(properties = vaultDialogProperties(), onDismissRequest = { discard = null },
            title = { Text(if (request == PdfEditorDiscard.TEXT) "Discard text changes?" else "Discard PDF edits?") },
            confirmButton = { TextButton(onClick = {
                discard = null
                if (request == PdfEditorDiscard.TEXT) clearDraft() else onClose(false)
            }) { Text("Discard") } },
            dismissButton = { TextButton(onClick = { discard = null }) { Text("Keep editing") } })
    }

    confirmSave?.let { request ->
        var verify by remember(request) { mutableStateOf(browser.preferences.verifyTransfers) }
        val redacting = request.plan.applyRedactions
        val kept = request.plan.pages.mapTo(hashSetOf()) { it.sourceIndex }
        val replacesText = request.plan.annotations.any { it.page in kept && it.kind == PdfEditKind.REPLACE_TEXT }
        val removesContent = request.plan.annotations.any { it.page in kept && it.kind == PdfEditKind.REDACTION }
        val title = when {
            redacting && replacesText -> "Apply text changes?"
            redacting -> "Apply redactions?"
            else -> "Replace original PDF?"
        }
        AlertDialog(properties = vaultDialogProperties(), onDismissRequest = { confirmSave = null },
            title = { Text(title) },
            text = {
                Column {
                    if (redacting) {
                        val changes = when {
                            replacesText && removesContent -> "Selected original text will be replaced, and marked areas will be redacted."
                            replacesText -> "Selected original text will be replaced."
                            else -> "Content under the marked areas will be removed."
                        }
                        Text(if (request.replace) "The original PDF will be replaced. $changes" else changes)
                    } else Text(entry.name)
                    if (request.replace) VerifyCheckbox(verify) { verify = it }
                }
            },
            confirmButton = {
                TextButton(onClick = { confirmSave = null; acceptSave(request, verify) }) {
                    Text(if (redacting) "Apply and save" else "Replace")
                }
            },
            dismissButton = { TextButton(onClick = { confirmSave = null }) { Text("Cancel") } })
    }
    if (flatten) AlertDialog(properties = vaultDialogProperties(), onDismissRequest = { flatten = false },
        title = { Text("Save flattened copy?") },
        text = { Text("Annotations and form fields will become part of the page content.") },
        confirmButton = { TextButton(onClick = {
            flatten = false
            requestSave(PdfSaveRequest(plan.copy(flatten = true), "$baseName-flattened.pdf"))
        }) { Text("Continue") } },
        dismissButton = { TextButton(onClick = { flatten = false }) { Text("Cancel") } })

    saveCopy?.let { request ->
        val overwrite = replacement?.takeIf { request.countsAsSave }?.let { expected ->
            DestinationOverwrite(entry, revision = { expected }) { _, _ ->
                val snapshot = history.current
                onReplace(request.plan).also {
                    pending = PdfPendingSave(request.copy(replace = true), snapshot, it)
                }
            }
        }
        SaveToFolderDialog(viewModel, request.fileName, browser.preferences.showHidden,
            browser.session.skipVaultTransferWarning, onDismiss = { saveCopy = null },
            failureMessage = "This PDF could not be saved", sourceVault = sourceVault,
            sourceRefs = listOf(entry.ref), overwrite = overwrite) { destination, name, confirmed ->
            val snapshot = history.current
            onSaveCopy(request.plan, destination, name, confirmed).also {
                pending = PdfPendingSave(request, snapshot, it)
            }
        }
    }
}

private fun PdfEditBounds.overlaps(other: PdfEditBounds): Boolean =
    left < other.right && right > other.left && top < other.bottom && bottom > other.top

private val PdfEditKind.isEditablePdfText: Boolean
    get() = this == PdfEditKind.FREE_TEXT || this == PdfEditKind.REPLACE_TEXT
