package com.lunaexplorer.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.lunaexplorer.core.ProcedureEntryKind

private val extensionGroups = listOf(ProcedureEntryKind.IMAGES, ProcedureEntryKind.VIDEOS,
    ProcedureEntryKind.AUDIO, ProcedureEntryKind.DOCUMENTS).associateWith { it.extensions }
private val extensionSeparator = Regex("[,\\s]+")

@Composable
internal fun ColumnScope.LockboxFilters(initial: LockboxLimits, apply: (LockboxLimits) -> Unit, back: () -> Unit) {
    var draft by remember(initial) { mutableStateOf(initial) }
    val valid = remember(draft) { draft.valid() }
    val extensions = remember(draft.extensions) { draft.extensions.split(extensionSeparator).filter(String::isNotEmpty) }
    val selected = remember(extensions) { extensions.mapTo(HashSet()) { it.removePrefix(".").lowercase() } }
    val invalidTypes = !valid && !LockboxLimits(extensions = draft.extensions).valid()
    val invalidSize = !valid && !LockboxLimits(minSize = draft.minSize, maxSize = draft.maxSize).valid()
    val invalidCount = !valid && !LockboxLimits(minTags = draft.minTags, maxTags = draft.maxTags).valid()
    val invalidName = !valid && !LockboxLimits(name = draft.name).valid()
    val invalidFolder = !valid && !LockboxLimits(folder = draft.folder).valid()
    val invalidDate = !valid && !LockboxLimits(from = draft.from, through = draft.through).valid()
    BackHandler(onBack = back)
    ToolBar("Filters", back) {
        TextButton(enabled = valid, onClick = { apply(draft) }) { Text("Apply") }
    }
    Column(Modifier.weight(1f).fillMaxWidth().fastVerticalScroll(rememberScrollState())
        .padding(start = 16.dp, end = 24.dp, bottom = 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("File type", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(enabled = draft != LockboxLimits(), onClick = { draft = LockboxLimits() }) { Text("Clear filters") }
        }
        OutlinedTextField(draft.extensions, { draft = draft.copy(extensions = it) }, Modifier.fillMaxWidth(),
            label = { Text("Extensions") }, placeholder = { Text("jpg, .png, webp") }, maxLines = 3, isError = invalidTypes,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next))
        if (invalidTypes) FilterError("Enter up to 100 extensions separated by commas or spaces")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((kind, group) in extensionGroups) {
                val included = selected.containsAll(group)
                FilterChip(selected = included, label = { Text(kind.label) }, onClick = {
                    val next = if (included) extensions.filterNot { it.removePrefix(".").lowercase() in group }
                        else extensions + group.filterNot { it in selected }
                    draft = draft.copy(extensions = next.joinToString(", "))
                })
            }
        }
        SettingsSectionHeading("Size (inclusive)")
        FilterRange(draft.minSize, draft.maxSize, tags = false, invalid = invalidSize) { min, max ->
            draft = draft.copy(minSize = min, maxSize = max)
        }
        if (invalidSize) FilterError("Use whole bytes or units such as 2MiB. Minimum must not exceed maximum.")
        SettingsSectionHeading("Tag count")
        FilterRange(draft.minTags, draft.maxTags, tags = true, invalid = invalidCount) { min, max ->
            draft = draft.copy(minTags = min, maxTags = max)
        }
        if (invalidCount) FilterError("Use 0–65535. Minimum must not exceed maximum.")
        val tagged = draft.minTags == "1" && draft.maxTags.isEmpty()
        val untagged = draft.minTags.isEmpty() && draft.maxTags == "0"
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = tagged, label = { Text("Tagged") }, onClick = {
                draft = draft.copy(minTags = if (tagged) "" else "1", maxTags = "")
            })
            FilterChip(selected = untagged, label = { Text("Untagged") }, onClick = {
                draft = draft.copy(minTags = "", maxTags = if (untagged) "" else "0")
            })
        }
        SettingsSectionHeading("Location")
        OutlinedTextField(draft.folder, { draft = draft.copy(folder = it) }, Modifier.fillMaxWidth(),
            label = { Text("Folder and subfolders") }, placeholder = { Text("Photos/Trips") },
            isError = invalidFolder, singleLine = true, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
        if (invalidFolder) FilterError("Enter a vault-relative folder path")
        OutlinedTextField(draft.name, { draft = draft.copy(name = it) }, Modifier.fillMaxWidth(),
            label = { Text("Exact filename") }, placeholder = { Text("Snow day.jpg") },
            isError = invalidName, singleLine = true, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
        if (invalidName) FilterError("Enter just the filename")
        SettingsSectionHeading("Modified (UTC, inclusive)")
        OutlinedTextField(draft.from, { draft = draft.copy(from = it) }, Modifier.fillMaxWidth(),
            label = { Text("From") }, placeholder = { Text("YYYY-MM-DD") },
            isError = invalidDate, singleLine = true, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
        OutlinedTextField(draft.through, { draft = draft.copy(through = it) }, Modifier.fillMaxWidth(),
            label = { Text("Through") }, placeholder = { Text("YYYY-MM-DD") }, isError = invalidDate, singleLine = true)
        if (invalidDate) FilterError("Use YYYY-MM-DD in chronological order")
    }
}

@Composable
private fun FilterError(message: String) {
    Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

@Composable
private fun FilterRange(min: String, max: String, tags: Boolean, invalid: Boolean, change: (String, String) -> Unit) {
    val field: @Composable (Boolean, Modifier) -> Unit = { lower, modifier ->
        val bound = if (lower) "Minimum" else "Maximum"
        OutlinedTextField(if (lower) min else max, { if (lower) change(it, max) else change(min, it) },
            modifier, label = { Text(if (tags) "$bound tags" else "$bound size") },
            placeholder = { Text(if (tags) "0–65535" else "1024 or 2MiB") },
            singleLine = true, isError = invalid,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false,
                keyboardType = if (tags) KeyboardType.Number else KeyboardType.Text,
                imeAction = if (tags && !lower) ImeAction.Done else ImeAction.Next))
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 328.dp * LocalDensity.current.fontScale) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                field(true, Modifier.weight(1f))
                field(false, Modifier.weight(1f))
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                field(true, Modifier.fillMaxWidth())
                field(false, Modifier.fillMaxWidth())
            }
        }
    }
}
