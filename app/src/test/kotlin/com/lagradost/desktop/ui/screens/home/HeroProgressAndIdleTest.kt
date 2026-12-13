package com.lagradost.desktop.ui.screens.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.desktop.DesktopLifecycle
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.FeaturedStrip
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Skin
import com.lagradost.desktop.ui.fluent.Skins
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HeroProgressAndIdleTest {
    @get:Rule val compose = createComposeRule()

    private var savedHeroMs: Int = 15_000
    private var savedHeroShownSince: Long = 0L
    private var savedLastInputAt: Long = 0L
    private var savedTmdbEnabled: Boolean = true

    @Before
    fun saveState() {
        savedHeroMs = HERO_MS
        savedHeroShownSince = heroShownSince
        savedLastInputAt = InputMode.lastInputAt
        savedTmdbEnabled = Appearance.tmdbEnabled

        // Keep tests offline, fast, and deterministic (10 ticks per slide instead of 125 software Skia frames)
        HERO_MS = HERO_TICK_MS * 10
        Appearance.tmdbEnabled = false
        assertTrue(DesktopLifecycle.windowActive, "Expected windowActive to be true in headless tests")
        heroShownSince = System.currentTimeMillis()
        InputMode.lastInputAt = heroShownSince
    }

    @After
    fun restoreState() {
        HERO_MS = savedHeroMs
        heroShownSince = savedHeroShownSince
        InputMode.lastInputAt = savedLastInputAt
        Appearance.tmdbEnabled = savedTmdbEnabled
    }

    private fun fakeHeroItems(): List<LoadResponse> {
        val api = object : MainAPI() {
            override var name = "TestHeroProvider"
            override var mainUrl = "https://example.invalid"
        }
        return runBlocking {
            listOf(
                api.newMovieLoadResponse("First Hero Title", "https://example.invalid/1", TvType.Movie, "video-1"),
                api.newMovieLoadResponse("Second Hero Title", "https://example.invalid/2", TvType.Movie, "video-2"),
            )
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun hoveringPreviewKeepsTargetsStillAndClickingExpandsIt() {
        val current = mutableIntStateOf(0)
        compose.setContent {
            FluentTheme {
                FeaturedStrip(
                    count = 3, selected = current.intValue, progress = { 0f },
                    image = { null to null }, onSelect = { current.intValue = it }, label = { "Title $it" },
                )
            }
        }
        val first = compose.onNodeWithContentDescription("Title 0")
        val next = compose.onNodeWithContentDescription("Title 1")
        val last = compose.onNodeWithContentDescription("Title 2")
        first.assertIsSelected()
        val before = next.getUnclippedBoundsInRoot()
        val neighbor = last.getUnclippedBoundsInRoot()
        next.performMouseInput { enter(center) }
        compose.waitForIdle()
        assertEquals(before, next.getUnclippedBoundsInRoot())
        assertEquals(neighbor, last.getUnclippedBoundsInRoot())
        next.performClick()
        compose.waitForIdle()
        next.assertIsSelected()
        assertTrue(next.getUnclippedBoundsInRoot().width > before.width)
    }

    @Test
    fun skinHeroDoesNotRecomposeDuringProgressTicks() {
        val spec = requireNotNull(Skins.specOf(Skin.Netflix))
        val items = fakeHeroItems()
        var parentCompositions = 0
        var heroCompositions = 0

        compose.mainClock.autoAdvance = false
        compose.setContent {
            FluentTheme {
                SideEffect { parentCompositions++ }
                SkinHero(
                    spec = spec,
                    all = items,
                    height = 520.dp,
                    width = 1000.dp,
                    scroll = { 0f },
                    onCompose = { heroCompositions++ },
                )
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("First Hero Title").assertIsDisplayed()

        val parentBaseline = parentCompositions
        val heroBaseline = heroCompositions

        // Advance through 6 progress ticks (720 ms < HERO_MS): drawBehind must isolate ticks from composition
        repeat(6) {
            compose.mainClock.advanceTimeBy(HERO_TICK_MS.toLong(), ignoreFrameDuration = true)
            compose.mainClock.advanceTimeByFrame()
        }

        assertEquals(parentBaseline, parentCompositions, "Parent should not recompose during SkinHero progress ticks")
        assertEquals(heroBaseline, heroCompositions, "SkinHero should not recompose during 120 ms progress ticks")

        // Verify the hero still advances to the second slide once the remaining ticks of HERO_MS elapse
        compose.mainClock.advanceTimeBy((HERO_TICK_MS * 5).toLong(), ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(500L, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Second Hero Title").assertIsDisplayed()
    }

    @Test
    fun compactHomeHeroDoesNotRecomposeDuringProgressTicks() {
        val items = fakeHeroItems()
        var parentCompositions = 0
        var heroCompositions = 0

        compose.mainClock.autoAdvance = false
        compose.setContent {
            FluentTheme {
                SideEffect { parentCompositions++ }
                HomeHero(
                    all = items,
                    height = 520.dp,
                    compact = true,
                    width = 760.dp,
                    scroll = { 0f },
                    onCompose = { heroCompositions++ },
                )
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("First Hero Title").assertIsDisplayed()

        val parentBaseline = parentCompositions
        val heroBaseline = heroCompositions

        // Advance through 6 progress ticks (720 ms < HERO_MS)
        repeat(6) {
            compose.mainClock.advanceTimeBy(HERO_TICK_MS.toLong(), ignoreFrameDuration = true)
            compose.mainClock.advanceTimeByFrame()
        }

        assertEquals(parentBaseline, parentCompositions, "Parent should not recompose during compact HomeHero progress ticks")
        assertEquals(heroBaseline, heroCompositions, "Compact HomeHero should not recompose during 120 ms progress ticks")

        // Verify rotation still happens once the remaining ticks of HERO_MS elapse
        compose.mainClock.advanceTimeBy((HERO_TICK_MS * 5).toLong(), ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(500L, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Second Hero Title").assertIsDisplayed()
    }

    @Test
    fun compactHomeMarkersKeepTheirPositionsWhenSelected() {
        val items = fakeHeroItems()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            FluentTheme {
                HomeHero(items, height = 440.dp, compact = true, width = 760.dp, scroll = { 0f })
            }
        }
        compose.mainClock.advanceTimeByFrame()
        val first = compose.onNodeWithContentDescription("First Hero Title")
        val second = compose.onNodeWithContentDescription("Second Hero Title")
        val original = first.assertIsSelected().getUnclippedBoundsInRoot()
        second.performClick()
        compose.mainClock.advanceTimeBy(360L)
        second.assertIsSelected()
        assertEquals(original, first.getUnclippedBoundsInRoot())
    }

    @Test
    fun skinHeroPausesWhileIdleAndResumesOnInput() {
        val spec = requireNotNull(Skins.specOf(Skin.Netflix))
        val items = fakeHeroItems()
        var heroCompositions = 0

        // Simulate > 60 s without user input
        heroShownSince = System.currentTimeMillis() - HERO_IDLE_MS - 5_000L
        InputMode.lastInputAt = 0L

        compose.mainClock.autoAdvance = false
        compose.setContent {
            FluentTheme {
                SkinHero(
                    spec = spec,
                    all = items,
                    height = 520.dp,
                    width = 1000.dp,
                    scroll = { 0f },
                    onCompose = { heroCompositions++ },
                )
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("First Hero Title").assertIsDisplayed()
        val baselineCompositions = heroCompositions

        // Advance virtual time well past HERO_MS while idle: SkinHero must stay paused on slide 0
        compose.mainClock.advanceTimeBy(HERO_MS.toLong() + 5_000L, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("First Hero Title").assertIsDisplayed()
        compose.onNodeWithText("Second Hero Title").assertDoesNotExist()
        assertEquals(baselineCompositions, heroCompositions, "Idle SkinHero should not recompose or rotate")

        // Simulate user input: SkinHero must resume and advance to slide 1
        InputMode.lastInputAt = System.currentTimeMillis()
        compose.mainClock.advanceTimeBy(HERO_IDLE_POLL_MS + HERO_MS.toLong() + HERO_TICK_MS.toLong(), ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(500L, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Second Hero Title").assertIsDisplayed()
    }

    @Test
    fun heroProgressSegmentReadsProgressInDrawPhaseAndClampsOutOfRangeValues() {
        val progress = mutableFloatStateOf(0f)
        var compositions = 0
        var drawReads = 0

        compose.mainClock.autoAdvance = false
        compose.setContent {
            SideEffect { compositions++ }
            Box(Modifier.width(34.dp)) {
                HeroProgressSegment(
                    active = true,
                    progress = {
                        drawReads++
                        progress.floatValue
                    },
                )
            }
        }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(1, compositions, "Expected a single initial composition")
        val initialReads = drawReads
        assertTrue(initialReads >= 1, "Expected progress lambda to be read during draw")

        for (value in listOf(-0.5f, 0f, 0.25f, 0.75f, 1f, 1.5f)) {
            progress.floatValue = value
            compose.mainClock.advanceTimeByFrame()
        }

        assertEquals(1, compositions, "Updating progress must not trigger recomposition")
        assertTrue(drawReads > initialReads, "Updating progress must trigger draw phase reads")
    }
}
