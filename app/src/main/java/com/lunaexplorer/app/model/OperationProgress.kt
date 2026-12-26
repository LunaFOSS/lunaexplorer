package com.lunaexplorer.app.model

import com.lunaexplorer.core.OperationCounts
import java.util.Locale
import kotlin.math.ceil

data class OperationProgress(
    val phase: String,
    val name: String = "",
    val bytes: Long? = null,
    val totalBytes: Long? = null,
    val transferred: Long = 0,
    val bytesPerSecond: Long? = null,
    val completedItems: Int = 0,
    val totalItems: Int = 0,
    val archive: Boolean = false,
    val step: Int = 0,
    val steps: Int = 0,
    val counts: OperationCounts? = null,
    val itemsPerSecond: Double? = null,
    val cleanup: Boolean = false,
    val activeFiles: Int = 1,
    /** Use a phase's byte counts for its bar without announcing a private file's size. */
    val aggregateVolume: Boolean = false,
) {
    private val knownSize = totalBytes?.takeIf { it > 0 && bytes != null && bytes in 0..it }
    private val knownCount = counts?.total?.takeIf { it > 0 }
    private val percentage = when {
        knownSize != null && bytes != null -> bytes * 100.0 / knownSize
        knownCount != null && counts != null -> counts.completed.coerceIn(0, knownCount) * 100.0 / knownCount
        counts != null -> null
        totalItems > 1 -> completedItems.coerceIn(0, totalItems) * 100.0 / totalItems
        else -> null
    }
    val fraction: Float? get() = percentage?.let { (it / 100).toFloat() }
    val percent: Int? get() = percentage?.toInt()
    val batchFraction: Float? get() = if (!archive && totalItems > 1 && (knownSize != null || counts != null))
        completedItems.coerceIn(0, totalItems).toFloat() / totalItems else null
    val secondsLeft: Long? get() {
        if (knownCount != null && counts != null && counts.completed < knownCount && itemsPerSecond != null && itemsPerSecond > 0)
            return ceil((knownCount - counts.completed) / itemsPerSecond).toLong()
        if (activeFiles > 1 || knownSize == null || bytes == null || bytesPerSecond == null || bytesPerSecond <= 0 || bytes >= knownSize) return null
        return ceil((knownSize - bytes).toDouble() / bytesPerSecond).toLong()
    }

    val position: String get() = listOfNotNull(
        if (step > 0 && steps > 0) "Step $step/$steps" else null,
        if (activeFiles > 1) "$activeFiles active" else null,
        when {
            archive && totalItems > 0 -> "$completedItems/$totalItems entries"
            archive && completedItems > 0 -> if (completedItems == 1) "1 entry" else "$completedItems entries"
            totalItems > 1 && knownSize == null && counts == null -> "$completedItems/$totalItems done"
            totalItems > 1 -> "Item ${(completedItems + 1).coerceAtMost(totalItems)}/$totalItems"
            else -> null
        },
    ).joinToString(" · ")

    val volume: String? get() = when {
        !aggregateVolume && knownSize != null && bytes != null -> "${formatByteCount(bytes)} / ${formatByteCount(knownSize)}"
        !aggregateVolume && bytes != null && bytes > 0 -> formatByteCount(bytes)
        transferred > 0 -> "${formatByteCount(transferred)} processed"
        else -> null
    }
    val speed: String? get() = itemsPerSecond?.let {
        if (it < 1) "${ceil(1 / it).toLong()} s/item" else String.format(Locale.getDefault(), "%.1f items/s", it)
    } ?: bytesPerSecond?.let { "${formatByteCount(it)}/s" }
    val remaining: String? get() = secondsLeft?.let {
        when {
            it < 60 -> "~${it}s left"
            it < 3600 -> "~${it / 60}m ${it % 60}s left"
            else -> "~${it / 3600}h ${it / 60 % 60}m left"
        }
    }
    val metrics: String get() = listOfNotNull(volume, speed, remaining).joinToString(" · ")
    val activity: String get() = when {
        counts == null -> phase
        knownCount != null -> "$phase · ${counts.completed}/$knownCount ${if (knownCount == 1) "item" else "items"}"
        counts.files -> "$phase · ${counts.completed} ${if (counts.completed == 1) "file" else "files"} done"
        cleanup -> "$phase · ${counts.completed} removed"
        else -> "$phase · ${counts.completed} found"
    }
    val heading: String get() = listOf(activity, position).filter(String::isNotEmpty).joinToString(" · ")
}

internal fun formatByteCount(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KiB", "MiB", "GiB", "TiB", "PiB", "EiB")
    var value = bytes.toDouble() / 1024.0
    var index = 0
    while (value >= 1024 && index < units.lastIndex) { value /= 1024; index++ }
    return String.format(Locale.getDefault(), if (value >= 10) "%.0f %s" else "%.1f %s", value, units[index])
}
