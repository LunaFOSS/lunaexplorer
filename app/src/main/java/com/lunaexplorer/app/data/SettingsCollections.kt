package com.lunaexplorer.app.data

import com.lunaexplorer.app.model.*
import com.lunaexplorer.app.storage.MediaCategory
import com.lunaexplorer.app.storage.NetworkDocumentRoot
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.VaultPasswordTransfer
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.SavedRemoteVaultCredentials
import com.lunaexplorer.app.storage.vaultPasswordId
import com.lunaexplorer.app.storage.ViewerAdvertising
import com.lunaexplorer.app.storage.b2.B2Account
import com.lunaexplorer.app.storage.smb.SmbAccount
import com.lunaexplorer.core.ProcedureDepth
import com.lunaexplorer.core.ProcedureEntryKind
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.requiresCurrentFolder
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

internal fun interface PathCheck {
    fun exists(path: String): Boolean
}

// Missing paths flag preview rows without blocking import; compare paths exactly as typed.
internal var transferPathCheck: PathCheck = PathCheck { true }

private val codec = TransferCodec.json

private val vaultSettingsKey = Regex("[a-z0-9-]+:[a-f0-9]{64}")

private fun readThumbnailOverrides(json: JsonElement): Map<String, Int>? {
    val values = json as? JsonObject ?: return null
    return values.mapValues { (key, value) ->
        if (!vaultSettingsKey.matches(key)) return null
        (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 } ?: return null
    }
}

internal fun vaultThumbnailOverrides() = TransferUnit(
    id = "vaults.thumbnailOverrides", page = "Vaults", label = "Per-vault thumbnail limits", claims = setOf("vaultThumbnailOverrides"),
    read = { source -> source.preferences.vaultThumbnailOverrides.takeIf { it.isNotEmpty() }?.let { limits ->
        JsonObject(limits.mapValues { JsonPrimitive(it.value) })
    } },
    items = { json, _ -> readThumbnailOverrides(json).orEmpty().map { (id, limit) ->
        TransferItem(id, vaultSettingsLabel(id), if (limit == 0) "Off" else "$limit MB", probe = "")
    } },
    write = { value, source ->
        val limits = readThumbnailOverrides(value.json)
        if (limits == null) TransferWrite.Refused("Invalid vault thumbnail limits")
        else TransferWrite.Applied(source.copy(preferences = source.preferences.copy(
            vaultThumbnailOverrides = source.preferences.vaultThumbnailOverrides + limits.filterKeys(value::keeps))))
    },
)

private fun readWriteOverrides(json: JsonElement): Map<String, Boolean>? {
    val values = json as? JsonObject ?: return null
    return values.mapValues { (key, value) ->
        if (lockboxWriteKind(key) == null) return null
        (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: return null
    }
}

internal fun lockboxWriteOverrides() = TransferUnit(
    id = "vaults.lockboxWriteOverrides", page = "Vaults", label = "Per-vault write defaults",
    claims = setOf("lockboxWriteOverrides"), suggestOnImport = false,
    read = { source -> source.preferences.lockboxWriteOverrides.filterKeys { lockboxWriteKind(it) != null }
        .takeIf { it.isNotEmpty() }?.let { overrides -> JsonObject(overrides.mapValues { JsonPrimitive(it.value) }) } },
    items = { json, _ -> readWriteOverrides(json).orEmpty().map { (id, writable) ->
        TransferItem(id, vaultSettingsLabel(id), if (writable) "Allow writes" else "Read-only", probe = "")
    } },
    write = { value, source ->
        val overrides = readWriteOverrides(value.json)
        if (overrides == null) TransferWrite.Refused("Invalid LunaLockbox write defaults")
        else TransferWrite.Applied(source.copy(preferences = source.preferences.copy(
            lockboxWriteOverrides = source.preferences.lockboxWriteOverrides + overrides.filterKeys(value::keeps))))
    },
)

internal const val VAULT_PASSWORDS = "vaults.passwords"
internal const val REMEMBERED_VAULTS = "vaults.remembered"
internal const val REMOTE_VAULT_CREDENTIALS = "vaults.remoteCredentials"

internal fun rememberedVaults() = TransferUnit(
    id = REMEMBERED_VAULTS, page = "Vaults", label = "Remembered vault locations", sensitive = true,
    claims = setOf("rememberedVaults"), mayHold = { it.hasRememberedVaults },
    read = { source -> source.rememberedVaults.takeIf { it.isNotEmpty() }?.let {
        codec.encodeToJsonElement(ListSerializer(RememberedVault.serializer()), it)
    } },
    items = { json, _ -> readRememberedVaults(json).orEmpty().map { record ->
        TransferItem(record.id, record.title, probe = "")
    } },
    write = { value, source ->
        val incoming = readRememberedVaults(value.json)
        if (incoming == null) TransferWrite.Refused("Invalid remembered vaults")
        else TransferWrite.Applied(source.copy(rememberedVaults = (source.rememberedVaults + incoming.filter { value.keeps(it.id) })
            .associateBy { it.id }.values.toList()))
    },
)

private fun readRememberedVaults(json: JsonElement): List<RememberedVault>? {
    val records = try { codec.decodeFromJsonElement(ListSerializer(RememberedVault.serializer()), json) }
        catch (_: IllegalArgumentException) { return null }
    return records.takeIf { it.all(RememberedVault::valid) && it.distinctBy(RememberedVault::id).size == it.size }
}

internal fun remoteVaultCredentials() = TransferUnit(
    id = REMOTE_VAULT_CREDENTIALS, page = "Vaults", label = "Saved remote vault credentials", sensitive = true,
    mayHold = { it.hasRemoteVaultCredentials }, suggestOnImport = false,
    read = { source -> source.remoteVaultCredentials.takeIf { it.isNotEmpty() }?.let {
        codec.encodeToJsonElement(ListSerializer(SavedRemoteVaultCredentials.serializer()), it)
    } },
    items = { json, _ -> readRemoteVaultCredentials(json).orEmpty().map { record ->
        TransferItem(record.id, record.title, probe = "")
    } },
    write = { value, source ->
        val incoming = readRemoteVaultCredentials(value.json)
        if (incoming == null) TransferWrite.Refused("Invalid saved remote vault credentials")
        else TransferWrite.Applied(source.copy(remoteVaultCredentials =
            (source.remoteVaultCredentials + incoming.filter { value.keeps(it.id) }).associateBy { it.id }.values.toList()))
    },
)

private fun readRemoteVaultCredentials(json: JsonElement): List<SavedRemoteVaultCredentials>? {
    val records = try { codec.decodeFromJsonElement(ListSerializer(SavedRemoteVaultCredentials.serializer()), json) }
        catch (_: IllegalArgumentException) { return null }
    return records.takeIf { it.all(SavedRemoteVaultCredentials::valid) && it.distinctBy { record -> record.id }.size == it.size }
}

private val VaultPasswordTransfer.itemKey: String get() = "$format:$folderId"

internal fun vaultPasswords() = TransferUnit(
    id = VAULT_PASSWORDS, page = "Vaults", label = "Saved vault passwords", sensitive = true,
    claims = setOf("fileVaultPasswords"), mayHold = { it.hasVaultPasswords },
    read = { source -> source.vaultPasswords.takeIf { it.isNotEmpty() }?.let {
        codec.encodeToJsonElement(ListSerializer(VaultPasswordTransfer.serializer()), it)
    } },
    items = { json, source ->
        val labels = buildMap {
            for (bookmark in source.bookmarks + source.homeBookmarks) {
                val destination = bookmark.destination as? Destination.Vault ?: continue
                vaultPasswordId(destination.backingPath, destination.containerFile)?.let { put(it, bookmark.title) }
                if (!destination.containerFile) {
                    vaultPasswordId(destination.backingPath, VaultKind.LOCKBOX_LOCAL)?.let { put(it, bookmark.title) }
                }
            }
        }
        readVaultPasswords(json).orEmpty().map { record ->
            val identity = "${record.format} · ${record.folderId.take(12)}"
            val label = labels[record.folderId]
            TransferItem(record.itemKey, label ?: identity, if (label == null) "" else identity, probe = "")
        }
    },
    write = { value, source ->
        val incoming = readVaultPasswords(value.json)
        if (incoming == null) TransferWrite.Refused("Invalid saved vault credentials")
        else {
            val merged = (source.vaultPasswords + incoming.filter { value.keeps(it.itemKey) })
                .associateBy { it.itemKey }.values.toList()
            TransferWrite.Applied(source.copy(vaultPasswords = merged))
        }
    },
)

private fun readVaultPasswords(json: JsonElement): List<VaultPasswordTransfer>? {
    val rows = json as? JsonArray ?: return null
    val keys = mutableSetOf<String>()
    return rows.map { row ->
        fun field(name: String) = row.primitiveField(name)?.takeIf { it.isString }?.content
        val record = VaultPasswordTransfer(field("format") ?: return null, field("folderId") ?: return null,
            field("configDigest") ?: return null, field("password") ?: return null)
        if (!record.valid() || !keys.add(record.itemKey)) return null
        record
    }
}

internal fun storedProcedures() = TransferUnit(
    id = "procedures.saved", page = "Stored procedures", label = "Stored procedures",
    claims = setOf("procedures"),
    read = { source ->
        source.procedures.takeIf { it.isNotEmpty() }?.let { procedures ->
            val encoded = codec.encodeToJsonElement(ListSerializer(StoredProcedure.serializer()), procedures)
            val steps = procedures.flatMap { it.steps }
            // Older readers would silently drop new actions and filters from a plain procedure array.
            when {
                steps.any { it.verify != null } -> JsonObject(mapOf("transferVerification" to encoded))
                steps.any { it.folderDepth != ProcedureDepth.ALL_LEVELS || it.sources.any { source -> source.subfoldersOnly } } ->
                    JsonObject(mapOf("scopedProcedures" to encoded))
                procedures.any { it.showInFolderMenu } || steps.requiresCurrentFolder ||
                    steps.any { it.deleteEmptyFolders || it.sources.any { source ->
                        source.filters.rules.isNotEmpty() || source.kind !in setOf(ProcedureEntryKind.FILES,
                            ProcedureEntryKind.FOLDERS, ProcedureEntryKind.ALL)
                    } } -> JsonObject(mapOf("folderProcedures" to encoded))
                steps.any { it.copyChanges != null } -> JsonObject(mapOf("copyChanges" to encoded))
                steps.any { it.tagAction != null || it.sources.any { source -> source.tag != null } } -> JsonObject(mapOf("tagAware" to encoded))
                else -> encoded
            }
        }
    },
    items = { json, _ ->
        decode(procedureRows(json), StoredProcedure.serializer()).map { procedure ->
            TransferItem(procedure.id, procedure.name,
                detail = if (procedure.schedule?.enabled == true) "Schedule disabled on import" else "",
                probe = "")
        }
    },
    write = { value, source ->
        try {
            val incoming = codec.decodeFromJsonElement(ListSerializer(StoredProcedure.serializer()), procedureRows(value.json))
                .filter { value.keeps(it.id) }
                .onEach { it.validate() }
                .map { it.copy(schedule = it.schedule?.copy(enabled = false)) }
            require(incoming.map { it.id }.distinct().size == incoming.size) { "Duplicate procedure IDs" }
            val merged = source.procedures.mergeImported(incoming) { it.id }
            TransferWrite.Applied(source.copy(procedures = merged))
        } catch (error: IllegalArgumentException) {
            TransferWrite.Refused(error.message ?: "Invalid stored procedures")
        } catch (error: StorageException) {
            TransferWrite.Refused(error.message ?: "Invalid stored procedures")
        }
    },
)

private fun procedureRows(json: JsonElement): JsonElement {
    if (json !is JsonObject) return json
    return json["transferVerification"] ?: json["scopedProcedures"] ?: json["folderProcedures"] ?:
        json["copyChanges"] ?: json["tagAware"] ?: json
}

private val Bookmark.isVaultRoot get() = destination is Destination.Vault || destination is Destination.RemoteVault

internal fun bookmarks(id: String, label: String, list: BookmarkList, vaultRoots: Boolean = false): TransferUnit {
    fun saved(source: TransferSource) = if (list == BookmarkList.SIDEBAR) source.bookmarks else source.homeBookmarks
    fun encoded(bookmarks: List<Bookmark>): JsonArray? = bookmarks.takeIf { it.isNotEmpty() }?.let { rows ->
        JsonArray(rows.map { codec.encodeToJsonElement(Bookmark.serializer(), it) })
    }
    fun forImport(json: JsonElement) = decode(json, Bookmark.serializer()).filter { bookmark ->
        val destination = bookmark.destination
        !bookmark.inFileVault && (!vaultRoots || bookmark.isVaultRoot) &&
            (destination !is Destination.RemoteVault || destination.kind.remote)
    }
    return TransferUnit(
        id = id, page = if (vaultRoots) "Vaults" else "Bookmarks", label = label,
        claims = setOf(if (list == BookmarkList.SIDEBAR) "bookmarks" else "homeBookmarks"),
        exportWarning = if (vaultRoots) "Vault bookmark names and locations are written in cleartext." else "",
        read = { source -> encoded(saved(source).filter { !it.inFileVault && it.isVaultRoot == vaultRoots }) },
        // An older export can carry vault roots in the ordinary bookmark units.
        readForImport = { source -> encoded(saved(source).filter { !it.inFileVault && (!vaultRoots || it.isVaultRoot) }) },
        items = { json, _ ->
            forImport(json).map { bookmark ->
                val path = when (val destination = bookmark.destination) {
                    is Destination.Place -> destination.path
                    is Destination.Vault -> destination.backingPath
                    else -> null
                }
                TransferItem(
                    key = bookmark.id,
                    label = bookmark.title,
                    detail = when (val destination = bookmark.destination) {
                        is Destination.Place, is Destination.Vault -> path.orEmpty()
                        is Destination.Tool -> destination.screen.title
                        is Destination.RemoteVault -> "Remote vault"
                        is Destination.Procedure -> "Stored procedure"
                    },
                    missing = path != null && !transferPathCheck.exists(path),
                )
            }
        },
        write = { value, source ->
            val merged = saved(source).mergeImported(forImport(value.json).filter { value.keeps(it.id) }) { it.id }
            TransferWrite.Applied(
                if (list == BookmarkList.SIDEBAR) source.copy(bookmarks = merged)
                else source.copy(homeBookmarks = merged),
            )
        },
    )
}

internal fun folderViews() = TransferUnit(
    id = "files.folderViews", page = "Files and folders", label = "Per-folder display settings",
    claims = setOf("folderViews"),
    read = { source ->
        source.folderViews.takeIf { it.isNotEmpty() }?.let { views ->
        JsonArray(views.map { (key, own) ->
            JsonObject(mapOf(
                "folder" to JsonPrimitive(key),
                "view" to JsonPrimitive(own.view.name),
                "sort" to JsonPrimitive(own.sort.name),
                "descending" to JsonPrimitive(own.descending),
            ))
        }) }
    },
    items = { json, _ ->
        readViews(json).map { (key, _) ->
            TransferItem(key, key.trimEnd('/').substringAfterLast('/').ifEmpty { key }, key,
                missing = !transferPathCheck.exists(key))
        }
    },
    write = { value, source ->
        val incoming = readViews(value.json).filter { value.keeps(it.first) }.toMap()
        // Rewritten keys are removed before being re-added so they move to the end; the cap then
        // evicts the least recently set, as setViewOptions does.
        val merged = ((source.folderViews - incoming.keys) + incoming).entries
            .toList().takeLast(FOLDER_VIEW_LIMIT).associate { it.key to it.value }
        TransferWrite.Applied(source.copy(folderViews = merged))
    },
)

private fun readViews(json: JsonElement): List<Pair<String, FolderView>> =
    (json as? JsonArray).orEmpty().mapNotNull { row ->
        val folder = row.primitiveField("folder")?.contentOrNull ?: return@mapNotNull null
        val view = ViewMode.entries.firstOrNull { it.name == row.primitiveField("view")?.contentOrNull }
            ?: return@mapNotNull null
        val sort = SortOrder.entries.firstOrNull { it.name == row.primitiveField("sort")?.contentOrNull }
            ?: return@mapNotNull null
        val descending = row.primitiveField("descending")?.booleanOrNull ?: false
        folder to FolderView(view, sort, descending)
    }

internal fun categoryExtras() = TransferUnit(
    id = "categories.extras", page = "Media categories", label = "Additional extensions",
    claims = setOf("categoryExtras"),
    read = { source ->
        source.preferences.categoryExtras.takeIf { it.isNotEmpty() }?.let { extras ->
            JsonObject(extras.mapValues { (_, extensions) ->
                JsonArray(extensions.sorted().map { JsonPrimitive(it) })
            })
        }
    },
    items = { json, _ ->
        (json as? JsonObject).orEmpty().map { (category, extensions) ->
            val names = (extensions as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            val label = MediaCategory.entries.firstOrNull { it.name == category }?.label ?: category
            TransferItem(category, label, names.joinToString(", ") { ".$it" })
        }
    },
    write = { value, source ->
        val incoming = (value.json as? JsonObject).orEmpty()
            .filterKeys { value.keeps(it) }
            .filterKeys { key -> MediaCategory.entries.any { it.name == key } }
            .mapValues { (_, extensions) ->
                (extensions as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trimStart('.')?.lowercase()?.ifBlank { null } }
                    .toSet()
            }
        TransferWrite.Applied(source.copy(
            preferences = source.preferences.copy(
                categoryExtras = source.preferences.categoryExtras + incoming)))
    },
)

internal fun openWithLuna() = TransferUnit(
    id = "openWith.kinds", page = "Open with Luna", label = "Kinds Luna offers to open",
    claims = setOf("openWithLuna"),
    read = { source -> JsonArray(source.preferences.openWithLuna.sorted().map { JsonPrimitive(it) }) },
    items = { json, _ ->
        (json as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.map { key ->
            TransferItem(key, ViewerAdvertising.kinds.firstOrNull { it.key == key }?.label ?: key)
        }
    },
    write = { value, source ->
        val offered = (value.json as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .filter { it in ViewerAdvertising.allKeys }
        val taken = offered.filter { value.keeps(it) }.toSet()
        // Kinds the file does not list were off at its source, so they end up off here. Kinds it
        // lists but the user unticked keep their current state.
        val untouched = offered.toSet() - taken
        val kept = source.preferences.openWithLuna.filter { it in untouched }
        TransferWrite.Applied(source.copy(
            preferences = source.preferences.copy(openWithLuna = taken + kept)))
    },
)

internal fun servedFolders() = TransferUnit(
    id = "documents.folders", page = "Document provider", label = "Folders served to other apps",
    claims = setOf("servedFolders"),
    read = { source ->
        source.preferences.servedFolders.takeIf { it.isNotEmpty() }?.let { folders ->
            codec.encodeToJsonElement(ListSerializer(ServedFolder.serializer()), folders)
        }
    },
    items = { json, _ ->
        readServed(json).map {
            val path = if (it.remote == null) it.path else ""
            val access = if (it.readOnly) "Read only" else "Read and write"
            TransferItem(it.identity, it.name.ifBlank { it.path.trimEnd('/').substringAfterLast('/') },
                "${it.path} · $access", missing = path.isNotEmpty() && !transferPathCheck.exists(path), probe = path)
        }
    },
    write = { value, source ->
        val incoming = readServed(value.json).filter { value.keeps(it.identity) }
        val existing = source.preferences.servedFolders
        val merged = existing.mergeImported(incoming) { it.identity }
        TransferWrite.Applied(source.copy(
            preferences = source.preferences.copy(servedFolders = merged)))
    },
)

private val servedEndpoint = Regex("[a-f0-9]{64}")

private fun readServed(json: JsonElement): List<ServedFolder> =
    decode(json, ServedFolder.serializer()).mapNotNull { folder ->
        if (folder.path.isBlank()) return@mapNotNull null
        val remote = folder.remote ?: return@mapNotNull folder.takeIf { it.networkIdentity == null }
        if (remote.provider !in NetworkDocumentRoot.providers || remote.key.isBlank() ||
            !servedEndpoint.matches(folder.networkIdentity.orEmpty())) return@mapNotNull null
        if (!NetworkDocumentRoot.supportsWrites(remote.provider)) folder.copy(readOnly = true) else folder
    }.distinctBy { it.identity }

internal fun smbAccounts() = TransferUnit(
    id = "network.smb", page = "Network", label = "SMB servers",
    claims = setOf("smbAccounts"),
    read = { source ->
        source.smbAccounts.takeIf { it.isNotEmpty() }
            ?.let { saved -> JsonArray(saved.map { codec.encodeToJsonElement(SmbAccount.serializer(), it) }) }
    },
    items = { json, _ ->
        decode(json, SmbAccount.serializer()).map {
            TransferItem(it.id, it.name.ifBlank { it.host }, it.address)
        }
    },
    write = { value, source ->
        val chosen = decode(value.json, SmbAccount.serializer()).filter { value.keeps(it.id) }
        val incoming = chosen.mapNotNull(::sane)
        val merged = source.smbAccounts.mergeImported(incoming) { it.id }
        if (incoming.isEmpty() && chosen.isNotEmpty()) {
            TransferWrite.Refused("A server needs a host, a port from 1 to 65535 and a timeout from 1 to 600")
        } else {
            TransferWrite.Applied(source.copy(smbAccounts = merged))
        }
    },
)

/** SmbAccount does not validate itself; these are the account editor's limits. */
private fun sane(account: SmbAccount): SmbAccount? = account.takeIf {
    it.host.isNotBlank() && it.port in 1..65535 && it.options.timeoutSeconds in 1..600
}

internal fun smbPasswords() = TransferUnit(
    id = "network.smbPasswords", page = "Network", label = "Stored passwords", sensitive = true,
    mayHold = { it.smbAccounts.isNotEmpty() },
    read = { source ->
        source.passwords.takeIf { it.isNotEmpty() }
            ?.let { held -> JsonObject(held.mapValues { (_, password) -> JsonPrimitive(password) }) }
    },
    items = { json, source ->
        (json as? JsonObject).orEmpty().map { (accountId, _) ->
            val account = source.smbAccounts.firstOrNull { it.id == accountId }
            TransferItem(accountId, account?.name?.ifBlank { account.host } ?: "Unknown server",
                account?.address.orEmpty(), missing = account == null)
        }
    },
    write = { value, source ->
        readSecrets(value)?.let { incoming ->
            TransferWrite.Applied(source.copy(passwords = source.passwords + incoming))
        } ?: TransferWrite.Refused("Expected stored credentials as text")
    },
)

internal fun b2Accounts() = TransferUnit(
    id = "network.b2", page = "Network", label = "B2 accounts",
    claims = setOf("b2Accounts"),
    read = { source ->
        source.b2Accounts.takeIf { it.isNotEmpty() }
            ?.let { saved -> JsonArray(saved.map { codec.encodeToJsonElement(B2Account.serializer(), it) }) }
    },
    items = { json, _ ->
        decode(json, B2Account.serializer()).map { TransferItem(it.id, it.name.ifBlank { it.keyId }, it.address) }
    },
    write = { value, source ->
        val chosen = decode(value.json, B2Account.serializer()).filter { value.keeps(it.id) }
        val incoming = chosen.mapNotNull(::sane)
        val merged = source.b2Accounts.mergeImported(incoming) { it.id }
        if (incoming.isEmpty() && chosen.isNotEmpty()) {
            TransferWrite.Refused("An account needs a key ID, a timeout from 1 to 600 and a part size from 5 to 5000")
        } else {
            TransferWrite.Applied(source.copy(b2Accounts = merged))
        }
    },
)

/** B2Account does not validate itself; these are the account editor's limits. */
private fun sane(account: B2Account): B2Account? = account.takeIf {
    it.keyId.isNotBlank() && it.options.timeoutSeconds in 1..600 && it.options.partMegabytes in 5..5000
}

internal fun b2Keys() = TransferUnit(
    id = "network.b2Keys", page = "Network", label = "Stored B2 keys", sensitive = true,
    mayHold = { it.b2Accounts.isNotEmpty() },
    read = { source ->
        source.b2Keys.takeIf { it.isNotEmpty() }
            ?.let { held -> JsonObject(held.mapValues { (_, key) -> JsonPrimitive(key) }) }
    },
    items = { json, source ->
        (json as? JsonObject).orEmpty().map { (accountId, _) ->
            val account = source.b2Accounts.firstOrNull { it.id == accountId }
            TransferItem(accountId, account?.name?.ifBlank { account.keyId } ?: "Unknown account",
                account?.address.orEmpty(), missing = account == null)
        }
    },
    write = { value, source ->
        readSecrets(value)?.let { incoming ->
            TransferWrite.Applied(source.copy(b2Keys = source.b2Keys + incoming))
        } ?: TransferWrite.Refused("Expected stored credentials as text")
    },
)

private fun readSecrets(value: TransferValue): Map<String, String>? {
    val objectValue = value.json as? JsonObject ?: return null
    return objectValue.filterKeys(value::keeps).mapValues { (_, secret) ->
        (secret as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    }
}

internal fun openDefaults() = TransferUnit(
    id = "defaults.apps", page = "Default apps", label = "What opens each kind of file",
    read = { source ->
        source.openDefaults.takeIf { it.isNotEmpty() }?.let { defaults ->
        JsonArray(defaults.map {
            JsonObject(mapOf(
                "key" to JsonPrimitive(it.key), "target" to JsonPrimitive(it.target),
                "mime" to JsonPrimitive(it.mime), "label" to JsonPrimitive(it.label),
            ))
        }) }
    },
    items = { json, _ ->
        readDefaults(json).map {
            TransferItem(it.key, it.key.substringAfter(':'), it.label.ifBlank { it.target },
                missing = !transferPathCheck.exists(APP_TARGET + it.target),
                probe = APP_TARGET + it.target)
        }
    },
    write = { value, source ->
        val incoming = readDefaults(value.json).filter { value.keeps(it.key) }
        val merged = source.openDefaults.mergeImported(incoming) { it.key }
        TransferWrite.Applied(source.copy(openDefaults = merged))
    },
)

/** Prefix for asking the path check about an installed app, by component, instead of a folder. */
internal const val APP_TARGET = "app:"

private fun readDefaults(json: JsonElement): List<OpenDefault> =
    (json as? JsonArray).orEmpty().mapNotNull { row ->
        val key = row.primitiveField("key")?.contentOrNull?.ifBlank { null } ?: return@mapNotNull null
        val target = row.primitiveField("target")?.contentOrNull?.ifBlank { null } ?: return@mapNotNull null
        OpenDefault(key, target, row.primitiveField("mime")?.contentOrNull.orEmpty(),
            row.primitiveField("label")?.contentOrNull.orEmpty())
    }

internal fun <T : Any> List<T>.mergeImported(incoming: List<T>, key: (T) -> String): List<T> {
    val replacements = HashMap<String, T>()
    for (item in incoming) replacements.putIfAbsent(key(item), item)
    val existingKeys = mapTo(HashSet(), key)
    return map { replacements[key(it)] ?: it } + incoming.filterNot { key(it) in existingKeys }
}

private fun <T> decode(json: JsonElement, serializer: KSerializer<T>): List<T> =
    (json as? JsonArray).orEmpty().mapNotNull { runCatching { codec.decodeFromJsonElement(serializer, it) }.getOrNull() }

private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
private fun JsonObject?.orEmpty(): Map<String, JsonElement> = this ?: emptyMap()
