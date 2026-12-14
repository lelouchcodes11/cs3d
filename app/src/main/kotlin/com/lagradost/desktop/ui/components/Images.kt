package com.lagradost.desktop.ui.components

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.utils.UiImage
import com.lagradost.desktop.ui.fluent.ScrollActivity

// Sample at request creation. An existing image must not restart each time a glide starts or stops.
internal fun requestCrossfade(duration: Int): Int =
    if (duration > 0 && Snapshot.withoutReadObservation { ScrollActivity.active }) 0 else duration

private val defaultImageHeaders: NetworkHeaders = NetworkHeaders.Builder().apply {
    this["User-Agent"] = USER_AGENT
}.build()

private fun imageHeadersFor(headers: Map<String, String>?): NetworkHeaders {
    if (headers.isNullOrEmpty()) return defaultImageHeaders
    return NetworkHeaders.Builder().also { builder ->
        builder["User-Agent"] = USER_AGENT
        headers.forEach { (key, value) -> builder[key] = value }
    }.build()
}

/** Image request with CloudStream's default user agent plus extension provided headers */
@Composable
fun rememberImageRequest(url: String?, headers: Map<String, String>?, inexact: Boolean = true): ImageRequest? {
    val context = coil3.compose.LocalPlatformContext.current
    val crossfadeMs = com.lagradost.desktop.ui.fluent.LocalImageRenderPolicy.current?.imageCrossfadeMs
        ?: com.lagradost.desktop.ui.fluent.LocalUiMotionPolicy.current.imageCrossfadeMs
    return remember(url, headers, inexact, crossfadeMs) {
        if (url.isNullOrBlank()) return@remember null
        ImageRequest.Builder(context)
            .data(url)
            .also { if (inexact) it.precision(coil3.size.Precision.INEXACT) }
            // Zero explicitly overrides the loader's 200 ms default in Light and Motion Off.
            .crossfade(requestCrossfade(crossfadeMs))
            .httpHeaders(imageHeadersFor(headers))
            .build()
    }
}

/** Remote poster with headers; shows nothing while loading or on error (callers draw a background) */
@Composable
fun RemoteImage(
    url: String?,
    headers: Map<String, String>? = null,
    contentDescription: String? = null,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    alpha: Float = 1f,
    colorFilter: ColorFilter? = null,
    alignment: androidx.compose.ui.Alignment = androidx.compose.ui.Alignment.Center,
    /** told the picture's size in pixels once it is loaded (a layout that follows its shape) */
    onSize: ((width: Int, height: Int) -> Unit)? = null,
    /** never enlarged while decoding: [onSize] then tells the picture's own size when it is smaller than its place (the draw still fills the place) */
    inexact: Boolean = true,
    /** told when the picture could not be had (an error answer, not an image) */
    onError: (() -> Unit)? = null,
    /** told once the picture has loaded successfully */
    onSuccess: (() -> Unit)? = null,
) {
    val request = rememberImageRequest(url, headers, inexact) ?: return
    val handleSuccess: ((coil3.compose.AsyncImagePainter.State.Success) -> Unit)? = remember(onSize, onSuccess) {
        if (onSize != null || onSuccess != null) {
            { state: coil3.compose.AsyncImagePainter.State.Success ->
                onSize?.invoke(state.result.image.width, state.result.image.height)
                onSuccess?.invoke()
            }
        } else {
            null
        }
    }
    val handleError: ((coil3.compose.AsyncImagePainter.State.Error) -> Unit)? = remember(onError) {
        onError?.let { cb -> { _: coil3.compose.AsyncImagePainter.State.Error -> cb() } }
    }
    AsyncImage(
        model = request,
        onSuccess = handleSuccess,
        onError = handleError,
        alignment = alignment,
        contentDescription = contentDescription,
        modifier = modifier,
        contentScale = contentScale,
        alpha = alpha,
        colorFilter = colorFilter,
        // bilinear: the decoder already made the picture at the size of its place (ImageQuality), so a bicubic draw added nothing to see and cost the
        // most of all drawing while a page scrolled (measured: software drawing of Home 41 -> 17 ms a frame, first GPU scroll stall 578 -> 361 ms)
        filterQuality = androidx.compose.ui.graphics.FilterQuality.Low,
    )
}

internal fun buildSoftImageRequest(
    context: coil3.PlatformContext,
    url: String?,
    headers: Map<String, String>?,
    tiny: Boolean,
    crossfadeMs: Int,
): ImageRequest? {
    if (url.isNullOrBlank()) return null
    return ImageRequest.Builder(context)
        .data(url)
        .memoryCacheKey(if (tiny) "tiny:$url" else "soft:$url")
        .size(if (tiny) coil3.size.Size(10, 14) else coil3.size.Size(40, 60))
        .precision(coil3.size.Precision.INEXACT)
        .crossfade(crossfadeMs)
        .httpHeaders(imageHeadersFor(headers))
        .build()
}

/**
 * A poster as a soft backdrop. It is decoded at a tiny size and stretched with a smooth filter, which looks like a blur
 * but costs nothing per frame (a real blur of a window-sized image made every redraw of those screens slow).
 */
@Composable
fun SoftImage(url: String?, headers: Map<String, String>? = null, modifier: Modifier = Modifier, alpha: Float = 1f, tiny: Boolean = false) {
    val context = coil3.compose.LocalPlatformContext.current
    val renderPolicy = com.lagradost.desktop.ui.fluent.LocalImageRenderPolicy.current
    val crossfadeMs = renderPolicy?.imageCrossfadeMs ?: com.lagradost.desktop.ui.fluent.LocalUiMotionPolicy.current.imageCrossfadeMs
    // Tiny 10x14 ambient washes stretched full-screen look identically soft with bilinear (Low) at a fraction of the fragment cost.
    val filterQuality = if (tiny) androidx.compose.ui.graphics.FilterQuality.Low else {
        renderPolicy?.softImageFilterQuality ?: com.lagradost.desktop.ui.fluent.LocalUiMotionPolicy.current.softImageFilterQuality
    }
    val request = remember(url, headers, tiny, crossfadeMs) {
        buildSoftImageRequest(context, url, headers, tiny, requestCrossfade(crossfadeMs))
    } ?: return
    AsyncImage(
        model = request,
        contentDescription = null,
        modifier = modifier,
        contentScale = ContentScale.Crop,
        alpha = alpha,
        filterQuality = filterQuality,
    )
}

/** Any [UiImage] (url, drawable resource or bitmap) */
@Composable
fun UiImageView(
    image: UiImage?,
    contentDescription: String? = null,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
) {
    when (image) {
        is UiImage.Image -> RemoteImage(image.url, image.headers, contentDescription, modifier, contentScale)
        is UiImage.Drawable -> Image(painterResource(image.resId), contentDescription, modifier, contentScale = contentScale)
        is UiImage.Bitmap -> {
            val bitmap = remember(image.bitmap) { image.bitmap.skia.asComposeImageBitmap() }
            Image(bitmap, contentDescription, modifier, contentScale = contentScale)
        }
        null -> {}
    }
}


private val appLogo by lazy {
    com.lagradost.desktop.platform.AppIcon.logoBitmap()?.let {
        androidx.compose.ui.graphics.painter.BitmapPainter(it, filterQuality = androidx.compose.ui.graphics.FilterQuality.Medium)
    }
}

/** The app's logo as a painter (null if the resource is missing) */
fun brandLogo(): androidx.compose.ui.graphics.painter.Painter? = appLogo
