package com.lagradost.desktop.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.platform.Graphics
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.player.MpvPlayer
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.Motion
import com.lagradost.desktop.ui.fluent.Upscaler
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LowEndOverrideUiTest {
    @get:Rule
    val compose = createComposeRule()

    private fun ensureRuntime() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-lowend-ui-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
    }

    @Test
    fun layoutAndControlItemsShowLowEndOverrideIndicatorsAndOpenPerformanceSettings() {
        ensureRuntime()
        val prevPerf = Appearance.performance
        val prevMotion = Appearance.motionChoice
        val prevHover = Appearance.hoverZoom
        val prevSeek = Appearance.seekPreviews
        val prevNav = SettingsNav.page
        try {
            Appearance.performance = PerformanceMode.Light
            Appearance.motionChoice = Motion.Full
            Appearance.hoverZoom = true
            Appearance.seekPreviews = true
            SettingsNav.page = null

            compose.setContent {
                FluentTheme {
                    Box(Modifier.fillMaxWidth().background(Fluent.colors.bg).padding(20.dp)) {
                        val layout = group("Layout") { layoutItems() }
                        val controls = group("Controls") { controlItems() }
                        val relevant = (layout.items + controls.items).filter {
                            it.title in setOf("Animations", "Zoom on hover", "Seek preview")
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            relevant.forEach { it.content() }
                        }
                    }
                }
            }

            compose.waitForIdle()
            compose.onNodeWithText("Reduced (Low-end PC)").assertIsDisplayed()
            compose.onNodeWithText("Low-end PC mode is active: animations are reduced even while Full is selected.").assertIsDisplayed()
            compose.onAllNodesWithText("Off (Low-end PC)").assertCountEquals(2)
            compose.onNodeWithText("Low-end PC mode is active: zoom on hover is paused while this preference stays saved.").assertIsDisplayed()
            compose.onNodeWithText("Low-end PC mode is active: seek preview is paused while this preference stays saved.").assertIsDisplayed()
            compose.onAllNodesWithText("Open Performance settings").assertCountEquals(3)

            System.getenv("CS3D_CAPTURE_DIR")?.let { dir ->
                captureScene("$dir/low_end_layout_and_controls.png", 960, 520) {
                    FluentTheme {
                        Box(Modifier.fillMaxWidth().background(Fluent.colors.bg).padding(24.dp)) {
                            val layout = group("Layout") { layoutItems() }
                            val controls = group("Controls") { controlItems() }
                            val relevant = (layout.items + controls.items).filter {
                                it.title in setOf("Animations", "Zoom on hover", "Seek preview")
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                relevant.forEach { it.content() }
                            }
                        }
                    }
                }
            }

            // Clicking Open Performance settings navigates to general
            compose.onAllNodesWithText("Open Performance settings")[0].performClick()
            compose.waitForIdle()
            assertEquals("general", SettingsNav.page)

            // Motion.Reduced and Motion.Off are unaffected by Low-end PC mode -> no Animations badge
            Appearance.motionChoice = Motion.Reduced
            compose.waitForIdle()
            compose.onNodeWithText("Reduced (Low-end PC)").assertDoesNotExist()
            compose.onNodeWithText("Low-end PC mode is active: animations are reduced even while Full is selected.").assertDoesNotExist()

            Appearance.motionChoice = Motion.Off
            compose.waitForIdle()
            compose.onNodeWithText("Reduced (Low-end PC)").assertDoesNotExist()

            // Turning hoverZoom and seekPreviews off clears their override badges
            Appearance.hoverZoom = false
            Appearance.seekPreviews = false
            compose.waitForIdle()
            compose.onAllNodesWithText("Off (Low-end PC)").assertCountEquals(0)
            compose.onAllNodesWithText("Open Performance settings").assertCountEquals(0)

            // Re-enable preferences and switch to Full mode -> badges disappear while saved prefs stay true/Full
            Appearance.motionChoice = Motion.Full
            Appearance.hoverZoom = true
            Appearance.seekPreviews = true
            Appearance.performance = PerformanceMode.Full
            compose.waitForIdle()
            compose.onNodeWithText("Reduced (Low-end PC)").assertDoesNotExist()
            compose.onAllNodesWithText("Off (Low-end PC)").assertCountEquals(0)
            assertEquals(Motion.Full, Appearance.motionChoice)
            assertTrue(Appearance.hoverZoom)
            assertTrue(Appearance.seekPreviews)
        } finally {
            Appearance.performance = prevPerf
            Appearance.motionChoice = prevMotion
            Appearance.hoverZoom = prevHover
            Appearance.seekPreviews = prevSeek
            SettingsNav.page = prevNav
        }
    }

    @Test
    fun videoItemsShowsSmoothMotionOverrideAndDispatchesUpscalerLive() {
        ensureRuntime()
        val prevApi = Graphics.api
        val prevFellBack = Graphics.fellBack
        val prevNote = Graphics.note
        val prevPerf = Appearance.performance
        val prevSmooth = Appearance.smoothMotion
        val prevUpscaler = Appearance.upscaler
        val prevNative = Appearance.nativePlayer
        val prevNav = SettingsNav.page
        val prevActive = MpvPlayer.active
        val prevDispatch = upscalerLiveDispatchOverride
        try {
            Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false)
            Appearance.performance = PerformanceMode.Light
            Appearance.smoothMotion = true
            Appearance.upscaler = Upscaler.Off
            Appearance.nativePlayer = true
            SettingsNav.page = null
            MpvPlayer.active = null

            val liveDispatches = AtomicInteger(0)
            upscalerLiveDispatchOverride = { liveDispatches.incrementAndGet() }

            compose.setContent {
                FluentTheme {
                    Box(Modifier.fillMaxWidth().background(Fluent.colors.bg).padding(20.dp)) {
                        val video = group("Video") { videoItems() }
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            video.items.forEach { it.content() }
                        }
                    }
                }
            }

            compose.waitForIdle()
            compose.onNodeWithText("Off (Low-end PC)").assertIsDisplayed()
            compose.onNodeWithText("Low-end PC mode is active: smooth motion is paused while this preference stays saved.").assertIsDisplayed()
            compose.onNodeWithText("Open Performance settings").assertIsDisplayed()

            compose.onNodeWithText("Open Performance settings").performClick()
            compose.waitForIdle()
            assertEquals("general", SettingsNav.page)

            // Changing Upscaling saves Appearance.upscaler and dispatches live apply
            applyUpscalerChoice(Upscaler.Sharp)
            assertEquals(Upscaler.Sharp, Appearance.upscaler)
            assertEquals(1, liveDispatches.get())

            // Default ioTask path with no active session does not throw
            upscalerLiveDispatchOverride = null
            applyUpscalerChoice(Upscaler.Fsr)
            assertEquals(Upscaler.Fsr, Appearance.upscaler)

            // Turning Smooth motion off removes its override indicator
            Appearance.smoothMotion = false
            compose.waitForIdle()
            compose.onNodeWithText("Off (Low-end PC)").assertDoesNotExist()
            compose.onNodeWithText("Open Performance settings").assertDoesNotExist()
        } finally {
            upscalerLiveDispatchOverride = prevDispatch
            MpvPlayer.active = prevActive
            Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote)
            Appearance.performance = prevPerf
            Appearance.smoothMotion = prevSmooth
            Appearance.upscaler = prevUpscaler
            Appearance.nativePlayer = prevNative
            SettingsNav.page = prevNav
        }
    }

    @Test
    fun quickSettingsReusesOverriddenCardsAndNavigatesToPerformance() {
        ensureRuntime()
        val prevPerf = Appearance.performance
        val prevMotion = Appearance.motionChoice
        val prevHover = Appearance.hoverZoom
        val prevSmooth = Appearance.smoothMotion
        val prevNav = SettingsNav.page
        try {
            Appearance.performance = PerformanceMode.Light
            Appearance.motionChoice = Motion.Full
            Appearance.hoverZoom = true
            Appearance.smoothMotion = true
            SettingsNav.page = null

            compose.setContent {
                FluentTheme {
                    Box(Modifier.fillMaxWidth().background(Fluent.colors.bg).padding(20.dp)) {
                        val quick = quickItems()
                        assertEquals(
                            listOf("App mode", "Animations", "Zoom on hover", "Poster size",
                                "Hide spoilers in episode lists", "Autoplay next episode", "Smooth motion"),
                            quick.map { it.title },
                        )
                        QuickSettingsRows(quick)
                    }
                }
            }

            compose.waitForIdle()
            compose.onNodeWithText("Reduced (Low-end PC)").assertIsDisplayed()
            compose.onNodeWithText("Low-end PC mode is active: animations are reduced even while Full is selected").assertIsDisplayed()
            compose.onAllNodesWithText("Off (Low-end PC)").assertCountEquals(2)
            compose.onNodeWithText("Low-end PC mode is active: zoom on hover is paused while this preference stays saved").assertIsDisplayed()
            compose.onNodeWithText("Low-end PC mode is active: smooth motion is paused while this preference stays saved").assertIsDisplayed()
            compose.onAllNodesWithText("Open Performance settings").assertCountEquals(1)

            System.getenv("CS3D_CAPTURE_DIR")?.let { dir ->
                captureScene("$dir/low_end_quick_settings.png", 960, 820) {
                    FluentTheme {
                        Box(Modifier.fillMaxWidth().background(Fluent.colors.bg).padding(24.dp)) {
                            val quick = quickItems()
                            QuickSettingsRows(quick)
                        }
                    }
                }
            }

            compose.onNodeWithText("Open Performance settings").performClick()
            compose.waitForIdle()
            assertEquals("general", SettingsNav.page)

            compose.runOnIdle {
                Appearance.motionChoice = Motion.Reduced
                Appearance.hoverZoom = false
                Appearance.smoothMotion = false
            }
            compose.onNodeWithText("Open Performance settings").assertDoesNotExist()
        } finally {
            Appearance.performance = prevPerf
            Appearance.motionChoice = prevMotion
            Appearance.hoverZoom = prevHover
            Appearance.smoothMotion = prevSmooth
            SettingsNav.page = prevNav
        }
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    private fun captureScene(path: String, width: Int, height: Int, content: @androidx.compose.runtime.Composable () -> Unit) {
        val scene = androidx.compose.ui.ImageComposeScene(width = width, height = height, content = content)
        try {
            val image = scene.render(0L)
            val data = image.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG) ?: return
            java.io.File(path).parentFile?.mkdirs()
            java.io.File(path).writeBytes(data.bytes)
        } finally {
            scene.close()
        }
    }
}
