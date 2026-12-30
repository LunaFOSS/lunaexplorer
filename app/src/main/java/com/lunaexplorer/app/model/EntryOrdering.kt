package com.lunaexplorer.app.model

import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NaturalOrder
import com.lunaexplorer.core.SectionRun

internal fun SortOrder.entryComparator(descending: Boolean): Comparator<Entry> {
    val valueOrder = when (this) {
        SortOrder.NAME -> compareBy<Entry, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
        SortOrder.SIZE -> compareBy<Entry> { it.size ?: -1L }
        SortOrder.MODIFIED -> compareBy<Entry> { it.modified ?: -1L }
        SortOrder.TYPE -> compareBy<Entry> { it.mimeType }
        SortOrder.EXTENSION -> compareBy<Entry, String>(String.CASE_INSENSITIVE_ORDER) {
            it.name.substringAfterLast('.', "")
        }
        SortOrder.NATURAL -> NaturalOrder
    }.thenBy { it.name }.let { if (descending) it.reversed() else it }
    return compareByDescending<Entry> { it.directory }.then(valueOrder)
}

internal fun Preferences.entryOrdering(filter: String = "", extensions: Set<String> = emptySet()) =
    EntryOrdering(sort, descending, showHidden, sections, filter, extensions)

internal val BrowserState.entryOrdering: EntryOrdering
    get() = folderPreferences.entryOrdering(filter, extensions)

internal data class EntryOrdering(
    val sort: SortOrder,
    val descending: Boolean,
    val showHidden: Boolean,
    val sections: Boolean,
    val filter: String,
    val extensions: Set<String>,
) {
    fun rows(entries: List<Entry>, presorted: Boolean, category: Boolean, prefix: Prefix? = null): Pair<List<Entry>, List<SectionRun>> {
        val visible = if (presorted) entries else prefix?.update(entries, this) ?: filterAndSort(entries)
        // The media index supplies category results in modification-date order.
        val sectionSort = if (category) SortOrder.MODIFIED else sort
        val runs = if (sections && visible.isNotEmpty()) sectionsOf(visible, sectionSort) else emptyList()
        return visible to runs
    }

    // Scoped to a single append-only provider listing. Count includes rows hidden by the current filters.
    class Prefix {
        private var count = 0
        private var previous: EntryOrdering? = null
        private var visible = emptyList<Entry>()

        fun covers(size: Int, order: EntryOrdering) = size == count && order == previous

        fun update(entries: List<Entry>, order: EntryOrdering): List<Entry> {
            visible = if (order == previous) order.filterAndSort(entries.subList(count, entries.size), visible)
                else order.filterAndSort(entries)
            previous = order
            count = entries.size
            return visible
        }
    }

    private fun filterAndSort(entries: List<Entry>, prefix: List<Entry> = emptyList()): List<Entry> {
        val comparator = sort.entryComparator(descending)
        val term = filter.trim()
        val added = entries.asSequence()
            .filter { showHidden || !it.hidden }
            .filter { term.isEmpty() || it.name.contains(term, ignoreCase = true) }
            .filter { extensions.isEmpty() || it.name.substringAfterLast('.', "").lowercase() in extensions }
            .toMutableList()
        if (added.isEmpty()) return prefix
        added.sortWith(comparator)
        if (prefix.isEmpty()) return added
        val merged = ArrayList<Entry>(prefix.size + added.size)
        var i = 0
        var j = 0
        while (i < prefix.size && j < added.size) {
            merged += if (comparator.compare(prefix[i], added[j]) <= 0) prefix[i++] else added[j++]
        }
        while (i < prefix.size) merged += prefix[i++]
        while (j < added.size) merged += added[j++]
        return merged
    }
}
