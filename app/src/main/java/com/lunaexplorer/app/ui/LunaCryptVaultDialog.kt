package com.lunaexplorer.app.ui

import android.os.Process
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.ArrowDropUp
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.SavedFileVaultPassword
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.VaultLoginStatus
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptArgon2id
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptCipher
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptCreation
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptCreationOutcome
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.validateName
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val Entry.isLunaCryptFile: Boolean get() =
    !directory && !link && Capability.READ in capabilities && name.endsWith(".luna", ignoreCase = true)

internal val LunaCryptCipher.title get() = when (this) {
    LunaCryptCipher.XCHACHA20_POLY1305 -> "XChaCha20-Poly1305"
    LunaCryptCipher.AES_256_GCM_SIV -> "AES-256-GCM-SIV"
    LunaCryptCipher.CASCADE -> "Cascade"
}

private enum class LunaCryptSizeUnit(val title: String, val bytes: Long) {
    BYTE("B", 1),
    KB("kB", 1_000),
    KIB("KiB", 1L shl 10),
    MB("MB", 1_000_000),
    MIB("MiB", 1L shl 20),
    GB("GB", 1_000_000_000),
    GIB("GiB", 1L shl 30),
}

private val catalogUnits = LunaCryptSizeUnit.entries.filter { it.bytes <= LunaCryptCreation.catalogCapacityRange.last }
private val argonMemoryUnits = listOf(LunaCryptSizeUnit.KIB, LunaCryptSizeUnit.MIB, LunaCryptSizeUnit.GIB)
private val defaultArgon2id = LunaCryptArgon2id()

@Composable
internal fun LunaCryptVaultDialog(entry: Entry, viewModel: BrowserViewModel, creating: Boolean,
    rememberedTitle: String? = null, dismiss: () -> Unit) {
    ProtectDialogOverview(true)
    var name by remember(entry.ref, creating) { mutableStateOf("Vault.luna") }
    var size by remember(entry.ref, creating) { mutableStateOf("1") }
    var unit by remember(entry.ref, creating) { mutableStateOf(LunaCryptSizeUnit.GB) }
    var cipher by remember(entry.ref, creating) { mutableStateOf(LunaCryptCipher.XCHACHA20_POLY1305) }
    var advanced by remember(entry.ref, creating) { mutableStateOf(false) }
    var chunkSize by remember(entry.ref, creating) { mutableIntStateOf(LunaCryptCreation.DEFAULT_CHUNK_SIZE) }
    var catalogSize by remember(entry.ref, creating) { mutableStateOf("") }
    var catalogUnit by remember(entry.ref, creating) { mutableStateOf(LunaCryptSizeUnit.MIB) }
    var fill by remember(entry.ref, creating) { mutableStateOf(false) }
    var argonMemory by remember(entry.ref, creating) { mutableStateOf((defaultArgon2id.memoryKiB / 1024).toString()) }
    var argonMemoryUnit by remember(entry.ref, creating) { mutableStateOf(LunaCryptSizeUnit.MIB) }
    var argonPasses by remember(entry.ref, creating) { mutableStateOf(defaultArgon2id.passes.toString()) }
    var argonLanes by remember(entry.ref, creating) { mutableStateOf(defaultArgon2id.lanes.toString()) }
    var password by remember(entry.ref, creating) { mutableStateOf("") }
    var confirmation by remember(entry.ref, creating) { mutableStateOf("") }
    var readOnly by remember(entry.ref, creating) { mutableStateOf(false) }
    var status by remember(entry.ref, creating) { mutableStateOf(VaultLoginStatus(rememberedTitle != null, title = rememberedTitle)) }
    var rememberVault by remember(entry.ref, creating) { mutableStateOf(rememberedTitle != null) }
    var savePassword by remember(entry.ref, creating) { mutableStateOf(false) }
    var manualEntry by remember(entry.ref, creating) { mutableStateOf(false) }
    var checkingLogin by remember(entry.ref, creating, rememberedTitle) { mutableStateOf(!creating) }
    var vaultTitle by remember(entry.ref, creating) { mutableStateOf("") }
    var confirmLarge by remember(entry.ref, creating) { mutableStateOf(false) }
    var working by remember(entry.ref, creating) { mutableStateOf(false) }
    var authenticating by remember(entry.ref, creating) { mutableStateOf(false) }
    var failure by remember(entry.ref, creating) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val authenticate = LocalAuthenticateFileVault.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val close by rememberUpdatedState(dismiss)

    suspend fun vaultId(): String = RememberedVault.localId(VaultKind.LUNACRYPT, viewModel.lunaCryptVaultBacking(entry.ref).path)

    LaunchedEffect(entry.ref, creating, rememberedTitle) {
        if (creating) return@LaunchedEffect
        try {
            val backing = viewModel.lunaCryptVaultBacking(entry.ref)
            if (rememberedTitle == null && viewModel.enterOpenLunaCryptVault(backing)) {
                close()
                return@LaunchedEffect
            }
            status = withContext(Dispatchers.IO) {
                val hasPassword = viewModel.fileVaultPasswords.hasSaved(backing, containerFile = true)
                if (rememberedTitle != null) VaultLoginStatus(true, hasPassword, rememberedTitle)
                else viewModel.rememberedVaults.loginStatus(RememberedVault.localId(VaultKind.LUNACRYPT, backing.path), hasPassword)
            }
            rememberVault = status.remembered
        } catch (error: Exception) {
            ensureActive()
            failure = error.message ?: "Could not read vault details"
        }
        checkingLogin = false
    }
    if (checkingLogin) return

    suspend fun authenticateForVault(): Boolean {
        check(viewModel.vault.canLock()) { "Set a screen lock on this device first" }
        authenticating = true
        return try { if (authenticate()) lifecycle.withResumed { true } else false }
        finally { authenticating = false }
    }

    val sizeBytes = lunaCryptBytes(size, unit)?.takeIf { it <= LunaCryptCreation.maximumCapacity(chunkSize) }
    val catalogBytes = lunaCryptBytes(catalogSize, catalogUnit)?.takeIf { it in LunaCryptCreation.catalogCapacityRange }
    val catalogError = catalogSize.isNotEmpty() && catalogBytes == null
    val is64Bit = remember { Process.is64Bit() }
    val memoryKiBRange = LunaCryptArgon2id.memoryKiBRange(is64Bit)
    val passesRange = LunaCryptArgon2id.passesRange(is64Bit)
    val memoryKiB = lunaCryptMemoryKiB(argonMemory, argonMemoryUnit, memoryKiBRange)
    val passes = argonPasses.toIntOrNull()?.takeIf { it in passesRange }
    val lanes = argonLanes.toIntOrNull()?.takeIf { it in LunaCryptArgon2id.lanesRange }
    val argon2id = if (memoryKiB != null && passes != null && lanes != null) LunaCryptArgon2id(memoryKiB, passes, lanes) else null
    val nameError = remember(name) { lunaCryptNameError(name) }
    val passwordError = "Passwords do not match".takeIf { confirmation.isNotEmpty() && password != confirmation }
    val offerSaved = status.hasCredential && rememberVault && !creating
    val useSaved = offerSaved && !manualEntry
    val ready = !working && (useSaved || password.isNotEmpty() && (!creating ||
        nameError == null && sizeBytes != null && !catalogError && argon2id != null && password == confirmation))
    val warningShown = confirmLarge

    fun submit() {
        if (working || !ready || warningShown != confirmLarge) return
        val typed = if (useSaved) null else password.encodeToByteArray()
        val keepPassword = rememberVault && savePassword && !useSaved
        val keepLocation = rememberVault && !status.remembered
        val forgetLocation = !rememberVault && status.remembered
        val title = status.title ?: vaultTitle
        if (!creating || warningShown) {
            password = ""
            confirmation = ""
        }
        failure = null
        working = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var credential: SavedFileVaultPassword? = null
            try {
                if (useSaved) {
                    if (!authenticateForVault()) return@launch
                    val id = vaultId()
                    withContext(Dispatchers.IO) { credential = viewModel.rememberedVaults.readLocalPassword(id) }
                }
                val pass = credential?.password ?: requireNotNull(typed)
                suspend fun rememberOpened(file: File, mount: String) {
                    if (keepPassword || keepLocation) {
                        if (!viewModel.vault.canLock()) {
                            viewModel.showMessage("Set a screen lock on this device first")
                            return
                        }
                        val cancelled = if (keepPassword) "Vault opened. Credentials were not saved."
                            else "Vault opened. Location was not saved."
                        viewModel.rememberAfterUnlock(::authenticateForVault, cancelled) {
                            if (keepPassword) viewModel.saveLunaCryptPassword(file, title, mount, pass)
                            else viewModel.rememberLunaCryptVault(file, title)
                        }
                    }
                    if (forgetLocation) viewModel.rememberAfterUnlock(::authenticateForVault,
                        cancelledMessage = "Vault opened. Location was not removed.") {
                        viewModel.forgetRememberedVault(RememberedVault.localId(VaultKind.LUNACRYPT, file.path))
                    }
                }
                if (creating) {
                    val creation = LunaCryptCreation(requireNotNull(sizeBytes), cipher, chunkSize, catalogBytes, fill,
                        argon2id = requireNotNull(argon2id))
                    val outcome = viewModel.createLunaCryptVault(entry.ref, name, pass.copyOf(), creation,
                        confirmedLarge = warningShown, afterOpened = ::rememberOpened)
                    if (outcome == LunaCryptCreationOutcome.CONFIRM_SIZE) {
                        confirmLarge = true
                        return@launch
                    }
                } else viewModel.openLunaCryptVault(entry.ref, pass.copyOf(), readOnly, status.title.takeIf { rememberVault },
                    expectedConfigDigest = credential?.configDigest, afterOpened = ::rememberOpened)
                password = ""
                confirmation = ""
                close()
            } catch (error: Exception) {
                ensureActive()
                confirmLarge = false
                if (useSaved) manualEntry = true
                password = ""
                confirmation = ""
                failure = error.message ?: if (creating) "Could not create vault" else "Could not open vault"
            } finally {
                credential?.password?.fill(0)
                typed?.fill(0)
                working = false
            }
        }
    }

    fun forgetPassword() {
        if (working) return
        working = true
        scope.launch {
            try {
                if (!authenticateForVault()) return@launch
                val id = vaultId()
                withContext(Dispatchers.IO) { viewModel.rememberedVaults.forgetCredential(id) }
                status = status.copy(hasCredential = false)
                savePassword = false
                failure = null
            } catch (error: Exception) {
                ensureActive()
                failure = error.message ?: "Could not forget password"
            } finally { working = false }
        }
    }

    fun dismissStep() {
        if (working) return
        if (confirmLarge) confirmLarge = false else close()
    }

    val title = when {
        warningShown -> "Create large vault?"
        creating -> "Create LunaCrypt vault"
        else -> "Open LunaCrypt vault"
    }
    val action = when {
        warningShown -> "Create anyway"
        creating -> "Create"
        useSaved -> "Use saved password"
        else -> "Unlock"
    }
    AlertDialog(
        onDismissRequest = ::dismissStep,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = vaultDialogContent(true) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Outlined.Lock, null, tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleLarge)
                    if (!warningShown) Text(entry.name, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        },
        text = vaultDialogContent(true) {
            if (warningShown) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("The vault’s full size exceeds 25% of the available disk space.")
                    if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                return@vaultDialogContent
            }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.fillMaxWidth().weight(1f, fill = false).fastVerticalScroll(rememberScrollState())
                    .padding(end = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (creating) {
                        OutlinedTextField(name, { name = it; failure = null }, label = { Text("File name") },
                            modifier = Modifier.fillMaxWidth(), enabled = !working, singleLine = true,
                            isError = nameError != null, supportingText = nameError?.let { error -> { Text(error) } })
                        LunaCryptSizeField("Capacity", size, unit, LunaCryptSizeUnit.entries, !working, sizeBytes == null,
                            setValue = { size = it; failure = null }, setUnit = { unit = it; failure = null })
                        if (sizeBytes == null) Text("Enter a valid capacity", color = MaterialTheme.colorScheme.error)
                        Text("Cipher", style = MaterialTheme.typography.labelMedium)
                        VaultChoice(cipher, LunaCryptCipher.entries, LunaCryptCipher::title, !working) {
                            cipher = it; failure = null
                        }
                        TextButton(enabled = !working, onClick = { advanced = !advanced }) {
                            Text("Advanced options")
                            Icon(if (advanced) Icons.Outlined.ArrowDropUp else Icons.Outlined.ArrowDropDown, null, Modifier.size(18.dp))
                        }
                        if (advanced) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Chunk size", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                                VaultChoice(chunkSize, LunaCryptCreation.chunkSizes, ::lunaCryptChunkLabel, !working) {
                                    chunkSize = it; failure = null
                                }
                            }
                            LunaCryptSizeField("Catalog capacity", catalogSize, catalogUnit, catalogUnits, !working, catalogError,
                                placeholder = "Auto", setValue = { catalogSize = it; failure = null },
                                setUnit = { catalogUnit = it; failure = null })
                            SwitchRow("Fill with random data", fill) { if (!working) { fill = it; failure = null } }
                            Text("Argon2id", style = MaterialTheme.typography.labelMedium)
                            LunaCryptSizeField("Memory", argonMemory, argonMemoryUnit, argonMemoryUnits, !working, memoryKiB == null,
                                setValue = { argonMemory = it; failure = null }, setUnit = { argonMemoryUnit = it; failure = null })
                            if (memoryKiB == null) {
                                val range = memoryKiBRange
                                val error = if (argonMemoryUnit == LunaCryptSizeUnit.KIB) "Use ${range.first}–${range.last} KiB"
                                    else "Use ${range.first / 1024}–${range.last / 1024} MiB in whole KiB"
                                Text(error, color = MaterialTheme.colorScheme.error)
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                LunaCryptArgonCountField("Passes", argonPasses, passesRange, passes == null,
                                    !working, Modifier.weight(1f)) { argonPasses = it; failure = null }
                                LunaCryptArgonCountField("Lanes", argonLanes, LunaCryptArgon2id.lanesRange, lanes == null,
                                    !working, Modifier.weight(1f)) { argonLanes = it; failure = null }
                            }
                        }
                        if (catalogError) Text("Enter a valid catalog capacity", color = MaterialTheme.colorScheme.error)
                        if (!advanced && argon2id == null) Text("Check Argon2id settings", color = MaterialTheme.colorScheme.error)
                    }
                    if (!useSaved) OutlinedTextField(password, { password = it; failure = null }, label = { Text("Password") },
                        modifier = Modifier.fillMaxWidth(), enabled = !working, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password,
                            imeAction = if (creating) ImeAction.Next else ImeAction.Done))
                    if (creating) {
                        OutlinedTextField(confirmation, { confirmation = it; failure = null }, label = { Text("Confirm password") },
                            modifier = Modifier.fillMaxWidth(), enabled = !working, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            isError = passwordError != null, supportingText = passwordError?.let { { Text(it) } },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    } else {
                        SwitchRow("Read-only", readOnly) { if (!working) { readOnly = it; failure = null } }
                    }
                    if (offerSaved) OutlinedButton(enabled = !working, onClick = { manualEntry = !manualEntry; failure = null }) {
                        Text(if (useSaved) "Enter password" else "Use saved password")
                    }
                    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                            SwitchRow("Remember vault", rememberVault) {
                                if (!working) { rememberVault = it; if (!it) savePassword = false }
                            }
                            if (rememberVault && !status.remembered) VaultNameField(vaultTitle, !working) { vaultTitle = it }
                            if (rememberVault && !useSaved && viewModel.vault.canLock()) {
                                SwitchRow(if (status.hasCredential) "Replace saved password" else "Save password", savePassword) {
                                    if (!working) savePassword = it
                                }
                            }
                        }
                    }
                    if (status.hasCredential) ForgetCredentialButton(!working, ::forgetPassword)
                }
                if (working && !authenticating) LinearProgressIndicator(Modifier.fillMaxWidth())
                failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { Button(onClick = ::submit, enabled = ready) { Text(action) } },
        dismissButton = { TextButton(onClick = ::dismissStep, enabled = !working) { Text(if (warningShown) "Back" else "Cancel") } },
    )
}

@Composable
internal fun <T> VaultChoice(current: T, options: List<T>, label: (T) -> String, enabled: Boolean, select: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(enabled = enabled, onClick = { expanded = true }) {
            Text(label(current))
            Icon(Icons.Outlined.ArrowDropDown, null, Modifier.size(18.dp))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(text = { Text(label(option)) }, onClick = { expanded = false; select(option) })
            }
        }
    }
}

@Composable
private fun LunaCryptSizeField(label: String, value: String, unit: LunaCryptSizeUnit, units: List<LunaCryptSizeUnit>,
    enabled: Boolean, invalid: Boolean, placeholder: String? = null, setValue: (String) -> Unit,
    setUnit: (LunaCryptSizeUnit) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(value, setValue, label = { Text(label) }, modifier = Modifier.weight(1f),
            enabled = enabled, singleLine = true, isError = invalid,
            placeholder = placeholder?.let { text -> { Text(text) } },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
        VaultChoice(unit, units, LunaCryptSizeUnit::title, enabled, setUnit)
    }
}

@Composable
private fun LunaCryptArgonCountField(label: String, value: String, range: IntRange, invalid: Boolean, enabled: Boolean,
    modifier: Modifier, setValue: (String) -> Unit) {
    OutlinedTextField(value, setValue, label = { Text(label) }, modifier = modifier, enabled = enabled,
        singleLine = true, isError = invalid,
        supportingText = if (invalid) ({ Text("Use ${range.first}–${range.last}") }) else null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}

private fun lunaCryptNameError(name: String): String? {
    try { validateName(name) } catch (error: StorageException) { return error.message ?: "Invalid file name" }
    return null
}

private fun lunaCryptChunkLabel(size: Int): String =
    if (size >= (1 shl 20)) "${size shr 20} MiB" else "${size shr 10} KiB"

private fun lunaCryptAmount(value: String, multiplier: Long): BigDecimal? {
    if (value.length > 40 || value.contains('e', ignoreCase = true)) return null
    return value.replace(',', '.').toBigDecimalOrNull()?.multiply(BigDecimal.valueOf(multiplier))
}

private fun lunaCryptBytes(value: String, unit: LunaCryptSizeUnit): Long? =
    lunaCryptAmount(value, unit.bytes)
        ?.takeIf { it.signum() > 0 && it <= BigDecimal.valueOf(Long.MAX_VALUE) }
        ?.setScale(0, RoundingMode.CEILING)
        ?.toLong()

private fun lunaCryptMemoryKiB(value: String, unit: LunaCryptSizeUnit, range: IntRange): Int? {
    val kib = lunaCryptAmount(value, unit.bytes / 1024) ?: return null
    return try { kib.intValueExact().takeIf { it in range } }
    catch (_: ArithmeticException) { null }
}
