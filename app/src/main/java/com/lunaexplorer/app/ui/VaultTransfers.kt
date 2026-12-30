package com.lunaexplorer.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.lunaexplorer.core.VaultTransfer
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow

internal fun VaultTransfer?.warning(skipped: Boolean): String? = if (skipped) null else when (this) {
    VaultTransfer.INTO -> "Transfer into vault?"
    VaultTransfer.OUT -> "Transfer out of vault?"
    VaultTransfer.BETWEEN -> "Transfer between vaults?"
    null -> null
}

internal fun Set<String>.allowsSave(sources: Set<String>, destination: String?): Boolean =
    containsAll(sources) && (destination == null || destination in this)

/** Stop rendering private UI immediately, even if cleanup of the save takes longer. */
@Composable
internal fun saveVaultsAvailable(
    unlockedVaults: StateFlow<Set<String>>,
    sources: Set<String>,
    destination: String?,
    saving: Job?,
    onClosed: () -> Unit,
): Boolean {
    if (sources.isEmpty() && destination == null) return true
    val unlocked by unlockedVaults.collectAsState()
    if (unlocked.allowsSave(sources, destination)) return true
    LaunchedEffect(Unit) {
        saving?.cancel()
        onClosed()
    }
    return false
}
