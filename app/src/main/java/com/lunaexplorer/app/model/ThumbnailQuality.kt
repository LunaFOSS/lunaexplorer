package com.lunaexplorer.app.model

internal val THUMBNAIL_PERCENT = 75..200

enum class ThumbnailContext(val label: String, val defaultPercent: Int = 100) {
    FILE_LIST("File lists"),
    FILE_GRID("File grids"),
    GALLERY("Gallery"),
    NETWORK("Network folders"),
    VAULT("Vault folders"),
    SEARCH("Search results"),
    PICKER("Import and file pickers"),
    LOCKBOX_LIST("Lockbox list"),
    LOCKBOX_GALLERY("Lockbox gallery", 150),
    LOCKBOX_PREVIEW("Lockbox file details");

    // Explicit surfaces (search, imports and the Lockbox browser) take precedence over storage.
    internal fun pixels(percentages: Map<ThumbnailContext, Int>, target: Int,
        vault: Boolean = false, network: Boolean = false): Int {
        val context = when (this) {
            FILE_LIST, FILE_GRID, GALLERY -> when {
                vault -> VAULT
                network -> NETWORK
                else -> this
            }
            else -> this
        }
        val percent = percentages[context] ?: context.defaultPercent
        return ((target.toLong() * percent + 50) / 100).coerceIn(1, 1024).toInt()
    }
}

internal fun Preferences.withThumbnailQuality(context: ThumbnailContext, percent: Int): Preferences {
    require(percent in THUMBNAIL_PERCENT)
    return copy(thumbnailPercentages = if (percent == context.defaultPercent) thumbnailPercentages - context
        else thumbnailPercentages + (context to percent))
}
