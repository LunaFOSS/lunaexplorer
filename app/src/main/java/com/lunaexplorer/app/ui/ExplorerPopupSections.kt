package com.lunaexplorer.app.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.lunaexplorer.app.model.ExplorerAction
import com.lunaexplorer.app.model.ExplorerMenus
import com.lunaexplorer.app.model.ExplorerSurface

@Composable
internal fun <T : Any> ExplorerPopupSections(
    menus: ExplorerMenus,
    surface: ExplorerSurface,
    available: Map<ExplorerAction, T>,
    item: @Composable (T) -> Unit,
) {
    val layout = remember(menus, surface) { menus.layout(surface) }
    val sections = layout.sections.mapNotNull { section ->
        val visible = section.actions.mapNotNull(available::get)
        if (visible.isEmpty()) null else section to visible
    }
    val defaults = !menus.isCustomized(surface)
    val compact = surface in menus.layouts || (defaults && sections.sumOf { it.second.size } <= 5)
    sections.forEachIndexed { index, (section, visible) ->
        key(surface, section.title) {
            val direct = compact || (defaults && visible.size == 1)
            var expanded by remember(section.collapsed) { mutableStateOf(!section.collapsed) }
            if (index > 0 && !compact) HorizontalDivider()
            if (!direct) {
                DropdownMenuItem(
                    text = {
                        Text(section.title, style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary)
                    },
                    trailingIcon = {
                        Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null,
                            tint = MaterialTheme.colorScheme.primary)
                    },
                    modifier = Modifier.semantics {
                        heading()
                        stateDescription = if (expanded) "Expanded" else "Collapsed"
                    },
                    onClick = { expanded = !expanded },
                )
            }
            if (direct || expanded) for (action in visible) item(action)
        }
    }
}
