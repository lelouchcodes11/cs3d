package com.lagradost.desktop.ui.fluent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.platform.AccentPalette
import com.lagradost.desktop.platform.Graphics
import com.lagradost.desktop.platform.PerformanceMode
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PageFadeTest {
    @get:Rule
    val compose = createComposeRule()

    private fun testDarkColors(): FluentColors {
        val o = Color(0xFF4CC2FF)
        val palette = AccentPalette(
            lerp(o, Color.White, 0.6f), lerp(o, Color.White, 0.35f), lerp(o, Color.White, 0.15f), o,
            lerp(o, Color.Black, 0.15f), lerp(o, Color.Black, 0.3f), lerp(o, Color.Black, 0.45f),
        )
        return fluentColors(true, palette)
    }

    private var savedBackdrop = Backdrop.Black
    private var savedWallpaper = ""
    private var savedNavPosition = NavPosition.Floating
    private var savedTheme = "classic"
    private var savedSkinLayout = true
    private var savedPerformance = PerformanceMode.Auto
    private var savedApi = "DIRECT3D"
    private var savedFellBack = false
    private var savedNote = ""

    @Before
    fun saveState() {
        savedBackdrop = Appearance.backdrop
        savedWallpaper = Appearance.wallpaper
        savedNavPosition = Appearance.navPosition
        savedTheme = Appearance.theme
        savedSkinLayout = Appearance.skinLayout
        savedPerformance = Appearance.performance
        savedApi = Graphics.api
        savedFellBack = Graphics.fellBack
        savedNote = Graphics.note
        Appearance.performance = PerformanceMode.Full
        Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false)
    }

    @After
    fun restoreState() {
        Appearance.backdrop = savedBackdrop
        Appearance.wallpaper = savedWallpaper
        Appearance.navPosition = savedNavPosition
        Appearance.theme = savedTheme
        Appearance.skinLayout = savedSkinLayout
        Appearance.performance = savedPerformance
        Graphics.setRuntimeStateForTest(savedApi, savedFellBack, savedNote)
    }

    @Test
    fun resolvePageFadeSpecUsesSolidOverlayWithBgForFloatingDockAndSkins() {
        val colors = testDarkColors()

        for (backdrop in listOf(Backdrop.Black, Backdrop.Solid)) {
            val floating = resolvePageFadeSpec(
                colors = colors,
                backdrop = backdrop,
                wallpaper = "",
                navPosition = NavPosition.Floating,
                hasSkin = false,
            )
            assertTrue(floating.useSolidOverlay, "Floating with $backdrop must use solid overlay fast path")
            assertEquals(colors.bg, floating.surfaceColor, "Floating must fade into c.bg")

            val dock = resolvePageFadeSpec(
                colors = colors,
                backdrop = backdrop,
                wallpaper = "",
                navPosition = NavPosition.Dock,
                hasSkin = false,
            )
            assertTrue(dock.useSolidOverlay, "Dock with $backdrop must use solid overlay fast path")
            assertEquals(colors.bg, dock.surfaceColor, "Dock must fade into c.bg")

            for (pos in NavPosition.entries) {
                val skinned = resolvePageFadeSpec(
                    colors = colors,
                    backdrop = backdrop,
                    wallpaper = "",
                    navPosition = pos,
                    hasSkin = true,
                )
                assertTrue(skinned.useSolidOverlay, "Active Skins.spec ($pos) with $backdrop must use solid overlay fast path")
                assertEquals(colors.bg, skinned.surfaceColor, "Active Skins.spec ($pos) must fade into c.bg")
            }
        }
    }

    @Test
    fun resolvePageFadeSpecUsesSolidOverlayWithLayerForLeftRightTopBottom() {
        val colors = testDarkColors()
        val nonEdgePositions = listOf(NavPosition.Left, NavPosition.Right, NavPosition.Top, NavPosition.Bottom)

        for (backdrop in listOf(Backdrop.Black, Backdrop.Solid)) {
            for (pos in nonEdgePositions) {
                val spec = resolvePageFadeSpec(
                    colors = colors,
                    backdrop = backdrop,
                    wallpaper = "",
                    navPosition = pos,
                    hasSkin = false,
                )
                assertTrue(spec.useSolidOverlay, "$pos with $backdrop must use solid overlay fast path")
                assertEquals(colors.layer, spec.surfaceColor, "$pos must fade into c.layer to match ContentArea")
            }
        }
    }

    @Test
    fun resolvePageFadeSpecFallsBackToOffscreenOnlyForAmbientOrWallpaper() {
        val colors = testDarkColors()

        for (pos in NavPosition.entries) {
            val ambient = resolvePageFadeSpec(
                colors = colors,
                backdrop = Backdrop.Ambient,
                wallpaper = "",
                navPosition = pos,
                hasSkin = false,
            )
            assertFalse(ambient.useSolidOverlay, "Ambient backdrop ($pos) must use offscreen DstIn fallback")

            val wallpapered = resolvePageFadeSpec(
                colors = colors,
                backdrop = Backdrop.Black,
                wallpaper = "/tmp/custom-bg.jpg",
                navPosition = pos,
                hasSkin = false,
            )
            assertFalse(wallpapered.useSolidOverlay, "Non-blank wallpaper ($pos) must use offscreen DstIn fallback")
        }
    }

    @Test
    fun fadeIntoPageModifierAvoidsOffscreenLayerForAllNavPositionsWhenSolidAndNoWallpaper() {
        Appearance.backdrop = Backdrop.Black
        Appearance.wallpaper = ""
        Appearance.skinLayout = false

        compose.setContent {
            FluentTheme {
                Box(Modifier.size(200.dp).testTag("hero").fadeIntoPage())
            }
        }

        for (pos in NavPosition.entries) {
            Appearance.navPosition = pos
            compose.waitForIdle()
            val modifiers = compose.onNodeWithTag("hero").fetchSemanticsNode().layoutInfo.getModifierInfo()
            val hasOffscreenGraphicsLayer = modifiers.any {
                it.modifier.toString().contains("BlockGraphicsLayerElement")
            }
            assertFalse(hasOffscreenGraphicsLayer, "NavPosition.$pos must not attach Offscreen graphicsLayer on solid backdrop")
        }

        // Switching to Ambient backdrop must attach the offscreen graphicsLayer
        Appearance.backdrop = Backdrop.Ambient
        compose.waitForIdle()
        val ambientModifiers = compose.onNodeWithTag("hero").fetchSemanticsNode().layoutInfo.getModifierInfo()
        assertTrue(
            ambientModifiers.any { it.modifier.toString().contains("BlockGraphicsLayerElement") },
            "Backdrop.Ambient must attach Offscreen graphicsLayer for DstIn mask",
        )

        // Switching to solid backdrop with non-blank wallpaper must also attach offscreen graphicsLayer
        Appearance.backdrop = Backdrop.Solid
        Appearance.wallpaper = "/tmp/wallpaper.png"
        compose.waitForIdle()
        val wallpaperModifiers = compose.onNodeWithTag("hero").fetchSemanticsNode().layoutInfo.getModifierInfo()
        assertTrue(
            wallpaperModifiers.any { it.modifier.toString().contains("BlockGraphicsLayerElement") },
            "Non-blank wallpaper must attach Offscreen graphicsLayer for DstIn mask",
        )
    }

    @Test
    fun lightModeAndRestrictedGraphicsForceSolidOverlayEvenWithAmbientOrWallpaper() {
        val colors = testDarkColors()

        // Pure spec checks
        for ((backdrop, wallpaper) in listOf(Backdrop.Ambient to "", Backdrop.Solid to "/tmp/wallpaper.png")) {
            val lightSpec = resolvePageFadeSpec(
                colors = colors,
                backdrop = backdrop,
                wallpaper = wallpaper,
                lightMode = true,
                offscreenAllowed = true,
            )
            assertTrue(lightSpec.useSolidOverlay, "lightMode=true must force solid overlay for $backdrop / '$wallpaper'")

            val restrictedSpec = resolvePageFadeSpec(
                colors = colors,
                backdrop = backdrop,
                wallpaper = wallpaper,
                lightMode = false,
                offscreenAllowed = false,
            )
            assertTrue(restrictedSpec.useSolidOverlay, "offscreenAllowed=false must force solid overlay for $backdrop / '$wallpaper'")
        }

        // Compose modifier check: Appearance.light = true omits BlockGraphicsLayerElement even with Ambient & wallpaper
        Appearance.performance = PerformanceMode.Light
        Appearance.backdrop = Backdrop.Ambient
        Appearance.wallpaper = "/tmp/wallpaper.png"
        compose.setContent {
            FluentTheme {
                Box(Modifier.size(200.dp).testTag("hero-light").fadeIntoPage())
            }
        }
        compose.waitForIdle()
        val lightModifiers = compose.onNodeWithTag("hero-light").fetchSemanticsNode().layoutInfo.getModifierInfo()
        assertFalse(
            lightModifiers.any { it.modifier.toString().contains("BlockGraphicsLayerElement") },
            "Appearance.light must omit offscreen BlockGraphicsLayerElement even with Ambient and wallpaper",
        )
    }

    @Test
    fun restrictedGraphicsPolicyOmitsOffscreenLayerEvenInFullModeWithAmbientAndWallpaper() {
        Graphics.setRuntimeStateForTest("SOFTWARE_FAST", didFallBack = false)
        Appearance.performance = PerformanceMode.Full
        Appearance.backdrop = Backdrop.Ambient
        Appearance.wallpaper = "/tmp/wallpaper.png"

        compose.setContent {
            FluentTheme {
                Box(Modifier.size(200.dp).testTag("hero-safe").fadeIntoPage())
            }
        }
        compose.waitForIdle()
        val modifiers = compose.onNodeWithTag("hero-safe").fetchSemanticsNode().layoutInfo.getModifierInfo()
        assertFalse(
            modifiers.any { it.modifier.toString().contains("BlockGraphicsLayerElement") },
            "Graphics.policy.restricted must omit offscreen BlockGraphicsLayerElement even with Ambient and wallpaper",
        )
    }
}
