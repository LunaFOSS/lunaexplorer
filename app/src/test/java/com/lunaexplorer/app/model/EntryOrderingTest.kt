package com.lunaexplorer.app.model

import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EntryOrderingTest {
    private fun entry(id: Int, name: String, folder: Boolean = false) =
        Entry(NodeRef("test", id.toString()), name, folder, size = if (folder) null else id % 3L,
            modified = if (id % 2 == 0) null else 1L, mimeType = if (folder) "inode/directory" else "image/jpeg")

    @Test fun `incremental rows and section boundaries match a single stable sort in either direction`() {
        val listing = listOf(
            entry(0, "photo10.JPG"), entry(1, "Album", true), entry(2, ".hidden"),
            entry(3, "photo2.jpg"), entry(4, "album", true), entry(5, "notes.txt"),
            entry(6, "photo10.JPG"), entry(7, "photo02.jpg"), entry(8, "alpha", true),
        )
        for (sort in SortOrder.entries) for (descending in listOf(false, true)) {
            val order = Preferences(sort = sort, descending = descending, sections = true).entryOrdering()
            val prefix = EntryOrdering.Prefix()
            val first = order.rows(listing.take(3), false, false, prefix)
            for (end in listOf(6, 9)) {
                val input = listing.take(end)
                assertEquals("$sort descending=$descending", order.rows(input, false, false),
                    order.rows(input, false, false, prefix))
            }
            assertEquals(order.rows(listing.take(3), false, false), first)
        }
    }

    @Test fun `changing a filter or order while loading reconsiders hidden and filtered rows`() {
        val listing = listOf(entry(0, ".cat.jpg"), entry(1, "CAT.jpg"), entry(2, "cat.txt"), entry(3, "frog.jpg"))
        val prefix = EntryOrdering.Prefix()
        val initial = Preferences(showHidden = false).entryOrdering("cat", setOf("jpg"))
        assertFalse(prefix.covers(0, initial))
        assertEquals(listOf(listing[1]), initial.rows(listing.take(3), false, false, prefix).first)
        assertTrue(prefix.covers(3, initial))
        assertFalse(prefix.covers(4, initial))
        for (order in listOf(initial.copy(showHidden = true), initial.copy(filter = "frog"),
                initial.copy(extensions = setOf("txt")), initial.copy(descending = true), initial)) {
            assertFalse(prefix.covers(4, order))
            assertEquals(order.rows(listing, false, false), order.rows(listing, false, false, prefix))
        }
    }

    @Test fun `a growing 50000 file listing reads each raw entry once and keeps earlier snapshots intact`() {
        val order = Preferences(sort = SortOrder.NATURAL).entryOrdering()
        val prefix = EntryOrdering.Prefix()
        var reads = 0
        fun input(count: Int) = object : AbstractList<Entry>() {
            override val size = count
            override fun get(index: Int): Entry {
                reads++
                val id = if (index < 25_000) index * 2 else (50_000 - index) * 2 - 1
                return entry(id, "photo$id.jpg")
            }
        }
        val early = order.rows(input(25_000), false, false, prefix).first
        val final = order.rows(input(50_000), false, false, prefix).first
        assertEquals(50_000, reads)
        assertEquals(25_000, early.size)
        assertEquals(50_000, final.size)
        for (index in final.indices) assertEquals("photo$index.jpg", final[index].name)
    }
}
