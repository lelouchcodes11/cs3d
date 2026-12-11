package com.lagradost.desktop.ui.screens.explore

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.lagradost.cloudstream3.TvType
import com.lagradost.desktop.DesktopLifecycle
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.tmdb.TmdbCard
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Motion
import com.lagradost.desktop.ui.fluent.UiMotionPolicy
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class ExploreHeroPolicyTest {
    @get:Rule
    val compose = createComposeRule()

    private var savedExploreHeroMs: Long = 8_000L
    private var savedShownSince: Long = 0L
    private var savedLastInputAt: Long = 0L
    private var savedMotionChoice: Motion = Motion.Full
    private var savedPerformance: PerformanceMode = PerformanceMode.Auto

    @Before
    fun saveState() {
        savedExploreHeroMs = EXPLORE_HERO_MS
        savedShownSince = exploreHeroShownSince
        savedLastInputAt = InputMode.lastInputAt
        savedMotionChoice = Appearance.motionChoice
        savedPerformance = Appearance.performance

        EXPLORE_HERO_MS = 400L
        Appearance.performance = PerformanceMode.Full
        Appearance.motionChoice = Motion.Full
        DesktopLifecycle.windowFocus(true)
        DesktopLifecycle.windowMinimized(false)
        exploreHeroShownSince = System.currentTimeMillis()
        InputMode.lastInputAt = exploreHeroShownSince
    }

    @After
    fun restoreState() {
        EXPLORE_HERO_MS = savedExploreHeroMs
        exploreHeroShownSince = savedShownSince
        InputMode.lastInputAt = savedLastInputAt
        Appearance.motionChoice = savedMotionChoice
        Appearance.performance = savedPerformance
        DesktopLifecycle.windowFocus(true)
        DesktopLifecycle.windowMinimized(false)
    }

    private fun fakeRow(): ExploreRow = ExploreRow("Trending", null) {
        listOf(
            TmdbCard(
                name = "Explore First Title",
                url = "tmdb://1",
                type = TvType.Movie,
                posterUrl = null,
                year = 2025,
                genres = emptyList(),
                score = null,
                backdrop = "https://example.invalid/backdrop1.jpg",
                overview = "First overview",
            ),
            TmdbCard(
                name = "Explore Second Title",
                url = "tmdb://2",
                type = TvType.Movie,
                posterUrl = null,
                year = 2026,
                genres = emptyList(),
                score = null,
                backdrop = "https://example.invalid/backdrop2.jpg",
                overview = "Second overview",
            ),
        )
    }

    @Test
    fun exploreHeroPausesWhenUnfocusedOrMinimizedAndResumesWhenActive() {
        compose.mainClock.autoAdvance = false
        DesktopLifecycle.windowFocus(false)

        compose.setContent {
            FluentTheme {
                ExploreHero(fakeRow())
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Explore First Title").assertIsDisplayed()

        // While unfocused, advancing well past EXPLORE_HERO_MS must not rotate slides
        compose.mainClock.advanceTimeBy(EXPLORE_HERO_MS * 3, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Explore First Title").assertIsDisplayed()
        compose.onNodeWithText("Explore Second Title").assertDoesNotExist()

        // Minimized while focused must also stay paused
        DesktopLifecycle.windowFocus(true)
        DesktopLifecycle.windowMinimized(true)
        compose.mainClock.advanceTimeBy(EXPLORE_HERO_MS * 3, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Explore First Title").assertIsDisplayed()
        compose.onNodeWithText("Explore Second Title").assertDoesNotExist()

        // Restoring window resumes rotation
        DesktopLifecycle.windowMinimized(false)
        compose.mainClock.advanceTimeBy(EXPLORE_HERO_MS + 100L, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(1_000L, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Explore Second Title").assertIsDisplayed()
    }

    @Test
    fun exploreHeroPausesWhenIdleAndResumesOnUserInput() {
        compose.mainClock.autoAdvance = false
        exploreHeroShownSince = System.currentTimeMillis() - UiMotionPolicy.DEFAULT_IDLE_TIMEOUT_MS - 5_000L
        InputMode.lastInputAt = 0L

        compose.setContent {
            FluentTheme {
                ExploreHero(fakeRow())
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Explore First Title").assertIsDisplayed()

        // Advance past EXPLORE_HERO_MS while idle -> stays on slide 0
        compose.mainClock.advanceTimeBy(EXPLORE_HERO_MS * 3, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Explore First Title").assertIsDisplayed()
        compose.onNodeWithText("Explore Second Title").assertDoesNotExist()

        // User input resumes rotation on the next idle poll
        InputMode.lastInputAt = System.currentTimeMillis()
        compose.mainClock.advanceTimeBy(EXPLORE_HERO_IDLE_POLL_MS + 100L, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(1_000L, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Explore Second Title").assertIsDisplayed()
    }

    @Test
    fun exploreHeroPausesInMotionOffAndLightMode() {
        compose.mainClock.autoAdvance = false
        Appearance.motionChoice = Motion.Off

        compose.setContent {
            FluentTheme {
                ExploreHero(fakeRow())
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Explore First Title").assertIsDisplayed()

        compose.mainClock.advanceTimeBy(EXPLORE_HERO_MS * 3, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Explore First Title").assertIsDisplayed()
        compose.onNodeWithText("Explore Second Title").assertDoesNotExist()

        // Motion.Full but Low-end PC mode (light=true) also stays paused
        Appearance.motionChoice = Motion.Full
        Appearance.performance = PerformanceMode.Light
        compose.mainClock.advanceTimeBy(EXPLORE_HERO_MS * 3, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Explore First Title").assertIsDisplayed()
        compose.onNodeWithText("Explore Second Title").assertDoesNotExist()
    }
}
