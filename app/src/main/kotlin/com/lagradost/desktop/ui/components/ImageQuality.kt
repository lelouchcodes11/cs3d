package com.lagradost.desktop.ui.components

import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DecodeResult
import coil3.decode.DecodeUtils
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.request.Options
import coil3.request.maxBitmapSize
import coil3.size.Dimension
import coil3.size.Precision
import com.lagradost.desktop.platform.HighPerformance
import com.lagradost.desktop.ui.fluent.Appearance
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode

/**
 * Two things that make every picture of the app sharp.
 *
 * 1. [CrispDecoder]: Coil's decoder for the desktop draws a picture that is larger (or smaller) than its place with Skia's default sampling, which is
 *    "nearest neighbour": a 2000 x 3000 poster in a 340 x 510 card keeps one pixel in six, so edges turn into stairs and thin lines into
 *    speckles, and a 185 px poster stretched to 340 px is a mosaic. The same size is computed here, and the picture is made with the
 *    filters a photo editor uses (halving with a box average while it is more than twice too big, then a bicubic last step).
 * 2. [ImageUpgrade]: an extension often sends the small version of a picture (TMDB's w185 for a card that is 340 px on this screen, a banner of 780 px for a
 *    1920 px wide window). Before the picture is asked for, its address is changed to the size the place needs; when the larger one
 *    does not exist the original is used.
 */
internal object ImageQuality {
    val upgrade: Interceptor = ImageUpgrade
    val decoder: Decoder.Factory = CrispDecoder.Factory()

    internal fun decodeConcurrencyLimit(
        light: Boolean,
        highPerformance: Boolean,
        availableProcessors: Int = Runtime.getRuntime().availableProcessors(),
    ): Int {
        val tier = when {
            light -> if (availableProcessors <= 2) 1 else 2
            highPerformance -> 8
            else -> 4
        }
        return minOf(tier, availableProcessors.coerceAtLeast(1))
    }

    internal val currentDecodeConcurrencyLimit: Int
        get() = CrispDecoder.concurrencyLimit

    internal fun applyPerformanceMode(light: Boolean, highPerformance: Boolean) {
        CrispDecoder.setConcurrencyLimit(decodeConcurrencyLimit(light = light, highPerformance = highPerformance))
    }

    internal fun samplingModeFor(
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        light: Boolean = false,
    ): SamplingMode = when {
        srcW == dstW && srcH == dstH -> SamplingMode.DEFAULT
        light || (dstW <= 64 && dstH <= 64) -> SamplingMode.LINEAR
        else -> SamplingMode.CATMULL_ROM
    }

    /** The picture at [w] x [h] pixels: halved with a box average while it is more than twice too large, then one bicubic step (or bilinear in light mode) */
    fun scaled(image: Image, w: Int, h: Int, light: Boolean = false, job: Job? = null): Bitmap {
        var current = image
        var owned = false
        try {
            while (current.width >= w * 2 && current.height >= h * 2) {
                job?.ensureActive()
                val half = draw(current, current.width / 2, current.height / 2, SamplingMode.LINEAR)
                if (half.width == w && half.height == h) return half
                val next = half.use {
                    it.setImmutable()
                    Image.makeFromBitmap(it)
                }
                if (owned) current.close()
                current = next
                owned = true
            }
            job?.ensureActive()
            val sampling = samplingModeFor(current.width, current.height, w, h, light = light)
            return draw(current, w, h, sampling)
        } finally {
            if (owned) current.close()
        }
    }

    /**
     * Decode JPEGs in eighths, choosing the smallest native size covering both target dimensions.
     * WebP can scale to the target directly. Unsupported sizes fall back to the full decode.
     */
    fun reducedDecode(codec: Codec, srcW: Int, srcH: Int, w: Int, h: Int): Bitmap? {
        if (w >= srcW || h >= srcH) return null
        val width: Int
        val height: Int
        when (codec.encodedImageFormat) {
            org.jetbrains.skia.EncodedImageFormat.JPEG -> {
                // Skip 7/8. At that size keep the original detail for the final filter.
                val eighths = (1..6).firstOrNull {
                    (srcW * it + 7) / 8 >= w && (srcH * it + 7) / 8 >= h
                } ?: return null
                width = (srcW * eighths + 7) / 8
                height = (srcH * eighths + 7) / 8
            }
            org.jetbrains.skia.EncodedImageFormat.WEBP -> {
                width = w
                height = h
            }
            else -> return null
        }
        val bitmap = Bitmap()
        return try {
            bitmap.allocN32Pixels(width, height, false)
            codec.readPixels(bitmap)
            bitmap.setImmutable()
            bitmap
        } catch (_: Exception) {
            bitmap.close()
            null
        }
    }

    private fun draw(image: Image, w: Int, h: Int, sampling: SamplingMode): Bitmap {
        val bitmap = Bitmap()
        try {
            bitmap.allocN32Pixels(w, h, false)
            Canvas(bitmap).use { canvas ->
                canvas.drawImageRect(image, Rect.makeWH(image.width.toFloat(), image.height.toFloat()), Rect.makeWH(w.toFloat(), h.toFloat()), sampling, null, true)
            }
            return bitmap
        } catch (t: Throwable) {
            bitmap.close()
            throw t
        }
    }

    /**
     * Reuse a single native [Data] buffer for codec probe and pixel decode (1:1 direct, reduced decode,
     * or full direct decode), closing the encoded native buffer before any Canvas rescaling so two copies
     * of the encoded bytes are never held in off-heap memory simultaneously.
     */
    fun decode(bytes: ByteArray, light: Boolean = false, job: Job? = null, target: (Int, Int) -> Pair<Int, Int>): DecodeResult {
        job?.ensureActive()
        var decodedBitmap: Bitmap? = null
        var targetW = 0
        var targetH = 0
        var sampled = false
        var directReady = false

        Data.makeFromBytes(bytes).use { data ->
            runCatching { Codec.makeFromData(data) }.getOrNull()?.use { codec ->
                val srcW = codec.width
                val srcH = codec.height
                val (w, h) = target(srcW, srcH)
                job?.ensureActive()
                targetW = w
                targetH = h
                sampled = w < srcW || h < srcH
                if (w == srcW && h == srcH) {
                    val direct = Bitmap()
                    val ok = try {
                        direct.allocN32Pixels(srcW, srcH, false)
                        codec.readPixels(direct)
                        direct.setImmutable()
                        true
                    } catch (_: Exception) {
                        direct.close()
                        false
                    }
                    if (ok) {
                        decodedBitmap = direct
                        directReady = true
                        return@use
                    }
                }
                val reduced = reducedDecode(codec, srcW, srcH, w, h)
                if (reduced != null) {
                    decodedBitmap = reduced
                    sampled = true
                    directReady = reduced.width == w && reduced.height == h
                    return@use
                }
                job?.ensureActive()
                // Decode directly from the already-open codec so we don't
                // copy bytes a second time into native memory or re-parse image headers via makeFromEncoded.
                val full = Bitmap()
                val ok = try {
                    full.allocN32Pixels(srcW, srcH, false)
                    codec.readPixels(full)
                    full.setImmutable()
                    true
                } catch (_: Exception) {
                    full.close()
                    false
                }
                if (ok) {
                    decodedBitmap = full
                }
            }
        }

        val bmp = decodedBitmap
        if (bmp != null) {
            if (directReady) {
                if (job != null && !job.isActive) {
                    bmp.close()
                    job.ensureActive()
                }
                return DecodeResult(bmp.asImage(), isSampled = sampled)
            }
            val output = bmp.use {
                job?.ensureActive()
                Image.makeFromBitmap(it).use { image -> scaled(image, targetW, targetH, light = light, job = job) }
            }
            output.setImmutable()
            return DecodeResult(output.asImage(), isSampled = sampled)
        }

        job?.ensureActive()
        return Image.makeFromEncoded(bytes).use { image ->
            val (w, h) = target(image.width, image.height)
            val output = scaled(image, w, h, light = light, job = job)
            output.setImmutable()
            DecodeResult(output.asImage(), isSampled = w < image.width || h < image.height)
        }
    }

    private val tmdb = Regex("""(image\.tmdb\.org/t/p/)(w\d+|original)(/)""")
    private val tmdbSizes = intArrayOf(185, 342, 500, 780, 1280)
    private val tmdbLightSizes = intArrayOf(185, 342, 500)
    private val metahub = Regex("""((?:images|live)\.metahub\.space/(?:poster|background|logo)/)(small|medium|large)(/)""")
    private val metahubSizes = listOf("small", "medium", "large")
    // the episode stills of the Netflix / Hotstar mirrors (CNCVerse): the extensions ask for 150 px (a 150 x 84 picture blown up on a 430 px card);
    // the same address serves 300, 480, 720 and 1280 px (checked 2026-11-11). A size that is missing falls back to the original (ImageUpgrade).
    private val mirrorStill = Regex("""(imgcdn\.[a-z]+/(?:epimg|hsepimg)/)(\d+)(/)""")
    private val mirrorStillSizes = intArrayOf(300, 480, 720, 1280)
    private val mirrorStillLightSizes = intArrayOf(300, 480, 720)

    /**
     * The address of a larger version of a picture that has several, or null (the address is not one of those, the picture is large enough already, or
     * [need], the pixels the picture must have across to be sharp where it is drawn, is not known)
     */
    fun betterUrl(url: String, need: Int, light: Boolean = false): String? {
        if (need <= 0) return null
        if ("image.tmdb.org/t/p/" in url) tmdb.find(url)?.let { m ->
            val current = m.groupValues[2]
            if (current == "original") return null
            val have = current.drop(1).toIntOrNull() ?: return null
            if (have * 10 >= need * 9) return null
            if (light) {
                val pick = tmdbLightSizes.firstOrNull { it > have && it * 100 >= need * 95 } ?: tmdbLightSizes.last()
                return if (pick <= have) null else url.replaceRange(m.groups[2]!!.range, "w$pick")
            }
            val pick = tmdbSizes.firstOrNull { it > have && it * 100 >= need * 95 }
            return url.replaceRange(m.groups[2]!!.range, if (pick != null) "w$pick" else "original")
        }
        if ("imgcdn." in url) mirrorStill.find(url)?.let { m ->
            val have = m.groupValues[2].toIntOrNull() ?: return null
            if (have * 10 >= need * 9) return null
            val sizes = if (light) mirrorStillLightSizes else mirrorStillSizes
            val pick = sizes.firstOrNull { it > have && it * 100 >= need * 95 } ?: sizes.last()
            return if (pick <= have) null else url.replaceRange(m.groups[2]!!.range, pick.toString())
        }
        if (".metahub.space/" in url) metahub.find(url)?.let { m ->
            val rank = metahubSizes.indexOf(m.groupValues[2])
            val maxRank = if (light) 1 else 2
            val want = (if (need > 320) 2 else if (need > 160) 1 else 0).coerceAtMost(maxRank)
            if (want <= rank) return null
            return url.replaceRange(m.groups[2]!!.range, metahubSizes[want])
        }
        return null
    }
}

/**
 * Dynamically bounded coroutine concurrency limiter.
 * Lowering [limit] lets already-running permits finish naturally while holding new arrivals until
 * in-flight count drops below the new limit; raising [limit] immediately wakes waiting coroutines.
 */
internal class DynamicConcurrencyLimiter(initialLimit: Int) {
    private class Waiter(val cont: CancellableContinuation<Unit>) {
        var granted = false
        var cancelled = false
    }

    private val lock = Any()
    private var _limit = initialLimit.coerceAtLeast(1)
    private var inFlight = 0
    private val waiters = ArrayDeque<Waiter>()

    val limit: Int
        get() = synchronized(lock) { _limit }

    fun setLimit(newLimit: Int) {
        val toResume = ArrayList<CancellableContinuation<Unit>>()
        synchronized(lock) {
            _limit = newLimit.coerceAtLeast(1)
            drainWaitersLocked(toResume)
        }
        resumeWaiters(toResume)
    }

    suspend fun <T> withPermit(block: suspend () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    private suspend fun acquire() {
        val fastAcquired = synchronized(lock) {
            if (inFlight < _limit && waiters.isEmpty()) {
                inFlight++
                true
            } else {
                false
            }
        }
        if (fastAcquired) return

        suspendCancellableCoroutine<Unit> { cont ->
            var acquiredNow = false
            var waiter: Waiter? = null
            synchronized(lock) {
                if (inFlight < _limit && waiters.isEmpty()) {
                    inFlight++
                    acquiredNow = true
                } else {
                    val w = Waiter(cont)
                    waiter = w
                    waiters.addLast(w)
                }
            }
            if (acquiredNow) {
                cont.resume(Unit) { _, _, _ -> release() }
            } else {
                cont.invokeOnCancellation {
                    synchronized(lock) {
                        val w = waiter
                        if (w != null && !w.granted) {
                            w.cancelled = true
                            waiters.remove(w)
                        }
                    }
                }
            }
        }
    }

    private fun release() {
        val toResume = ArrayList<CancellableContinuation<Unit>>()
        synchronized(lock) {
            inFlight = (inFlight - 1).coerceAtLeast(0)
            drainWaitersLocked(toResume)
        }
        resumeWaiters(toResume)
    }

    private fun drainWaitersLocked(toResume: MutableList<CancellableContinuation<Unit>>) {
        while (inFlight < _limit && waiters.isNotEmpty()) {
            val w = waiters.removeFirst()
            if (!w.cancelled && w.cont.isActive) {
                w.granted = true
                inFlight++
                toResume.add(w.cont)
            }
        }
    }

    private fun resumeWaiters(toResume: List<CancellableContinuation<Unit>>) {
        for (cont in toResume) {
            cont.resume(Unit) { _, _, _ -> release() }
        }
    }
}

private class CrispDecoder(private val source: ImageSource, private val options: Options) : Decoder {
    companion object {
        // Limit simultaneous native pixel buffers separately from network concurrency.
        private val limiter = DynamicConcurrencyLimiter(
            ImageQuality.decodeConcurrencyLimit(
                light = HighPerformance.lightAtStart,
                highPerformance = HighPerformance.atStart,
            ),
        )

        val concurrencyLimit: Int
            get() = limiter.limit

        fun setConcurrencyLimit(limit: Int) {
            limiter.setLimit(limit)
        }
    }

    override suspend fun decode(): DecodeResult = limiter.withPermit {
        val job = currentCoroutineContext().job
        job.ensureActive()
        ImageQuality.decode(
            bytes = source.source().use { it.readByteArray() },
            light = Appearance.light,
            job = job,
            target = ::target,
        )
    }

    /** The size Coil's own decoder would make (same rules, so the memory cache treats the result as before) */
    private fun target(srcW: Int, srcH: Int): Pair<Int, Int> {
        val dst = DecodeUtils.computeDstSize(srcW, srcH, options.size, options.scale, options.maxBitmapSize)
        var multiplier = DecodeUtils.computeSizeMultiplier(srcW, srcH, dst.first, dst.second, options.scale)
        if (options.precision == Precision.INEXACT) multiplier = multiplier.coerceAtMost(1.0)
        return (multiplier * srcW).toInt().coerceAtLeast(1) to (multiplier * srcH).toInt().coerceAtLeast(1)
    }

    class Factory : Decoder.Factory {
        override fun create(result: SourceFetchResult, options: Options, imageLoader: ImageLoader): Decoder = CrispDecoder(result.source, options)
    }
}

private object ImageUpgrade : Interceptor {
    /** addresses whose larger version did not exist: not asked again in this run (bounded for long sessions) */
    private const val MAX_MISSING = 2048
    private val missing = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val url = chain.request.data as? String
        if (url == null || url in missing) return chain.proceed()
        val size = chain.size
        val width = (size.width as? Dimension.Pixels)?.px ?: 0
        val height = (size.height as? Dimension.Pixels)?.px ?: 0
        val better = ImageQuality.betterUrl(url, maxOf(width, height * 2 / 3), light = Appearance.light)
        if (better == null || better == url) return chain.proceed()
        val result = chain.withRequest(chain.request.newBuilder().data(better).build()).proceed()
        if (result is ErrorResult) {
            currentCoroutineContext().ensureActive()
            if (missing.size >= MAX_MISSING) missing.clear()
            missing += url
            return chain.proceed()
        }
        return result
    }
}
