package com.lagradost.desktop.ui.fluent

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.TvType
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.notify.UpdateNotices
import com.lagradost.desktop.platform.Graphics
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.screens.settings.group
import com.lagradost.desktop.ui.screens.settings.performanceItems
import com.lagradost.desktop.ui.screens.setup.SetupScreen
import com.lagradost.desktop.ui.shell.NewEpisodesPopup
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ShadowPolicyUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var savedPerformance = PerformanceMode.Auto
    private var savedMotionChoice = Motion.Full
    private var savedTheme = "classic"
    private var savedSkinLayout = true
    private var savedApi = "DIRECT3D"
    private var savedFellBack = false
    private var savedNote = ""
    private var savedPopup: List<UpdateNotices.Notice> = emptyList()

    private fun ensureRuntime() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-shadow-ui-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
    }

    @Before
    fun saveState() {
        ensureRuntime()
        savedPerformance = Appearance.performance
        savedMotionChoice = Appearance.motionChoice
        savedTheme = Appearance.theme
        savedSkinLayout = Appearance.skinLayout
        savedApi = Graphics.api
        savedFellBack = Graphics.fellBack
        savedNote = Graphics.note
        savedPopup = UpdateNotices.popup
        Appearance.performance = PerformanceMode.Full
        Appearance.motionChoice = Motion.Full
        Appearance.theme = "classic"
        Appearance.skinLayout = false
        Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false)
        UpdateNotices.popup = emptyList()
    }

    @After
    fun restoreState() {
        UpdateNotices.popup = savedPopup
        Appearance.performance = savedPerformance
        Appearance.motionChoice = savedMotionChoice
        Appearance.theme = savedTheme
        Appearance.skinLayout = savedSkinLayout
        Graphics.setRuntimeStateForTest(savedApi, savedFellBack, savedNote)
    }

    private fun modifierHasPositiveShadow(modifier: Any): Boolean {
        val text = modifier.toString()
        if (text.contains("ShadowGraphicsLayerElement")) {
            return !text.contains("elevation=0.0.dp")
        }
        if (text.contains("BlockGraphicsLayerElement")) {
            val block = runCatching {
                val field = modifier.javaClass.getDeclaredField("block")
                field.isAccessible = true
                @Suppress("UNCHECKED_CAST")
                field.get(modifier) as? (GraphicsLayerScope.() -> Unit)
            }.getOrNull()
            if (block != null) {
                val scope = GraphicsLayerScope()
                scope.block()
                return scope.shadowElevation > 0f
            }
        }
        val match = Regex("""shadowElevation=([0-9.]+)""").find(text) ?: return false
        return (match.groupValues[1].toFloatOrNull() ?: 0f) > 0f
    }

    private fun hasShadowInSubtree(node: SemanticsNode): Boolean {
        if (node.layoutInfo.getModifierInfo().any { modifierHasPositiveShadow(it.modifier) }) {
            return true
        }
        return node.children.any { hasShadowInSubtree(it) }
    }

    private fun sampleItem(): SearchResponse = object : SearchResponse {
        override val name: String = "Sample Movie"
        override val url: String = "https://example.invalid/movie"
        override val apiName: String = "TestProvider"
        override var type: TvType? = TvType.Movie
        override var posterUrl: String? = null
        override var posterHeaders: Map<String, String>? = null
        override var id: Int? = 1
        override var quality: SearchQuality? = null
        override var score: Score? = null
    }

    @Test
    fun contentDialogCardDisablesShadowInLightModeAndSafeGraphics() {
        val dialog = Overlays.Dialog(
            title = "Confirm Action",
            primary = "OK",
            close = "Cancel",
            body = { FText("Body text") },
        )

        // Normal GPU + Full mode -> 48dp shadow present
        Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false)
        Appearance.performance = PerformanceMode.Full
        compose.setContent {
            FluentTheme {
                Box(Modifier.testTag("dialog-root")) {
                    ContentDialogCard(dialog, windowWidth = 900.dp, windowHeight = 600.dp)
                }
            }
        }
        compose.waitForIdle()
        assertTrue(
            hasShadowInSubtree(compose.onNodeWithTag("dialog-root").fetchSemanticsNode()),
            "ContentDialogCard must apply drop shadow in normal GPU Full mode",
        )

        // Low-end PC mode -> zero shadow
        Appearance.performance = PerformanceMode.Light
        compose.waitForIdle()
        assertFalse(
            hasShadowInSubtree(compose.onNodeWithTag("dialog-root").fetchSemanticsNode()),
            "ContentDialogCard must apply zero shadow in Appearance.light",
        )

        // Safe graphics with Full mode -> zero shadow
        Appearance.performance = PerformanceMode.Full
        Graphics.setRuntimeStateForTest("SOFTWARE_FAST", didFallBack = false)
        compose.setContent {
            FluentTheme {
                Box(Modifier.testTag("dialog-safe")) {
                    ContentDialogCard(dialog, windowWidth = 900.dp, windowHeight = 600.dp)
                }
            }
        }
        compose.waitForIdle()
        assertFalse(
            hasShadowInSubtree(compose.onNodeWithTag("dialog-safe").fetchSemanticsNode()),
            "ContentDialogCard must apply zero shadow under Graphics.policy.restricted",
        )

        System.getenv("CS3D_CAPTURE_DIR")?.let { dir ->
            captureScene("$dir/dialog_safe_graphics.png", 640, 380) {
                FluentTheme {
                    Box(Modifier.fillMaxSize().background(Fluent.colors.bg)) {
                        ContentDialogCard(dialog, windowWidth = 640.dp, windowHeight = 380.dp)
                    }
                }
            }
        }
    }

    @Test
    fun setupScreenDisablesShadowInLightModeAndSafeGraphics() {
        // Normal GPU + Full mode -> 40dp shadow present
        Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false)
        Appearance.performance = PerformanceMode.Full
        compose.setContent {
            FluentTheme {
                Box(Modifier.size(900.dp, 640.dp).testTag("setup-root")) {
                    SetupScreen()
                }
            }
        }
        compose.waitForIdle()
        assertTrue(
            hasShadowInSubtree(compose.onNodeWithTag("setup-root").fetchSemanticsNode()),
            "SetupScreen must apply drop shadow in normal GPU Full mode",
        )

        // Low-end PC mode -> zero shadow
        Appearance.performance = PerformanceMode.Light
        compose.waitForIdle()
        assertFalse(
            hasShadowInSubtree(compose.onNodeWithTag("setup-root").fetchSemanticsNode()),
            "SetupScreen must apply zero shadow in Appearance.light",
        )

        // Safe graphics -> zero shadow even in Full mode
        Appearance.performance = PerformanceMode.Full
        Graphics.setRuntimeStateForTest("SOFTWARE_FAST", didFallBack = false)
        compose.setContent {
            FluentTheme {
                Box(Modifier.size(900.dp, 640.dp).testTag("setup-safe")) {
                    SetupScreen()
                }
            }
        }
        compose.waitForIdle()
        assertFalse(
            hasShadowInSubtree(compose.onNodeWithTag("setup-safe").fetchSemanticsNode()),
            "SetupScreen must apply zero shadow under Graphics.policy.restricted",
        )
    }

    @Test
    fun newEpisodesPopupDisablesShadowInLightModeAndSafeGraphics() {
        val notice = UpdateNotices.Notice(
            key = "k1",
            title = "Show Title",
            text = "New episode",
            apiName = "TestApi",
            url = "https://example.invalid/show",
            poster = null,
            posterHeaders = null,
            time = 1000L,
            read = false,
            episode = 5,
        )
        UpdateNotices.popup = listOf(notice)

        // Normal GPU + Full mode -> 22dp shadow present
        Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false)
        Appearance.performance = PerformanceMode.Full
        compose.setContent {
            FluentTheme {
                Box(Modifier.size(600.dp, 300.dp).testTag("popup-root")) {
                    NewEpisodesPopup()
                }
            }
        }
        compose.waitForIdle()
        assertTrue(
            hasShadowInSubtree(compose.onNodeWithTag("popup-root").fetchSemanticsNode()),
            "NewEpisodesPopup must apply drop shadow in normal GPU Full mode",
        )

        // Low-end PC mode -> zero shadow
        Appearance.performance = PerformanceMode.Light
        compose.waitForIdle()
        assertFalse(
            hasShadowInSubtree(compose.onNodeWithTag("popup-root").fetchSemanticsNode()),
            "NewEpisodesPopup must apply zero shadow in Appearance.light",
        )

        // Safe graphics -> zero shadow
        Appearance.performance = PerformanceMode.Full
        Graphics.setRuntimeStateForTest("OPENGL", didFallBack = true)
        compose.setContent {
            FluentTheme {
                Box(Modifier.size(600.dp, 300.dp).testTag("popup-safe")) {
                    NewEpisodesPopup()
                }
            }
        }
        compose.waitForIdle()
        assertFalse(
            hasShadowInSubtree(compose.onNodeWithTag("popup-safe").fetchSemanticsNode()),
            "NewEpisodesPopup must apply zero shadow under automatic fallback",
        )
    }

    @Test
    fun mediaPosterCardAndSkinPosterCardDisableHoverShadowInLightModeAndSafeGraphics() {
        val item = sampleItem()

        // 1. Media PosterCard in Light mode: even when hovered, shadowElevation must stay 0
        Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false)
        Appearance.performance = PerformanceMode.Light
        compose.setContent {
            FluentTheme {
                Box(Modifier.padding(24.dp).testTag("media-light")) {
                    PosterCard(item = item, onClick = {}, width = 160.dp)
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("media-light").performMouseInput { moveTo(Offset(80f, 100f)) }
        compose.waitForIdle()
        assertFalse(
            hasShadowInSubtree(compose.onNodeWithTag("media-light").fetchSemanticsNode()),
            "Media PosterCard must apply zero shadow elevation when Appearance.light is true",
        )

        // 2. Media PosterCard under safe graphics with PerformanceMode.Full
        Appearance.performance = PerformanceMode.Full
        Graphics.setRuntimeStateForTest("SOFTWARE_FAST", didFallBack = false)
        compose.setContent {
            FluentTheme {
                Box(Modifier.padding(24.dp).testTag("media-safe")) {
                    PosterCard(item = item, onClick = {}, width = 160.dp)
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("media-safe").performMouseInput { moveTo(Offset(80f, 100f)) }
        compose.waitForIdle()
        assertFalse(
            hasShadowInSubtree(compose.onNodeWithTag("media-safe").fetchSemanticsNode()),
            "Media PosterCard must apply zero shadow elevation when Graphics.policy.restricted is true",
        )

        // 3. SkinPosterCard in Light mode
        Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false)
        Appearance.performance = PerformanceMode.Light
        compose.setContent {
            FluentTheme {
                Box(Modifier.padding(24.dp).testTag("skin-light")) {
                    SkinPosterCard(item = item, onClick = {}, width = 160.dp)
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("skin-light").performMouseInput { moveTo(Offset(80f, 100f)) }
        compose.waitForIdle()
        assertFalse(
            hasShadowInSubtree(compose.onNodeWithTag("skin-light").fetchSemanticsNode()),
            "SkinPosterCard must apply zero shadow elevation when Appearance.light is true",
        )

        // 4. SkinPosterCard under safe graphics with PerformanceMode.Full
        Appearance.performance = PerformanceMode.Full
        Graphics.setRuntimeStateForTest("SOFTWARE_FAST", didFallBack = false)
        compose.setContent {
            FluentTheme {
                Box(Modifier.padding(24.dp).testTag("skin-safe")) {
                    SkinPosterCard(item = item, onClick = {}, width = 160.dp)
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("skin-safe").performMouseInput { moveTo(Offset(80f, 100f)) }
        compose.waitForIdle()
        assertFalse(
            hasShadowInSubtree(compose.onNodeWithTag("skin-safe").fetchSemanticsNode()),
            "SkinPosterCard must apply zero shadow elevation when Graphics.policy.restricted is true",
        )
    }

    @Test
    fun performanceSettingsShowsSafeGraphicsCautionNoteWithoutMutatingSavedPerformanceMode() {
        Graphics.setRuntimeStateForTest("SOFTWARE_FAST", didFallBack = false)
        Appearance.performance = PerformanceMode.Smooth

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxWidth().background(Fluent.colors.bg).padding(20.dp)) {
                    val perf = group("Performance") { performanceItems() }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        perf.items.forEach { it.content() }
                    }
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Safe graphics").assertIsDisplayed()
        compose.onNodeWithText(
            "Safe graphics is active: Light mode is forced and drop shadows and offscreen effects are disabled while your saved performance setting stays unchanged.",
        ).assertIsDisplayed()
        compose.onNodeWithText(
            "Safe graphics disables GPU video, hardware decoding, drop shadows, offscreen fades, and seek previews to keep the window responsive.",
        ).assertIsDisplayed()

        // Saved preference stays Smooth
        assertTrue(Appearance.performance == PerformanceMode.Smooth)

        System.getenv("CS3D_CAPTURE_DIR")?.let { dir ->
            captureScene("$dir/performance_settings_safe_graphics.png", 980, 560) {
                FluentTheme {
                    Box(Modifier.fillMaxWidth().background(Fluent.colors.bg).padding(24.dp)) {
                        val perf = group("Performance") { performanceItems() }
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            perf.items.forEach { it.content() }
                        }
                    }
                }
            }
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
