package com.lunaexplorer.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.lockboxWriteKind
import com.lunaexplorer.app.model.vaultSettingsLabel
import com.lunaexplorer.app.model.withLockboxWriteOverride

@Composable
internal fun LockboxWriteSettings(preferences: Preferences, viewModel: BrowserViewModel, onChange: (Preferences) -> Unit) {
    var confirming by remember { mutableStateOf(false) }
    SwitchRow("Allow LunaLockbox writes by default", preferences.lockboxWritesByDefault) { allow ->
        if (allow) confirming = true else onChange(preferences.copy(lockboxWritesByDefault = false))
    }
    if (confirming) LockboxWriteWarning(null, { confirming = false }) {
        confirming = false
        onChange(preferences.copy(lockboxWritesByDefault = true))
    }

    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val mounted = remember(unlocked) {
        unlocked.mapNotNull(viewModel::lockboxWriteKey)
    }
    val targets = remember(mounted, preferences.lockboxWriteOverrides) {
        (mounted + preferences.lockboxWriteOverrides.keys.filter { lockboxWriteKind(it) != null }).distinct()
    }
    SettingsSectionHeading("Per-vault write defaults", divider = false)
    if (targets.isEmpty()) Text("No unlocked vaults or saved overrides",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    for (target in targets) key(target) {
        LockboxWriteChoice(vaultSettingsLabel(target), target, preferences) {
            onChange(preferences.withLockboxWriteOverride(target, it))
        }
    }
}

@Composable
internal fun LockboxWriteDefault(id: String, viewModel: BrowserViewModel) {
    val state by viewModel.state.collectAsState()
    val target = viewModel.lockboxWriteKey(id) ?: return
    key(target) {
        LockboxWriteChoice("Default access on unlock", target, state.preferences, showId = true) {
            if (viewModel.lockboxWriteKey(id) == target) {
                viewModel.setPreferences(viewModel.state.value.preferences.withLockboxWriteOverride(target, it))
            }
        }
    }
}

@Composable
private fun LockboxWriteChoice(title: String, target: String, preferences: Preferences, showId: Boolean = false,
    onChange: (Boolean?) -> Unit) {
    val kind = lockboxWriteKind(target) ?: return
    val current = preferences.lockboxWriteOverrides[target]
    val inherit = if (preferences.lockboxWritesByDefault) "Use global setting (allow writes)" else "Use global setting (read-only)"
    val value = when (current) {
        null -> inherit
        false -> "Read-only"
        true -> "Allow writes"
    }
    var expanded by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    SettingsLink(title, if (showId) "$value · ${vaultSettingsLabel(target)}" else value) { expanded = !expanded }
    if (expanded) {
        fun choose(writable: Boolean?) {
            expanded = false
            onChange(writable)
        }
        ChoiceRow(inherit, current == null) { choose(null) }
        ChoiceRow("Read-only", current == false) { choose(false) }
        ChoiceRow("Allow writes", current == true) {
            if (kind.remote && current != true) confirming = true else choose(true)
        }
        if (confirming) LockboxWriteWarning(kind, { confirming = false }) {
            confirming = false
            choose(true)
        }
    }
}
