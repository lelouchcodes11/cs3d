package com.lagradost.desktop.ui.screens.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.desktop.DesktopLifecycle
import com.lagradost.desktop.platform.Graphics
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.FeaturedStrip
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Motion
import com.lagradost.desktop.ui.fluent.Skin
import com.lagradost.desktop.ui.fluent.Skins
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class HeroProgressAndIdleTest {
    @get:Rule val compose = createComposeRule()

    private var savedHeroMs: Int = 15_000
    private var savedHeroShownSince: Long = 0L
    private var savedLastInputAt: Long = 0L
    private var savedTmdbEnabled: Boolean = true
    private var savedPerformance: PerformanceMode = PerformanceMode.Auto
    private var savedMotionChoice: Motion = Motion.Full
    private var savedGraphicsApi: String = "OPENGL"
    private var savedGraphicsFellBack: Boolean = false
    private var savedGraphicsNote: String = ""

    @Before
    fun saveState() {
        savedHeroMs = HERO_MS
        savedHeroShownSince = heroShownSince
        savedLastInputAt = InputMode.lastInputAt
        savedTmdbEnabled = Appearance.tmdbEnabled
        savedPerformance = Appearance.performance
        savedMotionChoice = Appearance.motionChoice
        savedGraphicsApi = Graphics.api
        savedGraphicsFellBack = Graphics.fellBack
        savedGraphicsNote = Graphics.note

        // Keep tests offline, fast, and deterministic (10 ticks per slide instead of 125 software Skia frames)
        HERO_MS = HERO_TICK_MS * 10
        Appearance.tmdbEnabled = false
        Appearance.performance = PerformanceMode.Full
        Appearance.motionChoice = Motion.Full
        Graphics.setRuntimeStateForTest("OPENGL", didFallBack = false)
        DesktopLifecycle.windowFocus(true)
        DesktopLifecycle.windowMinimized(false)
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
        Appearance.performance = savedPerformance
        Appearance.motionChoice = savedMotionChoice
        Graphics.setRuntimeStateForTest(savedGraphicsApi, savedGraphicsFellBack, savedGraphicsNote)
        DesktopLifecycle.windowFocus(true)
        DesktopLifecycle.windowMinimized(false)
    }

    private fun fakeHeroItems(provider: String = "TestHeroProvider", prefix: String = "Hero"): List<LoadResponse> {
        val api = object : MainAPI() {
            override var name = provider
            override var mainUrl = "https://example.invalid"
        }
        val slug = provider.lowercase()
        return runBlocking {
            listOf(
                api.newMovieLoadResponse("First $prefix Title", "https://example.invalid/$slug/1", TvType.Movie, "video-1"),
                api.newMovieLoadResponse("Second $prefix Title", "https://example.invalid/$slug/2", TvType.Movie, "video-2"),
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

    @Test
    fun homeHeroPausesInLightMotionOffAndSoftwareRendererWhileAllowingManualSelection() {
        val items = fakeHeroItems()
        var heroCompositions = 0

        compose.mainClock.autoAdvance = false
        compose.setContent {
            FluentTheme {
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

        // 1. PerformanceMode.Light -> paused
        compose.runOnIdle { Appearance.performance = PerformanceMode.Light }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        val lightBaseline = heroCompositions
        compose.mainClock.advanceTimeBy(HERO_MS.toLong() * 2, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("First Hero Title").assertIsDisplayed()
        compose.onNodeWithText("Second Hero Title").assertDoesNotExist()
        assertEquals(lightBaseline, heroCompositions, "HomeHero must not tick or rotate in Light mode")

        // Manual selection still works in Light mode (and snaps immediately)
        compose.onNodeWithContentDescription("Second Hero Title").performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Second Hero Title").assertIsDisplayed()

        // Return to slide 0 for Motion.Off check
        compose.onNodeWithContentDescription("First Hero Title").performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("First Hero Title").assertIsDisplayed()

        // 2. Motion.Off -> paused
        compose.runOnIdle {
            Appearance.performance = PerformanceMode.Full
            Appearance.motionChoice = Motion.Off
        }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        val motionOffBaseline = heroCompositions
        compose.mainClock.advanceTimeBy(HERO_MS.toLong() * 2, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("First Hero Title").assertIsDisplayed()
        compose.onNodeWithText("Second Hero Title").assertDoesNotExist()
        assertEquals(motionOffBaseline, heroCompositions, "HomeHero must not tick or rotate in Motion.Off")

        // 3. SOFTWARE_FAST -> paused
        compose.runOnIdle {
            Appearance.motionChoice = Motion.Full
            Graphics.setRuntimeStateForTest("SOFTWARE_FAST", didFallBack = false)
        }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        val swBaseline = heroCompositions
        compose.mainClock.advanceTimeBy(HERO_MS.toLong() * 2, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("First Hero Title").assertIsDisplayed()
        compose.onNodeWithText("Second Hero Title").assertDoesNotExist()
        assertEquals(swBaseline, heroCompositions, "HomeHero must not tick or rotate in SOFTWARE_FAST")

        // Manual selection still works in SOFTWARE_FAST
        compose.onNodeWithContentDescription("Second Hero Title").performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Second Hero Title").assertIsDisplayed()
    }

    @Test
    fun skinHeroPausesInLightMotionOffAndSoftwareRendererWhileAllowingManualSelection() {
        val spec = requireNotNull(Skins.specOf(Skin.Netflix))
        val items = fakeHeroItems()
        var heroCompositions = 0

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

        // 1. PerformanceMode.Light -> paused
        compose.runOnIdle { Appearance.performance = PerformanceMode.Light }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        val lightBaseline = heroCompositions
        compose.mainClock.advanceTimeBy(HERO_MS.toLong() * 2, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("First Hero Title").assertIsDisplayed()
        compose.onNodeWithText("Second Hero Title").assertDoesNotExist()
        assertEquals(lightBaseline, heroCompositions, "SkinHero must not tick or rotate in Light mode")

        // 2. Motion.Off -> paused
        compose.runOnIdle {
            Appearance.performance = PerformanceMode.Full
            Appearance.motionChoice = Motion.Off
        }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        val motionOffBaseline = heroCompositions
        compose.mainClock.advanceTimeBy(HERO_MS.toLong() * 2, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("First Hero Title").assertIsDisplayed()
        compose.onNodeWithText("Second Hero Title").assertDoesNotExist()
        assertEquals(motionOffBaseline, heroCompositions, "SkinHero must not tick or rotate in Motion.Off")

        // 3. SOFTWARE_FAST -> paused
        compose.runOnIdle {
            Appearance.motionChoice = Motion.Full
            Graphics.setRuntimeStateForTest("SOFTWARE_FAST", didFallBack = false)
        }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        val swBaseline = heroCompositions
        compose.mainClock.advanceTimeBy(HERO_MS.toLong() * 2, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("First Hero Title").assertIsDisplayed()
        compose.onNodeWithText("Second Hero Title").assertDoesNotExist()
        assertEquals(swBaseline, heroCompositions, "SkinHero must not tick or rotate in SOFTWARE_FAST")

        // Manual marker selection still works in SOFTWARE_FAST
        compose.onNodeWithContentDescription("Second Hero Title").performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Second Hero Title").assertIsDisplayed()
    }

    @Test
    fun homeHeroResetsToFirstSlideWhenProviderChanges() {
        val items = mutableStateOf(fakeHeroItems("ProviderA", "Alpha"))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            FluentTheme {
                HomeHero(items.value, height = 460.dp, compact = true, width = 760.dp, scroll = { 0f })
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithContentDescription("Second Alpha Title").performClick()
        compose.mainClock.advanceTimeBy(500L, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithContentDescription("Second Alpha Title").assertIsSelected()

        compose.runOnIdle { items.value = fakeHeroItems("ProviderB", "Beta") }
        compose.mainClock.advanceTimeBy(500L, ignoreFrameDuration = true)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithContentDescription("First Beta Title").assertIsSelected()
        compose.onNodeWithText("First Beta Title").assertIsDisplayed()
    }

    @Test
    fun heroScrimMirrorsInRtlAndProgressSegmentRendersInRtlWithoutRecomposing() {
        assertNotEquals(
            heroHorizontalScrim(Color.Black, rtl = false),
            heroHorizontalScrim(Color.Black, rtl = true),
            "Hero horizontal scrim should mirror its gradient stops for RTL",
        )
        val progress = mutableFloatStateOf(0.25f)
        var compositions = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                SideEffect { compositions++ }
                Box(Modifier.width(34.dp)) {
                    HeroProgressSegment(active = true, progress = { progress.floatValue })
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(1, compositions)
        progress.floatValue = 0.75f
        compose.mainClock.advanceTimeByFrame()
        assertEquals(1, compositions)
    }
}
