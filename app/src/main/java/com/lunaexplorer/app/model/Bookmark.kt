package com.lunaexplorer.app.model

import java.io.File
import java.util.UUID
import com.lunaexplorer.core.isVaultEntry
import com.lunaexplorer.app.storage.VaultKind
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Serializable
data class Bookmark(
    val title: String,
    val destination: Destination,
    // Always written, even with encodeDefaults = false: the default is a fresh UUID and never equals it.
    val id: String = UUID.randomUUID().toString(),
    // Older vault bookmarks infer this from their original folder or connection label.
    val followVaultName: Boolean? = null,
    val saveFavorite: Boolean = false,
)

@Serializable
sealed interface Destination {
    fun sameAs(other: Destination): Boolean

    @Serializable
    @SerialName("vault")
    data class Vault(val backingPath: String, val containerFile: Boolean = false) : Destination {
        internal val defaultTitle get() = File(backingPath).name.ifEmpty { backingPath }
        override fun sameAs(other: Destination): Boolean = this == other
    }

    @Serializable
    @SerialName("remoteVault")
    data class RemoteVault(val vaultId: String, val kind: VaultKind, val endpoint: String,
        val region: String = "", val bucket: String = "", val prefix: String = "") : Destination {
        internal val defaultTitle get() = if (kind == VaultKind.S3) {
            prefix.split('/').lastOrNull(String::isNotEmpty) ?: bucket
        } else {
            val url = if (kind == VaultKind.LOCKBOX_SMB) "https://" + endpoint.substringAfter("://") else endpoint
            url.toHttpUrlOrNull()?.let { it.pathSegments.lastOrNull(String::isNotEmpty) ?: it.host } ?: "Vault"
        }
        override fun sameAs(other: Destination): Boolean = other is RemoteVault && other.kind == kind && other.vaultId == vaultId
        override fun toString() = "RemoteVault"
    }

    @Serializable
    @SerialName("tool")
    data class Tool(val screen: Screen) : Destination {
        override fun sameAs(other: Destination): Boolean = other is Tool && other.screen == screen
    }

    @Serializable
    @SerialName("procedure")
    data class Procedure(val procedureId: String) : Destination {
        override fun sameAs(other: Destination): Boolean = other is Procedure && other.procedureId == procedureId
    }

    /** [location] is an optional cached reference. [path] is resolved on use, so an unreachable path can still be bookmarked. */
    @Serializable
    @SerialName("place")
    data class Place(
        val path: String? = null,
        val location: Location? = null,
        val file: Boolean = false,
    ) : Destination {
        override fun sameAs(other: Destination): Boolean = other is Place &&
            ((path != null && path == other.path) ||
                (location?.ref != null && location.ref == other.location?.ref))
    }
}

enum class BookmarkList(val label: String) { SIDEBAR("Sidebar"), HOME("Home") }

internal val Bookmark.inFileVault: Boolean get() =
    (destination as? Destination.Place)?.location?.crumbs?.any { it.ref.isVaultEntry } == true

internal val Bookmark.canFavoriteForSaving: Boolean get() {
    val place = destination as? Destination.Place ?: return false
    return !place.file && !inFileVault && (!place.path.isNullOrEmpty() || place.location?.crumbs?.isNotEmpty() == true)
}

internal fun BrowserState.saveFavorites(): List<Bookmark> = buildList {
    for (bookmark in bookmarks + homeBookmarks) {
        if (bookmark.saveFavorite && bookmark.canFavoriteForSaving && none { it.destination.sameAs(bookmark.destination) }) {
            add(bookmark)
        }
    }
}
