package com.lagradost.desktop.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.crossfadeMillis
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.desktop.platform.Graphics
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Backdrop
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.LocalUiMotionPolicy
import com.lagradost.desktop.ui.fluent.Motion
import com.lagradost.desktop.ui.fluent.UiMotionPolicy
import com.lagradost.desktop.ui.screens.details.DetailsBackdrop
import com.lagradost.desktop.ui.screens.home.HeroBackdrop
import com.lagradost.desktop.ui.shell.AmbientBackdrop
import com.lagradost.desktop.ui.shell.ShellState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class ImageRenderPolicyAndBackdropTest {
    @get:Rule
    val compose = createComposeRule()

    private var savedPerformance: PerformanceMode = PerformanceMode.Auto
    private var savedMotionChoice: Motion = Motion.Full
    private var savedBackdrop: Backdrop = Backdrop.Black
    private var savedAmbientUrl: String? = null
    private var savedGraphicsApi: String = "OPENGL"
    private var savedGraphicsFellBack: Boolean = false
    private var savedGraphicsNote: String = ""

    private lateinit var tempDir: File
    private lateinit var validPosterFile: File
    private lateinit var validBackdropFile: File
    private lateinit var validBackdropFile2: File
    private lateinit var missingBackdropFile: File

    @Before
    fun setUp() {
        savedPerformance = Appearance.performance
        savedMotionChoice = Appearance.motionChoice
        savedBackdrop = Appearance.backdrop
        savedAmbientUrl = ShellState.ambientUrl
        savedGraphicsApi = Graphics.api
        savedGraphicsFellBack = Graphics.fellBack
        savedGraphicsNote = Graphics.note

        Appearance.performance = PerformanceMode.Full
        Appearance.motionChoice = Motion.Full
        Graphics.setRuntimeStateForTest("OPENGL", didFallBack = false)

        tempDir = java.nio.file.Files.createTempDirectory("cs3d-backdrop-test").toFile()
        validPosterFile = writePng(File(tempDir, "poster.png"), 64, 96, 0xFF335577.toInt())
        validBackdropFile = writePng(File(tempDir, "backdrop1.png"), 320, 180, 0xFF224466.toInt())
        validBackdropFile2 = writePng(File(tempDir, "backdrop2.png"), 320, 180, 0xFF664422.toInt())
        missingBackdropFile = File(tempDir, "missing-backdrop.png")
    }

    @After
    fun tearDown() {
        Appearance.performance = savedPerformance
        Appearance.motionChoice = savedMotionChoice
        Appearance.backdrop = savedBackdrop
        ShellState.ambientUrl = savedAmbientUrl
        Graphics.setRuntimeStateForTest(savedGraphicsApi, savedGraphicsFellBack, savedGraphicsNote)
        tempDir.deleteRecursively()
    }

    private fun writePng(file: File, width: Int, height: Int, argb: Int): File {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until height) {
            for (x in 0 until width) {
                img.setRGB(x, y, argb)
            }
        }
        ImageIO.write(img, "png", file)
        return file
    }

    @Test
    fun rememberImageRequestAndSoftImageGateCrossfadeAndFilterQualityByPolicy() {
        var policy by mutableStateOf(
            UiMotionPolicy(windowActive = true, motion = Motion.Full, light = false, softwareRenderer = false),
        )
        var capturedRequest: ImageRequest? = null
        var capturedSoftRequest: ImageRequest? = null
        var capturedSoftFilter: FilterQuality? = null

        compose.setContent {
            CompositionLocalProvider(LocalUiMotionPolicy provides policy) {
                val ctx = LocalPlatformContext.current
                val currentPolicy = LocalUiMotionPolicy.current
                capturedRequest = rememberImageRequest("https://example.invalid/poster.jpg", null)
                capturedSoftRequest = buildSoftImageRequest(
                    ctx,
                    "https://example.invalid/poster.jpg",
                    null,
                    tiny = false,
                    crossfadeMs = currentPolicy.imageCrossfadeMs,
                )
                capturedSoftFilter = currentPolicy.softImageFilterQuality
            }
        }
        compose.waitForIdle()

        // Capable PC (Full, Motion.Full, GPU) -> 160 ms crossfade + FilterQuality.High
        assertEquals(160, assertNotNull(capturedRequest).crossfadeMillis)
        assertEquals(160, assertNotNull(capturedSoftRequest).crossfadeMillis)
        assertEquals(FilterQuality.High, capturedSoftFilter)

        // Low-end PC (light = true) -> no crossfade + FilterQuality.Low
        policy = UiMotionPolicy(windowActive = true, motion = Motion.Full, light = true, softwareRenderer = false)
        compose.waitForIdle()
        assertEquals(0, assertNotNull(capturedRequest).crossfadeMillis)
        assertEquals(0, assertNotNull(capturedSoftRequest).crossfadeMillis)
        assertEquals(FilterQuality.Low, capturedSoftFilter)

        // Motion.Off -> no crossfade
        policy = UiMotionPolicy(windowActive = true, motion = Motion.Off, light = false, softwareRenderer = false)
        compose.waitForIdle()
        assertEquals(0, assertNotNull(capturedRequest).crossfadeMillis)
        assertEquals(0, assertNotNull(capturedSoftRequest).crossfadeMillis)

        // Software renderer -> no crossfade + FilterQuality.Low
        policy = UiMotionPolicy(windowActive = true, motion = Motion.Full, light = false, softwareRenderer = true)
        compose.waitForIdle()
        assertEquals(0, assertNotNull(capturedRequest).crossfadeMillis)
        assertEquals(0, assertNotNull(capturedSoftRequest).crossfadeMillis)
        assertEquals(FilterQuality.Low, capturedSoftFilter)
    }

    @Test
    fun heroBackdropUnmountsSoftImageAfterRemoteImageLoadsAndRestoresOnFailureOrUrlChange() {
        val api = object : MainAPI() {
            override var name = "BackdropTestApi"
            override var mainUrl = "https://example.invalid"
        }
        val posterUri = validPosterFile.toURI().toString()
        val backdropUri = validBackdropFile.toURI().toString()
        val missingUri = missingBackdropFile.toURI().toString()

        var tmdbBackdrop by mutableStateOf<String?>(null)
        val item = runBlocking {
            api.newMovieLoadResponse("Backdrop Test", "https://example.invalid/item", TvType.Movie, "v1") {
                this.posterUrl = posterUri
                this.backgroundPosterUrl = null
            }
        }

        compose.setContent {
            FluentTheme {
                Box(Modifier.size(320.dp, 180.dp)) {
                    HeroBackdrop(
                        item = item,
                        tmdbBackdrop = tmdbBackdrop,
                        tmdbPending = false,
                    )
                }
            }
        }
        compose.waitForIdle()

        // While backdrop == null, SoftImage must stay mounted
        compose.onNodeWithTag("hero-soft-backdrop").assertExists()

        // Once a valid backdrop loads, SoftImage must unmount
        tmdbBackdrop = backdropUri
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag("hero-soft-backdrop").fetchSemanticsNodes().isEmpty()
        }

        // If backdrop changes to a failing URL, SoftImage must be restored
        tmdbBackdrop = missingUri
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag("hero-soft-backdrop").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("hero-soft-backdrop").assertExists()
    }

    @Test
    fun detailsBackdropUnmountsSoftImageAfterRemoteImageLoadsAndRestoresOnFailureOrUrlChange() {
        val posterUri = validPosterFile.toURI().toString()
        val backdropUri = validBackdropFile.toURI().toString()
        val missingUri = missingBackdropFile.toURI().toString()

        var backdropUrl by mutableStateOf<String?>(null)

        compose.setContent {
            FluentTheme {
                Box(Modifier.size(320.dp, 180.dp)) {
                    DetailsBackdrop(
                        poster = posterUri,
                        backdrop = backdropUrl,
                        headers = null,
                    )
                }
            }
        }
        compose.waitForIdle()

        // When backdrop == null, SoftImage must stay mounted
        compose.onNodeWithTag("details-soft-backdrop").assertExists()

        // When a valid backdrop loads, SoftImage must unmount
        backdropUrl = backdropUri
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag("details-soft-backdrop").fetchSemanticsNodes().isEmpty()
        }

        // When backdrop changes to a failing URL, SoftImage must be restored
        backdropUrl = missingUri
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag("details-soft-backdrop").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("details-soft-backdrop").assertExists()

        // Recovering with another valid backdrop unmounts SoftImage again
        backdropUrl = validBackdropFile2.toURI().toString()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag("details-soft-backdrop").fetchSemanticsNodes().isEmpty()
        }
    }

    @Test
    fun ambientBackdropOmitsSoftImageInLightModeAndSoftwareRenderer() {
        Appearance.backdrop = Backdrop.Ambient
        ShellState.ambientUrl = validPosterFile.toURI().toString()

        compose.setContent {
            FluentTheme {
                Box(Modifier.size(320.dp, 180.dp)) {
                    AmbientBackdrop()
                }
            }
        }
        compose.waitForIdle()

        // Capable PC -> Ambient SoftImage mounted
        compose.onNodeWithTag("ambient-soft-backdrop").assertExists()

        // Light mode -> Ambient SoftImage omitted
        Appearance.performance = PerformanceMode.Light
        compose.waitForIdle()
        compose.onNodeWithTag("ambient-soft-backdrop").assertDoesNotExist()

        // Restore Full -> mounted again
        Appearance.performance = PerformanceMode.Full
        compose.waitForIdle()
        compose.onNodeWithTag("ambient-soft-backdrop").assertExists()

        // Software renderer -> Ambient SoftImage omitted
        Graphics.setRuntimeStateForTest("SOFTWARE_FAST", didFallBack = false)
        compose.waitForIdle()
        compose.onNodeWithTag("ambient-soft-backdrop").assertDoesNotExist()
    }
}
