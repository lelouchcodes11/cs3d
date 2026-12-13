package com.lagradost.desktop.ui.screens.home

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeroBackdropPlanTest {
    @Test
    fun hidesFallbackPosterWhileTmdbIsStillFetching() {
        val plan = resolveHeroBackdrop(
            own = null,
            posterUrl = "https://example.invalid/poster.jpg",
            tmdbBackdrop = null,
            tmdbPending = true,
            ownWidth = 0,
            ownHeight = 0,
            placeWidth = 1280,
            placeHeight = 640,
            failed = emptySet(),
        )
        assertNull(plan.backdropUrl)
        assertFalse(plan.showFallbackPoster, "Must not flash a vertical half-screen poster while TMDB lookup is in flight")
    }

    @Test
    fun showsTmdbBackdropOnceResolved() {
        val plan = resolveHeroBackdrop(
            own = null,
            posterUrl = "https://example.invalid/poster.jpg",
            tmdbBackdrop = "https://image.tmdb.org/t/p/w1280/wide.jpg",
            tmdbPending = false,
            ownWidth = 0,
            ownHeight = 0,
            placeWidth = 1280,
            placeHeight = 640,
            failed = emptySet(),
        )
        assertEquals("https://image.tmdb.org/t/p/w1280/wide.jpg", plan.backdropUrl)
        assertFalse(plan.usePosterHeaders)
        assertFalse(plan.showFallbackPoster)
    }

    @Test
    fun defersOwnBackdropMatchingPosterUrlUntilTmdbResolves() {
        val poster = "https://example.invalid/vertical-poster.jpg"
        val pending = resolveHeroBackdrop(
            own = poster,
            posterUrl = poster,
            tmdbBackdrop = null,
            tmdbPending = true,
            ownWidth = 0,
            ownHeight = 0,
            placeWidth = 1280,
            placeHeight = 640,
            failed = emptySet(),
        )
        assertNull(pending.backdropUrl)
        assertFalse(pending.showFallbackPoster)

        val resolved = resolveHeroBackdrop(
            own = poster,
            posterUrl = poster,
            tmdbBackdrop = "https://image.tmdb.org/t/p/w1280/wide.jpg",
            tmdbPending = false,
            ownWidth = 0,
            ownHeight = 0,
            placeWidth = 1280,
            placeHeight = 640,
            failed = emptySet(),
        )
        assertEquals("https://image.tmdb.org/t/p/w1280/wide.jpg", resolved.backdropUrl)
        assertFalse(resolved.usePosterHeaders)
    }

    @Test
    fun usesDistinctProviderBackdropImmediatelyAndRejectsPortraitOwnImage() {
        val immediate = resolveHeroBackdrop(
            own = "https://example.invalid/wide-bg.jpg",
            posterUrl = "https://example.invalid/poster.jpg",
            tmdbBackdrop = null,
            tmdbPending = true,
            ownWidth = 0,
            ownHeight = 0,
            placeWidth = 1280,
            placeHeight = 640,
            failed = emptySet(),
        )
        assertEquals("https://example.invalid/wide-bg.jpg", immediate.backdropUrl)
        assertTrue(immediate.usePosterHeaders)
        assertFalse(immediate.showFallbackPoster)

        val portraitOwn = resolveHeroBackdrop(
            own = "https://example.invalid/wide-bg.jpg",
            posterUrl = "https://example.invalid/poster.jpg",
            tmdbBackdrop = null,
            tmdbPending = true,
            ownWidth = 400,
            ownHeight = 600,
            placeWidth = 1280,
            placeHeight = 640,
            failed = emptySet(),
        )
        assertNull(portraitOwn.backdropUrl)
        assertFalse(portraitOwn.showFallbackPoster)
    }

    @Test
    fun enablesFallbackPosterOnlyAfterTmdbFinishesWithoutBackdrop() {
        val plan = resolveHeroBackdrop(
            own = null,
            posterUrl = "https://example.invalid/poster.jpg",
            tmdbBackdrop = null,
            tmdbPending = false,
            ownWidth = 0,
            ownHeight = 0,
            placeWidth = 1280,
            placeHeight = 640,
            failed = emptySet(),
        )
        assertNull(plan.backdropUrl)
        assertTrue(plan.showFallbackPoster)
    }
}
