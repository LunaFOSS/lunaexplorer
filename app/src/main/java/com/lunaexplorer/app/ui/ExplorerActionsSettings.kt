package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.model.ExplorerAction
import com.lunaexplorer.app.model.ExplorerSurface
import com.lunaexplorer.app.model.Preferences

@Composable
internal fun ExplorerActionsSettings(
    preferences: Preferences,
    surface: ExplorerSurface?,
    onChange: (Preferences) -> Unit,
    onSurface: (ExplorerSurface) -> Unit,
) {
    if (surface == null) {
        Text("Actions appear when they apply to the current folder or selection.", Modifier.padding(vertical = 12.dp),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        for (choice in ExplorerSurface.entries) {
            SettingsLink(choice.label, "", icon = choice.settingsIcon) { onSurface(choice) }
        }
        return
    }

    val menus = preferences.explorerMenus
    if (surface.supportsSections) {
        ExplorerSectionSettings(menus, surface) { onChange(preferences.copy(explorerMenus = it)) }
        return
    }
    val grouped = surface == ExplorerSurface.SELECTION_MORE
    fun update(actions: List<ExplorerAction>) {
        onChange(preferences.copy(explorerMenus = menus.withActions(surface, actions)))
    }
    val shownHeader: (@Composable (List<ExplorerAction>, Int) -> Unit)? = if (grouped) {
        { actions, index -> MoreActionSettingsHeading(actions, index, ::update) }
    } else null
    val availableHeader: (@Composable (List<ExplorerAction>, Int) -> Unit)? = if (grouped) {
        { actions, index -> MoreActionSettingsHeading(actions, index) }
    } else null

    Spacer(Modifier.height(8.dp))
    OutlinedButton(onClick = { onChange(preferences.copy(explorerMenus = menus.reset(surface))) },
        enabled = menus.isCustomized(surface)) { Text("Reset defaults") }

    SettingsOrderList(choices = menus.available(surface), shown = menus.actions(surface), title = { it.labelFor(surface) },
        icon = ExplorerAction::actionIcon, onChange = ::update, shownHeader = shownHeader, availableHeader = availableHeader)
    Spacer(Modifier.height(32.dp))
}

@Composable
private fun MoreActionSettingsHeading(actions: List<ExplorerAction>, index: Int,
    onChange: ((List<ExplorerAction>) -> Unit)? = null) {
    val item = actions[index]
    val group = item.selectionGroup
    if (index > 0 && actions[index - 1].selectionGroup == group) return

    key(item) {
        val sections = if (onChange == null) emptyList() else remember(actions) {
            actions.selectionActionSections(ExplorerAction::selectionGroup)
        }
        val trailing: (@Composable () -> Unit)? = if (onChange != null && sections.size > 1) {
            {
                val sectionIndex = sections.indexOfFirst { it.first == index }
                ExplorerActionSectionMenu(group, canMoveUp = sectionIndex > 0,
                    canMoveDown = sectionIndex < sections.lastIndex) { step ->
                    val order = sections.toMutableList().apply { add(sectionIndex + step, removeAt(sectionIndex)) }
                    onChange(order.flatMap { actions.slice(it) })
                }
            }
        } else null
        SelectionActionSectionHeading(group, index > 0, trailing = trailing)
    }
}

@Composable
private fun ExplorerActionSectionMenu(group: SelectionActionGroup, canMoveUp: Boolean, canMoveDown: Boolean,
    onMove: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        ToolIcon(Icons.Outlined.MoreVert, "Reorder ${group.label} section") { expanded = true }
        FastDropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("Move section up") }, enabled = canMoveUp, onClick = {
                expanded = false
                onMove(-1)
            })
            DropdownMenuItem(text = { Text("Move section down") }, enabled = canMoveDown, onClick = {
                expanded = false
                onMove(1)
            })
        }
    }
}

internal val ExplorerSurface.settingsIcon: ImageVector get() = when (this) {
    ExplorerSurface.LOCATION_MENU -> Icons.Outlined.MoreVert
    ExplorerSurface.SELECTION_MENU -> Icons.Outlined.CheckBox
    ExplorerSurface.SELECTION_BAR -> Icons.Outlined.HorizontalSplit
    ExplorerSurface.VIEWER_MENU -> Icons.Outlined.Visibility
    ExplorerSurface.LOCKBOX_BAR -> Icons.Outlined.PhotoLibrary
    ExplorerSurface.SELECTION_MORE, ExplorerSurface.LOCKBOX_MORE -> Icons.Outlined.MoreHoriz
}
