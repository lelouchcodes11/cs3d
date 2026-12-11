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
    // desktop: coil's PlatformContext is not an android Context on the JVM, so take the Context
    internal fun buildImageLoader(context: android.content.Context): ImageLoader {
        val isBrokenHardware = hasPotentialBrokenHardware()
        return ImageLoader.Builder(PlatformContext.INSTANCE)
            .crossfade(200)
            .allowHardware(SDK_INT >= 28 && !isBrokenHardware)
            .diskCachePolicy(CachePolicy.ENABLED)
            .networkCachePolicy(CachePolicy.ENABLED)
            .memoryCache {
                buildMemoryCache(
                    lightAtStart = com.lagradost.desktop.platform.HighPerformance.lightAtStart,
                    highPerformanceAtStart = com.lagradost.desktop.platform.HighPerformance.atStart,
                )
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("cs3_image_cache").toOkioPath())
                    // desktop: a fixed size (the percentage of the disk, capped at 250 MB, made it the largest folder of the data). 400 MB keeps the posters of
                    // many visits: on a slow connection a picture that is on the disk is the difference between a page that is there and one that fills in
                    .maxSizeBytes((if (com.lagradost.desktop.platform.HighPerformance.atStart) 1536L else 400L) * 1024 * 1024)
                    .build()
            }
            /** Pass interceptors with care, unnecessary passing tokens to servers
            or image hosting services causes unauthorized exceptions **/
            .components {
                // desktop: pictures of a site whose Cloudflare check the browser passed carry that pass (see net/CloudflarePass.kt)
                // desktop: pictures have a request line of their own, wider per site than the usual 5 at a time: nearly every picture of a title page
                // (cast, posters, gallery, episode stills) comes from image.tmdb.org, so 5 at a time left most of a page grey for seconds
                add(OkHttpNetworkFetcherFactory(callFactory = { buildCoilOkHttpClient(context) }))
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
        val maxSizeMb = when {
            lightAtStart -> 64L
            highPerformanceAtStart -> 512L
            else -> 160L
        }
        return MemoryCache.Builder()
            .maxSizeBytes(maxSizeMb * 1024 * 1024)
            .build()
    }

    internal fun buildCoilOkHttpClient(context: android.content.Context): okhttp3.OkHttpClient =
        buildDefaultClient(context).newBuilder()
            // Coil manages its own disk cache in cs3_image_cache; disable OkHttp's HTTP disk cache so images never write to http_cache.
            .cache(null)
            .dispatcher(okhttp3.Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = Integer.getInteger("cloudstream.imagehost", if (com.lagradost.desktop.platform.HighPerformance.atStart) 32 else 16) })
            // a picture without a User-Agent went out as OkHttp's "okhttp/x", which image hosts refuse: Wikimedia (where most TV playlist logos
            // live) answered 403/429 (measured 2026-11-18; 200 with a browser's). The extensions' own requests carry the browser's too.
            .addInterceptor { chain -> chain.request().let { r -> chain.proceed(if (r.header("User-Agent") == null) r.newBuilder().header("User-Agent", com.lagradost.cloudstream3.USER_AGENT).build() else r) } }
            .addInterceptor(com.lagradost.desktop.net.CloudflarePass.pictures)
            .build()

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
