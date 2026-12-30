package com.lunaexplorer.app.storage.lockbox

import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.core.Entry

// Sensitive, session-local results. Avoid generated toString methods that
// would include the title, filenames, query results or tag vocabulary.
internal class LockboxCatalog(
    val title: String,
    val kind: VaultKind,
    val formatVersion: Int,
    val cipher: Int,
    val writable: Boolean,
    val fileCount: Int,
    val folderCount: Int,
    val bytes: Long,
    val taggedFileCount: Int,
    val tagCounts: Map<String, Int>,
)

internal class LockboxMatches(
    val files: List<Pair<String, Entry>>,
    val tagCounts: Map<String, Int>,
)
