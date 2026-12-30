package com.lunaexplorer.app.model

import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry

internal val Entry.canReceiveFiles: Boolean get() = directory && Capability.CREATE in capabilities

internal val List<Entry>.canCopyFiles: Boolean get() = isNotEmpty() && all {
    (if (it.directory) Capability.LIST else Capability.READ) in it.capabilities
}

internal val List<Entry>.canDeleteFiles: Boolean get() = isNotEmpty() && all { Capability.DELETE in it.capabilities }
internal val List<Entry>.canMoveFiles: Boolean get() = canCopyFiles && canDeleteFiles
