package com.lagradost.desktop.ui.screens.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.ui.player.CustomDecoder
import com.lagradost.cloudstream3.ui.player.ExtractorLinkGenerator
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.subtitles.DEFAULT_SUBTITLE_SIZE
import com.lagradost.cloudstream3.ui.subtitles.DEF_SUBS_ELEVATION
import com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.player.SubtitleStyler
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.screens.settings.SubtitlePreview
import com.lagradost.desktop.ui.screens.settings.SubtitleStyleEditor
import com.lagradost.desktop.ui.screens.settings.subtitlePreviewVerticalPadding
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubtitlePositionControlsTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var savedStyle: SaveCaptionStyle
    private var savedUniversal: Boolean = false

    private fun ensureBootstrapped() {
        if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || ContextImpl.appResourceTable == null) {
            val dir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir
            else File.createTempFile("subtitle-pos-test", "").also { it.delete(); it.mkdirs(); it.deleteOnExit() }
            DesktopBootstrap.init(dir)
        }
    }

    private fun createSession(): PlayerSession {
        var session: PlayerSession? = null
        EventQueue.invokeAndWait {
            session = PlayerSession(
                vm = PlayerGeneratorViewModel(),
                generator = ExtractorLinkGenerator(emptyList(), emptyList()),
                index = 0,
                sync = SyncViewModel(),
                exit = {},
            )
        }
        return session!!
    }

    @Before
    fun setUp() {
        ensureBootstrapped()
        savedStyle = SubtitlesFragment.subtitleStyleState.value
        savedUniversal = Appearance.subtitleUniversal
        SubtitlesFragment.subtitleStyleState.value = SubtitlesFragment.defaultSubtitleStyle.copy(
            fixedTextSize = DEFAULT_SUBTITLE_SIZE,
            alignment = null,
            elevation = DEF_SUBS_ELEVATION,
        )
        Appearance.subtitleUniversal = false
    }

    @After
    fun tearDown() {
        SubtitlesFragment.subtitleStyleState.value = savedStyle
        Appearance.subtitleUniversal = savedUniversal
    }

    @Test
    fun subtitlePreviewVerticalPaddingAppliesEdgeByAlignmentAndClamps() {
        // Top alignments (7..9) apply elevation to the top edge
        for (a in 7..9) {
            val (top, bottom) = subtitlePreviewVerticalPadding(a, 120)
            assertEquals(20.dp, top, "alignment=$a should pad top")
            assertEquals(0.dp, bottom, "alignment=$a should not pad bottom")
        }
        // Middle alignments (4..6) keep zero vertical offset
        for (a in 4..6) {
            val (top, bottom) = subtitlePreviewVerticalPadding(a, 240)
            assertEquals(0.dp, top, "alignment=$a should not pad top")
            assertEquals(0.dp, bottom, "alignment=$a should not pad bottom")
        }
        // Bottom alignments (1..3 and null/Automatic) apply elevation to the bottom edge
        for (a in listOf(null, 1, 2, 3)) {
            val (top, bottom) = subtitlePreviewVerticalPadding(a, 120)
            assertEquals(0.dp, top, "alignment=$a should not pad top")
            assertEquals(20.dp, bottom, "alignment=$a should pad bottom")
        }
        // Maximum elevation (400) is clamped to keep text inside the 150.dp box
        val (clampedTop, _) = subtitlePreviewVerticalPadding(CustomDecoder.SSA_ALIGNMENT_TOP_CENTER, 400)
        assertEquals(60.dp, clampedTop)
        val (_, clampedBottom) = subtitlePreviewVerticalPadding(CustomDecoder.SSA_ALIGNMENT_BOTTOM_CENTER, 400)
        assertEquals(60.dp, clampedBottom)
    }

    @Test
    fun subtitlePreviewMovesTopAlignedTextDownwardAndKeepsMiddleCentered() {
        val styleState = androidx.compose.runtime.mutableStateOf(
            SubtitlesFragment.defaultSubtitleStyle.copy(
                alignment = CustomDecoder.SSA_ALIGNMENT_TOP_CENTER,
                elevation = 0,
            ),
        )
        compose.setContent {
            FluentTheme {
                Box(Modifier.width(400.dp)) {
                    SubtitlePreview(styleState.value)
                }
            }
        }
        compose.waitForIdle()
        val topAtZero = compose.onNodeWithText("Subtitles look like this.", substring = true)
            .getUnclippedBoundsInRoot().top

        styleState.value = styleState.value.copy(elevation = 180)
        compose.waitForIdle()
        val topAt180 = compose.onNodeWithText("Subtitles look like this.", substring = true)
            .getUnclippedBoundsInRoot().top
        assertTrue(topAt180 > topAtZero + 20.dp, "Expected top-aligned preview to move downward ($topAtZero -> $topAt180)")

        // Middle center stays vertically centered regardless of elevation
        styleState.value = styleState.value.copy(alignment = CustomDecoder.SSA_ALIGNMENT_MIDDLE_CENTER, elevation = 0)
        compose.waitForIdle()
        val midAtZero = compose.onNodeWithText("Subtitles look like this.", substring = true)
            .getUnclippedBoundsInRoot().top

        styleState.value = styleState.value.copy(elevation = 300)
        compose.waitForIdle()
        val midAt300 = compose.onNodeWithText("Subtitles look like this.", substring = true)
            .getUnclippedBoundsInRoot().top
        assertEquals(midAtZero, midAt300, "Middle-aligned preview must stay vertically centered")
    }

    @Test
    fun playerSessionLiveMutatorsUpdateStylePersistAndEmitMpvProperties() {
        val session = createSession()
        val applied = AtomicReference<SaveCaptionStyle?>()
        val latch = CountDownLatch(1)
        val listener: (SaveCaptionStyle) -> Unit = { style ->
            applied.set(style)
            latch.countDown()
        }
        SubtitlesFragment.applyStyleEvent += listener
        try {
            session.changeSubtitleAlignment(CustomDecoder.SSA_ALIGNMENT_TOP_CENTER)
            session.changeSubtitleElevation(80)

            assertEquals(CustomDecoder.SSA_ALIGNMENT_TOP_CENTER, SubtitlesFragment.subtitleStyleState.value.alignment)
            assertEquals(80, SubtitlesFragment.subtitleStyleState.value.elevation)

            assertTrue(latch.await(1, TimeUnit.SECONDS), "Debounced applyStyleEvent should fire within 1s")
            val emitted = applied.get()
            assertNotNull(emitted)
            assertEquals(CustomDecoder.SSA_ALIGNMENT_TOP_CENTER, emitted.alignment)
            assertEquals(80, emitted.elevation)

            val props = SubtitleStyler.properties(emitted).toMap()
            assertEquals("center", props["sub-align-x"])
            assertEquals("top", props["sub-align-y"])
            assertEquals("82", props["sub-margin-y"])
        } finally {
            SubtitlesFragment.applyStyleEvent -= listener
        }
    }

    @Test
    fun subtitleTimingPageAlignmentGridAutoPillNoticeAndReset() {
        val session = createSession()
        val applied = AtomicReference<SaveCaptionStyle?>()
        val universalLatch = CountDownLatch(1)
        val listener: (SaveCaptionStyle) -> Unit = { style ->
            applied.set(style)
            if (Appearance.subtitleUniversal) universalLatch.countDown()
        }
        SubtitlesFragment.applyStyleEvent += listener
        try {
            compose.setContent {
                FluentTheme {
                    Box(Modifier.width(360.dp)) {
                        SubtitleTimingPage(session, onDelayEditing = {})
                    }
                }
            }
            compose.waitForIdle()

            // Inline ASS/SSA warning is visible when subtitleUniversal is false
            compose.onNodeWithText("ASS and SSA subtitles keep their own position in Subtitle's own mode.").assertIsDisplayed()
            compose.onNodeWithText("Switch to Universal").assertIsDisplayed()

            // Selecting Top center updates alignment state and label
            compose.onNodeWithContentDescription("Top center").performClick()
            compose.waitForIdle()
            assertEquals(CustomDecoder.SSA_ALIGNMENT_TOP_CENTER, SubtitlesFragment.subtitleStyleState.value.alignment)
            compose.onNodeWithContentDescription("Top center").assertIsSelected()
            compose.onNodeWithText("Top center").assertIsDisplayed()

            // Updating elevation via session reflects in UI and makes Reset available
            session.changeSubtitleElevation(120)
            compose.waitForIdle()
            compose.onNodeWithText("120").assertIsDisplayed()

            // Clicking Switch to Universal enables Universal mode, hides notice, and invokes applyStyleEvent
            compose.onNodeWithText("Switch to Universal").performClick()
            compose.waitForIdle()
            assertTrue(Appearance.subtitleUniversal, "Clicking Switch to Universal must enable Appearance.subtitleUniversal")
            assertEquals(0, compose.onAllNodesWithText("Switch to Universal").fetchSemanticsNodes().size)
            assertTrue(universalLatch.await(1, TimeUnit.SECONDS), "Switching to Universal must re-invoke applyStyleEvent")

            // Clicking Auto sets alignment back to null
            compose.onNodeWithContentDescription("Automatic alignment").performClick()
            compose.waitForIdle()
            assertNull(SubtitlesFragment.subtitleStyleState.value.alignment)
            compose.onNodeWithText("Automatic").assertIsDisplayed()

            // Set non-default alignment + size + delay + elevation, then click Reset
            session.setSubtitleDelay(200)
            session.changeSubtitleSize(30f)
            session.changeSubtitleAlignment(CustomDecoder.SSA_ALIGNMENT_TOP_RIGHT)
            session.changeSubtitleElevation(160)
            compose.waitForIdle()

            compose.onNodeWithText("Reset").performClick()
            compose.waitForIdle()
            assertEquals(0L, session.subtitleDelayMs)
            assertEquals(DEFAULT_SUBTITLE_SIZE, SubtitlesFragment.subtitleStyleState.value.fixedTextSize)
            assertNull(SubtitlesFragment.subtitleStyleState.value.alignment)
            assertEquals(DEF_SUBS_ELEVATION, SubtitlesFragment.subtitleStyleState.value.elevation)
        } finally {
            SubtitlesFragment.applyStyleEvent -= listener
        }
    }

    @Test
    fun subtitleStyleEditorDisplaysInlineAssWarningAndHidesOnSwitch() {
        val universalLatch = CountDownLatch(1)
        val listener: (SaveCaptionStyle) -> Unit = {
            if (Appearance.subtitleUniversal) universalLatch.countDown()
        }
        SubtitlesFragment.applyStyleEvent += listener
        try {
            compose.setContent {
                FluentTheme {
                    Column(Modifier.width(640.dp).verticalScroll(rememberScrollState()).padding(12.dp)) {
                        SubtitleStyleEditor()
                    }
                }
            }
            compose.waitForIdle()

            assertFalse(Appearance.subtitleUniversal)
            compose.onNodeWithText("ASS and SSA subtitles keep their own position in Subtitle's own mode.")
                .performScrollTo()
                .assertIsDisplayed()
            compose.onNodeWithText("Switch to Universal")
                .performScrollTo()
                .performClick()
            compose.waitForIdle()

            assertTrue(Appearance.subtitleUniversal)
            assertEquals(0, compose.onAllNodesWithText("Switch to Universal").fetchSemanticsNodes().size)
            assertTrue(universalLatch.await(1, TimeUnit.SECONDS), "Switching to Universal in SubtitleStyleEditor must re-invoke applyStyleEvent")
        } finally {
            SubtitlesFragment.applyStyleEvent -= listener
        }
    }

    @Test
    fun playerMenuSubtitlesPageOpensTimingSizeAndPositionPage() {
        val session = createSession()
        val pageState = androidx.compose.runtime.mutableStateOf<MenuPage?>(MenuPage.Subtitles)
        compose.setContent {
            FluentTheme {
                pageState.value?.let { current ->
                    PlayerMenu(
                        s = session,
                        page = current,
                        onPage = { pageState.value = it },
                        maxHeight = 640.dp,
                    )
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Timing, size, and position").assertIsDisplayed().performClick()
        compose.waitForIdle()

        assertEquals(MenuPage.SubtitleTiming, pageState.value)
        compose.onNodeWithText("Delay").assertIsDisplayed()
        compose.onNodeWithText("Size").assertIsDisplayed()
        compose.onNodeWithText("Position").assertIsDisplayed()
        compose.onNodeWithText("Elevation").assertIsDisplayed()
    }

    @Test
    fun captureVisualVerificationScreenshotsWhenRequested() {
        if (System.getenv("CAPTURE_SUBTITLE_SCREENSHOTS") != "true") return
        val session = createSession()
        SubtitlesFragment.subtitleStyleState.value = SubtitlesFragment.defaultSubtitleStyle.copy(
            fixedTextSize = 17f,
            alignment = CustomDecoder.SSA_ALIGNMENT_TOP_CENTER,
            elevation = 80,
        )
        Appearance.subtitleUniversal = false

        renderSceneToPng(420, 820, File("/tmp/player_menu_timing_position.png")) {
            FluentTheme {
                Box(Modifier.padding(24.dp)) {
                    PlayerMenu(
                        s = session,
                        page = MenuPage.SubtitleTiming,
                        onPage = {},
                        maxHeight = 760.dp,
                    )
                }
            }
        }

        val topStyle = SubtitlesFragment.defaultSubtitleStyle.copy(
            alignment = CustomDecoder.SSA_ALIGNMENT_TOP_CENTER,
            elevation = 160,
        )
        val middleStyle = SubtitlesFragment.defaultSubtitleStyle.copy(
            alignment = CustomDecoder.SSA_ALIGNMENT_MIDDLE_CENTER,
            elevation = 160,
        )
        val bottomStyle = SubtitlesFragment.defaultSubtitleStyle.copy(
            alignment = CustomDecoder.SSA_ALIGNMENT_BOTTOM_CENTER,
            elevation = 160,
        )
        renderSceneToPng(540, 560, File("/tmp/subtitle_preview_positions.png")) {
            FluentTheme {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp),
                ) {
                    SubtitlePreview(topStyle)
                    SubtitlePreview(middleStyle)
                    SubtitlePreview(bottomStyle)
                }
            }
        }
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    private fun renderSceneToPng(width: Int, height: Int, out: File, content: @androidx.compose.runtime.Composable () -> Unit) {
        val scene = androidx.compose.ui.ImageComposeScene(
            width = width,
            height = height,
            density = androidx.compose.ui.unit.Density(1f),
            content = content,
        )
        try {
            scene.render(0L)
            val image = scene.render(1_000_000_000L)
            val data = image.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)
                ?: error("Failed to encode PNG")
            out.writeBytes(data.bytes)
        } finally {
            scene.close()
        }
    }
}
