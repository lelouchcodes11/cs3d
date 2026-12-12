package com.lagradost.desktop.ui.screens.player

import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class VideoDrawHelperTest {
    @Test
    fun samplingModeUsesDefaultForUnscaledFrames() {
        assertEquals(
            SamplingMode.DEFAULT,
            videoSamplingMode(1920, 1080, 1920, 1080, lightMode = false, gpuVideoAllowed = true, qualityCapPixels = 0L),
        )
        assertEquals(
            SamplingMode.DEFAULT,
            videoSamplingMode(1920, 1080, 1920, 1080, lightMode = true, gpuVideoAllowed = false, qualityCapPixels = 921_600L),
        )
    }

    @Test
    fun samplingModeUsesCatmullRomOnUnrestrictedHardwareGpuWhenScaled() {
        assertEquals(
            SamplingMode.CATMULL_ROM,
            videoSamplingMode(1280, 720, 1920, 1080, lightMode = false, gpuVideoAllowed = true, qualityCapPixels = 0L),
        )
    }

    @Test
    fun samplingModeUsesLinearWhenLightSoftwareOrGovernorThrottled() {
        assertEquals(
            SamplingMode.LINEAR,
            videoSamplingMode(1280, 720, 1920, 1080, lightMode = true, gpuVideoAllowed = true, qualityCapPixels = 0L),
            "Low-end PC mode must select LINEAR on scaled frames",
        )
        assertEquals(
            SamplingMode.LINEAR,
            videoSamplingMode(1280, 720, 1920, 1080, lightMode = false, gpuVideoAllowed = false, qualityCapPixels = 0L),
            "Software Skia (!Graphics.gpuVideoAllowed) must select LINEAR on scaled frames",
        )
        assertEquals(
            SamplingMode.LINEAR,
            videoSamplingMode(1280, 720, 1920, 1080, lightMode = false, gpuVideoAllowed = true, qualityCapPixels = 1280L * 720L),
            "Governor qualityCapPixels > 0 must select LINEAR on scaled frames",
        )
    }

    @Test
    fun videoDrawCacheReusesPaintRectMatrixAndClosesShadersOnSwapAndDispose() {
        val img1 = Surface.makeRasterN32Premul(8, 8).use { it.makeImageSnapshot() }
        val img2 = Surface.makeRasterN32Premul(8, 8).use { it.makeImageSnapshot() }
        val cache = VideoDrawCache()
        try {
            val paint1 = cache.paint
            val paint2 = cache.paint
            assertSame(paint1, paint2, "Paint must be reused across frames")
            assertFalse(paint1.isClosed)

            val rect1 = cache.dstRect(1920f, 1080f)
            val rect2 = cache.dstRect(1920f, 1080f)
            assertSame(rect1, rect2, "Rect must be cached for unchanged dimensions")
            val rect3 = cache.dstRect(1280f, 720f)
            assertNotSame(rect1, rect3, "Rect must update when dimensions change")

            val mat1 = cache.scaleMatrix(1.5f, 1.5f)
            val mat2 = cache.scaleMatrix(1.5f, 1.5f)
            assertSame(mat1.mat, mat2.mat, "Matrix33 backing array must be cached for unchanged scale")
            val mat3 = cache.scaleMatrix(2f, 2f)
            assertNotSame(mat1.mat, mat3.mat, "Matrix33 backing array must update when scale changes")

            // Primary shader reused for identical Image identity
            val shader1a = cache.shaderFor(img1, SamplingMode.LINEAR, 2f, 2f, secondary = false)
            val shader1b = cache.shaderFor(img1, SamplingMode.LINEAR, 2f, 2f, secondary = false)
            assertSame(shader1a, shader1b, "Shader must be reused for identical Image identity")
            assertFalse(shader1a.isClosed)

            // Secondary slot caches independently without closing primary
            val secondaryShader = cache.shaderFor(img2, SamplingMode.LINEAR, 2f, 2f, secondary = true)
            assertNotSame(shader1a, secondaryShader)
            assertFalse(shader1a.isClosed)
            assertFalse(secondaryShader.isClosed)

            // Clearing secondary closes secondary immediately while preserving primary
            cache.clearSecondary()
            assertTrue(secondaryShader.isClosed, "Secondary shader must close immediately on clearSecondary()")
            assertFalse(shader1a.isClosed, "Primary shader must remain open when secondary clears")

            // Swapping primary image closes previous primary shader immediately
            val shader2 = cache.shaderFor(img2, SamplingMode.LINEAR, 2f, 2f, secondary = false)
            assertNotSame(shader1a, shader2)
            assertTrue(shader1a.isClosed, "Previous shader must close immediately when image swaps")
            assertFalse(shader2.isClosed)

            // Closing cache closes paint and active shader
            cache.close()
            assertTrue(shader2.isClosed, "Active shader must close when VideoDrawCache closes")
            assertTrue(cache.paint.isClosed, "Paint must close when VideoDrawCache closes")
        } finally {
            cache.close()
            img1.close()
            img2.close()
        }
    }
}
