package com.lagradost.desktop.ui.screens.details

import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.ui.shell.ShellState
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class Issue6UxImprovementsTest {
    @Test
    fun rawSiteTitleSubtitleShowsCardTitleWhenDifferentOrPageTitleWhenLogoHidesIt() {
        // Card carries release/audio tags stripped from clean page title -> show raw card title
        assertEquals(
            "Solo Leveling {S01E06 Added} Dual-Audio 720p WEB-DL",
            rawSiteTitleSubtitle(
                routeName = "Solo Leveling {S01E06 Added} Dual-Audio 720p WEB-DL",
                pageTitle = "Solo Leveling",
                logoUrl = null,
            ),
        )
        // Same title with logo replacing text -> show raw page title below logo
        assertEquals(
            "Solo Leveling Dual-Audio",
            rawSiteTitleSubtitle(
                routeName = "Solo Leveling Dual-Audio",
                pageTitle = "Solo Leveling Dual-Audio",
                logoUrl = "https://image.tmdb.org/t/p/w500/logo.png",
            ),
        )
        // Same title without logo -> no redundant subtitle
        assertNull(
            rawSiteTitleSubtitle(
                routeName = "Solo Leveling",
                pageTitle = "Solo Leveling",
                logoUrl = null,
            ),
        )
    }

    @Test
    fun navigatorSearchPreFillsShellSearchTextForEditableQueryTweaking() {
        val prev = ShellState.searchText
        try {
            ShellState.searchText = ""
            Navigator.search("Demon Slayer")
            assertEquals("Demon Slayer", ShellState.searchText)
        } finally {
            Navigator.back()
            ShellState.searchText = prev
        }
    }
}
