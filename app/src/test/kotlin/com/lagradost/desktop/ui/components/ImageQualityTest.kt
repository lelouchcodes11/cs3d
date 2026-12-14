package com.lagradost.desktop.ui.components

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.Codec
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImageQualityTest {
    private val tmdb = "https://image.tmdb.org/t/p/%s/9O7gLzmreU0nGkIB6K3BsJbzvNv.jpg"

    @Test
    fun aSmallTmdbPictureAsksForTheSizeThePlaceNeeds() {
        // a 340 px card on a 150 % screen
        assertEquals(tmdb.format("w342"), ImageQuality.betterUrl(tmdb.format("w185"), 340))
        // the whole width of a 1920 px window: only the original is big enough
        assertEquals(tmdb.format("original"), ImageQuality.betterUrl(tmdb.format("w780"), 1920))
        assertEquals(tmdb.format("w1280"), ImageQuality.betterUrl(tmdb.format("w780"), 1200))
    }

    @Test
    fun aPictureThatIsLargeEnoughIsLeftAlone() {
        assertNull(ImageQuality.betterUrl(tmdb.format("w342"), 340))
        assertNull(ImageQuality.betterUrl(tmdb.format("w500"), 340))
        assertNull(ImageQuality.betterUrl(tmdb.format("original"), 4000))
        assertNull(ImageQuality.betterUrl(tmdb.format("w185"), 0))
        assertNull(ImageQuality.betterUrl("https://example.com/poster-185x278.jpg", 340))
    }

    @Test
    fun metahubSizesGoUpOnly() {
        val small = "https://images.metahub.space/poster/small/tt0111161/img"
        assertEquals("https://images.metahub.space/poster/large/tt0111161/img", ImageQuality.betterUrl(small, 340))
        assertEquals("https://images.metahub.space/poster/medium/tt0111161/img", ImageQuality.betterUrl(small, 200))
        assertNull(ImageQuality.betterUrl("https://images.metahub.space/poster/large/tt0111161/img", 340))
    }

    @Test
    fun mirrorEpisodeStillsAskForTheSizeTheCardNeeds() {
        val still = "https://imgcdn.kim/epimg/150/80114856.jpg"
        // a 430 dp episode card on a 150 % screen: 645 px
        assertEquals("https://imgcdn.kim/epimg/720/80114856.jpg", ImageQuality.betterUrl(still, 645))
        assertEquals("https://imgcdn.kim/epimg/300/80114856.jpg", ImageQuality.betterUrl(still, 280))
        assertEquals("https://imgcdn.kim/hsepimg/1280/123.jpg", ImageQuality.betterUrl("https://imgcdn.kim/hsepimg/150/123.jpg", 3000))
        assertNull(ImageQuality.betterUrl("https://imgcdn.kim/epimg/1280/80114856.jpg", 3000))
        assertNull(ImageQuality.betterUrl(still, 140))
        // the posters of the same host have one size only
        assertNull(ImageQuality.betterUrl("https://imgcdn.kim/nf/v/200/80114856.jpg", 645))
    }

    @Test
    fun shrinkingAveragesInsteadOfPickingOnePixel() {
        // a 1 px checkerboard has no detail that survives a 4 x reduction: every pixel of the result is grey. Nearest neighbour keeps black or white.
        val size = 400
        val pixels = ByteArray(size * size * 4) { i -> if (i % 4 == 3) 0xFF.toByte() else if (((i / 4) % size + (i / 4) / size) % 2 == 0) 0 else 0xFF.toByte() }
        val source = Bitmap().apply { installPixels(ImageInfo.makeN32(size, size, ColorAlphaType.OPAQUE), pixels, size * 4) }
        source.setImmutable()
        val image = Image.makeFromBitmap(source)
        val out = ImageQuality.scaled(image, 100, 100)
        assertEquals(100, out.width)
        val bytes = assertNotNull(out.readPixels(ImageInfo.makeN32(100, 100, ColorAlphaType.OPAQUE), 400, 0, 0))
        var worst = 0
        for (y in 20 until 80) for (x in 20 until 80) {
            val grey = bytes[(y * 100 + x) * 4].toInt() and 0xFF
            worst = maxOf(worst, kotlin.math.abs(grey - 127))
        }
        assertTrue(worst <= 12, "the reduced checkerboard is not grey (off by $worst)")
    }

    @Test
    fun aJpegIsDecodedAtAReducedSizeThatLooksLikeTheFullOneScaledDown() {
        // a smooth 800 x 1200 picture with some detail, as a JPEG
        val w = 800; val h = 1200
        val pixels = ByteArray(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            val i = (y * w + x) * 4
            pixels[i] = (x * 255 / w).toByte(); pixels[i + 1] = (y * 255 / h).toByte(); pixels[i + 2] = (((x / 20 + y / 20) % 2) * 90 + 60).toByte(); pixels[i + 3] = 0xFF.toByte()
        }
        val source = Bitmap().apply { installPixels(ImageInfo.makeN32(w, h, ColorAlphaType.OPAQUE), pixels, w * 4) }
        source.setImmutable()
        val jpeg = org.jetbrains.skia.Data.makeFromBytes(Image.makeFromBitmap(source).encodeToData(org.jetbrains.skia.EncodedImageFormat.JPEG, 92)!!.bytes)
        val codec = org.jetbrains.skia.Codec.makeFromData(jpeg)
        // the card needs 200 x 300: a quarter of the picture is enough
        val reduced = assertNotNull(ImageQuality.reducedDecode(codec, w, h, 200, 300))
        assertEquals(200, reduced.width)
        assertEquals(300, reduced.height)
        // a card as large as the picture needs the whole of it
        assertNull(ImageQuality.reducedDecode(codec, w, h, 700, 1000))
        val viaReduced = reduced
        for ((width, height) in listOf(200 to 300, 190 to 285, 800 to 1200)) {
            val result = ImageQuality.decode(jpeg.bytes) { _, _ -> width to height }
            assertEquals(width, result.image.width)
            assertEquals(height, result.image.height)
            assertEquals(width < w, result.isSampled)
        }
        val whole = ImageQuality.scaled(Image.makeFromEncoded(jpeg.bytes), 200, 300)
        val a = assertNotNull(viaReduced.readPixels(ImageInfo.makeN32(200, 300, ColorAlphaType.OPAQUE), 800, 0, 0))
        val b = assertNotNull(whole.readPixels(ImageInfo.makeN32(200, 300, ColorAlphaType.OPAQUE), 800, 0, 0))
        var sum = 0L
        for (i in a.indices) sum += kotlin.math.abs((a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF))
        val mean = sum.toDouble() / a.size
        assertTrue(mean < 3.0, "the reduced decode differs from the scaled whole one by $mean on average")
    }

    @Test
    fun nativeDecodeCoversOddPosterDimensionsWithoutFullSizeIntermediate() {
        Bitmap().use { source ->
            source.allocN32Pixels(342, 513, true)
            source.erase(0xff2288aa.toInt())
            source.setImmutable()
            Image.makeFromBitmap(source).use { image ->
                for (format in listOf(EncodedImageFormat.JPEG, EncodedImageFormat.WEBP)) {
                    assertNotNull(image.encodeToData(format, 95)).use { data ->
                        Codec.makeFromData(data).use { codec ->
                            assertNotNull(ImageQuality.reducedDecode(codec, 342, 513, 183, 274)).use { bitmap ->
                                val expected = if (format == EncodedImageFormat.JPEG) 214 to 321 else 183 to 274
                                assertEquals(expected, bitmap.width to bitmap.height)
                                assertTrue((bitmap.getColor(90, 130) and 255) in 160..180)
                            }
                        }
                        val result = ImageQuality.decode(data.bytes) { _, _ -> 183 to 274 }
                        assertEquals(183 to 274, result.image.width to result.image.height)
                        assertTrue(result.isSampled)
                    }
                }
            }
        }
    }

    @Test
    fun cancelledPostersDoNotStartNativeWorkOrScaling() {
        val job = kotlinx.coroutines.Job().also { it.cancel() }
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            ImageQuality.decode(byteArrayOf(), job = job) { _, _ -> error("Unexpected decode") }
        }
        Bitmap().use { source ->
            source.allocN32Pixels(128, 128)
            source.setImmutable()
            Image.makeFromBitmap(source).use { image ->
                assertFailsWith<kotlinx.coroutines.CancellationException> {
                    ImageQuality.scaled(image, 8, 8, job = job)
                }
                assertTrue(!image.isClosed)
            }
        }
    }

    @Test
    fun lightModeCapsBetterUrlUpgrades() {
        // TMDB caps at w500 and never returns w1280 or original
        assertEquals(tmdb.format("w342"), ImageQuality.betterUrl(tmdb.format("w185"), 340, light = true))
        assertEquals(tmdb.format("w500"), ImageQuality.betterUrl(tmdb.format("w185"), 1920, light = true))
        assertEquals(tmdb.format("w500"), ImageQuality.betterUrl(tmdb.format("w342"), 1200, light = true))
        assertNull(ImageQuality.betterUrl(tmdb.format("w500"), 1920, light = true))
        assertNull(ImageQuality.betterUrl(tmdb.format("w780"), 1920, light = true))
        assertNull(ImageQuality.betterUrl(tmdb.format("w780"), 1200, light = true))

        // Mirror stills cap at 720 and never return 1280
        val still = "https://imgcdn.kim/epimg/150/80114856.jpg"
        assertEquals("https://imgcdn.kim/epimg/300/80114856.jpg", ImageQuality.betterUrl(still, 280, light = true))
        assertEquals("https://imgcdn.kim/epimg/720/80114856.jpg", ImageQuality.betterUrl(still, 645, light = true))
        assertEquals("https://imgcdn.kim/hsepimg/720/123.jpg", ImageQuality.betterUrl("https://imgcdn.kim/hsepimg/150/123.jpg", 3000, light = true))
        assertNull(ImageQuality.betterUrl("https://imgcdn.kim/epimg/720/80114856.jpg", 3000, light = true))

        // Metahub caps at medium and never returns large
        val small = "https://images.metahub.space/poster/small/tt0111161/img"
        assertEquals("https://images.metahub.space/poster/medium/tt0111161/img", ImageQuality.betterUrl(small, 340, light = true))
        assertEquals("https://images.metahub.space/poster/medium/tt0111161/img", ImageQuality.betterUrl(small, 200, light = true))
        assertNull(ImageQuality.betterUrl("https://images.metahub.space/poster/medium/tt0111161/img", 340, light = true))
    }

    @Test
    fun lightModeUsesLinearSamplingAbove64x64() {
        assertEquals(org.jetbrains.skia.SamplingMode.DEFAULT, ImageQuality.samplingModeFor(200, 200, 200, 200, light = false))
        assertEquals(org.jetbrains.skia.SamplingMode.DEFAULT, ImageQuality.samplingModeFor(200, 200, 200, 200, light = true))
        assertEquals(org.jetbrains.skia.SamplingMode.LINEAR, ImageQuality.samplingModeFor(200, 200, 64, 64, light = false))
        assertEquals(org.jetbrains.skia.SamplingMode.CATMULL_ROM, ImageQuality.samplingModeFor(200, 200, 120, 120, light = false))
        assertEquals(org.jetbrains.skia.SamplingMode.LINEAR, ImageQuality.samplingModeFor(200, 200, 120, 120, light = true))

        // Verify scaled() actually produces different (non-overshooting) output with light=true vs light=false on a sharp step edge > 64x64
        val srcW = 160
        val srcH = 160
        val pixels = ByteArray(srcW * srcH * 4) { i ->
            val px = (i / 4) % srcW
            val channel = i % 4
            when {
                channel == 3 -> 0xFF.toByte()
                px < srcW / 2 -> 40.toByte()
                else -> 215.toByte()
            }
        }
        val source = Bitmap().apply { installPixels(ImageInfo.makeN32(srcW, srcH, ColorAlphaType.OPAQUE), pixels, srcW * 4) }
        source.setImmutable()
        val image = Image.makeFromBitmap(source)
        val bicubic = ImageQuality.scaled(image, 120, 120, light = false)
        val linear = ImageQuality.scaled(image, 120, 120, light = true)
        try {
            val bicubicBytes = assertNotNull(bicubic.readPixels(ImageInfo.makeN32(120, 120, ColorAlphaType.OPAQUE), 120 * 4, 0, 0))
            val linearBytes = assertNotNull(linear.readPixels(ImageInfo.makeN32(120, 120, ColorAlphaType.OPAQUE), 120 * 4, 0, 0))
            // Bilinear stays strictly within [40, 215]; Catmull-Rom overshoots past 215 or undershoots below 40 near the step edge
            var linearOutOfRange = false
            var bicubicOutOfRange = false
            for (x in 0 until 120) {
                val idx = (60 * 120 + x) * 4
                val lVal = linearBytes[idx].toInt() and 0xFF
                val bVal = bicubicBytes[idx].toInt() and 0xFF
                if (lVal < 40 || lVal > 215) linearOutOfRange = true
                if (bVal < 40 || bVal > 215) bicubicOutOfRange = true
            }
            assertTrue(!linearOutOfRange, "Linear sampling should not ring outside [40, 215]")
            assertTrue(bicubicOutOfRange, "Catmull-Rom sampling should exhibit expected edge overshoot outside [40, 215]")
        } finally {
            bicubic.close()
            linear.close()
            image.close()
            source.close()
        }
    }

    @Test
    fun decodeConcurrencyLimitRespectsTiersPriorityAndCpuCount() {
        assertEquals(2, ImageQuality.decodeConcurrencyLimit(light = true, highPerformance = false, availableProcessors = 16))
        assertEquals(2, ImageQuality.decodeConcurrencyLimit(light = true, highPerformance = true, availableProcessors = 16))
        assertEquals(4, ImageQuality.decodeConcurrencyLimit(light = false, highPerformance = false, availableProcessors = 16))
        assertEquals(8, ImageQuality.decodeConcurrencyLimit(light = false, highPerformance = true, availableProcessors = 16))

        // Bounded by CPU count
        assertEquals(1, ImageQuality.decodeConcurrencyLimit(light = true, highPerformance = false, availableProcessors = 1))
        assertEquals(1, ImageQuality.decodeConcurrencyLimit(light = true, highPerformance = false, availableProcessors = 2))
        assertEquals(2, ImageQuality.decodeConcurrencyLimit(light = false, highPerformance = false, availableProcessors = 2))
        assertEquals(4, ImageQuality.decodeConcurrencyLimit(light = false, highPerformance = true, availableProcessors = 4))
    }

    @Test
    fun dynamicConcurrencyLimiterEnforcesRuntimeTransitionsWithoutLeakingPermits() = runBlocking {
        val limiter = DynamicConcurrencyLimiter(initialLimit = 4)
        val gates = List(6) { CompletableDeferred<Unit>() }
        val entered = java.util.concurrent.atomic.AtomicInteger(0)

        // Acquire 4 permits at initial limit=4
        val initialJobs = List(4) { i ->
            launch(Dispatchers.Default) {
                limiter.withPermit {
                    entered.incrementAndGet()
                    gates[i].await()
                }
            }
        }
        while (entered.get() < 4) delay(5)

        // Shrink limit to 2 while 4 are in flight; a 5th arrival must wait until in-flight drops below 2
        limiter.setLimit(2)
        assertEquals(2, limiter.limit)

        val waiterJob = launch(Dispatchers.Default) {
            limiter.withPermit {
                entered.incrementAndGet()
                gates[4].await()
            }
        }
        // Release 2 of the 4 -> in-flight is 2 (not < 2), waiter must still be blocked
        gates[0].complete(Unit)
        gates[1].complete(Unit)
        initialJobs[0].join()
        initialJobs[1].join()
        delay(30)
        assertEquals(4, entered.get(), "Waiter should remain blocked while 2 permits are still in flight at limit=2")

        // Release a 3rd -> in-flight drops to 1 (< 2), waiter enters
        gates[2].complete(Unit)
        initialJobs[2].join()
        while (entered.get() < 5) delay(5)

        // Enqueue a 6th arrival while 2 permits (job 3 and waiterJob) are held at limit=2, then raise limit to 4 -> wakes immediately
        val growthWaiter = launch(Dispatchers.Default) {
            limiter.withPermit {
                entered.incrementAndGet()
                gates[5].await()
            }
        }
        delay(30)
        assertEquals(5, entered.get(), "6th arrival should block at limit=2")
        limiter.setLimit(4)
        while (entered.get() < 6) delay(5)

        gates[3].complete(Unit)
        gates[4].complete(Unit)
        gates[5].complete(Unit)
        initialJobs[3].join()
        waiterJob.join()
        growthWaiter.join()
    }
}
