package com.lunaexplorer.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.PackageInfoCompat
import com.lunaexplorer.app.R
import com.lunaexplorer.app.model.Accent
import com.lunaexplorer.app.model.ThemeMode
import com.lunaexplorer.app.model.Preferences

@Composable
internal fun LunaAbout(onLicenses: () -> Unit) {
    val context = LocalContext.current
    val info = remember(context) { context.packageManager.getPackageInfo(context.packageName, 0) }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${stringResource(R.string.app_name)} ${info.versionName.orEmpty()}",
                    Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                Text("Build ${PackageInfoCompat.getLongVersionCode(info)}", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(4.dp))
                Text("GPL-3.0-only", style = MaterialTheme.typography.bodyMedium)
                val source = "https://github.com/LunaFOSS/lunaexplorer"
                Text(buildAnnotatedString { withLink(LinkAnnotation.Url(source)) { append(source) } },
                    style = MaterialTheme.typography.bodyMedium, color = colors.primary)
            }
        }
        HorizontalDivider(Modifier.padding(top = 16.dp))
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onLicenses),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Outlined.Description, null, tint = colors.primary)
            Text("Open source licenses", Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = colors.onSurfaceVariant)
        }
    }
}

@Composable
internal fun LunaColors(preferences: Preferences, onChange: (Preferences) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        Text("Theme", Modifier.settingsSearchAnchor("Theme"), style = MaterialTheme.typography.titleSmall)
        FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (mode in ThemeMode.entries) {
                FilterChip(selected = mode == preferences.theme,
                    onClick = { onChange(preferences.copy(theme = mode)) },
                    label = { Text(mode.name.lowercase().replaceFirstChar { it.uppercase() }) })
            }
        }
        if (preferences.theme == ThemeMode.CUSTOM) return@Column
        Row(Modifier.fillMaxWidth().settingsSearchAnchor("Accent").padding(top = 8.dp)) {
            Text("Accent", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Text(preferences.accent.label, color = colors.primary, style = MaterialTheme.typography.titleSmall)
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val count = Accent.entries.size
            val capacity = (maxWidth / 48.dp).toInt().coerceAtLeast(1)
            val rows = (count + capacity - 1) / capacity
            FlowRow(Modifier.fillMaxWidth().selectableGroup(), maxItemsInEachRow = (count + rows - 1) / rows,
                horizontalArrangement = Arrangement.SpaceEvenly) {
                for (value in Accent.entries) {
                    val swatch = rememberColorScheme(preferences, accent = value).primary
                    val selected = value == preferences.accent
                    val icon = when {
                        value == Accent.CUSTOM -> Icons.Outlined.Edit
                        selected -> Icons.Outlined.Check
                        value == Accent.SYSTEM -> Icons.Outlined.Palette
                        else -> null
                    }
                    Box(Modifier.size(48.dp).clip(CircleShape)
                        .selectable(selected, role = Role.RadioButton) { onChange(preferences.copy(accent = value)) }
                        .semantics { contentDescription = "${value.label} accent" },
                        contentAlignment = Alignment.Center) {
                        Box(Modifier.size(40.dp)
                            .then(if (selected) Modifier.border(2.dp, swatch, CircleShape) else Modifier)
                            .padding(4.dp).background(swatch, CircleShape), contentAlignment = Alignment.Center) {
                            if (icon != null) {
                                Icon(icon, null, Modifier.size(18.dp),
                                    tint = if (swatch.usesLightInk()) Color.White else Color.Black)
                            }
                        }
                    }
                }
            }
        }
    }
}
