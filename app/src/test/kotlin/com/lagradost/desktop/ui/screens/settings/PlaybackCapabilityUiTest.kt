package com.lagradost.desktop.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.platform.Graphics
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.platform.RenderChoice
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.Upscaler
import com.lagradost.desktop.ui.screens.player.NativeVideo
import com.lagradost.desktop.ui.screens.player.PlayerSurface
import com.lagradost.desktop.ui.screens.player.UpscalingPage
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackCapabilityUiTest {
    @get:Rule
    val compose = createComposeRule()

    private fun ensureRuntime() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-playback-ui-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
    }

    @Test
    fun performanceSettingsPersistsRestartPromptAcrossTabSwitchesAndOffersRetryDirect3D() {
        ensureRuntime()
        val prevApi = Graphics.api
        val prevFellBack = Graphics.fellBack
        val prevNote = Graphics.note
        val prevRestart = Graphics.restartRequired
        val prevChoice = Graphics.choice()
        val prevState = Graphics.readState()
        val prevPerf = Appearance.performance
        val prevNav = SettingsNav.page
        try {
            Graphics.setChoice(RenderChoice.OpenGL)
            Graphics.writeState(Graphics.State(level = 1, pending = 2))
            Graphics.setRuntimeStateForTest("OPENGL", didFallBack = true, needsRestart = false)
            Appearance.performance = PerformanceMode.Light

            var showPerformance by mutableStateOf(true)
            compose.setContent {
                FluentTheme {
                    Box(Modifier.fillMaxWidth().background(Fluent.colors.bg).padding(20.dp)) {
                        if (showPerformance) {
                            val g = group("Performance") { performanceItems() }
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                g.items.forEach { it.content() }
                            }
                        } else {
                            Box(Modifier.fillMaxWidth())
                        }
                    }
                }
            }

            compose.waitForIdle()
            compose.onNodeWithText("Safe graphics fallback").assertIsDisplayed()
            compose.onNodeWithText("Retry Direct3D").assertIsDisplayed()
            compose.onNodeWithText("Heavy Anime4K upscalers warn while Low-end PC mode is active.").assertIsDisplayed()
            compose.onNodeWithText("Video & upscaling status").assertIsDisplayed()
            compose.onNodeWithText("Restart now").assertDoesNotExist()

            // Click Retry Direct3D -> sets restartRequired and shows Restart now
            compose.onNodeWithText("Retry Direct3D").performClick()
            compose.waitForIdle()
            assertTrue(Graphics.restartRequired)
            assertEquals(RenderChoice.Auto, Graphics.choice())
            compose.onNodeWithText("Restart now").assertIsDisplayed()

            // Simulate switching away from General > Performance and coming back
            showPerformance = false
            compose.waitForIdle()
            compose.onNodeWithText("Restart now").assertDoesNotExist()

            showPerformance = true
            compose.waitForIdle()
            compose.onNodeWithText("Restart now").assertIsDisplayed()

            System.getenv("CS3D_CAPTURE_DIR")?.let { dir ->
                captureScene("$dir/performance_settings_fallback.png", 960, 480) {
                    FluentTheme {
                        Box(Modifier.fillMaxWidth().background(Fluent.colors.bg).padding(24.dp)) {
                            val g = group("Performance") { performanceItems() }
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                g.items.forEach { it.content() }
                            }
                        }
                    }
                }
            }
        } finally {
            Graphics.setChoice(prevChoice)
            Graphics.writeState(prevState)
            Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote, needsRestart = prevRestart)
            Appearance.performance = prevPerf
            SettingsNav.page = prevNav
        }
    }

    @Test
    fun lookSettingsShowsInactiveUpscalerActionLowEndWarningAndSafeGraphicsLink() {
        ensureRuntime()
        val prevApi = Graphics.api
        val prevFellBack = Graphics.fellBack
        val prevNote = Graphics.note
        val prevRestart = Graphics.restartRequired
        val prevNative = Appearance.nativePlayer
        val prevUpscaler = Appearance.upscaler
        val prevPerf = Appearance.performance
        val prevNav = SettingsNav.page
        val prevWinOverride = DesktopPlatform.isWindowsOverrideForTest
        val prevBroken = NativeVideo.broken
        try {
            DesktopPlatform.isWindowsOverrideForTest = true
            NativeVideo.broken = false
            Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false, needsRestart = false)
            Appearance.nativePlayer = false
            Appearance.upscaler = Upscaler.Anime4kA
            Appearance.performance = PerformanceMode.Light
            SettingsNav.page = null

            var forceRefresh by mutableStateOf(0)
            compose.setContent {
                FluentTheme {
                    forceRefresh // read to recompose when test updates non-observable Graphics.api
                    Box(Modifier.fillMaxWidth().background(Fluent.colors.bg).padding(20.dp)) {
                        val g = group("Video") { videoItems() }
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            g.items.forEach { it.content() }
                        }
                    }
                }
            }

            compose.waitForIdle()
            compose.onNodeWithText("Inactive").assertIsDisplayed()
            compose.onNodeWithText("Enable Native GPU player").assertIsDisplayed()
            compose.onNodeWithText("Low-end PC mode is active: Anime4K · Mode A has a heavy GPU load and may drop frames.").assertIsDisplayed()

            System.getenv("CS3D_CAPTURE_DIR")?.let { dir ->
                captureScene("$dir/look_settings_upscaling.png", 960, 560) {
                    FluentTheme {
                        Box(Modifier.fillMaxWidth().background(Fluent.colors.bg).padding(24.dp)) {
                            val g = group("Video") { videoItems() }
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                g.items.forEach { it.content() }
                            }
                        }
                    }
                }
            }

            // Clicking inline Enable Native GPU player enables it and clears the inactive state
            compose.onNodeWithText("Enable Native GPU player").performClick()
            compose.waitForIdle()
            assertTrue(Appearance.nativePlayer)
            compose.onNodeWithText("Enable Native GPU player").assertDoesNotExist()
            compose.onNodeWithText("Heavy GPU load").assertIsDisplayed()

            // Safe graphics mode pauses upscaling and offers link to Performance settings
            Graphics.setRuntimeStateForTest("SOFTWARE_COMPAT", didFallBack = false)
            forceRefresh++
            compose.waitForIdle()
            assertFalse(Graphics.gpuVideoAllowed)
            compose.onNodeWithText("Paused (safe graphics)").assertIsDisplayed()
            compose.onAllNodesWithText("Open Performance settings").onFirst().assertIsDisplayed()
            compose.onAllNodesWithText("Open Performance settings").onFirst().performClick()
            compose.waitForIdle()
            assertEquals("general", SettingsNav.page)
        } finally {
            Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote, needsRestart = prevRestart)
            Appearance.nativePlayer = prevNative
            Appearance.upscaler = prevUpscaler
            Appearance.performance = prevPerf
            SettingsNav.page = prevNav
            DesktopPlatform.isWindowsOverrideForTest = prevWinOverride
            NativeVideo.broken = prevBroken
        }
    }

    @Test
    fun lookAndPerformanceSettingsShowBrokenNativeFailureAndNonWindowsStatesWithoutEnableButton() {
        ensureRuntime()
        val prevApi = Graphics.api
        val prevFellBack = Graphics.fellBack
        val prevNote = Graphics.note
        val prevRestart = Graphics.restartRequired
        val prevNative = Appearance.nativePlayer
        val prevUpscaler = Appearance.upscaler
        val prevPerf = Appearance.performance
        val prevWinOverride = DesktopPlatform.isWindowsOverrideForTest
        val prevBroken = NativeVideo.broken
        try {
            DesktopPlatform.isWindowsOverrideForTest = true
            Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false, needsRestart = false)
            Appearance.nativePlayer = false
            Appearance.upscaler = Upscaler.Anime4kA
            Appearance.performance = PerformanceMode.Full
            NativeVideo.broken = true

            var forceRefresh by mutableStateOf(0)
            compose.setContent {
                FluentTheme {
                    forceRefresh
                    Column(
                        Modifier.fillMaxWidth().background(Fluent.colors.bg).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val videoGroup = group("Video") { videoItems() }
                        videoGroup.items.forEach { it.content() }
                        val perfGroup = group("Performance") { performanceItems() }
                        perfGroup.items.forEach { it.content() }
                    }
                }
            }

            compose.waitForIdle()
            compose.onNodeWithText("Paused (GPU player failed)").assertIsDisplayed()
            compose.onNodeWithText("Native GPU player failed for this run, so GPU upscaling is paused until you restart the app.").assertIsDisplayed()
            compose.onNodeWithText("GPU upscaling is paused for this run (native GPU player failed)").assertIsDisplayed()
            compose.onNodeWithText("Enable Native GPU player").assertDoesNotExist()

            // Switch to non-Windows platform override
            NativeVideo.broken = false
            DesktopPlatform.isWindowsOverrideForTest = false
            forceRefresh++
            compose.waitForIdle()
            compose.onNodeWithText("Windows only").assertIsDisplayed()
            compose.onNodeWithText("GPU upscaling is only available on Windows.").assertIsDisplayed()
            compose.onNodeWithText("GPU upscaling is only available on Windows").assertIsDisplayed()
            compose.onNodeWithText("Enable Native GPU player").assertDoesNotExist()
        } finally {
            Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote, needsRestart = prevRestart)
            Appearance.nativePlayer = prevNative
            Appearance.upscaler = prevUpscaler
            Appearance.performance = prevPerf
            DesktopPlatform.isWindowsOverrideForTest = prevWinOverride
            NativeVideo.broken = prevBroken
        }
    }

    @Test
    fun playerMenuUpscalingPageGuardsNativePlayerAndShowsExplicitEnableAction() {
        ensureRuntime()
        val prevApi = Graphics.api
        val prevFellBack = Graphics.fellBack
        val prevNote = Graphics.note
        val prevRestart = Graphics.restartRequired
        val prevNative = Appearance.nativePlayer
        val prevUpscaler = Appearance.upscaler
        val prevPerf = Appearance.performance
        val prevWinOverride = DesktopPlatform.isWindowsOverrideForTest
        val prevBroken = NativeVideo.broken
        try {
            DesktopPlatform.isWindowsOverrideForTest = true
            Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false, needsRestart = false)
            Appearance.nativePlayer = false
            Appearance.upscaler = Upscaler.Anime4kA
            Appearance.performance = PerformanceMode.Light
            NativeVideo.broken = false

            var forceRefresh by mutableStateOf(0)
            compose.setContent {
                FluentTheme {
                    forceRefresh
                    Box(
                        Modifier.width(360.dp).clip(RoundedCornerShape(18.dp)).background(PlayerSurface).padding(vertical = 6.dp),
                    ) {
                        UpscalingPage(activeSessionNative = false)
                    }
                }
            }

            compose.waitForIdle()
            compose.onNodeWithText("Native GPU player is off. Anime4K · Mode A is saved, but will not run until you enable it.").assertIsDisplayed()
            compose.onNodeWithText("Enable Native GPU player").assertIsDisplayed()

            System.getenv("CS3D_CAPTURE_DIR")?.let { dir ->
                captureScene("$dir/player_menu_upscaling_inactive.png", 420, 680) {
                    FluentTheme {
                        Box(Modifier.fillMaxWidth().background(Fluent.colors.bg).padding(24.dp)) {
                            Box(Modifier.width(360.dp).clip(RoundedCornerShape(18.dp)).background(PlayerSurface).padding(vertical = 6.dp)) {
                                UpscalingPage(activeSessionNative = false)
                            }
                        }
                    }
                }
            }

            // Clicking a non-Off mode saves the upscaler preference without silently enabling nativePlayer
            compose.onNodeWithText(Upscaler.Fsr.label).performClick()
            compose.waitForIdle()
            assertEquals(Upscaler.Fsr, Appearance.upscaler)
            assertFalse(Appearance.nativePlayer)
            compose.onNodeWithText("Native GPU player is off. FSR + CAS is saved, but will not run until you enable it.").assertIsDisplayed()

            // Clicking explicit Enable Native GPU player enables it and transitions to PendingNextVideo
            compose.onNodeWithText("Enable Native GPU player").performClick()
            compose.waitForIdle()
            assertTrue(Appearance.nativePlayer)
            compose.onNodeWithText("Enable Native GPU player").assertDoesNotExist()
            compose.onNodeWithText("This video is using the standard player. FSR + CAS is saved and will start on the next video.").assertIsDisplayed()

            // Runtime GPU failure pauses upscaling, hides enable action, and guards mode clicks
            Appearance.nativePlayer = false
            NativeVideo.broken = true
            compose.waitForIdle()
            compose.onNodeWithText("Native GPU player failed for this run, so GPU upscaling is paused until restart. Your choice is saved for future runs.").assertIsDisplayed()
            compose.onNodeWithText("Enable Native GPU player").assertDoesNotExist()
            compose.onNodeWithText(Upscaler.Anime4kB.label).performClick()
            compose.waitForIdle()
            assertEquals(Upscaler.Anime4kB, Appearance.upscaler)
            assertFalse(Appearance.nativePlayer)

            // Non-Windows reports Windows-only, hides enable action, and guards mode clicks
            NativeVideo.broken = false
            DesktopPlatform.isWindowsOverrideForTest = false
            forceRefresh++
            compose.waitForIdle()
            compose.onNodeWithText("GPU upscaling is only available on Windows.").assertIsDisplayed()
            compose.onNodeWithText("Enable Native GPU player").assertDoesNotExist()
            compose.onNodeWithText(Upscaler.Sharp.label).performClick()
            compose.waitForIdle()
            assertEquals(Upscaler.Sharp, Appearance.upscaler)
            assertFalse(Appearance.nativePlayer)
        } finally {
            Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote, needsRestart = prevRestart)
            Appearance.nativePlayer = prevNative
            Appearance.upscaler = prevUpscaler
            Appearance.performance = prevPerf
            DesktopPlatform.isWindowsOverrideForTest = prevWinOverride
            NativeVideo.broken = prevBroken
        }
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    private fun captureScene(path: String, width: Int, height: Int, content: @androidx.compose.runtime.Composable () -> Unit) {
        val scene = androidx.compose.ui.ImageComposeScene(width = width, height = height, content = content)
        try {
            val image = scene.render(0L)
            val data = image.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG) ?: return
            java.io.File(path).writeBytes(data.bytes)
        } finally {
            scene.close()
        }
    }
}
