package com.lagradost.desktop.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GraphicsTest {
    private val windows = System.getProperty("os.name").orEmpty().lowercase().contains("win")

    @Test
    fun aStateFileIsReadWhateverIsInIt() {
        val s = Graphics.parseState("level=1\npending=2\n")
        assertEquals(1, s.level)
        assertEquals(2, s.pending)
        val none = Graphics.parseState(null)
        assertEquals(0, none.level)
        assertEquals(0, none.pending)
        val odd = Graphics.parseState("level=99\npending=-4\nnonsense")
        assertEquals(if (windows) 2 else 1, odd.level, "the level can not go past the last renderer")
        assertEquals(0, odd.pending)
    }

    @Test
    fun theThirdUnhealthyStartInARowStepsOneRendererDown() {
        var s = Graphics.State(0, 0)
        val levels = ArrayList<Int>()
        // Windows: Direct3D twice, OpenGL twice, Software for the rest; Linux: OpenGL twice, Software for the rest
        repeat(7) { s = Graphics.next(s); levels += s.level }
        val expected = if (windows) listOf(0, 0, 1, 1, 2, 2, 2) else listOf(0, 0, 1, 1, 1, 1, 1)
        assertEquals(expected, levels)
    }

    @Test
    fun aHealthyStartKeepsTheLevelAndClearsTheCount() {
        // the health timer writes State(level, 0) after 20 s: the next start counts from one again and stays on the level it reached
        val s = Graphics.next(Graphics.State(1, 0))
        assertEquals(1, s.level)
        assertEquals(1, s.pending)
    }

    @Test
    fun theSafeGraphicsArgumentsPickARenderer() {
        assertEquals(RenderChoice.Software, Graphics.choiceFromArgs(arrayOf("--safe-graphics")))
        assertEquals(RenderChoice.Software, Graphics.choiceFromArgs(arrayOf("cloudstreamapp://x", "--Software")))
        assertEquals(RenderChoice.OpenGL, Graphics.choiceFromArgs(arrayOf("--opengl")))
        assertEquals(RenderChoice.Direct3D, Graphics.choiceFromArgs(arrayOf("--direct3d")))
        assertEquals(RenderChoice.Auto, Graphics.choiceFromArgs(arrayOf("--auto-graphics")))
        assertEquals(null, Graphics.choiceFromArgs(arrayOf("cloudstreamapp://open", "--other")))
        assertEquals(null, Graphics.choiceFromArgs(emptyArray()))
    }

    @Test
    fun aWeakPcIsOneWithLittleMemoryOrFewThreads() {
        assertTrue(LowEnd.isLowEnd(LowEnd.Facts(3.9, 4)))
        assertTrue(LowEnd.isLowEnd(LowEnd.Facts(16.0, 2)))
        assertTrue(LowEnd.isLowEnd(LowEnd.Facts(5.8, 8)))
        assertFalse(LowEnd.isLowEnd(LowEnd.Facts(7.8, 4)))
        assertFalse(LowEnd.isLowEnd(LowEnd.Facts(16.0, 8)))
    }

    @Test
    fun automaticLimitsPreloadsWithoutForcingLightVisuals() {
        val fourThreads = LowEnd.Facts(16.0, 4)
        val eightGiB = LowEnd.Facts(8.59, 8)
        for (pc in listOf(fourThreads, eightGiB)) {
            assertFalse(LowEnd.isLowEnd(pc))
            assertTrue(LowEnd.limitPreloading(PerformanceMode.Auto, pc))
            assertFalse(LowEnd.limitPreloading(PerformanceMode.Full, pc))
            assertFalse(LowEnd.limitPreloading(PerformanceMode.Smooth, pc))
        }
        assertFalse(LowEnd.limitPreloading(PerformanceMode.Auto, LowEnd.Facts(16.0, 8)))
    }

    @Test
    fun theModeDecidesWhenTheLightLookIsOn() {
        val prevApi = Graphics.api
        val prevFellBack = Graphics.fellBack
        val prevNote = Graphics.note
        try {
            Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false)
            assertTrue(LowEnd.active(PerformanceMode.Light))
            assertFalse(LowEnd.active(PerformanceMode.Full))
            assertFalse(LowEnd.active(PerformanceMode.Smooth))
        } finally {
            Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote)
        }
    }

    @Test
    fun capabilityPolicyBlocksGpuVideoAndHwdecInSafeGraphicsAndFallback() {
        val normalD3d = Graphics.evaluatePolicy("DIRECT3D", didFallBack = false)
        assertTrue(normalD3d.gpuVideoAllowed)
        assertTrue(normalD3d.hwdecAllowed)
        assertFalse(normalD3d.softwareRenderer)
        assertFalse(normalD3d.forceLightUi)
        assertEquals(0, normalD3d.minGovernorLevel)
        assertTrue(normalD3d.shadowsAllowed)
        assertTrue(normalD3d.offscreenCompositingAllowed)
        assertFalse(normalD3d.restricted)
        assertEquals("gpuVideo=allowed, hwdec=allowed", normalD3d.summary())

        val manualOpenGl = Graphics.evaluatePolicy("OPENGL", didFallBack = false)
        assertTrue(manualOpenGl.gpuVideoAllowed)
        assertTrue(manualOpenGl.hwdecAllowed)
        assertFalse(manualOpenGl.softwareRenderer)
        assertFalse(manualOpenGl.forceLightUi)
        assertEquals(0, manualOpenGl.minGovernorLevel)
        assertTrue(manualOpenGl.shadowsAllowed)
        assertTrue(manualOpenGl.offscreenCompositingAllowed)
        assertFalse(manualOpenGl.restricted)

        val safeGraphics = Graphics.evaluatePolicy("SOFTWARE_FAST", didFallBack = false)
        assertFalse(safeGraphics.gpuVideoAllowed)
        assertFalse(safeGraphics.hwdecAllowed)
        assertTrue(safeGraphics.softwareRenderer)
        assertTrue(safeGraphics.forceLightUi)
        assertTrue(safeGraphics.minGovernorLevel >= 1)
        assertFalse(safeGraphics.shadowsAllowed)
        assertFalse(safeGraphics.offscreenCompositingAllowed)
        assertTrue(safeGraphics.restricted)
        assertTrue(safeGraphics.summary().contains("gpuVideo=blocked"))
        assertTrue(safeGraphics.summary().contains("hwdec=blocked"))

        val safeGraphicsLower = Graphics.evaluatePolicy("software_fast", didFallBack = false)
        assertFalse(safeGraphicsLower.gpuVideoAllowed)
        assertFalse(safeGraphicsLower.hwdecAllowed)
        assertTrue(safeGraphicsLower.softwareRenderer)
        assertTrue(safeGraphicsLower.forceLightUi)
        assertFalse(safeGraphicsLower.shadowsAllowed)
        assertFalse(safeGraphicsLower.offscreenCompositingAllowed)

        for (api in listOf("SOFTWARE", "software", "SOFTWARE_COMPAT", "software_compat", " SOFTWARE_FAST ")) {
            val policy = Graphics.evaluatePolicy(api, didFallBack = false)
            assertFalse(policy.gpuVideoAllowed, "Expected gpuVideo blocked for $api")
            assertFalse(policy.hwdecAllowed, "Expected hwdec blocked for $api")
            assertTrue(policy.softwareRenderer, "Expected softwareRenderer=true for $api")
            assertTrue(policy.forceLightUi, "Expected forceLightUi=true for $api")
            assertTrue(policy.minGovernorLevel >= 1, "Expected minGovernorLevel>=1 for $api")
            assertFalse(policy.shadowsAllowed, "Expected shadowsAllowed=false for $api")
            assertFalse(policy.offscreenCompositingAllowed, "Expected offscreenCompositingAllowed=false for $api")
            assertTrue(policy.restricted, "Expected restricted policy for $api")
            assertTrue(policy.summary().contains("safe graphics / software renderer"), "Unexpected summary for $api: ${policy.summary()}")

            val fallbackPolicy = Graphics.evaluatePolicy(api, didFallBack = true)
            assertFalse(fallbackPolicy.gpuVideoAllowed, "Expected gpuVideo blocked on fallback for $api")
            assertFalse(fallbackPolicy.hwdecAllowed, "Expected hwdec blocked on fallback for $api")
            assertTrue(fallbackPolicy.softwareRenderer, "Expected softwareRenderer=true on fallback for $api")
            assertTrue(fallbackPolicy.forceLightUi, "Expected forceLightUi=true on fallback for $api")
            assertTrue(fallbackPolicy.minGovernorLevel >= 1, "Expected minGovernorLevel>=1 on fallback for $api")
            assertFalse(fallbackPolicy.shadowsAllowed, "Expected shadowsAllowed=false on fallback for $api")
            assertFalse(fallbackPolicy.offscreenCompositingAllowed, "Expected offscreenCompositingAllowed=false on fallback for $api")
            assertTrue(fallbackPolicy.summary().contains("automatic fallback to software renderer"))
        }

        val fallbackOpenGl = Graphics.evaluatePolicy("OPENGL", didFallBack = true)
        assertFalse(fallbackOpenGl.gpuVideoAllowed)
        assertFalse(fallbackOpenGl.hwdecAllowed)
        assertFalse(fallbackOpenGl.softwareRenderer)
        assertTrue(fallbackOpenGl.forceLightUi)
        assertTrue(fallbackOpenGl.minGovernorLevel >= 1)
        assertFalse(fallbackOpenGl.shadowsAllowed)
        assertFalse(fallbackOpenGl.offscreenCompositingAllowed)
        assertTrue(fallbackOpenGl.restricted)
        assertTrue(fallbackOpenGl.summary().contains("automatic fallback"))

        val fallbackSoftware = Graphics.evaluatePolicy("SOFTWARE_FAST", didFallBack = true)
        assertFalse(fallbackSoftware.gpuVideoAllowed)
        assertFalse(fallbackSoftware.hwdecAllowed)
        assertTrue(fallbackSoftware.softwareRenderer)
        assertTrue(fallbackSoftware.forceLightUi)
        assertTrue(fallbackSoftware.minGovernorLevel >= 1)
        assertFalse(fallbackSoftware.shadowsAllowed)
        assertFalse(fallbackSoftware.offscreenCompositingAllowed)
        assertTrue(fallbackSoftware.summary().contains("automatic fallback"))
    }

    @Test
    fun retryDirect3DResetsFallbackStatePersistsAutoAndFlagsRestartRequired() {
        if (!com.lagradost.desktop.runtime.AndroidRuntime.isInitialized) {
            val dir = java.nio.file.Files.createTempDirectory("cs3d-graphics-test").toFile()
            dir.deleteOnExit()
            com.lagradost.desktop.DesktopBootstrap.init(dir)
        }
        val prevChoice = Graphics.choice()
        val prevState = Graphics.readState()
        val prevRestart = Graphics.restartRequired
        try {
            Graphics.setChoice(RenderChoice.OpenGL)
            Graphics.writeState(Graphics.State(level = 1, pending = 2))
            Graphics.restartRequired = false

            assertEquals(RenderChoice.OpenGL, Graphics.choice())
            assertEquals(1, Graphics.readState().level)
            assertEquals(2, Graphics.readState().pending)
            assertFalse(Graphics.restartRequired)

            Graphics.retryDirect3D()

            assertEquals(RenderChoice.Auto, Graphics.choice())
            val resetState = Graphics.readState()
            assertEquals(0, resetState.level)
            assertEquals(0, resetState.pending)
            assertTrue(Graphics.restartRequired)
        } finally {
            Graphics.setChoice(prevChoice)
            Graphics.writeState(prevState)
            Graphics.restartRequired = prevRestart
        }
    }

    @Test
    fun explicitSoftwareFastPropertyActivatesSafePlaybackPolicyWithoutTouchingSavedAppearance() {
        val prevApi = Graphics.api
        val prevFellBack = Graphics.fellBack
        val prevNote = Graphics.note
        val prevProp = System.getProperty("skiko.renderApi")
        val prevNative = com.lagradost.desktop.ui.fluent.Appearance.nativePlayer
        val prevDecoder = com.lagradost.desktop.ui.fluent.Appearance.videoDecoder
        val prevUpscaler = com.lagradost.desktop.ui.fluent.Appearance.upscaler
        val prevBroken = com.lagradost.desktop.ui.screens.player.NativeVideo.broken
        try {
            com.lagradost.desktop.ui.fluent.Appearance.nativePlayer = true
            com.lagradost.desktop.ui.fluent.Appearance.videoDecoder = com.lagradost.desktop.ui.fluent.VideoDecoder.Auto
            com.lagradost.desktop.ui.fluent.Appearance.upscaler = com.lagradost.desktop.ui.fluent.Upscaler.Fsr
            com.lagradost.desktop.ui.screens.player.NativeVideo.broken = false

            System.setProperty("skiko.renderApi", "SOFTWARE_FAST")
            Graphics.applyAtStart(explicitProperty = true, fromArgs = null)
            assertEquals("SOFTWARE_FAST", Graphics.api)
            assertFalse(Graphics.fellBack)
            assertFalse(Graphics.gpuVideoAllowed)
            assertFalse(Graphics.hwdecAllowed)
            assertFalse(com.lagradost.desktop.ui.screens.player.NativeVideo.available())

            // Saved preferences must remain intact
            assertTrue(com.lagradost.desktop.ui.fluent.Appearance.nativePlayer)
            assertEquals(com.lagradost.desktop.ui.fluent.VideoDecoder.Auto, com.lagradost.desktop.ui.fluent.Appearance.videoDecoder)
            assertEquals(com.lagradost.desktop.ui.fluent.Upscaler.Fsr, com.lagradost.desktop.ui.fluent.Appearance.upscaler)

            // Fallback also blocks native video and hwdec
            Graphics.setRuntimeStateForTest("OPENGL", didFallBack = true)
            assertFalse(Graphics.gpuVideoAllowed)
            assertFalse(Graphics.hwdecAllowed)
            assertFalse(com.lagradost.desktop.ui.screens.player.NativeVideo.available())

            // Restoring a healthy hardware renderer re-enables the capability policy
            System.setProperty("skiko.renderApi", "DIRECT3D")
            Graphics.applyAtStart(explicitProperty = true, fromArgs = null)
            assertTrue(Graphics.gpuVideoAllowed)
            assertTrue(Graphics.hwdecAllowed)
            assertEquals(com.lagradost.desktop.DesktopPlatform.isWindows, com.lagradost.desktop.ui.screens.player.NativeVideo.available())
        } finally {
            Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote)
            if (prevProp == null) System.clearProperty("skiko.renderApi") else System.setProperty("skiko.renderApi", prevProp)
            com.lagradost.desktop.ui.fluent.Appearance.nativePlayer = prevNative
            com.lagradost.desktop.ui.fluent.Appearance.videoDecoder = prevDecoder
            com.lagradost.desktop.ui.fluent.Appearance.upscaler = prevUpscaler
            com.lagradost.desktop.ui.screens.player.NativeVideo.broken = prevBroken
        }
    }

    @Test
    fun mpvHwdecResolutionRespectsCapabilityPolicy() {
        for (decoder in com.lagradost.desktop.ui.fluent.VideoDecoder.entries) {
            assertEquals("no", com.lagradost.desktop.player.MpvPlayer.resolveHwdec(decoder, useNative = true, hwdecAllowed = false))
            assertEquals("no", com.lagradost.desktop.player.MpvPlayer.resolveHwdec(decoder, useNative = false, hwdecAllowed = false))
            assertEquals(decoder.native, com.lagradost.desktop.player.MpvPlayer.resolveHwdec(decoder, useNative = true, hwdecAllowed = true))
            assertEquals(decoder.copy, com.lagradost.desktop.player.MpvPlayer.resolveHwdec(decoder, useNative = false, hwdecAllowed = true))
        }
    }

    @Test
    fun compatibleDecoderResolvesPlatformCopyBackendAndRespectsSafeGraphics() {
        val compat = com.lagradost.desktop.ui.fluent.VideoDecoder.Compatible
        assertEquals("dxva2-copy", com.lagradost.desktop.player.MpvPlayer.resolveHwdec(compat, useNative = true, hwdecAllowed = true, isWindows = true))
        assertEquals("dxva2-copy", com.lagradost.desktop.player.MpvPlayer.resolveHwdec(compat, useNative = false, hwdecAllowed = true, isWindows = true))
        assertEquals("vaapi-copy", com.lagradost.desktop.player.MpvPlayer.resolveHwdec(compat, useNative = true, hwdecAllowed = true, isWindows = false))
        assertEquals("vaapi-copy", com.lagradost.desktop.player.MpvPlayer.resolveHwdec(compat, useNative = false, hwdecAllowed = true, isWindows = false))
        assertEquals("no", com.lagradost.desktop.player.MpvPlayer.resolveHwdec(compat, useNative = false, hwdecAllowed = false, isWindows = false))
        assertEquals("no", com.lagradost.desktop.player.MpvPlayer.resolveHwdec(compat, useNative = false, hwdecAllowed = false, isWindows = true))
    }

    @Test
    fun gpuPlayerPromptIsGatedToWindowsWithGpuVideoAllowed() {
        assertTrue(com.lagradost.desktop.ui.screens.player.PlayerSession.canOfferGpuPlayer(isWindows = true, gpuVideoAllowed = true, nativeBroken = false))
        assertFalse(com.lagradost.desktop.ui.screens.player.PlayerSession.canOfferGpuPlayer(isWindows = true, gpuVideoAllowed = true, nativeBroken = true))
        assertFalse(com.lagradost.desktop.ui.screens.player.PlayerSession.canOfferGpuPlayer(isWindows = true, gpuVideoAllowed = false, nativeBroken = false))
        assertFalse(com.lagradost.desktop.ui.screens.player.PlayerSession.canOfferGpuPlayer(isWindows = false, gpuVideoAllowed = true, nativeBroken = false))
        assertFalse(com.lagradost.desktop.ui.screens.player.PlayerSession.canOfferGpuPlayer(isWindows = false, gpuVideoAllowed = false, nativeBroken = false))
    }

    @Test
    fun safeGraphicsForcesLightModeAcrossAllPerformanceModesWithoutMutatingSavedPreference() {
        val prevApi = Graphics.api
        val prevFellBack = Graphics.fellBack
        val prevNote = Graphics.note
        val prevPerf = com.lagradost.desktop.ui.fluent.Appearance.performance
        try {
            for ((api, fellBack) in listOf("SOFTWARE_FAST" to false, "OPENGL" to true)) {
                Graphics.setRuntimeStateForTest(api, didFallBack = fellBack)
                for (mode in listOf(PerformanceMode.Auto, PerformanceMode.Full, PerformanceMode.Smooth, PerformanceMode.Light)) {
                    com.lagradost.desktop.ui.fluent.Appearance.performance = mode
                    assertTrue(LowEnd.active(mode), "Expected LowEnd.active=true for $mode under $api (fellBack=$fellBack)")
                    assertTrue(com.lagradost.desktop.ui.fluent.Appearance.light, "Expected Appearance.light=true for $mode under $api")
                    assertTrue(com.lagradost.desktop.ui.fluent.Appearance.lightFromPrefs(), "Expected lightFromPrefs=true under $api")
                    assertTrue(com.lagradost.desktop.player.PlaybackGovernor.level >= 1)
                    assertEquals(mode, com.lagradost.desktop.ui.fluent.Appearance.performance, "Saved performance mode must remain intact")
                    assertFalse(Graphics.gpuVideoAllowed)
                    assertFalse(Graphics.hwdecAllowed)
                }
            }

            // Recovering to Direct3D restores normal behavior for Full and Smooth without changing saved preference
            Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false)
            com.lagradost.desktop.ui.fluent.Appearance.performance = PerformanceMode.Full
            assertFalse(LowEnd.active(PerformanceMode.Full))
            assertFalse(com.lagradost.desktop.ui.fluent.Appearance.light)
            com.lagradost.desktop.ui.fluent.Appearance.performance = PerformanceMode.Smooth
            assertFalse(LowEnd.active(PerformanceMode.Smooth))
            assertFalse(com.lagradost.desktop.ui.fluent.Appearance.light)
        } finally {
            Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote)
            com.lagradost.desktop.ui.fluent.Appearance.performance = prevPerf
        }
    }

    @Test
    fun diagnosticsIncludesEffectiveGraphicsCapabilityPolicy() {
        val prevApi = Graphics.api
        val prevFellBack = Graphics.fellBack
        val prevNote = Graphics.note
        try {
            Graphics.setRuntimeStateForTest("SOFTWARE_FAST", didFallBack = false, runtimeNote = "SOFTWARE_FAST (your choice)")
            val report = com.lagradost.desktop.Diagnostics.build()
            assertTrue(report.contains("Window renderer: SOFTWARE_FAST (your choice)"), report)
            assertTrue(report.contains("Graphics policy: gpuVideo=blocked, hwdec=blocked (safe graphics / software renderer)"), report)
        } finally {
            Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote)
        }
    }

    @Test
    fun safeGraphicsAndGpuVideoAllowedWireIntoJcefRuntimeGpuPolicy() {
        val prevApi = Graphics.api
        val prevFellBack = Graphics.fellBack
        val prevNote = Graphics.note
        val prevProp = System.getProperty("skiko.renderApi")
        val prevPerf = com.lagradost.desktop.ui.fluent.Appearance.performance
        try {
            com.lagradost.desktop.ui.fluent.Appearance.performance = PerformanceMode.Full
            System.setProperty("skiko.renderApi", "OPENGL")
            Graphics.applyAtStart(explicitProperty = true, fromArgs = null)
            assertTrue(com.lagradost.desktop.runtime.web.JcefRuntime.gpuAllowedProvider())
            assertTrue(com.lagradost.desktop.runtime.web.WebRuntime.policy.gpuAllowed)
            assertFalse(com.lagradost.desktop.runtime.web.WebRuntime.policy.lowEnd)

            // --safe-graphics disables JCEF and WebView2 GPU even if explicitProperty is set
            Graphics.applyAtStart(explicitProperty = true, fromArgs = Graphics.choiceFromArgs(arrayOf("--safe-graphics")))
            assertFalse(com.lagradost.desktop.runtime.web.JcefRuntime.gpuAllowedProvider())
            assertFalse(com.lagradost.desktop.runtime.web.WebRuntime.policy.gpuAllowed)

            // --software also disables browser GPU
            Graphics.applyAtStart(explicitProperty = true, fromArgs = Graphics.choiceFromArgs(arrayOf("--software")))
            assertFalse(com.lagradost.desktop.runtime.web.JcefRuntime.gpuAllowedProvider())
            assertFalse(com.lagradost.desktop.runtime.web.WebRuntime.policy.gpuAllowed)

            // Automatic fallback (gpuVideoAllowed == false) disables browser GPU
            Graphics.setRuntimeStateForTest("OPENGL", didFallBack = true)
            assertFalse(com.lagradost.desktop.runtime.web.JcefRuntime.gpuAllowedProvider())
            assertFalse(com.lagradost.desktop.runtime.web.WebRuntime.policy.gpuAllowed)

            // Restoring healthy renderer re-enables browser GPU; Light mode toggles lowEnd
            Graphics.setRuntimeStateForTest("OPENGL", didFallBack = false)
            assertTrue(com.lagradost.desktop.runtime.web.JcefRuntime.gpuAllowedProvider())
            assertTrue(com.lagradost.desktop.runtime.web.WebRuntime.policy.gpuAllowed)

            com.lagradost.desktop.ui.fluent.Appearance.performance = PerformanceMode.Light
            assertTrue(com.lagradost.desktop.runtime.web.WebRuntime.policy.lowEnd)
        } finally {
            com.lagradost.desktop.ui.fluent.Appearance.performance = prevPerf
            Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote)
            if (prevProp == null) System.clearProperty("skiko.renderApi") else System.setProperty("skiko.renderApi", prevProp)
        }
    }

    @Test
    fun isSoftwareRendererMatchesSoftwareApisAndReactsToRuntimeState() {
        val prevApi = Graphics.api
        val prevFellBack = Graphics.fellBack
        val prevNote = Graphics.note
        try {
            for (gpuApi in listOf("DIRECT3D", "OPENGL", "METAL", "direct3d", " opengl ")) {
                Graphics.setRuntimeStateForTest(gpuApi, didFallBack = false)
                assertFalse(Graphics.isSoftwareRenderer, "Expected GPU renderer for $gpuApi")
            }
            for (swApi in listOf("SOFTWARE", "software", "SOFTWARE_FAST", "software_fast", " SOFTWARE_COMPAT ")) {
                Graphics.setRuntimeStateForTest(swApi, didFallBack = false)
                assertTrue(Graphics.isSoftwareRenderer, "Expected software renderer for $swApi")
            }
        } finally {
            Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote)
        }
    }
}
