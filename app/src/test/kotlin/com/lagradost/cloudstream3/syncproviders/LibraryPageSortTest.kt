package com.lagradost.cloudstream3.syncproviders

import com.lagradost.cloudstream3.ui.library.ListSorting
import com.lagradost.cloudstream3.utils.txt
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.Test
import kotlin.test.assertEquals

class LibraryPageSortTest {
    private fun item(name: String) = SyncAPI.LibraryItem(
        name, "https://example.invalid/$name", name, null, null, null, null, "Local", null, null, null, null, null,
    )

    private fun page(vararg names: String) = SyncAPI.Page(txt("Watching"), names.map { item(it) })

    @Test fun alphabeticalIgnoresCase() {
        val p = page("xxxHOLiC", "Zom 100", "akira", "Bleach")
        p.sort(ListSorting.AlphabeticalA)
        assertEquals(listOf("akira", "Bleach", "xxxHOLiC", "Zom 100"), p.items.map { it.name })
        p.sort(ListSorting.AlphabeticalZ)
        assertEquals(listOf("Zom 100", "xxxHOLiC", "Bleach", "akira"), p.items.map { it.name })
    }

    @Test fun cancelledQueryStopsWithinOnePageAndLeavesTheOriginalListIntact() {
        val p = page("Another", "Snow", "Snow Day", "Slow train")
        val original = p.items
        var checked = 0
        assertFailsWith<CancellationException> {
            p.sortWithCancellation(ListSorting.Query, "snow") {
                if (++checked == 2) throw CancellationException("Replaced by another query")
            }
        }
        assertSame(original, p.items)
        assertEquals(2, checked)
        p.sort(ListSorting.Query, "snow")
        assertEquals(listOf("Snow", "Snow Day"), p.items.take(2).map { it.name })
    }
}
