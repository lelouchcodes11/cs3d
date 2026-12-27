package com.lagradost.desktop.ui.fluent

import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.ui.screens.details.moreLikeThisRows
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScrollHoverAndLazyListTest {
    @get:Rule
    val compose = createComposeRule()

    private fun sampleCard(i: Int, url: String = "https://example.test/title/$i"): SearchResponse =
        object : SearchResponse {
            override val name: String = "Sample Title $i"
            override val url: String = url
            override val apiName: String = ""
            override var type: TvType? = TvType.Movie
            override var posterUrl: String? = null
            override var posterHeaders: Map<String, String>? = null
            override var id: Int? = i
            override var quality: SearchQuality? = null
            override var score: Score? = null
        }

    @Test
    fun wheelDiagnosticsKeepTheNewestSixtySamplesInOrder() {
        val deltas = List(72) { it - 20.25f }
        deltas.forEach(WheelLog::add)
        val samples = WheelLog.text().split(' ')
        val expected = deltas.takeLast(60).map { String.format(java.util.Locale.ROOT, "%+.2f", it) }
        assertEquals(expected, samples.map { it.substringBefore('@') })
        assertTrue(samples.all { it.substringAfter('@').toLongOrNull() != null })
    }

    @Test
    fun posterTracksOverlappingEventsAndStopsHoverDuringWheelGlides() = kotlinx.coroutines.runBlocking {
        val previous = ScrollActivity.active
        val source = PosterInteractions()
        try {
            ScrollActivity.active = false
            val first = HoverInteraction.Enter()
            val second = HoverInteraction.Enter()
            val focus = FocusInteraction.Focus()
            val press = PressInteraction.Press(Offset.Zero)
            source.emit(first)
            assertTrue(source.tryEmit(second))
            source.emit(HoverInteraction.Exit(first))
            source.emit(focus)
            source.emit(press)
            assertTrue(source.hovered && source.pressed && source.focused.value)
            ScrollActivity.active = true
            assertFalse(source.hovered)
            assertEquals(0, com.lagradost.desktop.ui.components.requestCrossfade(160))
            assertTrue(source.tryEmit(PressInteraction.Cancel(press)))
            assertFalse(source.pressed)
            assertTrue(source.focused.value)
            ScrollActivity.active = false
            assertTrue(source.hovered)
            assertEquals(160, com.lagradost.desktop.ui.components.requestCrossfade(160))
            source.emit(HoverInteraction.Exit(second))
            source.emit(FocusInteraction.Unfocus(focus))
            assertFalse(source.hovered || source.focused.value)
        } finally {
            ScrollActivity.active = previous
        }
    }

    @Test
    fun posterMotionIsAllocatedOnDemandAndReleasedAfterExit() {
        val previous = Appearance.performance
        val previousMotion = Appearance.motionChoice
        try {
            Appearance.performance = PerformanceMode.Smooth
            Appearance.motionChoice = Motion.Full
            val hover = mutableStateOf(false)
            var normal: PosterMotion? = null
            var skin: PosterMotion? = null
            compose.setContent {
                normal = rememberPosterMotion(hover.value, false, skin = false)
                skin = rememberPosterMotion(hover.value, false, skin = true)
            }
            compose.runOnIdle {
                assertTrue(normal == null && skin == null)
                hover.value = true
            }
            compose.runOnIdle {
                assertTrue(normal?.showing == true && skin?.showing == true)
                hover.value = false
            }
            compose.runOnIdle {
                assertTrue(normal == null && skin == null)
                Appearance.performance = PerformanceMode.Light
                hover.value = true
            }
            // Light mode keeps smooth single-card info fade without hover zoom
            compose.runOnIdle {
                assertTrue(normal?.showing == true && skin?.showing == true)
                assertEquals(1f, normal?.lift?.value)
                assertEquals(1f, skin?.lift?.value)
                hover.value = false
            }
            compose.runOnIdle {
                assertTrue(normal == null && skin == null)
                Appearance.motionChoice = Motion.Off
                hover.value = true
            }
            compose.runOnIdle { assertTrue(normal == null && skin == null) }
        } finally {
            Appearance.performance = previous
            Appearance.motionChoice = previousMotion
        }
    }

    @Test
    fun collectIsHoveredWhenStillAsStateSuppressesHoverDuringScrollAndSkipsUnrelatedCards() {
        val prevScroll = ScrollActivity.active
        try {
            ScrollActivity.active = true
            val sourceA = MutableInteractionSource()
            val sourceB = MutableInteractionSource()
            var hoveredA = false
            var hoveredB = false
            var compositionsB = 0

            compose.setContent {
                FluentTheme {
                    Column {
                        HoverProbe(sourceA) { hoveredA = it }
                        HoverProbe(sourceB, onCompose = { compositionsB++ }) { hoveredB = it }
                    }
                }
            }
            compose.waitForIdle()
            val baselineB = compositionsB

            // Pointer enters card A while wheel glide is active: hover must stay suppressed
            sourceA.tryEmit(HoverInteraction.Enter())
            compose.waitForIdle()
            assertFalse(hoveredA, "Hovered card must suppress hover while ScrollActivity.active is true")
            assertFalse(hoveredB, "Non-hovered card must remain unhovered")

            // Wheel glide stops: card A becomes hovered, card B must not recompose
            ScrollActivity.active = false
            compose.waitForIdle()
            assertTrue(hoveredA, "Hovered card must activate hover once ScrollActivity.active becomes false")
            assertFalse(hoveredB, "Non-hovered card must remain unhovered")
            assertEquals(
                baselineB,
                compositionsB,
                "Non-hovered card must not recompose when ScrollActivity.active toggles",
            )

            // Wheel glide resumes: card A suppresses hover again, card B still does not recompose
            ScrollActivity.active = true
            compose.waitForIdle()
            assertFalse(hoveredA, "Hovered card must suppress hover again when scrolling resumes")
            assertEquals(
                baselineB,
                compositionsB,
                "Non-hovered card must still not recompose when scrolling resumes",
            )
        } finally {
            ScrollActivity.active = prevScroll
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun posterCardAndSkinPosterCardSuppressHoverWhileScrollingAndRespectLowEndMode() {
        val prevScroll = ScrollActivity.active
        val prevPerf = Appearance.performance
        val prevHoverZoom = Appearance.hoverZoom
        val prevMotion = Appearance.motionChoice
        try {
            ScrollActivity.active = true
            Appearance.performance = PerformanceMode.Smooth
            Appearance.hoverZoom = true
            Appearance.motionChoice = Motion.Full
            compose.mainClock.autoAdvance = false

            val card = sampleCard(1)
            compose.setContent {
                FluentTheme {
                    Column {
                        PosterCard(
                            item = card,
                            onClick = {},
                            width = 180.dp,
                            modifier = Modifier.testTag("poster-card"),
                        )
                        SkinPosterCard(
                            item = card,
                            onClick = {},
                            width = 180.dp,
                            modifier = Modifier.testTag("skin-card"),
                        )
                    }
                }
            }
            compose.mainClock.advanceTimeByFrame()

            // Hover both cards while ScrollActivity.active is true
            compose.onNodeWithTag("poster-card").performMouseInput { moveTo(Offset(40f, 40f)) }
            compose.mainClock.advanceTimeBy(250L)
            compose.mainClock.advanceTimeByFrame()

            // Low-end PC mode keeps hover zoom disabled
            Appearance.performance = PerformanceMode.Light
            assertFalse(Appearance.hoverZoomOn, "Low-end PC mode must keep hoverZoomOn disabled")

            // Stop scrolling and advance animation frames: no crashes in draw-phase graphicsLayer
            ScrollActivity.active = false
            repeat(6) {
                compose.mainClock.advanceTimeBy(16L)
                compose.mainClock.advanceTimeByFrame()
            }

            compose.onNodeWithTag("skin-card").performMouseInput { moveTo(Offset(40f, 40f)) }
            repeat(6) {
                compose.mainClock.advanceTimeBy(16L)
                compose.mainClock.advanceTimeByFrame()
            }
        } finally {
            ScrollActivity.active = prevScroll
            Appearance.performance = prevPerf
            Appearance.hoverZoom = prevHoverZoom
            Appearance.motionChoice = prevMotion
        }
    }

    @Test
    fun moreLikeThisRowsComposesOnlyVisibleRowsLazily() {
        val prevMotion = Appearance.motionChoice
        try {
            Appearance.motionChoice = Motion.Off
            val cards = (1..60).map { sampleCard(it) }
            val composedUrls = HashSet<String>()

            compose.setContent {
                FluentTheme {
                    Box(Modifier.size(800.dp, 400.dp)) {
                        LazyColumn(Modifier.size(800.dp, 400.dp)) {
                            moreLikeThisRows(
                                title = "Test Show",
                                cards = cards,
                                minWidth = 160.dp,
                                pageWidth = 800.dp,
                                gutter = 24.dp,
                                open = {},
                                menu = { card ->
                                    composedUrls.add(card.url)
                                    val entries: () -> List<MenuEntry> = { emptyList() }
                                    entries
                                },
                            )
                        }
                    }
                }
            }
            compose.waitForIdle()

            assertTrue(composedUrls.isNotEmpty(), "Expected visible rows of moreLikeThisRows to compose")
            assertTrue(
                composedUrls.size < cards.size / 2,
                "Expected lazy row emission to compose only visible rows, but composed ${composedUrls.size} of ${cards.size} cards",
            )
        } finally {
            Appearance.motionChoice = prevMotion
        }
    }

    @Test
    fun duplicateKeysNeverReplaceOriginalExtensionKeysWithNumberedSuffixes() {
        val input = listOf("a", "a", "a#1", "a#2", "a", "a#1", "a#1#1")
        val keyed = withUniqueKeys(input) { it }
        assertEquals(listOf("a", "a#3", "a#1", "a#2", "a#4", "a#1#2", "a#1#1"), keyed.map { it.first })
        assertEquals(input, keyed.map { it.second })
    }

    @Test
    fun withUniqueKeysPreservesStableKeysAndDisambiguatesDuplicates() {
        val input = listOf("a", "b", "a", "c", "a", "b")
        val keyed = withUniqueKeys(input) { "k:$it" }
        assertEquals(
            listOf("k:a", "k:b", "k:a#1", "k:c", "k:a#2", "k:b#1"),
            keyed.map { it.first },
        )
        assertEquals(input, keyed.map { it.second })
        assertEquals(keyed.size, keyed.map { it.first }.toSet().size, "All generated keys must be unique")
    }
}

@Composable
private fun HoverProbe(
    source: MutableInteractionSource,
    onCompose: () -> Unit = {},
    onHovered: (Boolean) -> Unit,
) {
    SideEffect { onCompose() }
    val hovered by source.collectIsHoveredWhenStillAsState()
    onHovered(hovered)
    Box(Modifier.size(20.dp))
}
