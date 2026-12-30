package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.model.ExplorerAction
import com.lunaexplorer.app.model.ExplorerMenuLayout
import com.lunaexplorer.app.model.ExplorerMenus
import com.lunaexplorer.app.model.ExplorerSection
import com.lunaexplorer.app.model.ExplorerSurface

@Composable
internal fun ExplorerSectionSettings(menus: ExplorerMenus, surface: ExplorerSurface, save: (ExplorerMenus) -> Unit) {
    val layout = remember(menus, surface) { menus.layout(surface) }
    val choices = menus.available(surface) - ExplorerAction.LOCK_VAULT
    val shown = layout.actions
    var adding by remember(surface) { mutableStateOf(false) }
    fun update(next: ExplorerMenuLayout) {
        adding = false
        save(menus.withLayout(surface, next))
    }

    Spacer(Modifier.height(8.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { adding = true }, enabled = !adding && layout.sections.size < choices.size) {
            Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
            Text("New section")
        }
        OutlinedButton(onClick = { adding = false; save(menus.reset(surface)) },
            enabled = menus.isCustomized(surface)) { Text("Reset defaults") }
    }
    if (adding) SectionName("", { adding = false }, { title ->
        layout.copy(sections = layout.sections + ExplorerSection(title, emptyList()))
    }, surface, ::update)

    val headers = remember(layout) {
        var start = 0
        layout.sections.indices.groupBy { index -> start.also { start += layout.sections[index].actions.size } }
    }
    @Composable
    fun Headings(start: Int) {
        for (index in headers[start].orEmpty()) key(layout.sections[index].title) {
            SectionHeading(layout, surface, index, ::update)
        }
    }

    SettingsOrderList(
        choices = choices, shown = shown, title = ExplorerAction::label, icon = ExplorerAction::actionIcon,
        onChange = { order -> update(layout.remove(shown.single { it !in order })) },
        onMove = { from, to -> update(layout.reorder(from, to)) },
        shownHeader = { _, index -> Headings(index) },
        shownFooter = { Headings(shown.size) },
        shownExtra = { item ->
            if (layout.sections.size > 1) SectionDestination(layout, item, adding = false, save = ::update)
        },
        availableAction = { item -> SectionDestination(layout, item, adding = true, save = ::update) },
    )
    Spacer(Modifier.height(32.dp))
}

@Composable
private fun SectionHeading(layout: ExplorerMenuLayout, surface: ExplorerSurface, index: Int, save: (ExplorerMenuLayout) -> Unit) {
    val section = layout.sections[index]
    var menu by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf(false) }
    if (index > 0) HorizontalDivider(Modifier.padding(top = 8.dp))
    if (rename) {
        SectionName(section.title, { rename = false }, { layout.replace(index, section.copy(title = it)) }, surface) {
            rename = false
            save(it)
        }
    } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(section.title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary)
        val description = if (section.collapsed) "Expand ${section.title} by default" else "Collapse ${section.title} by default"
        TextButton(onClick = { save(layout.replace(index, section.copy(collapsed = !section.collapsed))) },
            modifier = Modifier.semantics { contentDescription = description }) {
            Text(if (section.collapsed) "Starts collapsed" else "Starts expanded")
        }
        Box {
            ToolIcon(Icons.Outlined.MoreVert, "Edit ${section.title} section") { menu = true }
            FastDropdownMenu(menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Rename section") }, onClick = { menu = false; rename = true })
                DropdownMenuItem(text = { Text("Move section up") }, enabled = index > 0, onClick = {
                    menu = false
                    save(layout.moveSection(index, index - 1))
                })
                DropdownMenuItem(text = { Text("Move section down") }, enabled = index < layout.sections.lastIndex, onClick = {
                    menu = false
                    save(layout.moveSection(index, index + 1))
                })
                DropdownMenuItem(text = { Text("Remove section") }, enabled = layout.sections.size > 1, onClick = {
                    menu = false
                    save(layout.removeSection(index))
                })
            }
        }
    }
}

@Composable
private fun SectionName(initial: String, cancel: () -> Unit, candidate: (String) -> ExplorerMenuLayout,
    surface: ExplorerSurface, save: (ExplorerMenuLayout) -> Unit) {
    var name by remember(initial) { mutableStateOf(initial) }
    val layout = candidate(name)
    val valid = layout.validFor(surface)
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(name, { if (it.length <= 48) name = it }, Modifier.weight(1f),
            singleLine = true, label = { Text("Section name") }, isError = name.isNotEmpty() && !valid)
        ToolIcon(Icons.Outlined.Check, "Save section", enabled = valid) { save(layout) }
        ToolIcon(Icons.Outlined.Close, "Cancel", onClick = cancel)
    }
}

@Composable
private fun SectionDestination(layout: ExplorerMenuLayout, item: ExplorerAction, adding: Boolean, save: (ExplorerMenuLayout) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        val label = if (adding) "Add ${item.label}" else "Move ${item.label} to section"
        ToolIcon(if (adding) Icons.Outlined.Add else Icons.AutoMirrored.Outlined.DriveFileMove, label) {
            if (layout.sections.size == 1) save(layout.moveTo(item, 0)) else expanded = true
        }
        if (expanded) FastDropdownMenu(true, onDismissRequest = { expanded = false }) {
            layout.sections.forEachIndexed { index, section ->
                DropdownMenuItem(text = { Text(section.title) }, enabled = item !in section.actions, onClick = {
                    expanded = false
                    save(layout.moveTo(item, index))
                })
            }
        }
    }
}
