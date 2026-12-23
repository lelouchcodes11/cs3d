package com.lagradost.desktop.ui.screens.details

import android.util.Log
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.layout.onSizeChanged
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.net.PrivateNetworkHttp
import com.lagradost.desktop.player.Mpv
import com.lagradost.desktop.player.MpvPlayer
import com.lagradost.desktop.runtime.BoundedExecutors
import com.lagradost.desktop.runtime.ui.MpvSurfaceView
import com.lagradost.desktop.runtime.ui.VideoFrameRenderer
import com.lagradost.desktop.ui.fluent.FluentMotion
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import java.awt.EventQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, self-contained software-rendered libmpv player for the Details header trailer preview.
 * Never touches [MpvPlayer.active] or [com.lagradost.desktop.ui.screens.player.NativeVideoHost],
 * caps rendering to 720p, starts muted, and tears down cleanly off the EDT without leaking handles.
 */
internal class HeaderTrailerPlayer {
    companion object {
        private const val TAG = "HeaderTrailerPlayer"
        private const val MAX_PREVIEW_PIXELS = 921_600L // 1280x720 cap for smooth scrolling and low CPU
        private val HOP_HEADERS = setOf("range", "host", "content-length", "connection", "accept-encoding")

        // Single-threaded sequential worker guarantees load/mute/pause/close never race on the same handle
        // and that at most one header trailer instance is being initialized/torn down at once.
        private val worker = BoundedExecutors.newBoundedPool(
            maxThreads = 1,
            name = "HeaderTrailer-Mpv",
            keepAliveSeconds = 30L,
            queueCapacity = 64,
        )

        fun isAvailable(): Boolean = !MpvPlayer.headless && Mpv.unavailableReason == null
    }

    val surface = MpvSurfaceView(DesktopBootstrap.activity).apply {
        scaledDrawing = true
        smoothMotion = false
        qualityCapPixels = MAX_PREVIEW_PIXELS
    }

    var hasFirstFrame by mutableStateOf(false)
        private set
    var muted by mutableStateOf(true)
        private set
    var failed by mutableStateOf(false)
        private set

    private val closed = AtomicBoolean(false)
    private val renderLock = Any()
    @Volatile private var handle: Pointer? = null
    @Volatile private var renderContext: Pointer? = null
    @Volatile private var eventThread: Thread? = null
    @Volatile private var paused = false
    @Volatile private var videoStarted = false
    @Volatile private var proxiedAddresses: List<String> = emptyList()

    // Native JNA structs reused across render calls under renderLock
    private val swSize = Memory(8)
    private val swStride = Memory(Native.POINTER_SIZE.toLong())
    private val swFormat = Memory(8).apply { setString(0, "bgr0") }
    private val swRenderParams = Memory(80).apply {
        clear()
        setInt(0L, Mpv.MPV_RENDER_PARAM_SW_SIZE)
        setPointer(8L, swSize)
        setInt(16L, Mpv.MPV_RENDER_PARAM_SW_FORMAT)
        setPointer(24L, swFormat)
        setInt(32L, Mpv.MPV_RENDER_PARAM_SW_STRIDE)
        setPointer(40L, swStride)
        setInt(48L, Mpv.MPV_RENDER_PARAM_SW_POINTER)
        setPointer(56L, null)
        setInt(64L, Mpv.MPV_RENDER_PARAM_INVALID)
        setPointer(72L, null)
    }

    // Keep strong reference so GC cannot collect the JNA callback while mpv holds it
    private val updateCallback = Mpv.RenderUpdateCallback {
        if (!closed.get()) surface.requestRender()
    }

    private val frameRenderer = VideoFrameRenderer { w, h, stride, address ->
        if (closed.get()) return@VideoFrameRenderer false
        val ok = synchronized(renderLock) {
            if (closed.get()) return@synchronized false
            val rc = renderContext ?: return@synchronized false
            val mpv = Mpv.INSTANCE
            mpv.mpv_render_context_update(rc)
            swSize.setInt(0, w)
            swSize.setInt(4, h)
            swStride.setLong(0, stride.toLong())
            swRenderParams.setPointer(56L, Pointer(address))
            mpv.mpv_render_context_render(rc, swRenderParams) >= 0
        }
        if (ok && videoStarted && !hasFirstFrame && !closed.get()) {
            EventQueue.invokeLater {
                if (!closed.get()) hasFirstFrame = true
            }
        }
        ok
    }

    /** Starts or replaces playback with [link] off the UI thread. */
    fun load(link: ExtractorLink, startMuted: Boolean = muted) {
        if (closed.get() || !isAvailable()) return
        if (!PrivateNetworkHttp.isAllowedPlaybackUrl(link.url)) {
            markFailed()
            return
        }
        val effectiveMute = startMuted || System.getProperty("cloudstream.mute") == "true"
        muted = effectiveMute
        worker.execute {
            if (closed.get()) return@execute
            try {
                val mpv = Mpv.INSTANCE
                val ctx = ensureInitialized(mpv) ?: run {
                    markFailed()
                    return@execute
                }
                if (closed.get()) return@execute

                videoStarted = false
                mpv.mpv_set_property_string(ctx, "mute", if (effectiveMute) "yes" else "no")
                mpv.mpv_set_property_string(ctx, "pause", if (paused) "yes" else "no")
                mpv.mpv_command(ctx, arrayOf("change-list", "http-header-fields", "clr", "", null))
                mpv.mpv_set_property_string(ctx, "referrer", "")

                for ((k, v) in link.headers) {
                    val lower = k.lowercase()
                    when {
                        lower == "user-agent" -> mpv.mpv_set_property_string(ctx, "user-agent", v)
                        lower == "referer" -> mpv.mpv_set_property_string(ctx, "referrer", v)
                        lower in HOP_HEADERS -> Unit
                        else -> mpv.mpv_command(ctx, arrayOf("change-list", "http-header-fields", "append", "$k: $v", null))
                    }
                }
                if (link.referer.isNotBlank() && link.headers.keys.none { it.equals("Referer", ignoreCase = true) }) {
                    mpv.mpv_set_property_string(ctx, "referrer", link.referer)
                }

                val defaultUa = com.lagradost.cloudstream3.USER_AGENT
                val needsProxy = com.lagradost.desktop.player.VideoProxyRouter.isHls(link) || com.lagradost.desktop.player.VideoProxyRouter.isDash(link)
                val playUrl = if (needsProxy && PrivateNetworkHttp.isAllowedHttpUrl(link.url)) {
                    val sentHeaders = com.lagradost.desktop.player.VideoProxyRouter.normalizeHeaders(link, defaultUa)
                    com.lagradost.desktop.player.VideoProxyRouter.wrap(link, headers = sentHeaders)
                } else {
                    link.url
                }
                val primaryAudio = link.audioTracks.firstOrNull { PrivateNetworkHttp.isAllowedPlaybackUrl(it.url) }?.url
                val newProxied = if (needsProxy) listOf(playUrl) else emptyList()
                val oldProxied = proxiedAddresses
                proxiedAddresses = newProxied
                for (old in oldProxied) {
                    if (old !in newProxied) com.lagradost.desktop.player.VideoProxyRouter.cancel(old)
                }

                val opts = buildList {
                    if (primaryAudio != null) {
                        val bytes = primaryAudio.toByteArray(Charsets.UTF_8).size
                        add("audio-files-append=%$bytes%$primaryAudio")
                    }
                }
                val cmd = if (opts.isNotEmpty()) {
                    arrayOf("loadfile", playUrl, "replace", "-1", opts.joinToString(","), null)
                } else {
                    arrayOf("loadfile", playUrl, "replace", null)
                }
                val rc = mpv.mpv_command(ctx, cmd)
                if (rc < 0) {
                    Log.w(TAG, "loadfile failed: ${mpv.mpv_error_string(rc)}")
                    markFailed()
                } else {
                    Log.i(TAG, "loaded preview (${link.name} ${link.quality}p, hasAudio=${primaryAudio != null})")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "load error: $t")
                markFailed()
            }
        }
    }

    private fun ensureInitialized(mpv: Mpv): Pointer? {
        handle?.let { return it }
        val ctx = mpv.mpv_create() ?: return null
        val hwdec = if (com.lagradost.desktop.platform.Graphics.hwdecAllowed) "auto-copy-safe" else "no"
        val options = buildList {
            add("vo" to "libmpv")
            add("hwdec" to hwdec)
            add("idle" to "yes")
            add("force-window" to "no")
            add("keep-open" to "yes")
            add("loop-file" to "inf")
            add("panscan" to "1.0")
            add("sub" to "no")
            add("osd-level" to "0")
            add("audio-display" to "no")
            add("mute" to "yes")
            add("volume" to String.format(java.util.Locale.ROOT, "%.1f", com.lagradost.desktop.runtime.DesktopAudio.volumePercent))
            add("network-timeout" to "15")
            if (System.getProperty("cloudstream.noproxy") != "true") {
                (System.getProperty("cloudstream.httpproxy") ?: com.lagradost.desktop.net.NetProxy.address)?.let {
                    add("http-proxy" to it)
                }
            }
            add("cache" to "yes")
            add("cache-secs" to "15")
            add("demuxer-readahead-secs" to "15")
            add("demuxer-max-bytes" to "16MiB")
            add("demuxer-max-back-bytes" to "4MiB")
            add("framedrop" to "vo")
            add("vd-lavc-threads" to "2")
            add("zimg-threads" to "2")
            add("ytdl" to "no")
            add("input-default-bindings" to "no")
            add("input-vo-keyboard" to "no")
            add("stream-lavf-o" to MpvPlayer.HTTP_RECONNECT_OPTS)
            add("demuxer-lavf-o" to MpvPlayer.HTTP_RECONNECT_OPTS)
        }
        for ((k, v) in options) {
            mpv.mpv_set_option_string(ctx, k, v)
        }
        val initRes = mpv.mpv_initialize(ctx)
        if (initRes < 0) {
            Log.w(TAG, "mpv_initialize failed: ${mpv.mpv_error_string(initRes)}")
            runCatching { mpv.mpv_terminate_destroy(ctx) }
            return null
        }
        runCatching { mpv.mpv_request_log_messages(ctx, "warn") }

        val apiType = Memory(8).apply { setString(0, "sw") }
        val params = Memory(32).apply {
            clear()
            setInt(0L, Mpv.MPV_RENDER_PARAM_API_TYPE)
            setPointer(8L, apiType)
            setInt(16L, Mpv.MPV_RENDER_PARAM_INVALID)
            setPointer(24L, null)
        }
        val out = PointerByReference()
        val rcRes = try {
            synchronized(renderLock) {
                if (closed.get()) -1 else mpv.mpv_render_context_create(out, ctx, params)
            }
        } finally {
            params.close()
            apiType.close()
        }
        if (rcRes < 0 || out.value == null || closed.get()) {
            if (out.value != null) runCatching { mpv.mpv_render_context_free(out.value) }
            runCatching { mpv.mpv_terminate_destroy(ctx) }
            return null
        }

        synchronized(renderLock) {
            if (closed.get()) {
                runCatching { mpv.mpv_render_context_free(out.value) }
                runCatching { mpv.mpv_terminate_destroy(ctx) }
                return null
            }
            handle = ctx
            renderContext = out.value
            mpv.mpv_render_context_set_update_callback(out.value, updateCallback, null)
        }

        // Lightweight event drain thread so libmpv's event queue never overflows while looping.
        val t = Thread({
            while (!closed.get()) {
                val evPtr = runCatching { mpv.mpv_wait_event(ctx, 0.5) }.getOrNull() ?: break
                val id = evPtr.getInt(0)
                if (id == Mpv.MPV_EVENT_SHUTDOWN) break
                if (id == Mpv.MPV_EVENT_PLAYBACK_RESTART || id == Mpv.MPV_EVENT_VIDEO_RECONFIG) {
                    videoStarted = true
                    surface.requestRender()
                }
                if (id == Mpv.MPV_EVENT_LOG_MESSAGE) {
                    val msg = runCatching { Mpv.MpvEvent(evPtr).getLogMessage() }.getOrNull()
                    if (msg != null && !msg.text.isNullOrBlank()) {
                        Log.w(TAG, "mpv[${msg.prefix}]: ${msg.text?.trim()}")
                    }
                }
                if (id == Mpv.MPV_EVENT_END_FILE) {
                    val end = runCatching { Mpv.MpvEvent(evPtr).getEndFile() }.getOrNull()
                    if (end?.reason == Mpv.MPV_END_FILE_REASON_ERROR) {
                        Log.w(TAG, "end-file error=${mpv.mpv_error_string(end.error)}")
                        markFailed()
                    }
                }
            }
        }, "HeaderTrailer-Events").apply {
            isDaemon = true
            start()
        }
        eventThread = t
        surface.renderer = frameRenderer
        return ctx
    }

    fun updateMuted(mute: Boolean) {
        if (closed.get()) return
        val effective = mute || System.getProperty("cloudstream.mute") == "true"
        muted = effective
        worker.execute {
            if (closed.get()) return@execute
            val ctx = handle ?: return@execute
            runCatching { Mpv.INSTANCE.mpv_set_property_string(ctx, "mute", if (effective) "yes" else "no") }
        }
    }

    fun updatePaused(shouldPause: Boolean) {
        if (closed.get() || paused == shouldPause) return
        paused = shouldPause
        surface.offScreen = shouldPause
        worker.execute {
            if (closed.get()) return@execute
            val ctx = handle ?: return@execute
            runCatching { Mpv.INSTANCE.mpv_set_property_string(ctx, "pause", if (shouldPause) "yes" else "no") }
            if (!shouldPause) surface.requestRender()
        }
    }

    private fun markFailed() {
        EventQueue.invokeLater {
            if (!closed.get()) failed = true
        }
    }

    /** Idempotent teardown: immediately detaches Compose rendering and destroys libmpv off the UI thread. */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        surface.renderer = null
        surface.dispose()
        handle?.let { ctx -> runCatching { Mpv.INSTANCE.mpv_wakeup(ctx) } }
        worker.execute {
            val mpv = runCatching { Mpv.INSTANCE }.getOrNull()
            val t = eventThread
            eventThread = null
            handle?.let { ctx -> if (mpv != null) runCatching { mpv.mpv_wakeup(ctx) } }
            runCatching { t?.join(800) }
            val rcToFree: Pointer?
            val ctxToFree: Pointer?
            synchronized(renderLock) {
                rcToFree = renderContext
                renderContext = null
                ctxToFree = handle
                handle = null
                if (mpv != null && rcToFree != null) {
                    runCatching { mpv.mpv_render_context_set_update_callback(rcToFree, null, null) }
                    runCatching { mpv.mpv_render_context_free(rcToFree) }
                }
                runCatching { swRenderParams.close() }
                runCatching { swSize.close() }
                runCatching { swStride.close() }
                runCatching { swFormat.close() }
            }
            if (mpv != null && ctxToFree != null) {
                runCatching { mpv.mpv_terminate_destroy(ctxToFree) }
            }
            val toCancel = proxiedAddresses
            proxiedAddresses = emptyList()
            for (addr in toCancel) {
                runCatching { com.lagradost.desktop.player.VideoProxyRouter.cancel(addr) }
            }
        }
    }
}

private val TrailerSampling: SamplingMode = FilterMipmap(FilterMode.LINEAR, MipmapMode.NONE)

/** Renders [player]'s frames center-cropped inside the Details header, fading in only once the first frame arrives. */
@Composable
internal fun HeaderTrailerVideoLayer(
    player: HeaderTrailerPlayer,
    modifier: Modifier = Modifier,
) {
    val alpha by animateFloatAsState(
        targetValue = if (player.hasFirstFrame) 1f else 0f,
        animationSpec = FluentMotion.tweenIn(420),
        label = "headerTrailerAlpha",
    )
    if (alpha <= 0.005f && !player.hasFirstFrame) {
        // Still measure surface size so mpv renders at the right aspect ratio before fading in
        Box(modifier.fillMaxSize().onSizeChanged { player.surface.setRenderSize(it.width, it.height) })
        return
    }
    Box(
        modifier
            .fillMaxSize()
            .onSizeChanged { player.surface.setRenderSize(it.width, it.height) }
            .graphicsLayer { this.alpha = alpha }
            .drawBehind {
                player.surface.frameVersion.intValue
                val image = player.surface.frame ?: return@drawBehind
                val imgW = image.width.toFloat()
                val imgH = image.height.toFloat()
                if (imgW <= 0f || imgH <= 0f || size.width <= 0f || size.height <= 0f) return@drawBehind
                val scale = maxOf(size.width / imgW, size.height / imgH)
                val drawW = imgW * scale
                val drawH = imgH * scale
                val left = (size.width - drawW) * 0.5f
                val top = (size.height - drawH) * 0.4f
                val dst = Rect.makeXYWH(left, top, drawW, drawH)
                val src = Rect.makeWH(imgW, imgH)
                drawIntoCanvas { canvas ->
                    val paint = Paint()
                    try {
                        canvas.skiaCanvas.drawImageRect(image, src, dst, TrailerSampling, paint, true)
                    } finally {
                        paint.close()
                    }
                }
            },
    )
}
