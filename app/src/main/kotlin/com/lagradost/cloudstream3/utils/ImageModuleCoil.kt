package com.lagradost.cloudstream3.utils

import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Build.VERSION.SDK_INT
import android.util.Log
import android.widget.ImageView
import androidx.annotation.DrawableRes
import coil3.EventListener
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.dispose
import coil3.get // desktop: SingletonImageLoader.get(android Context)
import coil3.load
import coil3.memory.MemoryCache
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.crossfade
import coil3.util.DebugLogger
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.network.buildDefaultClient
import okio.Path.Companion.toOkioPath
import java.io.File
import java.nio.ByteBuffer

object ImageLoader {
    private const val TAG = "CoilImgLoader"

    internal const val LIGHT_MEMORY_CACHE_BYTES = 64L * 1024 * 1024
    internal const val NORMAL_MEMORY_CACHE_BYTES = 160L * 1024 * 1024
    internal const val HIGH_PERFORMANCE_MEMORY_CACHE_BYTES = 512L * 1024 * 1024

    internal const val LIGHT_DISK_CACHE_BYTES = 150L * 1024 * 1024
    internal const val NORMAL_DISK_CACHE_BYTES = 400L * 1024 * 1024
    internal const val HIGH_PERFORMANCE_DISK_CACHE_BYTES = 1536L * 1024 * 1024

    internal const val LIGHT_MAX_REQUESTS = 16
    internal const val LIGHT_MAX_REQUESTS_PER_HOST = 4
    internal const val NORMAL_MAX_REQUESTS = 64
    internal const val NORMAL_MAX_REQUESTS_PER_HOST = 16
    internal const val HIGH_PERFORMANCE_MAX_REQUESTS = 64
    internal const val HIGH_PERFORMANCE_MAX_REQUESTS_PER_HOST = 32

    @Volatile
    private var activeMode: Pair<Boolean, Boolean>? = null

    @Volatile
    internal var activeMemoryCache: MemoryCache? = null
        private set

    @Volatile
    internal var activeDispatcher: okhttp3.Dispatcher? = null
        private set

    internal fun memoryCacheMaxBytes(light: Boolean, highPerformance: Boolean): Long = when {
        light -> LIGHT_MEMORY_CACHE_BYTES
        highPerformance -> HIGH_PERFORMANCE_MEMORY_CACHE_BYTES
        else -> NORMAL_MEMORY_CACHE_BYTES
    }

    internal fun diskCacheMaxBytes(light: Boolean, highPerformance: Boolean): Long = when {
        light -> LIGHT_DISK_CACHE_BYTES
        highPerformance -> HIGH_PERFORMANCE_DISK_CACHE_BYTES
        else -> NORMAL_DISK_CACHE_BYTES
    }

    internal fun configureMemoryCache(
        memoryCache: MemoryCache,
        light: Boolean,
        highPerformance: Boolean,
    ) {
        val targetBytes = memoryCacheMaxBytes(light = light, highPerformance = highPerformance)
        memoryCache.maxSize = targetBytes
        memoryCache.trimToSize(targetBytes)
    }

    internal fun configureDispatcher(
        dispatcher: okhttp3.Dispatcher,
        light: Boolean,
        highPerformance: Boolean,
        perHostOverride: Int? = Integer.getInteger("cloudstream.imagehost"),
    ) {
        val maxRequests = when {
            light -> LIGHT_MAX_REQUESTS
            highPerformance -> HIGH_PERFORMANCE_MAX_REQUESTS
            else -> NORMAL_MAX_REQUESTS
        }
        val defaultPerHost = when {
            light -> LIGHT_MAX_REQUESTS_PER_HOST
            highPerformance -> HIGH_PERFORMANCE_MAX_REQUESTS_PER_HOST
            else -> NORMAL_MAX_REQUESTS_PER_HOST
        }
        dispatcher.maxRequests = maxRequests
        dispatcher.maxRequestsPerHost = (perHostOverride ?: defaultPerHost).coerceAtLeast(1)
    }

    /**
     * Reconfigures the active Coil memory cache, OkHttp dispatcher, and CrispDecoder concurrency
     * limits in place for the given performance mode without replacing SingletonImageLoader.
     */
    fun applyPerformanceMode(light: Boolean, highPerformance: Boolean) {
        activeMode = light to highPerformance
        activeMemoryCache?.let { configureMemoryCache(it, light = light, highPerformance = highPerformance) }
        activeDispatcher?.let { configureDispatcher(it, light = light, highPerformance = highPerformance) }
        com.lagradost.desktop.ui.components.ImageQuality.applyPerformanceMode(light = light, highPerformance = highPerformance)
    }

    /**
     * Evicts decoded native Skia bitmaps down to [keepRatio] of the current max size without
     * altering [MemoryCache.maxSize], so background/minimized or video-playback states reclaim RAM.
     */
    fun trimMemory(keepRatio: Double = 0.0): Long {
        val cache = activeMemoryCache ?: return 0L
        val before = cache.size
        val target = (cache.maxSize * keepRatio.coerceIn(0.0, 1.0)).toLong().coerceAtLeast(0L)
        if (before > target) cache.trimToSize(target)
        return (before - cache.size).coerceAtLeast(0L)
    }

    internal fun resetActiveModeForTest() {
        activeMode = null
        activeMemoryCache = null
        activeDispatcher = null
    }

    // desktop: coil's PlatformContext is not an android Context on the JVM, so take the Context
    internal fun buildImageLoader(
        context: android.content.Context,
        lightAtStart: Boolean = com.lagradost.desktop.platform.HighPerformance.lightAtStart,
        highPerformanceAtStart: Boolean = com.lagradost.desktop.platform.HighPerformance.atStart,
        registerActive: Boolean = true,
    ): ImageLoader {
        val isBrokenHardware = hasPotentialBrokenHardware()
        val initialMode = if (registerActive) activeMode else null
        val initialLight = initialMode?.first ?: lightAtStart
        val initialHigh = initialMode?.second ?: highPerformanceAtStart
        val dispatcher = okhttp3.Dispatcher().also {
            configureDispatcher(it, light = initialLight, highPerformance = initialHigh)
        }
        if (registerActive) {
            activeDispatcher = dispatcher
            activeMemoryCache = null
        }
        return ImageLoader.Builder(PlatformContext.INSTANCE)
            .crossfade(200)
            .allowHardware(SDK_INT >= 28 && !isBrokenHardware)
            .diskCachePolicy(CachePolicy.ENABLED)
            .networkCachePolicy(CachePolicy.ENABLED)
            .memoryCache {
                val mode = if (registerActive) activeMode else null
                buildMemoryCache(
                    lightAtStart = mode?.first ?: lightAtStart,
                    highPerformanceAtStart = mode?.second ?: highPerformanceAtStart,
                ).also { cache ->
                    if (registerActive) activeMemoryCache = cache
                }
            }
            .diskCache {
                buildDiskCache(
                    context = context,
                    lightAtStart = lightAtStart,
                    highPerformanceAtStart = highPerformanceAtStart,
                )
            }
            /** Pass interceptors with care, unnecessary passing tokens to servers
            or image hosting services causes unauthorized exceptions **/
            .components {
                // desktop: pictures of a site whose Cloudflare check the browser passed carry that pass (see net/CloudflarePass.kt)
                // desktop: pictures have a request line of their own, wider per site than the usual 5 at a time: nearly every picture of a title page
                // (cast, posters, gallery, episode stills) comes from image.tmdb.org, so 5 at a time left most of a page grey for seconds
                add(OkHttpNetworkFetcherFactory(callFactory = { buildCoilOkHttpClient(context, dispatcher = dispatcher) }))
                // desktop: no BitmapFactoryDecoder/bitmapConfig (Android-only); resource ids need a fetcher on the JVM
                add(coil3.ResourceIntFetcher.Factory(context))
                add(WrappedImageFallback)
                // desktop: a picture that failed for good is not fetched again on every redraw (see FailedPictures)
                add(com.lagradost.desktop.ui.components.FailedPictures)
                // desktop: sharp pictures (filtered shrinking, the larger size of an address that has one)
                add(com.lagradost.desktop.ui.components.ImageQuality.upgrade)
                add(com.lagradost.desktop.ui.components.ImageQuality.decoder)
            }
            .apply {
                setupCoilLogger()
            }
            .build()
    }

    internal fun buildMemoryCache(
        lightAtStart: Boolean,
        highPerformanceAtStart: Boolean,
    ): MemoryCache {
        // desktop: the decoded pictures are Skia bitmaps in native memory, which the Java heap size says nothing about: 10 % of a 3.5 GB maximum heap
        // let them take 350 MB on a PC that often has less than 2 GB free. 160 MB holds some 150 posters and the banners of the page in view.
        return MemoryCache.Builder()
            .maxSizeBytes(memoryCacheMaxBytes(light = lightAtStart, highPerformance = highPerformanceAtStart))
            .build()
    }

    internal fun buildDiskCache(
        context: android.content.Context,
        lightAtStart: Boolean,
        highPerformanceAtStart: Boolean,
    ): DiskCache {
        val instance = com.lagradost.desktop.platform.MultiInstance.number
        val dirName = if (instance > 1) "cs3_image_cache_w$instance" else "cs3_image_cache"
        return DiskCache.Builder()
            .directory(context.cacheDir.resolve(dirName).toOkioPath())
            .fileSystem(com.lagradost.desktop.net.CacheFileSystem())
            // desktop: a fixed size (the percentage of the disk, capped at 250 MB, made it the largest folder of the data). 400 MB keeps the posters of
            // many visits: on a slow connection a picture that is on the disk is the difference between a page that is there and one that fills in
            .maxSizeBytes(diskCacheMaxBytes(light = lightAtStart, highPerformance = highPerformanceAtStart))
            .build()
    }

    internal fun buildCoilOkHttpClient(
        context: android.content.Context,
        light: Boolean = activeMode?.first ?: com.lagradost.desktop.platform.HighPerformance.lightAtStart,
        highPerformance: Boolean = activeMode?.second ?: com.lagradost.desktop.platform.HighPerformance.atStart,
        dispatcher: okhttp3.Dispatcher? = null,
    ): okhttp3.OkHttpClient {
        val effectiveDispatcher = dispatcher ?: okhttp3.Dispatcher().also {
            configureDispatcher(it, light = light, highPerformance = highPerformance)
        }
        return buildDefaultClient(context).newBuilder()
            // Coil manages its own disk cache in cs3_image_cache; disable OkHttp's HTTP disk cache so images never write to http_cache.
            .cache(null)
            .dispatcher(effectiveDispatcher)
            // a picture without a User-Agent went out as OkHttp's "okhttp/x", which image hosts refuse: Wikimedia (where most TV playlist logos
            // live) answered 403/429 (measured 2026-11-18; 200 with a browser's). The extensions' own requests carry the browser's too.
            .addInterceptor { chain -> chain.request().let { r -> chain.proceed(if (r.header("User-Agent") == null) r.newBuilder().header("User-Agent", com.lagradost.cloudstream3.USER_AGENT).build() else r) } }
            .addInterceptor(com.lagradost.desktop.net.CloudflarePass.pictures)
            .build()
    }

    /** DebugLogger on debug builds which won't slow down release builds & use EventListener for
    Errors on release builds. **/
    internal fun ImageLoader.Builder.setupCoilLogger() {
        if (BuildConfig.DEBUG) {
            logger(DebugLogger())
        } else {
            eventListener(object : EventListener() {
                override fun onError(request: ImageRequest, result: ErrorResult) {
                    super.onError(request, result)
                    // desktop: a picture already known to be broken, and a card with no picture address, are not news
                    if (result.throwable is com.lagradost.desktop.ui.components.FailedPictures.KnownBroken || request.data == null || request.data == coil3.request.NullRequestData) return
                    Log.e(TAG, "Image load error: ${result.throwable.message ?: result.throwable}")
                    Log.e(TAG, "  URL: ${request.data}")
                    Log.e(TAG, "  allowHardware: ${request.allowHardware}")
                    Log.e(TAG, "  hardware: ${Build.HARDWARE}, board: ${Build.BOARD}")
                }
            })
        }
    }

    /** coil's built in loader attached w/ global synchronized instance **/
    private fun ImageView.loadImageInternal(
        imageData: Any?,
        headers: Map<String, String>? = null,
        builder: ImageRequest.Builder.() -> Unit = {} // for placeholder, error & transformations
    ) {
        // clear image to avoid loading & flickering issue at fast scrolling (~recycler view/lazy column)
        this.dispose()
        if (imageData == null) return
        // setImageResource is better than coil3 on resources due to attr
        if (imageData is Int) {
            this.setImageResource(imageData); return
        }
        // headers can be overridden by extensions.
        this.load(imageData, SingletonImageLoader.get(context)) {
            this.httpHeaders(NetworkHeaders.Builder().also { headerBuilder ->
                headerBuilder["User-Agent"] = USER_AGENT
                headers?.forEach { (key, value) ->
                    headerBuilder[key] = value
                }
            }.build())
            builder() // if passed
        }
    }

    private fun hasPotentialBrokenHardware(): Boolean {
        val hardware = Build.HARDWARE?.lowercase() ?: ""
        val board = Build.BOARD?.lowercase() ?: ""
        val model = Build.MODEL?.lowercase() ?: ""
        val manufacturer = Build.MANUFACTURER?.lowercase() ?: ""
        val allwinnerPatterns = listOf("sun50iw9", "h713", "allwinner", "sunxi")
        val problematicModels =
            listOf("hy320", "hy300", "a10plus", "magcubic", "sinoy", "android tv box")
        return allwinnerPatterns.any { it in hardware || it in board || it in manufacturer } ||
                problematicModels.any { it in model }
    }

    /** TYPE_SAFE_LOADERS **/
    fun ImageView.loadImage(
        imageData: UiImage?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = when (imageData) {
        is UiImage.Image -> loadImageInternal(
            imageData = imageData.url,
            headers = imageData.headers,
            builder = builder
        )

        is UiImage.Bitmap -> loadImageInternal(imageData = imageData.bitmap, builder = builder)
        is UiImage.Drawable -> loadImageInternal(imageData = imageData.resId, builder = builder)
        null -> loadImageInternal(null, builder = builder)
    }

    fun ImageView.loadImage(
        imageData: String?,
        headers: Map<String, String>? = null,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, headers = headers, builder = builder)

    fun ImageView.loadImage(
        imageData: Uri?,
        headers: Map<String, String>? = null,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, headers = headers, builder = builder)

    fun ImageView.loadImage(
        imageData: File?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)

    fun ImageView.loadImage(
        @DrawableRes imageData: Int?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)

    fun ImageView.loadImage(
        imageData: Drawable?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)

    fun ImageView.loadImage(
        imageData: Bitmap?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)

    fun ImageView.loadImage(
        imageData: ByteArray?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)

    fun ImageView.loadImage(
        imageData: ByteBuffer?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)
}

/**
 * desktop: an image that cannot be decoded (Skia has no AVIF; Android does) whose address wraps the original one
 * (`https://serveproxy.com/?url=https://.../poster.jpg`, Kisskh: the proxy always answers AVIF) is loaded from the original address.
 */
private object WrappedImageFallback : coil3.intercept.Interceptor {
    override suspend fun intercept(chain: coil3.intercept.Interceptor.Chain): coil3.request.ImageResult {
        val result = chain.proceed()
        if (result !is coil3.request.ErrorResult) return result
        val address = chain.request.data as? String ?: return result
        val inner = runCatching {
            java.net.URI(address).rawQuery?.split('&')?.firstNotNullOfOrNull { part ->
                java.net.URLDecoder.decode(part.substringAfter('=', ""), "UTF-8").takeIf { part.substringBefore('=') == "url" && it.startsWith("http") }
            }
        }.getOrNull() ?: return result
        return chain.withRequest(chain.request.newBuilder().data(inner).build()).proceed()
    }
}
