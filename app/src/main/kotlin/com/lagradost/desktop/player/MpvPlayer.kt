package com.lagradost.desktop.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Rational
import androidx.annotation.AnyThread
import androidx.annotation.MainThread
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.lagradost.cloudstream3.ui.player.*
import com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp
import com.sun.jna.Pointer
import java.io.File
import kotlinx.coroutines.asExecutor

/** What the subtitle loader is doing with [subtitle]: fetching it, showing it, or giving up on it */
enum class SubtitleLoadState { Loading, Loaded, Failed }

data class SubtitleLoadEvent(
    val state: SubtitleLoadState,
    val subtitle: SubtitleData,
    override val source: PlayerEventSource = PlayerEventSource.Player,
) : PlayerEvent()

open class MpvPlayer internal constructor(
    private val mpvProvider: () -> Mpv = { Mpv.INSTANCE },
) : IPlayer {
    constructor() : this({ Mpv.INSTANCE })
    internal constructor(mpv: Mpv) : this({ mpv })
    companion object {
        // Matches mpv_observe_property reply_userdata 1..14 so hot property-change events avoid JNA Structure/String allocations.
        private val OBSERVED_PROPERTY_NAMES = arrayOf(
            "time-pos",
            "duration",
            "pause",
            "paused-for-cache",
            "eof-reached",
            "dwidth",
            "dheight",
            "track-list/count",
            "demuxer-cache-time",
            "sid",
            "aid",
            "vid",
            "seeking",
            "seekable",
        )

        // ABI-exact offsets inside mpv_event and mpv_event_property (64-bit: 8, 16, 8, 16; computed portably from Pointer size).
        private val EVENT_USERDATA_OFFSET = 8L
        private val EVENT_DATA_OFFSET = 16L
        private val PROP_FORMAT_OFFSET = com.sun.jna.Native.POINTER_SIZE.toLong()
        private val PROP_DATA_OFFSET = (com.sun.jna.Native.POINTER_SIZE * 2).toLong()

        /** A pool of up to [n] daemon threads that end when idle for 30 s (tasks wait in order when all are busy) */
        internal fun idlePool(n: Int, name: String, queueCapacity: Int = 256): java.util.concurrent.ExecutorService =
            com.lagradost.desktop.runtime.BoundedExecutors.newBoundedPool(
                maxThreads = n,
                name = name,
                keepAliveSeconds = 30L,
                queueCapacity = queueCapacity,
            )

        private val streamSubtitlesPool = idlePool(4, "stream-subtitles", queueCapacity = 128)
        private val backgroundPool = idlePool(6, "MpvPlayer-Bg", queueCapacity = 64)
        // Destruction waits for leases. A queued HWND detach holding one must be able
        // to run even when every teardown thread is waiting for a lease.
        private fun cleanupPool(name: String) =
            com.lagradost.desktop.runtime.BoundedExecutors.newBoundedPool(
                maxThreads = 2,
                name = name,
                queueCapacity = 64,
                // Native cleanup cannot be dropped or run on the window thread.
                rejectionHandler = { task, _ -> kotlinx.coroutines.Dispatchers.IO.asExecutor().execute(task) },
            )

        private val teardownPool = cleanupPool("MpvPlayer-Teardown")
        private val detachPool = cleanupPool("MpvPlayer-Detach")

        private const val TAG = "MpvPlayer"
        /** Link headers mpv must not send as given: it makes them itself for every request (Range for each seek) */
        private val HOP_HEADERS = listOf("Range", "Host", "Content-Length", "Connection", "Accept-Encoding")
        /** How much earlier CNCVerse whole-file subtitles are shown (see shiftedStreamSubtitle) */
        private const val STREAM_SUB_SHIFT_MS = 850L
        /** The most an online subtitle download is read (a zip of a whole season is a few MB) */
        internal const val SUBTITLE_DOWNLOAD_LIMIT = 24 * 1024 * 1024

        private data class SubtitleClientKey(
            val base: okhttp3.OkHttpClient,
            val timeoutSeconds: Long,
            val interceptor: okhttp3.Interceptor?,
        )
        private val subtitleClientCache = object : LinkedHashMap<SubtitleClientKey, okhttp3.OkHttpClient>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SubtitleClientKey, okhttp3.OkHttpClient>?) = size > 12
        }

        /** Guarded OkHttpClient for host-side subtitle downloads (blocks loopback/private IPs, DNS rebinding, and private redirects). */
        internal fun subtitleHttpClient(
            timeoutSeconds: Long,
            interceptor: okhttp3.Interceptor? = null,
        ): okhttp3.OkHttpClient {
            val base = com.lagradost.cloudstream3.app.baseClient
            val key = SubtitleClientKey(base, timeoutSeconds, interceptor)
            synchronized(subtitleClientCache) {
                subtitleClientCache[key]?.let { return it }
            }
            val builder = base.newBuilder()
                .callTimeout(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
                .connectTimeout(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
            if (interceptor != null) builder.addInterceptor(interceptor)
            val built = com.lagradost.desktop.net.PrivateNetworkHttp.guard(builder, base.dns).build()
            synchronized(subtitleClientCache) {
                subtitleClientCache[key] = built
            }
            return built
        }

        /** Builds a subtitle HTTP GET request skipping hop-by-hop headers, preserving non-ASCII values via [com.lagradost.desktop.net.RawHeaders.set], and falling back to the app default User-Agent. */
        internal fun buildSubtitleRequest(httpUrl: okhttp3.HttpUrl, headers: Map<String, String> = emptyMap()): okhttp3.Request {
            val builder = okhttp3.Request.Builder().url(httpUrl).get()
            var hasUserAgent = false
            for ((k, v) in headers) {
                if (HOP_HEADERS.any { k.equals(it, ignoreCase = true) }) continue
                if (k.equals("User-Agent", ignoreCase = true)) hasUserAgent = true
                com.lagradost.desktop.net.RawHeaders.set(builder, k, v)
            }
            if (!hasUserAgent) {
                builder.header("User-Agent", com.lagradost.cloudstream3.USER_AGENT)
            }
            return builder.build()
        }

        /** A live seek stops this far (s) before the newest buffered picture: a reserve for segments that come late */
        const val LIVE_MARGIN_S = 6.0

        /** A live DASH channel's window is the manifest's when it lists at least this much (s) */
        const val DVR_MIN_LISTED_S = 45.0

        /** The last seconds of what a live DASH manifest lists (the oldest) are not offered: they drop out while the channel is opened there */
        const val DVR_START_MARGIN_S = 20.0

        /** A live channel waiting this long for data is opened again (ms) */
        private const val LIVE_STALL_MS = 12_000L

        /** How long the picture may stand still after another embedded subtitle track was chosen before the file is opened again with it */
        private const val SWITCH_PATIENCE_MS = 9_000L
        /** The picture has not moved this long after a subtitle switch: pause and play once, what the viewer did by hand */
        private const val NUDGE_MS = 2_000L

        /** Client errors that bounded ranges, headers and the app's HTTP client can cure; 404/410 and rate limits (429) they cannot */
        private val RANGE_RETRY_STATUS = setOf(400, 403, 405, 406, 416)
        /** Answers that say the address itself is gone: no point in opening it another way */
        private val GONE_STATUS = setOf(404, 410, 451)
        /** FFmpeg HTTP reconnect options applied to BOTH stream_lavf (direct MP4/MKV) and demuxer_lavf (HLS/DASH segments) */
        internal const val HTTP_RECONNECT_OPTS =
            "reconnect=1,reconnect_streamed=1,reconnect_on_network_error=1,reconnect_on_http_error=%19%429,500,502,503,504,reconnect_delay_max=5"
        /** Remote server answers (confirmed by HlsProxy, not a local proxy error) where retrying directly without the playlist server only wastes time; 403/503 stay retried in case curl's TLS differs */
        private val UPSTREAM_HARD_FAIL = setOf(404, 410, 429, 451, 500, 502, 504)

        /** Tools without a window (link tests): no video output, no audio device */
        @Volatile
        var headless = false

        /**
         * Set while a native video window exists (see ui/screens/player/NativeVideo.kt): the window handle mpv draws into, 0 when it is not ready.
         * A core created while this is set draws with mpv's own GPU renderer into that window instead of the software render API.
         */
        @Volatile
        var nativeWindow: (() -> Long)? = null

        private val activeRef = java.util.concurrent.atomic.AtomicReference<MpvPlayer?>(null)

        /** The player that was started last (dev tools) */
        var active: MpvPlayer?
            get() = activeRef.get()
            set(value) { activeRef.set(value) }

        internal data class DemuxerCacheOptions(
            val cacheSecs: String,
            val readaheadSecs: String,
            val maxBytes: String,
            val maxBackBytes: String,
        )

        /** Resolves demuxer cache limits, scaling down in Low-end PC mode ([Appearance.light]). */
        internal fun resolveDemuxerCache(
            light: Boolean = com.lagradost.desktop.ui.fluent.Appearance.light,
        ): DemuxerCacheOptions = if (light) {
            DemuxerCacheOptions(
                cacheSecs = "30",
                readaheadSecs = "30",
                maxBytes = "48MiB",
                maxBackBytes = "12MiB",
            )
        } else {
            DemuxerCacheOptions(
                cacheSecs = "60",
                readaheadSecs = "60",
                maxBytes = "150MiB",
                maxBackBytes = "32MiB",
            )
        }

        /** Resolves the effective mpv `hwdec` option through the centralized runtime graphics capability policy */
        internal fun resolveHwdec(
            decoder: com.lagradost.desktop.ui.fluent.VideoDecoder,
            useNative: Boolean,
            hwdecAllowed: Boolean = com.lagradost.desktop.platform.Graphics.hwdecAllowed,
            isWindows: Boolean = com.lagradost.desktop.DesktopPlatform.isWindows,
        ): String {
            if (!hwdecAllowed) return "no"
            if (decoder == com.lagradost.desktop.ui.fluent.VideoDecoder.Compatible) {
                return if (isWindows) "dxva2-copy" else "vaapi-copy"
            }
            return if (useNative) decoder.native else decoder.copy
        }

        /** Resolves proactive `vo=libmpv` options from [SoftwarePlaybackPolicy.PlaybackBudget] before `mpv_initialize`. */
        internal fun resolveSoftwareVoOptions(
            budget: SoftwarePlaybackPolicy.PlaybackBudget,
        ): List<Pair<String, String>> = buildList {
            budget.zimgScaler?.let { add("zimg-scaler" to it) }
            budget.swsScaler?.let { add("sws-scaler" to it) }
            budget.vdLavcThreads?.let { add("vd-lavc-threads" to it.toString()) }
            if (budget.framedrop != "vo") add("framedrop" to budget.framedrop)
            if (budget.vdLavcFast) add("vd-lavc-fast" to "yes")
            if (budget.vdLavcSkipLoopFilter != "default") add("vd-lavc-skiploopfilter" to budget.vdLavcSkipLoopFilter)
        }

        /** Picks the automatic HLS edition index within [cap], returning null when [videoChosen] locks manual quality. */
        internal fun selectEditionIndex(
            variants: List<HlsProxy.Variant>,
            videoChosen: Boolean,
            cap: Int = SoftwarePlaybackPolicy.autoHeightCap(),
        ): Int? {
            if (videoChosen || variants.size <= 1) return null
            return HlsProxy.bestFor(variants, cap)
        }

        /** Whether a ClearKey link has no inline key (null, empty, or blank) and should query its [com.lagradost.cloudstream3.utils.DrmExtractorLink.licenseUrl]. */
        internal fun shouldFetchClearKeyLicense(drm: com.lagradost.cloudstream3.utils.DrmExtractorLink?): Boolean =
            drm != null && drm.key.isNullOrBlank() && !drm.licenseUrl.isNullOrBlank()

        internal fun clearKeyCacheKey(
            drm: com.lagradost.cloudstream3.utils.DrmExtractorLink,
            headers: Map<String, String>,
            isDashLink: Boolean = VideoProxyRouter.isDash(drm),
        ): ClearKeyLicense.CacheKey? {
            val licenseUrl = drm.licenseUrl?.takeIf { it.isNotBlank() } ?: return null
            val manifestUrl = drm.url.takeIf { isDashLink && it.startsWith("http", ignoreCase = true) }
            return ClearKeyLicense.cacheKey(
                licenseUrl = licenseUrl,
                manifestUrl = manifestUrl,
                explicitKid = drm.kid,
                keyRequestParameters = drm.keyRequestParameters,
                headers = headers,
            )
        }

        internal data class ResolvedClearKey(
            val keySet: List<Pair<String, String>>,
            val keyHex: String?,
            val kidHex: String?,
            val byKid: List<Pair<String, String>>,
        ) {
            fun clearKeysMap(): Map<String, String> = buildMap {
                for ((k, v) in byKid) put(k, v)
                if (keyHex != null) put("", keyHex)
            }
        }

        internal fun resolveClearKey(
            drm: com.lagradost.cloudstream3.utils.DrmExtractorLink?,
            licensed: List<Pair<String, String>>?,
        ): ResolvedClearKey {
            val keySet = drm?.key?.let { clearKeyPairs(it, drm.kid, drm.kty) }.orEmpty()
            val linkKid = drm?.kid?.let { clearKeyHex(it) }
            val keyHex = drm?.key?.let { clearKeyHex(it) }
                ?: keySet.firstOrNull { it.first == linkKid }?.second
                ?: keySet.firstOrNull()?.second
                ?: licensed?.firstOrNull()?.second
            val kidHex = linkKid ?: licensed?.firstOrNull()?.first?.takeIf { it.isNotEmpty() }
            val byKid = if (keyHex != null) {
                keySet.ifEmpty { licensed.orEmpty().filter { it.first.isNotEmpty() } }
                    .ifEmpty { listOfNotNull(kidHex?.let { it to keyHex }) }
            } else emptyList()
            return ResolvedClearKey(keySet, keyHex, kidHex, byKid)
        }

        /**
         * Builds `demuxer-lavf-o` options for mpv. On Windows, native `decryption_keys` / `cenc_decryption_keys` are passed
         * to bundled FFmpeg. On Linux, plural `decryption_keys` are unsupported by system `libmpv` so multi-KID DASH streams
         * decrypt in [DashProxy] (`proxyDecrypt = true`, omitting FFmpeg decryption options), while single-key non-DASH streams
         * pass only singular `decryption_key` / `cenc_decryption_key`.
         */
        internal fun buildDemuxerLavfOptions(
            keyHex: String?,
            byKid: List<Pair<String, String>>,
            isWindows: Boolean = com.lagradost.desktop.DesktopPlatform.isWindows,
            proxyDecrypt: Boolean = false,
        ): String = buildString {
            append(HTTP_RECONNECT_OPTS)
            if (keyHex != null && !proxyDecrypt) {
                append(",decryption_key=").append(keyHex)
                append(",cenc_decryption_key=").append(keyHex)
                if (isWindows && byKid.isNotEmpty()) {
                    byKid.joinToString(":") { (k, v) -> "$k=$v" }.let { dict ->
                        append(",decryption_keys=%").append(dict.length).append('%').append(dict)
                        append(",cenc_decryption_keys=%").append(dict.length).append('%').append(dict)
                    }
                }
            }
        }

        // (in the companion so that the tests can call them: an MpvPlayer loads the native player)
        /** The (KID, key) pairs of a JSON key set, in hex: every object with a "kid" and a "k" (base64url or hex); empty for anything else */
        internal fun jwkPairs(value: String): List<Pair<String, String>> {
            val v = value.trim()
            if (v.startsWith("{") || v.startsWith("[")) return jwkObjects(v)
            // the middle of a key set, without its opening (an extension filling a template that starts it): the first object's first field is
            // the key or the KID, whichever reads more pairs
            if (!v.contains("\"kid\"") || !v.contains("\"k\"")) return emptyList()
            return listOf(jwkObjects("{\"k\":\"$v"), jwkObjects("{\"kid\":\"$v")).maxBy { it.size }
        }

        /**
         * The (KID, key) pairs of a link, read as the phone's player reads them: CS3IPlayer puts the link's key and KID into one JSON template,
         * `{"keys":[{"kty":..,"k":"<key>","kid":"<kid>"}]}`. An extension that sends several keys (JIO TV) fills that template with them, and the LAST
         * key of its set gets its KID from the link. Reading the key alone lost that last pair: on JIO TV it was the picture's (green picture,
         * clean sound).
         */
        internal fun clearKeyPairs(key: String, kid: String?, kty: String?): List<Pair<String, String>> {
            val k = key.trim()
            if (kid != null && k.contains("\"kid\"") && !k.startsWith("{") && !k.startsWith("[")) {
                jwkObjects("{\"keys\":[{\"kty\":\"${kty ?: "oct"}\",\"k\":\"$k\",\"kid\":\"$kid\"}],\"type\":\"temporary\"}").takeIf { it.isNotEmpty() }?.let { return it }
            }
            return jwkPairs(k)
        }

        private val JWK_OBJ_REGEX = Regex("""\{[^{}]*\}""")
        private val JWK_KID_REGEX = Regex(""""kid"\s*:\s*"([^"]+)"""")
        private val JWK_K_REGEX = Regex(""""k"\s*:\s*"([^"]+)"""")
        private val HTTP_ERROR_REGEX = Regex("HTTP error (\\d{3})")
        private val LIVE_RANGE_REGEX = Regex("""\{"start":(-?[\d.eE+-]+),"end":(-?[\d.eE+-]+)\}""")

        private fun jwkObjects(value: String): List<Pair<String, String>> =
            JWK_OBJ_REGEX.findAll(value).mapNotNull { m ->
                val o = m.value
                val kid = JWK_KID_REGEX.find(o)?.groupValues?.get(1)?.let { clearKeyHex(it) } ?: return@mapNotNull null
                val k = JWK_K_REGEX.find(o)?.groupValues?.get(1)?.let { clearKeyHex(it) } ?: return@mapNotNull null
                kid to k
            }.toList()

        /** ClearKey JWK values are base64url; some extensions give hex, or a KID as a UUID (with dashes). Returns 32 lower-case hex digits or null. */
        internal fun clearKeyHex(value: String): String? {
            // a KID written as a UUID ("c94a85da-7e44-563f-8f3a-687b5bef641c", as in an MPD's default_KID) is the same 32 hex digits: it was taken
            // for base64, gave nothing, and a key set with such KIDs was "ClearKey link without a key"
            val v = value.trim().let { s -> if (s.length == 36 && s.count { it == '-' } == 4) s.replace("-", "") else s }
            if (v.length == 32 && v.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }) return v.lowercase()
            return runCatching {
                val bytes = java.util.Base64.getUrlDecoder().decode(v.replace('+', '-').replace('/', '_').trimEnd('='))
                if (bytes.size != 16) null else bytes.joinToString("") { "%02x".format(it) }
            }.getOrNull()
        }

        internal fun readMpvTracks(getProperty: (String) -> String?): List<MpvTrack> {
            val count = getProperty("track-list/count")?.toIntOrNull() ?: return emptyList()
            return (0 until count).mapNotNull { i ->
                val p = "track-list/$i/"
                val type = getProperty(p + "type") ?: return@mapNotNull null
                val id = getProperty(p + "id")?.toIntOrNull() ?: return@mapNotNull null
                MpvTrack(
                    type, id, getProperty(p + "title"), getProperty(p + "lang"), getProperty(p + "codec"),
                    getProperty(p + "selected") == "yes", getProperty(p + "external") == "yes", getProperty(p + "external-filename"),
                )
            }
        }

        internal fun existingSubtitleFiles(getProperty: (String) -> String?): MutableSet<String> =
            readMpvTracks(getProperty).asSequence()
                .filter { it.type == "sub" }
                .mapNotNull { it.externalFile }
                .toMutableSet()

        /**
         * Reverse-scans `track-list` from the tail to locate the most recently added subtitle track matching [file].
         * Reads only `type`, `external-filename` (for sub tracks), and `id` on the first match, making the common append case O(1).
         */
        internal fun findAddedSubtitleTrackId(file: String, getProperty: (String) -> String?): Int? {
            val count = getProperty("track-list/count")?.toIntOrNull() ?: return null
            for (i in count - 1 downTo 0) {
                val p = "track-list/$i/"
                if (getProperty(p + "type") != "sub") continue
                if (getProperty(p + "external-filename") != file) continue
                return getProperty(p + "id")?.toIntOrNull()
            }
            return null
        }

        internal fun addStreamSubtitleIfAbsent(
            file: String,
            existingFiles: MutableSet<String>,
            streamSubtitleTracks: MutableSet<Int>,
            getProperty: (String) -> String?,
            subAdd: (String) -> Int,
            onFailure: (Int) -> Unit = {},
        ): Boolean {
            if (file in existingFiles) return false
            val rc = subAdd(file)
            if (rc < 0) {
                onFailure(rc)
                return false
            }
            val trackId = findAddedSubtitleTrackId(file, getProperty)
            if (trackId != null) {
                streamSubtitleTracks.add(trackId)
                existingFiles.add(file)
                return true
            }
            onFailure(rc)
            return false
        }
    }

    /**
     * Race-free coalescer that collapses bursts of triggers into at most one in-flight draining task on [executor],
     * guaranteeing a trailing trigger arriving mid-work or during drain exit is never dropped.
     */
    internal class CoalescingRunner(
        private val executor: java.util.concurrent.Executor,
        private val onError: (Throwable) -> Unit = {},
        private val work: () -> Unit,
    ) {
        private val dirty = java.util.concurrent.atomic.AtomicBoolean(false)
        private val running = java.util.concurrent.atomic.AtomicBoolean(false)

        fun trigger() {
            dirty.set(true)
            scheduleIfNeeded()
        }

        private fun scheduleIfNeeded() {
            if (!running.compareAndSet(false, true)) return
            try {
                executor.execute { drain() }
            } catch (t: Throwable) {
                running.set(false)
                throw t
            }
        }

        private fun drain() {
            try {
                while (dirty.getAndSet(false)) {
                    try {
                        work()
                    } catch (t: Throwable) {
                        onError(t)
                    }
                }
            } finally {
                running.set(false)
                if (dirty.get()) {
                    scheduleIfNeeded()
                }
            }
        }
    }

    private val mpv: Mpv by lazy { mpvProvider() }

    /**
     * Per-core reference-counted lease around a single native `mpv_handle`.
     * Bit 31 of [state] is the closed flag; bits 0..30 are the active lease count
     * (initialized to 1 for the owner lease held until [release] finishes signaling stop/wakeup).
     */
    private class CoreLease(
        val handle: Pointer,
        val isNative: Boolean,
        val destroyed: java.util.concurrent.CompletableFuture<Unit> = java.util.concurrent.CompletableFuture(),
    ) {
        companion object {
            private const val CLOSED_BIT = Int.MIN_VALUE
            private const val COUNT_MASK = Int.MAX_VALUE
        }

        private val state = java.util.concurrent.atomic.AtomicInteger(1)
        private val drained = java.util.concurrent.CountDownLatch(1)

        @Volatile var renderContext: Pointer? = null
        @Volatile var eventThread: Thread? = null

        fun isOpen(): Boolean = (state.get() and CLOSED_BIT) == 0

        fun tryAcquire(): Boolean {
            while (true) {
                val cur = state.get()
                if ((cur and CLOSED_BIT) != 0) return false
                val count = cur and COUNT_MASK
                if (count == 0) return false
                if (state.compareAndSet(cur, cur + 1)) return true
            }
        }

        fun releaseLease() {
            while (true) {
                val cur = state.get()
                val count = cur and COUNT_MASK
                if (count <= 0) return
                val next = (cur and CLOSED_BIT) or (count - 1)
                if (state.compareAndSet(cur, next)) {
                    if (count == 1) drained.countDown()
                    return
                }
            }
        }

        fun close(): Boolean {
            while (true) {
                val cur = state.get()
                if ((cur and CLOSED_BIT) != 0) return false
                if (state.compareAndSet(cur, cur or CLOSED_BIT)) return true
            }
        }

        fun awaitDrained() {
            var interrupted = false
            while (true) {
                try {
                    drained.await()
                    break
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private val activeCore = java.util.concurrent.atomic.AtomicReference<CoreLease?>(null)

    private val hasActiveCore: Boolean get() = activeCore.get()?.isOpen() == true

    private inline fun <T> withCore(block: (CoreLease) -> T): T? {
        val core = activeCore.get() ?: return null
        if (!core.tryAcquire()) return null
        return try {
            block(core)
        } finally {
            core.releaseLease()
        }
    }

    private inline fun <T> withCoreLease(block: (Pointer) -> T): T? = withCore { core -> block(core.handle) }

    /** This core draws into a native window (see [nativeWindow]) */
    @Volatile
    var native = false
        internal set

    private val appliedUpscalerLock = Any()
    private var appliedUpscalerCore: CoreLease? = null
    private val appliedUpscalerProps = HashMap<String, String>()

    /** This core transiently fell back to software rendering (vo=libmpv) without permanently disabling NativeVideo */
    var softwareFallback by androidx.compose.runtime.mutableStateOf(false)
        private set

    private val initExecutor = idlePool(1, "MpvPlayer-Init")
    private val initInFlightCount = java.util.concurrent.atomic.AtomicInteger(0)

    /** True while an asynchronous libmpv core initialization is queued or running on [initExecutor] */
    val isInitializing: Boolean get() = initInFlightCount.get() > 0

    private val pendingPropsLock = Any()
    private val pendingProperties = LinkedHashMap<String, String>()
    @Volatile private var pendingSubtitleStyle: SaveCaptionStyle? = null

    // Video goes through libmpv's software render API into the view's bitmap (vo=libmpv), so the
    // player controls are drawn over it like on Android
    private val renderLock = Any()
    @Volatile
    private var surface: com.lagradost.desktop.runtime.ui.MpvSurfaceView? = null
    private val renderUpdateCallback = Mpv.RenderUpdateCallback { surface?.requestRender() }
    private val swFormat = com.sun.jna.Memory(8).apply { setString(0, "bgra") }
    private val swSize = com.sun.jna.Memory(8)
    private val swStride = com.sun.jna.Memory(8)
    // mpv_render_frame_info {uint64 flags; int64 target_time}: when mpv wants the frame it renders on screen (mpv's clock, in NANOseconds although mpv_get_time_us reads microseconds)
    private val frameInfo = com.sun.jna.Memory(16)
    private val nextFrameInfoParam = Mpv.RenderParam().apply {
        type = Mpv.MPV_RENDER_PARAM_NEXT_FRAME_INFO
        data = frameInfo
    }
    private val noBlock = com.sun.jna.Memory(8).apply { setInt(0, 0) }
    // mpv_render_param[6]: up to 5 entries (SW_SIZE, SW_FORMAT, SW_STRIDE, SW_POINTER, optional BLOCK_FOR_TARGET_TIME) + zero terminator (6 * 16 = 96 bytes)
    private val swRenderParams = com.sun.jna.Memory(96).apply {
        clear()
        setInt(0L, Mpv.MPV_RENDER_PARAM_SW_SIZE)
        setPointer(8L, swSize)
        setInt(16L, Mpv.MPV_RENDER_PARAM_SW_FORMAT)
        setPointer(24L, swFormat)
        setInt(32L, Mpv.MPV_RENDER_PARAM_SW_STRIDE)
        setPointer(40L, swStride)
        setInt(48L, Mpv.MPV_RENDER_PARAM_SW_POINTER)
    }
    @Volatile private var frameInfoWorks = true
    /**
     * Threads mpv's software renderer converts (colours, size) each frame with. mpv's default is one per logical processor: on a 16-thread PC
     * playback took 0.76-0.92 of a core in all, with 2-4 threads 0.24-0.41 (the same frames, ~3 ms each): waking and syncing 16 threads for a
     * few milliseconds of work cost more than the work. Large frames (above ~1440p-ish 2.2 MP) get 4 so a 60 fps video still finishes in time.
     * -Dcloudstream.zimgthreads=auto|<n> overrides it (A/B).
     */
    @Volatile private var zimgThreads = "2"

    /** Governor-managed mpv options already applied before `mpv_initialize` so [PlaybackGovernor] avoids redundant writes. */
    @Volatile
    internal var initialGovernorMpvOptions: Map<String, String> = emptyMap()

    private fun zimgThreadsFor(pixels: Long): String = System.getProperty("cloudstream.zimgthreads")
        ?: minOf(if (pixels > 2_200_000L) 4 else 2, Runtime.getRuntime().availableProcessors().coerceAtLeast(1)).toString()

    internal val frameRenderer = com.lagradost.desktop.runtime.ui.VideoFrameRenderer { w, h, stride, address ->
        zimgThreadsFor(w.toLong() * h).let { want ->
            // queued without waiting: posting setMpvProperty to mainHandler ran a synchronous mpv call on the UI thread
            if (want != zimgThreads) { zimgThreads = want; setMpvPropertyAsync("zimg-threads", want) }
        }
        var targetNs = 0L
        val rendered = withCore { core ->
            synchronized(renderLock) {
                val rc = core.renderContext ?: return@synchronized false
                mpv.mpv_render_context_update(rc)
                swSize.setInt(0, w)
                swSize.setInt(4, h)
                swStride.setLong(0, stride.toLong())
                // for the frame the render call below draws: when mpv wants it on screen (mpv's clock -> System.nanoTime(): the same instant read on both)
                if (FramePacer.enabled && frameInfoWorks) {
                    frameInfo.clear()
                    val got = runCatching { mpv.mpv_render_context_get_info(rc, nextFrameInfoParam) }
                    val targetMpvNs = frameInfo.getLong(8)
                    if (got.isFailure) { frameInfoWorks = false; Log.w(TAG, "no frame timing from mpv: ${got.exceptionOrNull()?.message}") }
                    else if (targetMpvNs > 0) {
                        val now = System.nanoTime()
                        val t = now + (targetMpvNs - mpv.mpv_get_time_us(core.handle) * 1000L)
                        // a frame time is within a second or two of now; anything else is a wrong clock or unit: mpv's own blocking is used
                        if (Math.abs(t - now) < 2_000_000_000L) targetNs = t
                    }
                }
                swRenderParams.setPointer(56L, Pointer(address))
                if (targetNs != 0L) {
                    // paced: mpv hands the frame over about a frame interval before its target time and FramePacer holds it for its refresh (mpv would block instead)
                    swRenderParams.setInt(64L, Mpv.MPV_RENDER_PARAM_BLOCK_FOR_TARGET_TIME)
                    swRenderParams.setPointer(72L, noBlock)
                    swRenderParams.setInt(80L, Mpv.MPV_RENDER_PARAM_INVALID)
                    swRenderParams.setPointer(88L, null)
                } else {
                    swRenderParams.setInt(64L, Mpv.MPV_RENDER_PARAM_INVALID)
                    swRenderParams.setPointer(72L, null)
                }
                mpv.mpv_render_context_render(rc, swRenderParams) >= 0
            }
        } ?: false
        // shown at the refresh this frame's target time belongs to (an even 2-3 rhythm for 24 fps on 60 Hz), not at whichever one the render jitter lands before
        // smooth motion draws every refresh from the frames and their target times itself, but only while blending is useful (24 / 25 fps on 60 Hz);
        // otherwise a frame waits here for its slot. (A 30 or 60 fps video with smooth motion on used to skip both: mpv hands frames over about a
        // frame early without blocking, so they showed at whichever refresh came next - an uneven 1-3 rhythm and the picture ahead of the sound)
        val smooth = surface?.smoothMotion == true
        surface?.lastTargetNs = if (smooth) targetNs else 0L
        if (rendered && targetNs != 0L && !(smooth && surface?.blendUseful == true)) FramePacer.hold(targetNs)
        rendered
    }

    /** mpv_render_param[]: {int type; void* data} entries, zero terminated */
    private fun renderParams(vararg entries: Pair<Int, Pointer?>): com.sun.jna.Memory {
        val m = com.sun.jna.Memory(16L * (entries.size + 1))
        m.clear()
        entries.forEachIndexed { i, (type, data) ->
            m.setInt(i * 16L, type)
            m.setPointer(i * 16L + 8, data)
        }
        return m
    }

    fun setVideoSurface(newSurface: com.lagradost.desktop.runtime.ui.MpvSurfaceView?) {
        val old = surface
        if (old === newSurface) return
        old?.renderer = null
        surface = newSurface
        newSurface?.present?.grid = VBlankGrid
        newSurface?.renderer = frameRenderer
    }

    private val playerListeners = java.util.concurrent.CopyOnWriteArrayList<Player.Listener>()
    @Volatile
    private var bufferedPositionMs: Long = 0L
    @Volatile
    private var lastPostedPositionMs: Long = 0L
    @Volatile
    private var fileLoaded: Boolean = false
    private var lastPlaybackState = Player.STATE_IDLE
    private var lastIsPlaying = false

    internal fun notifyListeners(block: (Player.Listener) -> Unit) {
        if (isReleased) return
        val capturedGeneration = eventGeneration.get()
        mainHandler.post {
            if (!isReleased && eventGeneration.get() == capturedGeneration) {
                for (l in playerListeners) block(l)
            }
        }
    }

    internal val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var isPlaying: Boolean = false
    @Volatile
    private var isPaused: Boolean = true
    @Volatile
    private var isBuffering: Boolean = false
    private var isSeeking = false
    /** Whether the current stream supports seeking, observed off the UI thread so seek keys never block on mpv's core */
    @Volatile
    var isSeekable: Boolean = true
        private set

    /** Fired on the main thread when [isSeekable] changes for the current stream */
    @Volatile
    var onSeekableChanged: ((Boolean) -> Unit)? = null

    private fun updateSeekable(value: Boolean) {
        val prev = isSeekable
        isSeekable = value
        if (prev != value) {
            mainHandler.post { onSeekableChanged?.invoke(value) }
        }
    }

    /** The playlist server address of the playing HLS stream (whole-file subtitle renditions are asked for there), "" otherwise */
    @Volatile private var hlsAddress = ""
    /** mpv tracks of those subtitle files: listed with the subtitles of the stream itself */
    private val streamSubtitleTracks = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Int, Boolean>())
    @Volatile
    private var isEnded: Boolean = false
    @Volatile
    private var currentPositionMs: Long = 0L
    @Volatile
    private var currentDurationMs: Long = 0L
    @Volatile
    private var currentSpeed: Float = 1.0f
    @Volatile
    private var currentSubtitleOffsetMs: Long = 0L
    @Volatile
    private var currentWidth: Int = 0
    @Volatile
    private var currentHeight: Int = 0

    private var activeSubtitles: MutableSet<SubtitleData> = mutableSetOf()
    // a playlist that does not play is tried once more through HlsProxy (repaired playlists)
    private var lastLinkUrl: String? = null
    private var useProxy = false
    // the user agent sent when a link does not name one: Android's, as ExoPlayer does (a link's own one must not stay set for the next source)
    private val defaultUserAgent = com.lagradost.cloudstream3.USER_AGENT
    private var proxyTried = false
    // a plain video file that was refused (403 ...) is tried once more through RangeProxy (bounded ranges, the app's HTTP client)
    private var useRangeProxy = false

    /** DASH manifests read ahead: the files of an on-demand one, or [NO_FILES] for any other kind (see OnDemandDash) */
    private val onDemand = java.util.concurrent.ConcurrentHashMap<String, OnDemandDash.Files>()
    private val NO_FILES = OnDemandDash.Files("", null, 0)
    /** Manifest type sniffed by RangeProxy or pre-routing probe for an extensionless stream, persisted across retry escalation */
    @Volatile private var detectedManifestType: Pair<String, com.lagradost.cloudstream3.utils.ExtractorLinkType>? = null
    /** Per-link pre-routing manifest probe results (`M3U8`, `DASH`, or `NONE`) to avoid re-probing on loadPlayer re-entry */
    private val probedManifests = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** Embedded text subtitles and audio metadata from the active OnDemandDash resolution */
    @Volatile private var currentOnDemandSubtitles: List<OnDemandDash.SubtitleTrack> = emptyList()
    @Volatile private var currentOnDemandSessionAddress: String? = null
    @Volatile private var currentOnDemandAudioMeta: Map<String, OnDemandDash.AudioTrack> = emptyMap()

    /** Counts loads: a manifest read ahead or async init for an older load does not start it any more */
    private val loadGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private var rangeTried = false
    @Volatile
    private var lastHttpStatus = 0
    /** The demuxer read the manifest (it logged about its playlists or fragments): an HTTP error after that is one of a fragment, often the app's own DASH/HLS server refusing a repeated request with 404, never "the address is gone" */
    @Volatile private var manifestRead = false
    @Volatile
    private var preferredSubtitle: SubtitleData? = null
    // External subtitles are added to the file that plays once it is open: SubtitleData id -> mpv track id
    private val externalTracks = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private var subtitlesDisabled = false
    private val embeddedLock = Any()
    @Volatile
    private var lastEmbedded: List<SubtitleData> = emptyList()
    // sub-add may download the file: never on the UI or event threads
    // idle threads end after 30 s: every video page makes a player, and pools that never let go kept 5 threads per video opened for the whole session
    private val subExecutor = idlePool(4, "MpvPlayer-Subtitles")
    private val publishEmbeddedRunner = CoalescingRunner(subExecutor, onError = { Log.w(TAG, "subtitles: ${it.message}", it) }) {
        publishEmbeddedSubtitles()
    }
    @Volatile
    private var fileGeneration = 0
    private var currentLink: ExtractorLink? = null
    @Volatile
    private var currentClearKeyCacheKey: ClearKeyLicense.CacheKey? = null

    private fun invalidateClearKeyCache(link: ExtractorLink?) {
        val activeKey = currentClearKeyCacheKey
        if (activeKey != null) {
            ClearKeyLicense.invalidate(activeKey)
            return
        }
        val drm = link as? com.lagradost.cloudstream3.utils.DrmExtractorLink ?: return
        val headers = VideoProxyRouter.normalizeHeaders(drm, defaultUserAgent)
        clearKeyCacheKey(drm, headers, isDash(drm))?.let { ClearKeyLicense.invalidate(it) }
    }
    private var currentUri: ExtractorUri? = null
    private var currentContext: Context? = null
    private var startPositionMs: Long? = null
    // set when mpv refused the `start` option: the seek is done once the file is open
    @Volatile
    private var pendingSeekMs = 0L
    @Volatile
    private var loadStartedAt = 0L
    /** How long the file that plays took from loadfile to its first picture (0 until it has one); see HostHealth.started */
    @Volatile
    var firstFrameMs = 0L
    // false from the moment a file is asked for until its first picture is on screen (PLAYBACK_RESTART)
    @Volatile
    private var firstFrameLogged = true
    // the user (or a dialog) paused on purpose; everything else - opening, a reload, a source switch - plays.
    // Observable: the play / pause button reads it (a stream that is still buffering reports "buffering" whether or not it is paused, so the
    // button's own state does not change on a keyboard pause; only a mouse click, which redrew the button anyway, showed the new icon)
    private var userPaused by androidx.compose.runtime.mutableStateOf(false)

    /** The viewer asked for a pause (mpv may also be paused for other reasons: the cache ran dry, the end of the file) */
    val pausedByUser: Boolean get() = userPaused

    /**
     * Play or pause by what the viewer last asked, not by what mpv last reported (that arrives a moment later: a second press before it came, or
     * one while the picture was buffering, read the old state and did the wrong thing). A video mpv itself stopped (end of the file) is resumed.
     * @return true when the video is told to play, false when it is told to pause
     */
    fun togglePause(): Boolean {
        val pause = !(userPaused || isPaused)
        userPaused = pause
        // queued, not waited for: Space while mpv's core sat on a slow network read froze the window until it was free
        setMpvPropertyAsync("pause", if (pause) "yes" else "no")
        return !pause
    }

    private var eventHandler: ((PlayerEvent) -> Unit)? = null
    private var requestedListeningPercentages: List<Int>? = null
    private val reportedPercentages = mutableSetOf<Int>()
    private var timeStamps: List<VideoSkipStamp> = emptyList()
    private var currentActiveStamp: VideoSkipStamp? = null

    @Volatile
    private var isReleased: Boolean = false
    private val eventGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    val exoPlayer: ExoPlayer = object : ExoPlayer, com.lagradost.desktop.runtime.ui.DesktopVideoOutput {
        override val duration: Long get() = this@MpvPlayer.getDuration() ?: 0L
        override val currentPosition: Long get() = this@MpvPlayer.getPosition() ?: 0L
        override val bufferedPosition: Long get() = maxOf(bufferedPositionMs, currentPositionMs)
        override val isPlaying: Boolean get() = this@MpvPlayer.getIsPlaying()
        override val playWhenReady: Boolean get() = !isPaused
        override val playbackState: Int get() = currentPlaybackState()
        override val videoSize: androidx.media3.common.VideoSize
            get() = androidx.media3.common.VideoSize(currentWidth, currentHeight)
        override val currentMediaItemIndex: Int get() = 0

        override fun setVideoSurface(surface: com.lagradost.desktop.runtime.ui.MpvSurfaceView?) =
            this@MpvPlayer.setVideoSurface(surface)

        override fun seekTo(positionMs: Long) {
            this@MpvPlayer.seekTo(positionMs)
        }

        override fun play() {
            this@MpvPlayer.handleEvent(CSPlayerEvent.Play)
        }

        override fun pause() {
            this@MpvPlayer.handleEvent(CSPlayerEvent.Pause)
        }

        override fun addListener(listener: Player.Listener) {
            playerListeners.addIfAbsent(listener)
        }

        override fun removeListener(listener: Player.Listener) {
            playerListeners.remove(listener)
        }
    }

    private fun currentPlaybackState(): Int = when {
        !hasActiveCore || !fileLoaded -> if (currentLink != null || currentUri != null) Player.STATE_BUFFERING else Player.STATE_IDLE
        isEnded -> Player.STATE_ENDED
        isBuffering -> Player.STATE_BUFFERING
        else -> Player.STATE_READY
    }

    internal fun postEvent(event: PlayerEvent) {
        if (isReleased) return
        val capturedGeneration = eventGeneration.get()
        mainHandler.post {
            if (!isReleased && eventGeneration.get() == capturedGeneration) {
                eventHandler?.invoke(event)
            }
        }
    }

    @Synchronized
    internal fun initMpvIfNeeded(
        expectedGeneration: Int? = null,
        lifecycleFuture: java.util.concurrent.CompletableFuture<Unit>? = null,
    ): Boolean {
        // like CS3IPlayer, a released player makes a new core on the next load
        if (hasActiveCore) {
            if (lifecycleFuture != null && destroyed !== lifecycleFuture) {
                lifecycleFuture.complete(Unit)
            }
            return true
        }
        fun isAborted(): Boolean = isReleased || (expectedGeneration != null && loadGeneration.get() != expectedGeneration)
        if (expectedGeneration == null) {
            isReleased = false
        } else if (isAborted()) {
            lifecycleFuture?.complete(Unit)
            return false
        }
        fileLoaded = false
        val gpuVideoAllowed = com.lagradost.desktop.platform.Graphics.gpuVideoAllowed
        val wid = if (headless || !gpuVideoAllowed) 0L else runCatching { nativeWindow?.invoke() ?: 0L }.getOrDefault(0L)
        if (isAborted()) {
            lifecycleFuture?.complete(Unit)
            return false
        }
        val ctx = mpv.mpv_create() ?: throw RuntimeException("Failed to create mpv context")
        val isNativeCore = wid != 0L
        native = isNativeCore
        val fellBackToSoftware = !headless && !isNativeCore && gpuVideoAllowed && (nativeWindow != null || com.lagradost.desktop.ui.screens.player.NativeVideo.available())
        // a future of its own for this core: the first release (before any core, when the page asks for its sources) completed the shared one and
        // leaving a GPU-player page no longer waited for the core to close
        val core = CoreLease(ctx, isNativeCore, lifecycleFuture ?: java.util.concurrent.CompletableFuture())
        fun destroyUnpublishedCore() {
            val render = synchronized(renderLock) { val r = core.renderContext; core.renderContext = null; r }
            if (render != null) runCatching { mpv.mpv_render_context_set_update_callback(render, null, null); mpv.mpv_render_context_free(render) }
            if (isNativeCore) runCatching { mpv.mpv_set_property_string(ctx, "wid", "0") }
            runCatching { mpv.mpv_terminate_destroy(ctx) }
            core.destroyed.complete(Unit)
        }
        try {
            if (fellBackToSoftware) {
                // transient canvas readiness miss: fall back to software rendering for this core without permanently disabling NativeVideo
                Log.w(TAG, "native video window not ready: falling back to software rendering (vo=libmpv) for this load")
            }
            val hwdec = resolveHwdec(com.lagradost.desktop.ui.fluent.Appearance.videoDecoder, isNativeCore)
            if (isNativeCore) {
                // mpv's own renderer in a window of the app: Direct3D 11, decoding stays on the GPU, frames timed to the audio clock (mpv's default).
                // display-resample + interpolation timed frames to the screen's refresh instead, but the refresh a child window sees is jittery
                // (mpv measured ~54 Hz, jitter 0.46 on a 60 Hz screen): 66 dropped and 155 mistimed frames in 40 s of 24p; audio timing: none
                Log.i(TAG, "native video window 0x${java.lang.Long.toHexString(wid)}")
                for ((k, v) in listOf("wid" to wid.toString(), "vo" to (if (System.getProperty("cloudstream.novo") != null) "null" else "gpu"), "gpu-api" to "d3d11", "hwdec" to hwdec,
                    "vd-lavc-threads" to (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 6).toString(),
                    "osc" to "no", "osd-level" to "0", "input-default-bindings" to "no", "input-vo-keyboard" to "no", "input-media-keys" to "no", "media-controls" to "no", "input-cursor" to "no", "cursor-autohide" to "no", "keepaspect" to "yes", "background-color" to "#000000"))
                    mpv.mpv_set_option_string(ctx, k, v)
                // persist compiled GPU shader binaries across cold starts
                runCatching {
                    val shaderCacheDir = java.io.File(com.lagradost.desktop.runtime.AndroidRuntime.dataDir, "cache/shaders").also { it.mkdirs() }
                    mpv.mpv_set_option_string(ctx, "gpu-shader-cache", "yes")
                    mpv.mpv_set_option_string(ctx, "gpu-shader-cache-dir", shaderCacheDir.absolutePath)
                }
                // the effective upscaling mode after low-end policy and governor step-downs (Off leaves mpv's own defaults alone)
                resolveEffectiveUpscaler().takeIf { it != com.lagradost.desktop.ui.fluent.Upscaler.Off }
                    ?.let { for ((k, v) in Upscaling.settings(it)) mpv.mpv_set_option_string(ctx, k, v) }
                // testing: -Dcloudstream.mpvopts=force-window=immediate,d3d11-flip=no sets more mpv options of the native window
                System.getProperty("cloudstream.mpvopts")?.split(',')?.forEach { kv -> kv.split('=', limit = 2).takeIf { it.size == 2 }?.let { mpv.mpv_set_option_string(ctx, it[0], it[1]) } }
                initialGovernorMpvOptions = emptyMap()
            } else {
                mpv.mpv_set_option_string(ctx, "vo", if (headless) "null" else "libmpv")
                // decoded frames are read back for the software renderer (forced to "no" when Graphics.hwdecAllowed is false)
                mpv.mpv_set_option_string(ctx, "hwdec", hwdec)
                // few picture-conversion threads (see zimgThreadsFor)
                zimgThreads = zimgThreadsFor(0L)
                mpv.mpv_set_option_string(ctx, "zimg-threads", zimgThreads)
                val swBudget = SoftwarePlaybackPolicy.compute(hwdec = hwdec)
                val swOptions = resolveSoftwareVoOptions(swBudget)
                for ((k, v) in swOptions) mpv.mpv_set_option_string(ctx, k, v)
                initialGovernorMpvOptions = swOptions.filter { (k, _) ->
                    k == "framedrop" || k == "vd-lavc-fast" || k == "vd-lavc-skiploopfilter"
                }.toMap()
            }
            mpv.mpv_set_option_string(ctx, "audio-spdif", com.lagradost.desktop.ui.fluent.Appearance.audioDecoder.spdif)
            // stable volume and the compressor of the settings (both off leaves the sound alone)
            com.lagradost.desktop.ui.fluent.Appearance.audioFilter.takeIf { it.isNotEmpty() && !headless }?.let { mpv.mpv_set_option_string(ctx, "af", it) }
            if (!headless && com.lagradost.desktop.ui.fluent.Appearance.hasVideoAdjust) {
                mpv.mpv_set_option_string(ctx, "brightness", com.lagradost.desktop.ui.fluent.Appearance.videoBrightness.toString())
                mpv.mpv_set_option_string(ctx, "contrast", com.lagradost.desktop.ui.fluent.Appearance.videoContrast.toString())
                mpv.mpv_set_option_string(ctx, "saturation", com.lagradost.desktop.ui.fluent.Appearance.videoSaturation.toString())
                mpv.mpv_set_option_string(ctx, "gamma", com.lagradost.desktop.ui.fluent.Appearance.videoGamma.toString())
            }
            if (headless) mpv.mpv_set_option_string(ctx, "ao", "null")
            mpv.mpv_set_option_string(ctx, "keep-open", "yes")
            mpv.mpv_set_option_string(ctx, "idle", "yes")
            mpv.mpv_set_option_string(ctx, "force-window", "no")
            mpv.mpv_set_option_string(ctx, "ytdl", "no")
            // embedded HLS WebVTT: every seek re-reads the cached cues and libass would draw each one again (the same line stacked 3, 5, 9 times)
            mpv.mpv_set_option_string(ctx, "sub-clear-on-seek", "yes")
            // the fonts of the subtitle style settings, found by libass by their family names
            runCatching { SubtitleStyler.prepareFonts(); mpv.mpv_set_option_string(ctx, "sub-fonts-dir", SubtitleStyler.fontsDir.absolutePath) }
            // test runs on the owner's PC: -Dcloudstream.mute=true keeps every player silent from its first frame
            if (System.getProperty("cloudstream.mute") == "true") runCatching { mpv.mpv_set_option_string(ctx, "mute", "yes") }
            // AudioManager STREAM_MUSIC + LoudnessEnhancer boost (up to 200%)
            mpv.mpv_set_option_string(ctx, "volume-max", "200")
            // a longer audio buffer (mpv's default is 0.2 s) rides out a busy moment of the PC without a crackle
            mpv.mpv_set_option_string(ctx, "audio-buffer", "0.4")
            mpv.mpv_set_option_string(ctx, "volume", DesktopAudioVolume.format())
            // a stalled connection ends in an error (and the next source) instead of waiting for ever; plenty of read-ahead
            mpv.mpv_set_option_string(ctx, "network-timeout", "15")
            // names are resolved with the app's DNS setting (DNS over HTTPS ...), like Android's player does; -Dcloudstream.noproxy=true switches it off
            if (System.getProperty("cloudstream.noproxy") != "true") (System.getProperty("cloudstream.httpproxy") ?: com.lagradost.desktop.net.NetProxy.address)?.let { mpv.mpv_set_option_string(ctx, "http-proxy", it) }
            // like ExoPlayer: Android's default user agent unless the link names its own
            mpv.mpv_set_option_string(ctx, "user-agent", com.lagradost.cloudstream3.USER_AGENT)
            mpv.mpv_set_option_string(ctx, "cache", "yes")
            val diskCache = VideoDiskCache.resolveConfig(
                enabled = com.lagradost.desktop.ui.fluent.Appearance.videoDiskCache,
                sizeMb = com.lagradost.desktop.ui.fluent.Appearance.videoDiskCacheMb,
                light = com.lagradost.desktop.ui.fluent.Appearance.light,
                headless = headless,
            )
            if (diskCache.onDisk && diskCache.cacheDir != null) {
                runCatching { diskCache.cacheDir.mkdirs() }
                mpv.mpv_set_option_string(ctx, "cache-on-disk", "yes")
                mpv.mpv_set_option_string(ctx, "demuxer-cache-dir", diskCache.cacheDir.absolutePath)
            }
            mpv.mpv_set_option_string(ctx, "cache-secs", diskCache.cacheSecs)
            mpv.mpv_set_option_string(ctx, "demuxer-readahead-secs", diskCache.readaheadSecs)
            mpv.mpv_set_option_string(ctx, "demuxer-max-bytes", diskCache.maxBytes)
            mpv.mpv_set_option_string(ctx, "demuxer-max-back-bytes", diskCache.maxBackBytes)

            // the viewer's subtitle encoding, for the files mpv opens itself (local ones; downloaded ones are converted before mpv sees them)
            SubtitleEncoding.value().takeIf { it.isNotEmpty() }?.let { mpv.mpv_set_option_string(ctx, "sub-codepage", it) }
            // debugging: ffmpeg demuxer messages only show with a module level, e.g. -Dcloudstream.mpvmsglevel=all=no,ffmpeg/demuxer=v,cplayer=v
            System.getProperty("cloudstream.mpvmsglevel")?.let { mpv.mpv_set_option_string(ctx, "msg-level", it) }
            val res = mpv.mpv_initialize(ctx)
            if (res < 0) {
                Log.e(TAG, "Failed to initialize mpv: ${mpv.mpv_error_string(res)}")
            }
            if (!headless && !isNativeCore) createRenderContext(core)
            mpv.mpv_request_log_messages(ctx, System.getProperty("cloudstream.mpvlog") ?: "warn")

            mpv.mpv_observe_property(ctx, 1, "time-pos", Mpv.MPV_FORMAT_DOUBLE)
            mpv.mpv_observe_property(ctx, 2, "duration", Mpv.MPV_FORMAT_DOUBLE)
            mpv.mpv_observe_property(ctx, 3, "pause", Mpv.MPV_FORMAT_FLAG)
            mpv.mpv_observe_property(ctx, 4, "paused-for-cache", Mpv.MPV_FORMAT_FLAG)
            mpv.mpv_observe_property(ctx, 5, "eof-reached", Mpv.MPV_FORMAT_FLAG)
            // display size (after aspect correction), what ExoPlayer reports as the video size
            mpv.mpv_observe_property(ctx, 6, "dwidth", Mpv.MPV_FORMAT_INT64)
            mpv.mpv_observe_property(ctx, 7, "dheight", Mpv.MPV_FORMAT_INT64)
            mpv.mpv_observe_property(ctx, 8, "track-list/count", Mpv.MPV_FORMAT_INT64)
            mpv.mpv_observe_property(ctx, 9, "demuxer-cache-time", Mpv.MPV_FORMAT_DOUBLE)
            // selected tracks, so track menus show what really plays
            mpv.mpv_observe_property(ctx, 10, "sid", Mpv.MPV_FORMAT_STRING)
            mpv.mpv_observe_property(ctx, 11, "aid", Mpv.MPV_FORMAT_STRING)
            mpv.mpv_observe_property(ctx, 12, "vid", Mpv.MPV_FORMAT_STRING)
            // a seek in progress shows the loading ring at once (paused-for-cache only comes once the buffer has run dry, often seconds later)
            mpv.mpv_observe_property(ctx, 13, "seeking", Mpv.MPV_FORMAT_FLAG)
            mpv.mpv_observe_property(ctx, 14, "seekable", Mpv.MPV_FORMAT_FLAG)
        } catch (t: Throwable) {
            destroyUnpublishedCore()
            throw t
        }
        val queuedStyle: SaveCaptionStyle?
        synchronized(pendingPropsLock) {
            if (isAborted()) {
                destroyUnpublishedCore()
                return false
            }
            for ((k, v) in pendingProperties) {
                runCatching { mpv.mpv_command_async(ctx, 0L, arrayOf("set", k, v, null)) }
            }
            pendingProperties.clear()
            queuedStyle = pendingSubtitleStyle
            pendingSubtitleStyle = null
            destroyed = core.destroyed
            activeCore.set(core)
            activeRef.set(this)
            com.lagradost.desktop.runtime.DesktopAudio.addListener(volumeListener)
            com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.applyStyleEvent += styleListener
        }
        if (java.awt.EventQueue.isDispatchThread()) {
            softwareFallback = fellBackToSoftware
        } else {
            mainHandler.post { if (!isReleased && activeCore.get() === core) softwareFallback = fellBackToSoftware }
        }
        startEventLoop(core)
        postEvent(PlayerAttachedEvent(exoPlayer))
        // the saved subtitle look (settings, Player, Subtitles), and later changes of it
        runCatching { SubtitleStyler.apply(this, queuedStyle ?: com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.getCurrentSavedStyle()) }
        return true
    }

    private val styleListener: (SaveCaptionStyle) -> Unit = { style -> updateSubtitleStyle(style) }

    private val volumeListener: (Double) -> Unit = { v -> if (hasActiveCore) setMpvPropertyAsync("volume", String.format(java.util.Locale.ROOT, "%.1f", v)) }

    private object DesktopAudioVolume {
        fun format(): String = String.format(java.util.Locale.ROOT, "%.1f", com.lagradost.desktop.runtime.DesktopAudio.volumePercent)
    }

    private fun createRenderContext(core: CoreLease) {
        synchronized(renderLock) {
            val apiType = com.sun.jna.Memory(8).apply { setString(0, "sw") }
            val params = renderParams(Mpv.MPV_RENDER_PARAM_API_TYPE to apiType)
            try {
                val out = com.sun.jna.ptr.PointerByReference()
                val res = mpv.mpv_render_context_create(out, core.handle, params)
                if (res < 0) {
                    Log.e(TAG, "Failed to create the render context: ${mpv.mpv_error_string(res)}")
                    return
                }
                core.renderContext = out.value
                mpv.mpv_render_context_set_update_callback(out.value, renderUpdateCallback, null)
            } finally {
                params.close()
                apiType.close()
            }
        }
        surface?.requestRender()
    }

    private fun startEventLoop(core: CoreLease) {
        if (!core.tryAcquire()) return
        val thread = Thread({
            try {
                val propNames = OBSERVED_PROPERTY_NAMES
                while (core.isOpen()) {
                    // release() calls mpv_wakeup() so a 0.5 s idle wait wakes immediately on stop while cutting paused/idle wakeups 10x.
                    val eventPtr = mpv.mpv_wait_event(core.handle, 0.5) ?: continue
                    // Fast-path MPV_EVENT_NONE (0) and MPV_EVENT_PROPERTY_CHANGE (22) directly from Pointer without allocating JNA Structures or UTF-8 Strings.
                    val eventId = eventPtr.getInt(0)
                    if (eventId == Mpv.MPV_EVENT_NONE) continue
                    if (eventId == Mpv.MPV_EVENT_PROPERTY_CHANGE) {
                        val propPtr = eventPtr.getPointer(EVENT_DATA_OFFSET) ?: continue
                        val userdata = eventPtr.getLong(EVENT_USERDATA_OFFSET)
                        val propName = if (userdata in 1L..propNames.size.toLong()) {
                            propNames[userdata.toInt() - 1]
                        } else {
                            propPtr.getPointer(0)?.getString(0) ?: continue
                        }
                        val format = propPtr.getInt(PROP_FORMAT_OFFSET)
                        val propData = propPtr.getPointer(PROP_DATA_OFFSET)
                        handlePropertyChange(propName, format, propData)
                        continue
                    }
                    val event = Mpv.MpvEvent(eventPtr)
                    when (eventId) {
                    Mpv.MPV_EVENT_NONE -> {}
                    Mpv.MPV_EVENT_PROPERTY_CHANGE -> {}
                    Mpv.MPV_EVENT_START_FILE -> {
                        loadsAtStart = loadsRequested.get()
                        fileLoaded = false
                        isSeeking = false
                        updateSeekable(true)
                        firstFrameLogged = false
                        isEnded = false
                        fileGeneration++
                        externalTracks.clear()
                        streamSubtitleTracks.clear()
                        synchronized(embeddedLock) { lastEmbedded = emptyList() }
                        tracksSnapshot = null
                        sidSnapshot = null
                        updateStatus()
                    }
                    Mpv.MPV_EVENT_PLAYBACK_RESTART -> {
                        if (!firstFrameLogged) {
                            firstFrameLogged = true
                            firstFrameMs = System.currentTimeMillis() - loadStartedAt
                            Log.i(TAG, "timing: first frame $firstFrameMs ms after loadfile")
                        }
                        updateStatus()
                        notifyListeners { it.onPositionDiscontinuity(Player.PositionInfo(), Player.PositionInfo(positionMs = currentPositionMs), 1) }
                    }
                    Mpv.MPV_EVENT_FILE_LOADED -> {
                        fileLoaded = true
                        fileOpenedAt = System.currentTimeMillis()
                        // the second subtitle belongs to the file it was chosen for (track ids are per file)
                        secondarySubtitle = null
                        liveStream = detectLive()
                        updateSeekable(getMpvPropertyString("seekable") != "no")
                        // the pause mpv puts on itself at the end of the failed source (keep-open) can land after our "play" for this one;
                        // delayed checks run on controlExecutor so synchronous mpv calls never block the UI thread
                        ensurePlaying()
                        mainHandler.postDelayed({ controlExecutor.execute { ensurePlaying() } }, 600)
                        mainHandler.postDelayed({ controlExecutor.execute { ensurePlaying() } }, 2000)
                        if (liveStream) Log.i(TAG, "live stream: seeks stay inside the buffered part")
                        if (native) mainHandler.postDelayed({ controlExecutor.execute { checkNativeOutput() } }, 6_000)
                        isBuffering = false
                        isEnded = false
                        Log.i(TAG, "timing: file opened ${System.currentTimeMillis() - loadStartedAt} ms after loadfile")
                        pendingSeekMs.takeIf { it > 0 }?.let { pendingSeekMs = 0; mpvCommand("seek", (it / 1000.0).toString(), "absolute") }
                        chooseBestEdition()
                        refreshTracks()
                        updateStatus()
                        subtitleTask { addStreamSubtitles(); syncSubtitles() }
                    }
                    Mpv.MPV_EVENT_LOG_MESSAGE -> {
                        event.getLogMessage()?.let {
                            val text = it.text?.trimEnd()
                            // the same warning over and over ("non-existing SPS 0 referenced": 75 lines for one film) pushed the useful part of the
                            // log out of its 3 MB: three of a kind are logged, then one line says the rest are not
                            val shape = "${it.prefix}|" + text.orEmpty().replace(digits, "#")
                            val seen = repeatedLog.merge(shape, 1, Int::plus) ?: 1
                            if (repeatedLog.size > 500) repeatedLog.clear()
                            if (seen <= 3) Log.w("mpv", "[${it.prefix}] $text")
                            else if (seen == 4) Log.w("mpv", "[${it.prefix}] $text (this message comes again: not logged any more for this player)")
                            // "[curl] HTTP error 403" / "[ffmpeg] http: HTTP error 403 Forbidden": why a plain file did not open
                            if (it.prefix?.startsWith("ffmpeg/demuxer") == true) manifestRead = true
                            if (text != null && text.contains("HTTP error")) {
                                HTTP_ERROR_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { code -> lastHttpStatus = code }
                            }
                            if (text != null && (text.contains("decrypt", ignoreCase = true) || text.contains("cenc", ignoreCase = true)) && text.contains("error", ignoreCase = true)) {
                                invalidateClearKeyCache(currentLink)
                            }
                        }
                    }
                    Mpv.MPV_EVENT_END_FILE -> {
                        // the end of a file that a newer load already replaced (mpv reports START_FILE of an entry before its END_FILE, so a load
                        // asked for after this file started is a newer one): its failure or end belonged to the old source, and was applied to the
                        // new one (a healthy new source skipped as failed, or "ended" right after it was chosen)
                        if (loadsRequested.get() != loadsAtStart) continue
                        val end = event.getEndFile()
                        if (end != null && end.reason == Mpv.MPV_END_FILE_REASON_ERROR) {
                            // ExoPlayer reports a failed source as a PlaybackException; the player UI then tries the next link
                            val message = mpv.mpv_error_string(end.error) ?: "error ${end.error}"
                            val failed = currentLink
                            invalidateClearKeyCache(failed)
                            val wrapper = failed?.url?.contains("enc-dec.app/api/parse-", ignoreCase = true) == true
                            val detected = playingAddress?.let { RangeProxy.detectedType(it) }
                            if (failed != null && onDemand[failed.url]?.let { it !== NO_FILES } == true) {
                                // the files of an on-demand manifest did not open: the manifest itself (playable, not seekable)
                                onDemand.put(failed.url, NO_FILES)?.takeIf { it !== NO_FILES }?.cancelAll()
                                Log.i(TAG, "the files of the on-demand DASH manifest did not play ($message), trying the manifest")
                                mainHandler.post {
                                    if (!isReleased && currentLink === failed) currentContext?.let { ctx -> loadPlayer(ctx, true, currentLink, currentUri, startPositionMs, activeSubtitles, preferredSubtitle, true, false) }
                                }
                            } else if (failed != null && detected != null && !proxyTried && !(lastHttpStatus in GONE_STATUS && !manifestRead) && com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedHttpUrl(com.lagradost.desktop.net.UrlFix.encode(failed.url))) {
                                // RangeProxy sniffed an extensionless HLS or DASH manifest: escalate to HlsProxy or DashProxy
                                detectedManifestType = linkKey(failed) to detected
                                proxyTried = true
                                useRangeProxy = false
                                useProxy = true
                                Log.i(TAG, "playback failed ($message) after sniffing $detected, escalating to ${if (detected == com.lagradost.cloudstream3.utils.ExtractorLinkType.DASH) "DashProxy" else "HlsProxy"}")
                                mainHandler.post {
                                    if (!isReleased && currentLink === failed) currentContext?.let { ctx -> loadPlayer(ctx, true, currentLink, currentUri, startPositionMs, activeSubtitles, preferredSubtitle, true, false) }
                                }
                            } else if (failed != null && !proxyTried && (isHls(failed) || isDash(failed)) && !(wrapper && useProxy) && !(lastHttpStatus in GONE_STATUS && !manifestRead) && !(useProxy && !manifestRead && isHls(failed) && HlsProxy.upstreamStatus(hlsAddress) in UPSTREAM_HARD_FAIL) && (useProxy || com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedHttpUrl(com.lagradost.desktop.net.UrlFix.encode(failed.url)))) {
                                // (not after "not found" / "gone" or a confirmed upstream 5xx/429 before any manifest was read: the site itself answered that way)
                                // once more the other way: plain when the playlist server failed, through it when the plain address did
                                proxyTried = true
                                useProxy = !useProxy
                                if (useProxy) useRangeProxy = false
                                Log.i(TAG, "playback failed ($message), trying again ${if (useProxy) "through" else "without"} the playlist server")
                                mainHandler.post {
                                    if (!isReleased && currentLink === failed) currentContext?.let { ctx -> loadPlayer(ctx, true, currentLink, currentUri, startPositionMs, activeSubtitles, preferredSubtitle, true, false) }
                                }
                            } else if (failed != null && !rangeTried && !isHls(failed) && !useRangeProxy && isPlainFile(failed) && lastHttpStatus in RANGE_RETRY_STATUS && com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedHttpUrl(com.lagradost.desktop.net.UrlFix.encode(failed.url))) {
                                rangeTried = true
                                useRangeProxy = true
                                Log.i(TAG, "opening failed (HTTP $lastHttpStatus), trying again through the range server")
                                mainHandler.post {
                                    if (!isReleased && currentLink === failed) currentContext?.let { ctx -> loadPlayer(ctx, true, currentLink, currentUri, startPositionMs, activeSubtitles, preferredSubtitle, true, false) }
                                }
                            } else {
                                // what the site answered, in words (the screen said only "loading failed")
                                val why = when (if (manifestRead) 0 else lastHttpStatus) {
                                    404, 410 -> "the site no longer has this video (HTTP $lastHttpStatus)"
                                    401, 403 -> "the site refused it (HTTP $lastHttpStatus)"
                                    429 -> "the site is limiting requests (HTTP 429): try again in a minute"
                                    in 500..599 -> "the site has a problem right now (HTTP $lastHttpStatus)"
                                    else -> message
                                }
                                postEvent(ErrorEvent(androidx.media3.common.PlaybackException(why, null, androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED)))
                            }
                        }
                        if (end != null && end.reason == Mpv.MPV_END_FILE_REASON_EOF) {
                            isEnded = true
                            isPlaying = false
                            postEvent(VideoEndedEvent())
                            updateStatus()
                        }
                    }
                    Mpv.MPV_EVENT_SHUTDOWN -> break
                    else -> {}
                }
                }
            } finally {
                core.releaseLease()
            }
        }, "MpvPlayer-EventLoop").apply {
            isDaemon = true
        }
        core.eventThread = thread
        try {
            thread.start()
        } catch (t: Throwable) {
            core.eventThread = null
            core.releaseLease()
            throw t
        }
    }

    private fun handlePropertyChange(name: String, format: Int, data: Pointer?) {
        when (name) {
            "time-pos" -> {
                if (data != null && format == Mpv.MPV_FORMAT_DOUBLE) {
                    val posSec = data.getDouble(0)
                    val posMs = (posSec * 1000).toLong()
                    currentPositionMs = posMs
                    if (dvrPending && liveStream) calibrateDvr(posSec)
                    // time-pos changes every frame; throttle UI PositionEvent, skip-stamp scan, and listening-percentage checks to ~250 ms or on jumps
                    if (kotlin.math.abs(posMs - lastPostedPositionMs) >= 250) {
                        postEvent(PositionEvent(PlayerEventSource.Player, lastPostedPositionMs, posMs, currentDurationMs))
                        lastPostedPositionMs = posMs

                        // Check timestamps
                        val matchingStamp = timeStamps.firstOrNull { posMs >= it.timestamp.startMs && posMs <= it.timestamp.endMs }
                        if (matchingStamp != currentActiveStamp) {
                            currentActiveStamp = matchingStamp
                            matchingStamp?.let { postEvent(TimestampInvokedEvent(it)) }
                        }

                        // Check listening percentages
                        if (currentDurationMs > 0) {
                            val pct = ((posMs.toDouble() / currentDurationMs) * 100).toInt()
                            val req = requestedListeningPercentages
                            if (req != null && pct in req && pct !in reportedPercentages) {
                                reportedPercentages.add(pct)
                            }
                        }
                    }
                }
            }
            "duration" -> {
                if (data != null && format == Mpv.MPV_FORMAT_DOUBLE) {
                    val durSec = data.getDouble(0)
                    currentDurationMs = (durSec * 1000).toLong()
                }
            }
            "pause" -> {
                if (data != null && format == Mpv.MPV_FORMAT_FLAG) {
                    val pausedFlag = data.getInt(0)
                    val wasPaused = isPaused
                    isPaused = (pausedFlag != 0)
                    isPlaying = !isPaused && !isBuffering && !isEnded
                    if (wasPaused != isPaused) {
                        postEvent(if (isPaused) PauseEvent() else PlayEvent())
                        updateStatus()
                    }
                    // a pause nobody asked for soon after a source change (the end of the failed source arriving late): undone,
                    // at whatever moment it lands (the checks at file-loaded time can be over by then), off the UI thread
                    if (isPaused && !userPaused && !isEnded && System.currentTimeMillis() - loadStartedAt < 20_000) controlExecutor.execute { ensurePlaying() }
                }
            }
            "seeking" -> {
                if (data != null && format == Mpv.MPV_FORMAT_FLAG) {
                    val seeking = data.getInt(0) != 0
                    if (seeking != isSeeking) { isSeeking = seeking; updateStatus() }
                }
            }
            "paused-for-cache" -> {
                if (data != null && format == Mpv.MPV_FORMAT_FLAG) {
                    val bufferingFlag = data.getInt(0)
                    val stallStarted = bufferingSince
                    isBuffering = (bufferingFlag != 0)
                    mainHandler.removeCallbacks(liveStallCheck)
                    if (isBuffering) { bufferingSince = System.currentTimeMillis(); mainHandler.postDelayed(liveStallCheck, LIVE_STALL_MS) } else bufferingSince = 0L
                    if (!isBuffering && stallStarted > 0) noteStall(System.currentTimeMillis() - stallStarted)
                    isPlaying = !isPaused && !isBuffering && !isEnded
                    updateStatus()
                }
            }
            "eof-reached" -> {
                if (data != null && format == Mpv.MPV_FORMAT_FLAG) {
                    val eof = data.getInt(0) != 0
                    // a long file that "ends" seconds after it opened, which was not started near its end, was not delivered: a host that refused
                    // or garbled the start of it (HubCloud / 4KHDHub workers) leaves mpv with a few bytes of the end, it sat on the last frame
                    // (black picture, nothing said). That is a failed source, so the app goes to the next one.
                    val sinceLoad = System.currentTimeMillis() - loadStartedAt
                    if (eof && !isEnded && fileLoaded && !liveStream && currentDurationMs > 120_000L && sinceLoad < 20_000L &&
                        (startPositionMs ?: 0L) < currentDurationMs - 120_000L && currentPositionMs >= currentDurationMs - 3_000L
                    ) {
                        Log.w(TAG, "the file ended ${sinceLoad / 1000} s after it opened, at its very end ($currentPositionMs of $currentDurationMs ms): the source did not deliver it")
                        isEnded = true
                        isPlaying = false
                        postEvent(ErrorEvent(androidx.media3.common.PlaybackException("The source ended right after it started (the host did not deliver the file)", null, androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED)))
                        updateStatus()
                        return
                    }
                    // (as END_FILE: not the end of a file that a newer load replaced)
                    if (eof && !isEnded && loadsRequested.get() == loadsAtStart) {
                        isEnded = true
                        isPlaying = false
                        postEvent(VideoEndedEvent())
                        updateStatus()
                    }
                }
            }
            "dwidth" -> {
                if (data != null && format == Mpv.MPV_FORMAT_INT64) {
                    currentWidth = data.getLong(0).toInt()
                    postEvent(ResizedEvent(currentHeight, currentWidth))
                    notifyListeners { it.onVideoSizeChanged(androidx.media3.common.VideoSize(currentWidth, currentHeight)) }
                }
            }
            "dheight" -> {
                if (data != null && format == Mpv.MPV_FORMAT_INT64) {
                    currentHeight = data.getLong(0).toInt()
                    postEvent(ResizedEvent(currentHeight, currentWidth))
                    notifyListeners { it.onVideoSizeChanged(androidx.media3.common.VideoSize(currentWidth, currentHeight)) }
                }
            }
            "track-list/count" -> {
                refreshTracks()
                schedulePublishEmbeddedSubtitles()
            }
            "sid", "aid", "vid" -> refreshTracks()
            "demuxer-cache-time" -> {
                if (data != null && format == Mpv.MPV_FORMAT_DOUBLE) bufferedPositionMs = (data.getDouble(0) * 1000).toLong()
            }
            "seekable" -> {
                if (data != null && format == Mpv.MPV_FORMAT_FLAG) updateSeekable(data.getInt(0) != 0)
            }
        }
    }

    fun debugState(): String = "fileLoaded=$fileLoaded duration=${getMpvPropertyString("duration")} proxyEnd=${playingAddress?.let { HlsProxy.liveEndSeconds(it) }} firstFrame=$firstFrameLogged paused=$isPaused buffering=$isBuffering ended=$isEnded startMs=$startPositionMs mpvStart=${getMpvPropertyString("start")} timePos=${getMpvPropertyString("time-pos")} eof=${getMpvPropertyString("eof-reached")} cacheEnd=${getMpvPropertyString("demuxer-cache-time")} url=${currentLink?.url?.take(50)}"

    private var lastStatus: CSPlayerLoading = CSPlayerLoading.IsBuffering
    private fun updateStatus() {
        // a file that is still opening is "loading", not "playing": the UI keeps its loading overlay up until the first frame
        val opening = (!fileLoaded || !firstFrameLogged) && (currentLink != null || currentUri != null)
        val currentStatus = when {
            isEnded -> CSPlayerLoading.IsEnded
            isBuffering || isSeeking || opening -> CSPlayerLoading.IsBuffering
            isPaused -> CSPlayerLoading.IsPaused
            else -> CSPlayerLoading.IsPlaying
        }
        val prev = lastStatus
        lastStatus = currentStatus
        postEvent(StatusEvent(prev, currentStatus))
        val state = currentPlaybackState()
        val playing = isPlaying
        if (state != lastPlaybackState) {
            lastPlaybackState = state
            notifyListeners { it.onPlaybackStateChanged(state) }
        }
        if (playing != lastIsPlaying) {
            lastIsPlaying = playing
            com.lagradost.desktop.runtime.DesktopAudio.isMusicActive = playing
            notifyListeners { it.onIsPlayingChanged(playing) }
        }
    }

    open fun getMpvPropertyString(name: String): String? = withCoreLease { ctx ->
        val ptr = mpv.mpv_get_property_string(ctx, name) ?: return@withCoreLease null
        try {
            ptr.getString(0, "UTF-8")
        } finally {
            mpv.mpv_free(ptr)
        }
    }

    open fun setMpvProperty(name: String, value: String) {
        withCoreLease { ctx ->
            mpv.mpv_set_property_string(ctx, name, value)
        }
    }

    /** A new audio decoder choice (SW / HW / HW+) while a video plays: mpv reopens the sound in place, the position stays */
    fun applyAudioDecoder() = setMpvProperty("audio-spdif", com.lagradost.desktop.ui.fluent.Appearance.audioDecoder.spdif)

    /** A new video decoder choice while a video plays: mpv switches the decoder in place, the position stays */
    fun applyVideoDecoder() = setMpvProperty("hwdec", resolveHwdec(com.lagradost.desktop.ui.fluent.Appearance.videoDecoder, native))

    /** A new compressor preset or Stable volume switch while a video plays: the audio filter chain is replaced (an empty value takes it away), the position stays */
    fun applyDynamicRange() = setMpvProperty("af", com.lagradost.desktop.ui.fluent.Appearance.audioFilter)

    /** Real-time GPU picture adjustments (brightness, contrast, saturation, gamma) applied asynchronously so slider drags never stall EDT. */
    fun applyVideoAdjust() {
        setMpvPropertyAsync("brightness", com.lagradost.desktop.ui.fluent.Appearance.videoBrightness.toString())
        setMpvPropertyAsync("contrast", com.lagradost.desktop.ui.fluent.Appearance.videoContrast.toString())
        setMpvPropertyAsync("saturation", com.lagradost.desktop.ui.fluent.Appearance.videoSaturation.toString())
        setMpvPropertyAsync("gamma", com.lagradost.desktop.ui.fluent.Appearance.videoGamma.toString())
    }

    /** Temporarily bypasses or restores picture color adjustments and upscaling shaders for live A/B comparison. */
    fun setVideoEffectsCompareOriginal(compareOriginal: Boolean) {
        if (compareOriginal) {
            setMpvPropertyAsync("brightness", "0")
            setMpvPropertyAsync("contrast", "0")
            setMpvPropertyAsync("saturation", "0")
            setMpvPropertyAsync("gamma", "0")
            if (native && com.lagradost.desktop.ui.fluent.Appearance.upscaler != com.lagradost.desktop.ui.fluent.Upscaler.Off) {
                applyUpscaler(com.lagradost.desktop.ui.fluent.Upscaler.Off)
            }
        } else {
            applyVideoAdjust()
            if (native) {
                applyUpscaler()
            }
        }
    }

    /** Configures mpv's hardware-accurate A–B repeat loop properties (`"no"` clears). */
    fun setAbLoop(aSeconds: String, bSeconds: String) {
        setMpvPropertyAsync("ab-loop-a", aSeconds)
        setMpvPropertyAsync("ab-loop-b", bSeconds)
    }

    /** Steps playback forward or backward by a single video frame (mpv pauses automatically). */
    fun stepFrame(forward: Boolean) {
        withCoreLease { ctx ->
            runCatching {
                mpv.mpv_command_async(ctx, 0L, arrayOf(if (forward) "frame-step" else "frame-back-step", null))
            }
        }
    }

    internal fun resolveEffectiveUpscaler(
        requested: com.lagradost.desktop.ui.fluent.Upscaler = com.lagradost.desktop.ui.fluent.Appearance.upscaler,
    ): com.lagradost.desktop.ui.fluent.Upscaler = PlaybackGovernor.effectiveUpscaler(
        requested = requested,
        lowEndActive = com.lagradost.desktop.ui.fluent.Appearance.light,
    )

    private fun applyUpscalerNow(mode: com.lagradost.desktop.ui.fluent.Upscaler) {
        val core = activeCore.get()
        val settings = Upscaling.settings(mode)
        synchronized(appliedUpscalerLock) {
            if (core !== appliedUpscalerCore) {
                appliedUpscalerCore = core
                appliedUpscalerProps.clear()
            }
            for ((k, v) in settings) {
                if (appliedUpscalerProps[k] != v) {
                    setMpvProperty(k, v)
                    appliedUpscalerProps[k] = v
                }
            }
        }
    }

    /** A new upscaling mode (scaling filters and shader chain) while a video plays: the picture is redrawn with it at once, the position stays */
    open fun applyUpscaler(mode: com.lagradost.desktop.ui.fluent.Upscaler = resolveEffectiveUpscaler()) {
        if (!native || !com.lagradost.desktop.platform.Graphics.gpuVideoAllowed || com.lagradost.desktop.ui.screens.player.NativeVideo.broken) return
        if (java.awt.EventQueue.isDispatchThread()) {
            controlExecutor.execute {
                if (!native || isReleased || !hasActiveCore) return@execute
                applyUpscalerNow(mode)
            }
            return
        }
        applyUpscalerNow(mode)
    }

    /** The picture on screen as a PNG file, at the video's own size, without subtitles and controls (for reading the writing on it); false when mpv has none */
    fun captureFrame(file: java.io.File): Boolean {
        if (!hasActiveCore) return false
        setMpvProperty("screenshot-format", "png")
        return mpvCommandResult("screenshot-to-file", file.absolutePath, "video") >= 0 && file.length() > 0
    }

    /** Where the picture lies inside the player window as fractions 0..1 (left, top, right, bottom); null when mpv does not say */
    fun pictureRect(): ScreenText.Picture? {
        fun n(name: String) = getMpvPropertyString("osd-dimensions/$name")?.toFloatOrNull()
        val w = n("w")?.takeIf { it > 0f } ?: return null
        val h = n("h")?.takeIf { it > 0f } ?: return null
        val ml = n("ml") ?: return null
        val mt = n("mt") ?: return null
        val mr = n("mr") ?: return null
        val mb = n("mb") ?: return null
        return ScreenText.Picture(ml / w, mt / h, 1f - mr / w, 1f - mb / h).takeIf { it.r > it.l && it.b > it.t }
    }

    /** Stops the file that is loading or playing (a load that follows replaces it anyway): its reads end now instead of going on in the background */
    fun stopFile() {
        clearInterceptor()
        withCoreLease { ctx ->
            runCatching { mpv.mpv_command_async(ctx, 0L, arrayOf("stop", null)) }
        }
    }

    open fun mpvErrorString(code: Int): String? = mpv.mpv_error_string(code)

    open fun mpvCommandResult(vararg args: String): Int = withCoreLease { ctx ->
        val arr = arrayOfNulls<String>(args.size + 1)
        for (i in args.indices) arr[i] = args[i]
        arr[args.size] = null
        mpv.mpv_command(ctx, arr)
    } ?: -1

    /**
     * The same without waiting for mpv: the opening of a video (loadPlayer) runs on the window's thread, and a core still busy with the video before it (a
     * stalled stream being dropped) held each call there, once 1.4 s of frozen window. mpv runs one client's requests in the order they were sent, so the
     * "set"s before a "loadfile" still apply to it. For calls whose result is not needed.
     * When the core is still initializing asynchronously, property updates are queued and flushed once the core publishes.
     */
    fun setMpvPropertyAsync(name: String, value: String) {
        val sent = withCoreLease { ctx ->
            mpv.mpv_command_async(ctx, 0L, arrayOf("set", name, value, null))
        }
        if (sent != null) return
        synchronized(pendingPropsLock) {
            if (isReleased) return
            val core = activeCore.get()
            if (core != null && core.tryAcquire()) {
                try {
                    mpv.mpv_command_async(core.handle, 0L, arrayOf("set", name, value, null))
                } finally {
                    core.releaseLease()
                }
                return
            }
            pendingProperties[name] = value
        }
    }

    private fun mpvCommandAsync(vararg args: String) {
        withCoreLease { ctx ->
            val arr = arrayOfNulls<String>(args.size + 1)
            for (i in args.indices) arr[i] = args[i]
            mpv.mpv_command_async(ctx, 0L, arr)
        }
    }

    fun mpvCommand(vararg args: String) {
        withCoreLease { ctx ->
            val arr = arrayOfNulls<String>(args.size + 1)
            for (i in args.indices) {
                arr[i] = args[i]
            }
            arr[args.size] = null
            mpv.mpv_command(ctx, arr)
        }
    }

    override fun getPlaybackSpeed(): Float = currentSpeed

    override fun setPlaybackSpeed(speed: Float) {
        currentSpeed = speed
        setMpvPropertyAsync("speed", speed.toString()) // not waiting: a core busy opening a stream held the window
    }

    override fun getIsPlaying(): Boolean = isPlaying

    override fun getDuration(): Long? = if (currentDurationMs > 0) currentDurationMs else null

    override fun getPosition(): Long? = currentPositionMs

    /** When the viewer last jumped: the buffering that follows a jump is not a slow connection (see noteStall) */
    @Volatile private var lastSeekAt = 0L
    // live seeks read mpv properties (seekable, duration, demuxer-cache-state) before clamping the target: a single worker keeps them off the UI thread and in order
    private val seekExecutor = idlePool(1, "MpvPlayer-Seek")

    override fun seekTime(time: Long, source: PlayerEventSource) {
        lastSeekAt = System.currentTimeMillis()
        if (liveStream) return seekTo(currentPositionMs + time, source)
        // queued like an absolute seek ([seekTo]): an arrow key on a buffering stream froze the window
        mpvCommandAsync("seek", (time / 1000.0).toString(), "relative")
    }

    override fun seekTo(time: Long, source: PlayerEventSource) {
        lastSeekAt = System.currentTimeMillis()
        if (liveStream) {
            enqueueLiveSeek(fileGeneration, loadsRequested.get()) { time / 1000.0 }
            return
        }
        // sent without waiting: arrow keys pressed while the stream buffers froze the window for as long as the core was busy
        mpvCommandAsync("seek", String.format(java.util.Locale.ROOT, "%.3f", time / 1000.0), "absolute")
    }

    private fun enqueueLiveSeek(gen: Int, load: Int, wanted: () -> Double?) {
        seekExecutor.execute {
            try {
                if (!hasActiveCore || isReleased || gen != fileGeneration || load != loadsRequested.get() || !liveStream) return@execute
                val seconds = wanted() ?: return@execute
                if (dvr != null && com.lagradost.desktop.ui.fluent.Appearance.liveWindow) {
                    dvrSeek(seconds, gen, load)
                } else {
                    val target = liveTarget(seconds)
                    mpvCommandAsync("seek", String.format(java.util.Locale.ROOT, "%.3f", target), "absolute")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "live seek: ${t.message}")
            }
        }
    }

    // ---- live streams ------------------------------------------------------------------------------------------------

    /** The address mpv plays (a proxy address for HLS / DASH) */
    @Volatile
    private var playingAddress: String? = null

    /** Active external audio track proxy addresses (OnDemandDash audio or wrapped ExtractorLink.audioTracks) */
    @Volatile
    private var playingAudioAddresses: List<String> = emptyList()

    /** A live channel: a dynamic DASH manifest, an HLS playlist without an end, or a timeline that counts from the wall clock */
    @Volatile
    var liveStream = false
        private set

    /** When the file being played opened (0 until it does): PlayerSession counts the open as progress, see watchStalls */
    @Volatile
    var fileOpenedAt = 0L
        private set

    private fun detectLive(): Boolean {
        val a = playingAddress ?: return false
        if (DashProxy.isLive(a) || HlsProxy.isLive(a)) return true
        return (getMpvPropertyString("demuxer-start-time")?.toDoubleOrNull() ?: 0.0) > 1.0e9
    }

    /** The stream being opened is a live one (the playlist server has read its manifest and it has no end): it may take a while to open, see PlayerSession.watchStalls */
    fun opensLive(): Boolean = playingAddress?.let { DashProxy.isLive(it) || HlsProxy.isLive(it) } == true

    /** The buffered stretch (time-pos seconds) that playback can move in; null when mpv does not say */
    fun liveRange(): Pair<Double, Double>? {
        val state = getMpvPropertyString("demuxer-cache-state") ?: return null
        val ranges = LIVE_RANGE_REGEX.findAll(state.substringAfter("seekable-ranges", ""))
            .mapNotNull { m -> val s = m.groupValues[1].toDoubleOrNull(); val e = m.groupValues[2].toDoubleOrNull(); if (s != null && e != null && e > s) s to e else null }.toList()
        if (ranges.isEmpty()) return null
        val pos = currentPositionMs / 1000.0
        return ranges.firstOrNull { pos >= it.first - 1 && pos <= it.second + 1 } ?: ranges.last()
    }

    /**
     * The stretch of a live stream that playback can be moved in, in mpv seconds. A live HLS playlist lists what the channel keeps (20 s on some channels,
     * 10 minutes on others, whatever the channel says) and ffmpeg's HLS demuxer seeks anywhere in it, so for HLS the window is the playlist's own: it ends
     * where mpv's duration ends and is as long as the playlist ([HlsProxy.windowSeconds]); it slides on as the channel goes on, new pictures at the end,
     * old ones dropped at the start. The oldest few seconds ([LIVE_MARGIN_S], at most a tenth of the window) are left out (they drop out while a seek there is being made). For other live streams
     * (DASH, whose demuxer cannot seek in a live manifest) it is what mpv has buffered, see [liveRange].
     */
    fun liveWindow(): Pair<Double, Double>? {
        val address = playingAddress
        // a DASH channel that is being opened again at another point has no clock yet: the session keeps the window it had
        if (dvrPending && address != null && DashProxy.isLive(address)) return null
        dvr?.let { d ->
            // a DASH channel: the manifest's whole window, however much of it the player holds (see [Dvr])
            if (com.lagradost.desktop.ui.fluent.Appearance.liveWindow) {
                val edge = currentPositionMs / 1000.0 + dvrBehind(d)
                liveWindowSliding = true
                // the oldest 20 s are not offered: a seek there opens the channel at the start of what the manifest lists, and those segments drop out while it opens
                return (edge - (d.listed - DVR_START_MARGIN_S)) to edge
            }
        }
        val hlsSeekable = address != null && HlsProxy.isLive(address) && com.lagradost.desktop.ui.fluent.Appearance.liveWindow && getMpvPropertyString("seekable") == "yes"
        liveWindowSliding = hlsSeekable
        if (hlsSeekable) {
            // the player's duration is only as far as it has read: a channel opened behind its live edge reports a minute where the live edge is minutes on,
            // so the end is also taken from the playlists themselves (the later of the two)
            val end = listOfNotNull(getMpvPropertyString("duration")?.toDoubleOrNull(), HlsProxy.liveEndSeconds(address)).maxOrNull()
            val length = HlsProxy.windowSeconds(address)
            if (end != null && length != null && end > 0 && length > LIVE_MARGIN_S * 3) return maxOf(0.0, end - length + minOf(LIVE_MARGIN_S, length * 0.1)) to end
        }
        val range = liveRange() ?: return null
        // a DASH channel can only be rewound as far as the player has loaded (its reader cannot seek in a live manifest). The player keeps what it loaded, which can be more
        // than the channel keeps: the window then slides on at the length the channel keeps (old pictures go off the start as new ones come at the end), as on the phone
        val kept = if (com.lagradost.desktop.ui.fluent.Appearance.liveWindow && address != null) DashProxy.windowSeconds(address) else 0.0
        if (kept > LIVE_MARGIN_S * 3 && range.second - range.first > kept) return (range.second - kept) to range.second
        return range
    }

    /**
     * The next live HLS channel that is opened starts this far (s) behind its live edge, or at its oldest picture when it keeps less (0: where its player starts, about
     * three segments behind). Set by the session for the source of a live channel that was changed; used once. DASH channels always start 30 s behind (DashLiveStart).
     */
    @Volatile
    var liveStartBehindS = 0.0

    /** The audio language an HLS stream with several is given (HlsProxy.oneAudio); null = the stream's default (a live channel keeps its own) */
    var hlsAudioLanguage: String? = null

    /**
     * A live DASH channel keeps a window of the past (a minute, ten minutes, an hour: what its manifest lists) but ffmpeg's DASH reader cannot seek in a live
     * manifest, so the player itself only holds a little of it (the part it has read, a bounded amount: [demuxer-max-back-bytes] and a minute ahead). The window
     * is the manifest's, and a seek inside what the player holds is a plain seek; a seek outside it opens the stream again at that point (the manifest handed to
     * the player is cut there, see [DashLiveStart]), as the phone's player jumps to another part of a long window.
     *
     * How far playback is behind the live edge is worked out from the clock: it was [behind0] at [pos0] (the first picture, the manifest says where it is and
     * how far the edge is), it grows by the time that passes and shrinks by the stream that is played: behind = behind0 + (time since) - (position - pos0).
     */
    private class Dvr(val t0: Long, val pos0: Double, val behind0: Double, val listed: Double)

    @Volatile
    private var dvr: Dvr? = null

    @Volatile
    private var dvrPending = false

    /** Counts the times a live channel was opened at a new place (and its clock set): the session waits for it after a seek that opens the channel again */
    @Volatile
    var liveLanded = 0
        private set

    /** The window slides (its start goes off as new pictures come at its end): an HLS playlist or a DASH manifest, not the player's own memory */
    @Volatile
    var liveWindowSliding = false
        private set

    private fun dvrBehind(d: Dvr): Double = d.behind0 + (System.nanoTime() - d.t0) / 1e9 - (currentPositionMs / 1000.0 - d.pos0)

    /** At the first picture of a live DASH channel: where it is behind the edge, from what the manifest says */
    private fun calibrateDvr(pos: Double) {
        dvrPending = false
        if (!com.lagradost.desktop.ui.fluent.Appearance.liveWindow) return
        val address = playingAddress ?: return
        if (!DashProxy.isLive(address)) return
        val first = DashProxy.firstKeptSeconds(address) ?: return
        val edge = DashProxy.edgeSeconds(address) ?: return
        val listed = DashProxy.windowSeconds(address)
        // a manifest that lists less than this is the player's own memory (a minute: the start is 30 s inside it anyway)
        if (listed < DVR_MIN_LISTED_S) return
        dvr = Dvr(System.nanoTime(), pos, (edge - first).coerceAtLeast(0.0), listed)
        liveLanded++
        Log.i(TAG, "live DVR: the channel keeps ${listed.toInt()} s, the picture begins ${"%.1f".format(edge - first)} s behind its edge")
    }

    /** A seek in a live DASH channel to [wanted] (the player's clock): inside what the player holds it is a seek, outside it the stream is opened at that point */
    private fun dvrSeek(wanted: Double, gen: Int, load: Int) {
        val d = dvr ?: return
        val target = liveTarget(wanted)
        val pos = currentPositionMs / 1000.0
        val range = liveRange()
        if (range != null && target >= range.first + 0.5 && target <= range.second - 1.0) {
            mpvCommandAsync("seek", String.format(java.util.Locale.ROOT, "%.3f", target), "absolute")
            return
        }
        // the manifest gives no picture closer to its start than this (and none closer than 15 s to its edge)
        val behindWanted = (dvrBehind(d) + (pos - target)).coerceIn(15.0, maxOf(15.0, d.listed - DVR_START_MARGIN_S))
        Log.i(TAG, "live DVR: ${"%.0f".format(behindWanted)} s behind live is not in the player's memory: opening the channel there")
        mainHandler.post {
            if (isReleased || gen != fileGeneration || load != loadsRequested.get() || !liveStream) return@post
            val link = currentLink
            val ctx = currentContext
            if (link == null || ctx == null) return@post
            liveStartBehindS = behindWanted
            loadPlayer(ctx, true, link, currentUri, null, activeSubtitles, preferredSubtitle, !userPaused, false)
        }
    }

    /** The segment length (s) a live HLS channel declares: its player starts about three of them behind the live edge, so that is "live" for it */
    fun liveSegmentSeconds(): Double? = playingAddress?.let { HlsProxy.targetSeconds(it) }

    /**
     * Where a seek in a live stream may go. ffmpeg cannot seek in live DASH/HLS (its seek answers "not supported"), so mpv can
     * only move inside what it has buffered; a target past that (+1 min on a channel whose buffer is 20 s) left the demuxer
     * stuck for good, and a target right at the end of the buffer played at the live edge with nothing in reserve (stalls,
     * picture and sound drifting apart). The target stays inside the buffer and [LIVE_MARGIN_S] short of its end.
     */
    private fun liveTarget(wanted: Double): Double {
        val (start, end) = liveWindow() ?: return currentPositionMs / 1000.0
        val low = start + 0.3
        val high = maxOf(low, if (end - LIVE_MARGIN_S > low) end - LIVE_MARGIN_S else (start + end) / 2)
        val target = wanted.coerceIn(low, high)
        if (target != wanted) Log.i(TAG, "live seek to ${"%.1f".format(wanted)} kept inside the buffer: ${"%.1f".format(target)} (buffer ${"%.1f".format(start)}..${"%.1f".format(end)})")
        return target
    }

    /** Live: back to the newest picture (as close to the live point as the buffer allows) */
    fun goLive() {
        if (!liveStream) return
        lastSeekAt = System.currentTimeMillis()
        enqueueLiveSeek(fileGeneration, loadsRequested.get()) { liveWindow()?.second }
    }

    // a live channel that waits for data for this long is opened again at the live point (a stuck demuxer never recovers)
    @Volatile
    private var bufferingSince = 0L
    private var lastLiveReopen = 0L
    private val liveStallCheck = Runnable {
        val since = bufferingSince
        if (liveStream && isBuffering && !isPaused && fileLoaded && since > 0 && System.currentTimeMillis() - since >= LIVE_STALL_MS - 500 && System.currentTimeMillis() - lastLiveReopen > 30_000) {
            val link = currentLink
            val ctx = currentContext
            if (link != null && ctx != null) {
                lastLiveReopen = System.currentTimeMillis()
                // a channel whose best quality is more than the connection carries: opened again with a lower one (if there is one), else at the live point
                if (stepDownQuality()) return@Runnable
                Log.i(TAG, "live stream waited ${LIVE_STALL_MS / 1000} s for data: opening it again at the live point")
                loadPlayer(ctx, true, link, currentUri, null, activeSubtitles, preferredSubtitle, true, false)
            }
        }
    }

    // Quality of a live DASH channel: it plays the best quality and ffmpeg cannot change it in an open stream (see DashQuality), so a channel that keeps
    // buffering (12 s of stalls in 45 s, or one stall of 12 s) is opened again with the next lower quality as the cap, for as long as this run lasts.
    private val dashCap = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** The video quality picked in the menu for a live DASH channel (its bandwidth), by link: the next open of it gets that one */
    private val dashExact = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val stallLog = java.util.ArrayDeque<LongArray>()
    private var lastQualityStep = 0L

    /** The viewer chose a quality of this stream: no automatic change any more */
    @Volatile private var qualityLocked = false

    private fun noteStall(ms: Long) {
        val now = System.currentTimeMillis()
        // the wait after a jump (the player fetches the new place) says nothing about the connection
        if (now - ms - lastSeekAt < 1_500) return
        val total = synchronized(stallLog) {
            stallLog.addLast(longArrayOf(now, ms))
            while (stallLog.isNotEmpty() && now - stallLog.first()[0] > 45_000) stallLog.removeFirst()
            stallLog.sumOf { it[1] }
        }
        if ((liveStream || HlsProxy.liveVariant(hlsAddress) != null) && total >= 12_000) stepDownQuality()
    }

    private fun stepDownQuality(): Boolean {
        val link = currentLink ?: return false
        val ctx = currentContext ?: return false
        val now = System.currentTimeMillis()
        // an HLS stream given one quality (a film or a channel, see HlsProxy): it opens again one quality lower, a film at the same moment. ffmpeg
        // does not change quality by itself, so a slow connection buffered at the top quality until the viewer picked a lower one by hand.
        HlsProxy.liveVariant(hlsAddress)?.let { playing ->
            if (qualityLocked || videoChosen || now - lastQualityStep < 60_000) return false
            val variants = HlsProxy.variants(hlsAddress)
            fun rank(v: HlsProxy.Variant) = if (v.bandwidth > 0) v.bandwidth else (v.height ?: 0) * 1000L
            val current = variants.getOrNull(playing) ?: return false
            val lower = variants.withIndex().filter { rank(it.value) in 1 until rank(current) }.maxByOrNull { rank(it.value) } ?: return false
            HlsProxy.chooseLiveVariant(hlsAddress, lower.index)
            lastQualityStep = now
            synchronized(stallLog) { stallLog.clear() }
            Log.i(TAG, "buffering: opened again in ${lower.value.height ?: "?"}p (it played ${current.height ?: "?"}p)")
            com.lagradost.desktop.ui.Toasts.show("Slow connection: switching to a lower quality", false)
            val at = if (HlsProxy.isLive(hlsAddress)) null else currentPositionMs.takeIf { it > 0 }
            mainHandler.post { if (!isReleased && currentLink === link) loadPlayer(ctx, true, link, currentUri, at, activeSubtitles, preferredSubtitle, !userPaused, false) }
            return true
        }
        if (!liveStream || !isDash(link) || qualityLocked || videoChosen || now - lastQualityStep < 60_000) return false
        val ladder = DashProxy.ladder(playingAddress)
        if (ladder.size < 2) return false
        val current = DashProxy.liveQualities(playingAddress)?.second ?: DashProxy.maxBandwidth(playingAddress).takeIf { it > 0 } ?: ladder.last()
        val next = DashQuality.below(ladder, current) ?: return false
        dashCap[link.url] = next
        lastQualityStep = now
        synchronized(stallLog) { stallLog.clear() }
        Log.i(TAG, "buffering: the channel is opened again with video up to ${next / 1000} kbit/s (it played up to ${current / 1000})")
        com.lagradost.desktop.ui.Toasts.show("Slow connection: switching to a lower quality", false)
        mainHandler.post { if (!isReleased && currentLink === link) loadPlayer(ctx, true, link, currentUri, null, activeSubtitles, preferredSubtitle, !userPaused, false) }
        return true
    }

    // property checks and off-EDT style/upscaler writes run here so synchronous mpv calls never block the UI thread or wait behind subtitle downloads
    private val controlExecutor = idlePool(1, "MpvPlayer-Control")

    internal fun runOffUi(task: () -> Unit) {
        controlExecutor.execute {
            if (!isReleased) runCatching(task).onFailure { Log.w(TAG, "off-UI task failed: ${it.message}") }
        }
    }

    /** Not paused by the user, the file is open and mpv is paused anyway: play */
    private fun ensurePlaying() {
        if (userPaused || isEnded || !fileLoaded || isReleased || !hasActiveCore) return
        if (getMpvPropertyString("pause") == "yes") {
            Log.i(TAG, "paused by mpv itself after a source change: playing")
            setMpvProperty("pause", "no")
        }
    }

    override fun getSubtitleOffset(): Long = currentSubtitleOffsetMs

    override fun setSubtitleOffset(offset: Long) {
        currentSubtitleOffsetMs = offset
        setMpvPropertyAsync("sub-delay", (offset / 1000.0).toString())
    }

    @AnyThread
    override fun initCallbacks(
        @MainThread eventHandler: (PlayerEvent) -> Unit,
        requestedListeningPercentages: List<Int>?
    ) {
        this.eventHandler = eventHandler
        this.requestedListeningPercentages = requestedListeningPercentages
        this.reportedPercentages.clear()
        if (hasActiveCore) {
            postEvent(PlayerAttachedEvent(exoPlayer))
        }
    }

    override fun releaseCallbacks() {
        this.eventHandler = null
    }

    override fun updateSubtitleStyle(style: SaveCaptionStyle) {
        if (isReleased) return
        if (!hasActiveCore) {
            synchronized(pendingPropsLock) {
                if (isReleased) return
                if (!hasActiveCore) {
                    pendingSubtitleStyle = style
                    return
                }
            }
        }
        SubtitleStyler.apply(this, style)
    }

    override fun saveData() {}

    override fun addTimeStamps(timeStamps: List<VideoSkipStamp>) {
        this.timeStamps = timeStamps
    }

    // Between sources release() has stopped the old core. Validation of the next link happens
    // before a new core exists, so its failure must still reach the session and trigger fallback.
    private fun rejectLoad(message: String) {
        val generation = loadGeneration.get()
        mainHandler.post {
            if (generation == loadGeneration.get()) {
                eventHandler?.invoke(ErrorEvent(androidx.media3.common.PlaybackException(
                    message, null, androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                )))
            }
        }
    }

    override fun loadPlayer(
        context: Context,
        sameEpisode: Boolean,
        link: ExtractorLink?,
        data: ExtractorUri?,
        startPosition: Long?,
        subtitles: Set<SubtitleData>,
        subtitle: SubtitleData?,
        autoPlay: Boolean?,
        preview: Boolean
    ) = loadPlayerInternal(context, sameEpisode, link, data, startPosition, subtitles, subtitle, autoPlay, preview, resumedFromGeneration = null)

    private fun loadPlayerInternal(
        context: Context,
        sameEpisode: Boolean,
        link: ExtractorLink?,
        data: ExtractorUri?,
        startPosition: Long?,
        subtitles: Set<SubtitleData>,
        subtitle: SubtitleData?,
        autoPlay: Boolean?,
        preview: Boolean,
        resumedFromGeneration: Int?,
    ) {
        if (resumedFromGeneration != null) {
            val stale = synchronized(pendingPropsLock) {
                isReleased || loadGeneration.get() != resumedFromGeneration
            }
            if (stale) return
        }
        if (link != null) {
            // a source that answers with a web page instead of a video address (JIO TV's playlist service sends a decoy video page when it refuses
            // a request): mpv would take the page for a file name and sit there for 30 s, so the player says what happened at once
            if (link !is com.lagradost.cloudstream3.utils.ExtractorLinkPlayList && link.url.trimStart().let { it.startsWith("<") || it.contains('\n') }) {
                Log.w(TAG, "the source gave a web page instead of a video address (${link.name}): ${link.url.take(80).replace('\n', ' ')}")
                rejectLoad("The source returned a web page instead of a video address")
                return
            }
            if (!VideoProxyRouter.isAllowedLink(link)) {
                Log.w(TAG, "refused disallowed playback URL (${link.name}): ${link.url.take(120).replace('\n', ' ').replace('\r', ' ')}")
                rejectLoad("Blocked disallowed playback URL")
                return
            }
            if (link.audioTracks.any { !com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedPlaybackUrl(it.url) }) {
                Log.w(TAG, "refused disallowed audio track URL (${link.name})")
                rejectLoad("Blocked disallowed audio track URL")
                return
            }
        }
        if (!hasActiveCore && !headless) {
            if (resumedFromGeneration != null) return
            currentContext = context
            currentLink = link
            currentUri = data
            startPositionMs = startPosition
            activeSubtitles = subtitles.toMutableSet()
            preferredSubtitle = subtitle
            val initFuture = java.util.concurrent.CompletableFuture<Unit>()
            val generation = synchronized(pendingPropsLock) {
                isReleased = false
                destroyed = initFuture
                loadGeneration.incrementAndGet()
            }
            initInFlightCount.incrementAndGet()
            initExecutor.execute {
                var published = false
                try {
                    published = initMpvIfNeeded(expectedGeneration = generation, lifecycleFuture = initFuture)
                    if (published && generation == loadGeneration.get() && !isReleased) {
                        mainHandler.post {
                            loadPlayerInternal(context, sameEpisode, link, data, startPosition, subtitles, subtitle, autoPlay, preview, resumedFromGeneration = generation)
                        }
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "Async mpv initialization failed: ${t.message}", t)
                    if (generation == loadGeneration.get() && !isReleased) {
                        postEvent(ErrorEvent(androidx.media3.common.PlaybackException("Failed to initialize player: ${t.message}", t, androidx.media3.common.PlaybackException.ERROR_CODE_UNSPECIFIED)))
                    }
                } finally {
                    if (!published) {
                        initFuture.complete(Unit)
                    }
                    initInFlightCount.decrementAndGet()
                }
            }
            return
        }
        if (resumedFromGeneration != null) {
            val stale = synchronized(pendingPropsLock) {
                isReleased || loadGeneration.get() != resumedFromGeneration || !hasActiveCore
            }
            if (stale) return
        }
        initMpvIfNeeded()
        currentContext = context
        // a DASH manifest is looked at first, off this thread: an on-demand one (one file per quality) is played as its files, which
        // can be seeked; ffmpeg's DASH reader cannot seek in them (OnDemandDash)
        val generation = loadGeneration.incrementAndGet()
        // count this load right away so a stale END_FILE from the previous file cannot fail the new source while a DASH probe or license fetch runs
        if (link != null || data != null) loadsRequested.incrementAndGet()
        val currentKey = link?.let(::linkKey)
        val mainProbeEligible = link != null && currentKey != null &&
            link !is com.lagradost.cloudstream3.utils.ExtractorLinkPlayList &&
            !VideoProxyRouter.isHls(link) &&
            !VideoProxyRouter.isDash(link) &&
            !VideoProxyRouter.isKnownDirectMediaUrl(link.url) &&
            link.type != com.lagradost.cloudstream3.utils.ExtractorLinkType.TORRENT &&
            link.type != com.lagradost.cloudstream3.utils.ExtractorLinkType.MAGNET &&
            com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedHttpUrl(com.lagradost.desktop.net.UrlFix.encode(link.url))
        val cachedMainProbe = if (mainProbeEligible) probedManifests[currentKey] else null
        val needMainProbe = mainProbeEligible && cachedMainProbe == null
        val unprobedAudio = link?.audioTracks.orEmpty().filter { track ->
            val enc = com.lagradost.desktop.net.UrlFix.encode(track.url)
            !VideoProxyRouter.isDashUrl(enc) &&
                !VideoProxyRouter.isHlsUrl(enc) &&
                !VideoProxyRouter.isKnownDirectMediaUrl(enc) &&
                com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedHttpUrl(enc) &&
                !probedManifests.containsKey(track.url)
        }
        if (needMainProbe || unprobedAudio.isNotEmpty()) {
            val l = link!!
            val headers = VideoProxyRouter.normalizeHeaders(l, defaultUserAgent)
            val interceptor = videoInterceptor(l)
            fun runProbes(): com.lagradost.cloudstream3.utils.ExtractorLinkType? {
                val mainProbed = if (needMainProbe && currentKey != null) {
                    VideoProxyRouter.probeManifestType(l, headers, interceptor).also {
                        probedManifests[currentKey] = it?.name ?: "NONE"
                    }
                } else null
                for (track in unprobedAudio) {
                    val audioHeaders = VideoProxyRouter.normalizeAudioHeaders(l, track, defaultUserAgent)
                    val audioProbed = VideoProxyRouter.probeManifestType(track.url, audioHeaders, interceptor)
                    probedManifests[track.url] = audioProbed?.name ?: "NONE"
                }
                return mainProbed
            }
            if (headless) {
                val probed = runProbes()
                if (probed != null && currentKey != null) detectedManifestType = currentKey to probed
            } else {
                backgroundPool.execute {
                    val probed = runProbes()
                    mainHandler.post {
                        if (generation == loadGeneration.get() && !isReleased) {
                            if (probed != null && currentKey != null) detectedManifestType = currentKey to probed
                            loadPlayer(context, sameEpisode, link, data, startPosition, subtitles, subtitle, autoPlay, preview)
                        }
                    }
                }
                return
            }
        } else if (mainProbeEligible && cachedMainProbe != null && cachedMainProbe != "NONE" && currentKey != null && detectedManifestType?.first != currentKey) {
            val probed = runCatching { com.lagradost.cloudstream3.utils.ExtractorLinkType.valueOf(cachedMainProbe) }.getOrNull()
            if (probed != null) detectedManifestType = currentKey to probed
        }
        if (link != null && isDash(link) && link !is com.lagradost.cloudstream3.utils.DrmExtractorLink &&
            com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedHttpUrl(com.lagradost.desktop.net.UrlFix.encode(link.url)) &&
            !onDemand.containsKey(link.url)
        ) {
            val headers = VideoProxyRouter.normalizeHeaders(link, defaultUserAgent)
            val interceptor = videoInterceptor(link)
            backgroundPool.execute {
                val files = runCatching { OnDemandDash.resolve(com.lagradost.desktop.net.UrlFix.encode(link.url), headers, interceptor) }
                    .onFailure { Log.w(TAG, "DASH manifest not read ahead: ${it.message}") }.getOrNull()
                onDemand[link.url] = files ?: NO_FILES
                mainHandler.post {
                    if (generation == loadGeneration.get() && !isReleased) {
                        loadPlayer(context, sameEpisode, link, data, startPosition, subtitles, subtitle, autoPlay, preview)
                    } else if (files != null) {
                        onDemand.remove(link.url, files)
                        files.cancelAll()
                    }
                }
            }
            return
        }
        val onDemandFiles = link?.let { onDemand[it.url] }?.takeIf { it !== NO_FILES }
        if (link == null) {
            clearInterceptor()
        } else if (currentKey != lastLinkUrl) {
            if (interceptorFor?.first != currentKey) clearInterceptor()
            lastLinkUrl = currentKey
            if (detectedManifestType?.first != currentKey) detectedManifestType = null
            // HLS goes through the local playlist server: it loads the many playlists of a master at the same time (ffmpeg asks
            // for them one after the other, ~10 s for a service that lists dozens of subtitle playlists) and repairs wrappers;
            // DASH goes through DashProxy, which keeps live channels from repeating a segment (the "2 second loop")
            val isPlaylist = link is com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
            val proxyAllowed = isPlaylist || com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedHttpUrl(com.lagradost.desktop.net.UrlFix.encode(link.url))
            useProxy = (isPlaylist || isHls(link) || isDash(link)) && proxyAllowed
            proxyTried = false
            useRangeProxy = false
            // the extension decodes or answers some requests itself (getVideoInterceptor, which ExoPlayer applies on Android): files go through the range server with it
            if (!isPlaylist && videoInterceptor(link) != null && !isHls(link) && !isDash(link) && proxyAllowed) useRangeProxy = true
            rangeTried = false
            // testing: -Dcloudstream.forcerange=1 plays every plain file through the range server
            if (!isPlaylist && System.getProperty("cloudstream.forcerange") != null && isPlainFile(link) && proxyAllowed) useRangeProxy = true
        }
        lastHttpStatus = 0
        manifestRead = false
        currentLink = link
        currentUri = data
        startPositionMs = startPosition
        // the last video's length and place no longer count (mpv does not report "unknown" for the new one): the subtitle check of episode 2 used episode 1's length
        currentDurationMs = 0L
        currentPositionMs = startPosition ?: 0L
        activeSubtitles = subtitles.toMutableSet()
        preferredSubtitle = subtitle

        // DRM: ClearKey keys go to ffmpeg's CENC decryption; other schemes need a CDM a desktop player
        // does not have, so they fail like an unsupported scheme and the UI moves to the next link
        val drm = link as? com.lagradost.cloudstream3.utils.DrmExtractorLink
        if (link == null && data != null) {
            Log.i(TAG, "load local ${data.name}: uri=${data.uri}")
        } else {
            Log.i(TAG, "load ${link?.type} ${link?.name}: drm=${drm?.uuid} key=${drm?.key != null} license=${drm?.licenseUrl != null} url=${link?.url?.take(1500)} referer=${link?.referer} headers=${link?.headers}")
        }
        if (drm != null && drm.uuid != com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID) {
            postEvent(ErrorEvent(androidx.media3.common.PlaybackException("Unsupported DRM scheme ${drm.uuid}", null, androidx.media3.common.PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED)))
            return
        }
        // a ClearKey link with a license address instead of a key (the Tata Play channels): the phone's player asks the server for the key itself, so does the app
        // (off this thread, then the load starts again with the key in hand, see ClearKeyLicense)
        var licensed: List<Pair<String, String>>? = null
        val licenseUrl = drm?.licenseUrl
        currentClearKeyCacheKey = null
        if (drm != null && shouldFetchClearKeyLicense(drm) && !licenseUrl.isNullOrBlank()) {
            val manifestHeaders = VideoProxyRouter.normalizeHeaders(link, defaultUserAgent)
            val cacheKey = clearKeyCacheKey(drm, manifestHeaders, isDash(link))!!
            currentClearKeyCacheKey = cacheKey
            licensed = ClearKeyLicense.cached(cacheKey)
            if (licensed == null) {
                val licenseHeaders = buildMap {
                    putAll(manifestHeaders)
                    for ((k, v) in drm.keyRequestParameters) {
                        keys.removeIf { it.equals(k, ignoreCase = true) }
                        put(k, v)
                    }
                }
                val interceptor = videoInterceptor(link)
                backgroundPool.execute {
                    val keys = runCatching {
                        ClearKeyLicense.fetch(
                            licenseUrl = licenseUrl,
                            manifestUrl = cacheKey.manifestUrl,
                            manifestHeaders = manifestHeaders,
                            licenseHeaders = licenseHeaders,
                            interceptor = interceptor,
                            explicitKid = drm.kid,
                        )
                    }.onFailure { Log.w(TAG, "license server not asked: ${it.message}") }.getOrDefault(emptyList())
                    Log.i(TAG, "license server ${licenseUrl.substringBefore('?').takeLast(40)}: ${keys.size} key(s)")
                    ClearKeyLicense.remember(cacheKey, keys)
                    mainHandler.post {
                        if (generation == loadGeneration.get() && !isReleased) {
                            if (keys.isEmpty()) postEvent(ErrorEvent(androidx.media3.common.PlaybackException("The license server gave no key (a channel can be blocked on this network)", null, androidx.media3.common.PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED)))
                            else loadPlayer(context, sameEpisode, link, data, startPosition, subtitles, subtitle, autoPlay, preview)
                        }
                    }
                }
                return
            }
        }
        // a set of keys by KID, as JSON (JIO TV: {"kid":..,"k":..} for each track, base64url): each one goes to the player by its KID
        val resolvedClearKey = resolveClearKey(drm, licensed)
        val keySet = resolvedClearKey.keySet
        val keyHex = resolvedClearKey.keyHex
        val byKid = resolvedClearKey.byKid
        if (keySet.isNotEmpty()) Log.i(TAG, "ClearKey: ${keySet.size} keys by KID (${keySet.joinToString { it.first.take(6) }}), link KID ${drm?.kid?.take(8)}")
        if (drm != null && keyHex == null) {
            // the shape only, never the key: what an extension sent that could not be read
            drm.key?.let { k -> Log.w(TAG, "ClearKey key not understood: ${k.length} characters, shape " + k.map { c -> if (c.isLetterOrDigit()) 'x' else c }.joinToString("").replace(Regex("x+"), "x").take(40)) }
            postEvent(ErrorEvent(androidx.media3.common.PlaybackException("ClearKey link without a key", null, androidx.media3.common.PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED)))
            return
        }
        val proxyDecrypt = !com.lagradost.desktop.DesktopPlatform.isWindows &&
            drm != null &&
            keyHex != null &&
            isDash(link) &&
            useProxy &&
            com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedHttpUrl(com.lagradost.desktop.net.UrlFix.encode(link.url))
        val dashClearKeys = if (proxyDecrypt) resolvedClearKey.clearKeysMap() else emptyMap()
        // Direct HTTP/HTTPS files use stream_lavf (stream-lavf-o); HLS/DASH segments and ClearKey use demuxer_lavf (demuxer-lavf-o).
        setMpvPropertyAsync("stream-lavf-o", HTTP_RECONNECT_OPTS)
        setMpvPropertyAsync(
            "demuxer-lavf-o",
            buildDemuxerLavfOptions(
                keyHex = keyHex,
                byKid = byKid,
                isWindows = com.lagradost.desktop.DesktopPlatform.isWindows,
                proxyDecrypt = proxyDecrypt,
            ),
        )

        // http-header-fields is a string list: one entry per header (commas in values stay intact with append)
        // nothing shows until the player logic selects a track: the list and the picture must agree
        setMpvPropertyAsync("sid", "no")
        subtitlesDisabled = preferredSubtitle == null
        mpvCommandAsync("change-list", "http-header-fields", "clr", "")
        setMpvPropertyAsync("referrer", "")
        hlsAddress = ""
        // another stream: the best quality is chosen again (the same one reloaded keeps the viewer's choice)
        if (currentKey != lastQualityUrl) { videoChosen = false; qualityLocked = false; synchronized(stallLog) { stallLog.clear() }; lastQualityUrl = currentKey }
        val url = when {
            link != null -> {
                setMpvPropertyAsync("user-agent", defaultUserAgent)
                for ((key, value) in link.headers) {
                    when {
                        key.equals("User-Agent", ignoreCase = true) -> setMpvPropertyAsync("user-agent", value)
                        key.equals("Referer", ignoreCase = true) -> setMpvPropertyAsync("referrer", value)
                        // ExoPlayer sets these per request itself; a fixed "Range: bytes=0-" (SuperStream) sent beside mpv's own Range made
                        // servers answer every seek from the start, or refuse the request
                        HOP_HEADERS.any { key.equals(it, ignoreCase = true) } -> {}
                        else -> mpvCommandAsync("change-list", "http-header-fields", "append", "$key: $value")
                    }
                }
                if (link.referer.isNotBlank() && link.headers.keys.none { it.equals("Referer", ignoreCase = true) }) {
                    setMpvPropertyAsync("referrer", link.referer)
                }
                val address = com.lagradost.desktop.net.UrlFix.encode(link.url)
                // mpv fetches the files itself, with the headers set above
                if (onDemandFiles != null) {
                    if (onDemandFiles.video.contains("/gen/")) hlsAddress = onDemandFiles.video
                    onDemandFiles.video
                } else if (link is com.lagradost.cloudstream3.utils.ExtractorLinkPlayList) {
                    val sent = VideoProxyRouter.normalizeHeaders(link, defaultUserAgent)
                    val wrapped = VideoProxyRouter.wrap(link, headers = sent, interceptor = videoInterceptor(link))
                    hlsAddress = wrapped
                    wrapped
                } else if (useRangeProxy && com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedHttpUrl(address)) {
                    val sent = VideoProxyRouter.normalizeHeaders(link, defaultUserAgent)
                    VideoProxyRouter.wrap(link, headers = sent, interceptor = videoInterceptor(link))
                } else if (useProxy && com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedHttpUrl(address)) {
                    // the playlists (DASH: the manifest and the segments) are fetched with what mpv would have sent
                    val sent = VideoProxyRouter.normalizeHeaders(link, defaultUserAgent)
                    val forced = detectedManifestType?.takeIf { it.first == currentKey }?.second
                    val wrapped = VideoProxyRouter.wrap(
                        link = link,
                        headers = sent,
                        interceptor = videoInterceptor(link),
                        dashMaxBandwidth = dashCap[link.url] ?: System.getProperty("cloudstream.dashcap")?.toLongOrNull() ?: 0L,
                        dashExactBandwidth = dashExact[link.url] ?: 0L,
                        startBehindSeconds = liveStartBehindS.also { liveStartBehindS = 0.0 },
                        audioLanguage = hlsAudioLanguage,
                        forcedType = forced,
                        clearKeys = dashClearKeys,
                    )
                    if (!isDash(link)) hlsAddress = wrapped
                    wrapped
                } else if (com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedPlaybackUrl(link.url)) {
                    address
                } else {
                    postEvent(ErrorEvent(androidx.media3.common.PlaybackException("Blocked disallowed playback URL", null, androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED)))
                    return
                }
            }
            data != null -> data.uri.toString()
            else -> null
        }
        val oldAddr = playingAddress
        if (oldAddr != null && oldAddr != url) {
            VideoProxyRouter.cancel(oldAddr)
            onDemand.entries.removeIf { (k, v) ->
                (k != link?.url && v !== NO_FILES && v.video == oldAddr).also { matched ->
                    if (matched) v.cancelAll()
                }
            }
        }
        val newAudioFiles = buildList {
            if (onDemandFiles != null) {
                if (onDemandFiles.audioTracks.isNotEmpty()) {
                    for (track in onDemandFiles.audioTracks) add(track.url)
                } else {
                    onDemandFiles.audio?.let { add(it) }
                }
            } else {
                link?.let { l ->
                    if (l.audioTracks.isNotEmpty()) {
                        val interceptor = videoInterceptor(l)
                        for (track in l.audioTracks) {
                            if (!com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedPlaybackUrl(track.url)) continue
                            val cachedAudioType = probedManifests[track.url]?.takeIf { it != "NONE" }?.let {
                                runCatching { com.lagradost.cloudstream3.utils.ExtractorLinkType.valueOf(it) }.getOrNull()
                            }
                            add(VideoProxyRouter.wrapAudioTrack(l, track, interceptor = interceptor, defaultUserAgent = defaultUserAgent, forcedType = cachedAudioType, allowProbe = headless))
                        }
                    }
                }
            }
        }
        val oldAudio = playingAudioAddresses
        val newAudioSet = newAudioFiles.toSet()
        for (addr in oldAudio) {
            if (addr !in newAudioSet) VideoProxyRouter.cancel(addr)
        }
        val oldSubs = currentOnDemandSubtitles
        val newSubs = onDemandFiles?.subtitles.orEmpty()
        val newSubUrls = newSubs.map { it.url }.toSet()
        for (sub in oldSubs) {
            if (sub.url !in newSubUrls) VideoProxyRouter.cancel(sub.url)
        }
        playingAddress = url
        playingAudioAddresses = newAudioFiles
        currentOnDemandAudioMeta = onDemandFiles?.audioTracks?.associateBy { it.url }.orEmpty()
        currentOnDemandSubtitles = newSubs
        currentOnDemandSessionAddress = onDemandFiles?.video?.takeIf { it.contains("/m/") || it.contains("/gen/") }
        // what a second headless mpv needs to open the same video for the previews above the seek bar (SeekThumbs)
        // not for a torrent: 72 places across the file made the engine fetch pieces all over it (for a 123 MB film more than the film), taking the speed
        // the playing part needs, and the previews' reads kept asking for a torrent the app had dropped
        thumbSource = if (url == null || (drm != null) || com.lagradost.desktop.torrent.TorrentEngine.isOwnAddress(url)) null else {
            val h = link?.headers.orEmpty()
            SeekThumbs.Source(
                url, h.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value ?: defaultUserAgent,
                h.entries.firstOrNull { it.key.equals("Referer", true) }?.value ?: link?.referer?.takeIf { it.isNotBlank() },
                h.filter { (k, _) -> !k.equals("User-Agent", true) && !k.equals("Referer", true) && HOP_HEADERS.none { k.equals(it, true) } },
            )
        }
        fileOpenedAt = 0L
        liveStream = false
        dvr = null
        dvrPending = true

        if (url != null) {
            // the start position is an option of the file that opens next: a seek sent right after loadfile is lost
            // while the (slow) HLS playlist is still opening, which made every resume start at 0:00
            pendingSeekMs = 0L
            // (without waiting, like the calls above: a number of seconds is always a valid start, the fallback seek of a refused one is not needed)
            if (startPosition != null && startPosition > 0) setMpvPropertyAsync("start", String.format(java.util.Locale.ROOT, "%.3f", startPosition / 1000.0))
            else setMpvPropertyAsync("start", "none")
            loadStartedAt = System.currentTimeMillis()
            firstFrameMs = 0L
            // from now on this is "opening", not the state of the file that played before
            fileLoaded = false
            firstFrameLogged = false
            isEnded = false
            userPaused = autoPlay != true
            // the audio track of a DASH stream is chosen here, see setPreferredAudioTrack
            val audioId = dashAudio?.takeIf { link != null && it.first == link.url && onDemandFiles == null }?.second
            // the sound of an on-demand manifest is a file of its own, opened beside the video (%n% quotes the address for mpv's option list)
            // the app's own HLS playlists (OnDemandDash) are read as HLS only: when one does not open (a segment server refusing TLS), mpv tried
            // the other readers on the stream it could not rewind and crashed (IStreamFlare "Mandaadi")
            // (only the reader is chosen: demuxer-lavf-format=hls also applied to the subtitle files added later and every SRT failed to open, MovieBox)
            val forceHls = onDemandFiles?.video?.contains("/gen/") == true
            val sidAtOpen = openWithSid?.also { openWithSid = null }
            val options = buildList {
                audioId?.let { add("aid=$it") }
                sidAtOpen?.let { add("sid=$it") }
                for (audio in newAudioFiles) {
                    add("audio-files-append=%${audio.toByteArray().size}%$audio")
                }
                if (forceHls) add("demuxer=lavf")
            }
            if (options.isNotEmpty()) mpvCommandAsync("loadfile", url, "replace", "-1", options.joinToString(",")) else mpvCommandAsync("loadfile", url, "replace")
            setMpvPropertyAsync("pause", if (autoPlay == true) "no" else "yes")
            isPaused = autoPlay != true
            isPlaying = autoPlay == true

            // subtitles are added and selected once the file is open (FILE_LOADED), see syncSubtitles
        }
    }

    @Volatile private var interceptorFor: Pair<String, okhttp3.Interceptor?>? = null

    /** True while this player holds an active sandboxed [com.lagradost.desktop.isolate.RemoteInterceptor] session. */
    internal fun hasActiveRemoteInterceptor(): Boolean =
        !isReleased && interceptorFor?.second is com.lagradost.desktop.isolate.RemoteInterceptor

    private fun clearInterceptor() {
        val previous = interceptorFor
        interceptorFor = null
        if (previous?.second is com.lagradost.desktop.isolate.RemoteInterceptor) {
            com.lagradost.desktop.isolate.IsolatedHost.touchActivity()
        }
    }

    /** The video interceptor of the extension that made [link] (MainAPI.getVideoInterceptor), asked once per link like CS3IPlayer does */
    private fun videoInterceptor(link: ExtractorLink): okhttp3.Interceptor? {
        val key = linkKey(link)
        interceptorFor?.let { (url, interceptor) -> if (url == key) return interceptor }
        val interceptor = VideoProxyRouter.resolveInterceptor(link)
        if (interceptor != null) Log.i(TAG, "${link.source} has a video interceptor: its requests go through it")
        val hadRemote = interceptorFor?.second is com.lagradost.desktop.isolate.RemoteInterceptor
        interceptorFor = key to interceptor
        if (hadRemote && interceptor !is com.lagradost.desktop.isolate.RemoteInterceptor) {
            com.lagradost.desktop.isolate.IsolatedHost.touchActivity()
        }
        return interceptor
    }

    /** A native core whose video output did not start (no Direct3D 11, a driver problem): the standard player is used from now on, and this video restarts in it */
    private fun checkNativeOutput() {
        if (!native || !hasActiveCore || isReleased) return
        val hasVideo = getMpvPropertyString("vid")?.let { it != "no" && it != "false" } == true
        if (hasVideo && getMpvPropertyString("current-vo").isNullOrBlank()) {
            Log.w(TAG, "native video output did not start: switching to the standard player")
            mainHandler.post {
                if (!native || isReleased) return@post
                com.lagradost.desktop.ui.screens.player.NativeVideo.broken = true
                com.lagradost.desktop.ui.Toasts.show("The native video player could not start, using the standard one", true)
                com.lagradost.desktop.ui.screens.player.PlayerSession.active?.restartPlayback()
            }
        }
    }

    private fun linkKey(link: ExtractorLink): String =
        if (link is com.lagradost.cloudstream3.utils.ExtractorLinkPlayList) {
            "playlist:" + link.playlist.joinToString("|") { it.url }
        } else {
            link.url
        }

    private fun isHls(link: ExtractorLink): Boolean =
        link.type == com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8 ||
            link.url.contains(".m3u8", ignoreCase = true) ||
            playingAddress?.let { RangeProxy.detectedType(it) == com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8 } == true ||
            detectedManifestType?.takeIf { it.first == linkKey(link) }?.second == com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8

    private fun isDash(link: ExtractorLink): Boolean =
        link.type == com.lagradost.cloudstream3.utils.ExtractorLinkType.DASH ||
            link.url.substringBefore('?').endsWith(".mpd", ignoreCase = true) ||
            playingAddress?.let { RangeProxy.detectedType(it) == com.lagradost.cloudstream3.utils.ExtractorLinkType.DASH } == true ||
            detectedManifestType?.takeIf { it.first == linkKey(link) }?.second == com.lagradost.cloudstream3.utils.ExtractorLinkType.DASH

    /** A single http(s) file (not a playlist, DASH manifest, torrent or local server address) */
    private fun isPlainFile(link: ExtractorLink): Boolean =
        link.type == com.lagradost.cloudstream3.utils.ExtractorLinkType.VIDEO && link.url.startsWith("http", ignoreCase = true) &&
            !link.url.contains("127.0.0.1") && link.url.substringBefore('?').substringAfterLast('.', "").lowercase() !in setOf("mpd", "m3u8")

    override fun reloadPlayer(context: Context) {
        loadPlayer(
            context = context,
            sameEpisode = true,
            link = currentLink,
            data = currentUri,
            // before the file opened there is no position yet: carry on from where this load was meant to start
            // (a live channel carries on live: a position on its old clock is somewhere in the past of the new one)
            startPosition = if (liveStream) null else if (fileLoaded && currentPositionMs > 0) currentPositionMs else startPositionMs,
            subtitles = activeSubtitles,
            subtitle = preferredSubtitle,
            autoPlay = !userPaused,
            preview = false
        )
    }

    override fun getPreview(fraction: Float): Bitmap? = null
    override fun hasPreview(): Boolean = false

    // ------------------------------------------------------------------------------------------
    // Subtitles. mpv's track list is the truth: what is listed, what is selected and what is drawn
    // always agree. Embedded tracks are published as SubtitleData (origin EMBEDDED_IN_VIDEO, url = the
    // mpv track id); external ones are added to the playing file with sub-add and remembered by id.

    private fun subtitleTask(block: () -> Unit) {
        subExecutor.execute { try { block() } catch (t: Throwable) { Log.w(TAG, "subtitles: ${t.message}", t) } }
    }

    class MpvTrack(
        val type: String,
        val id: Int,
        val title: String?,
        val lang: String?,
        val codec: String?,
        val selected: Boolean,
        val external: Boolean,
        val externalFile: String?,
    )

    fun tracks(): List<MpvTrack> = readMpvTracks(::getMpvPropertyString)

    internal fun findAddedSubtitleTrackId(file: String): Int? = Companion.findAddedSubtitleTrackId(file, ::getMpvPropertyString)

    /**
     * Subtitle renditions of the HLS master that are one whole file (the playlist server left them out, see HlsProxy.streamSubtitles):
     * added to mpv as subtitle files and listed with the stream's own subtitles
     */
    private fun addStreamSubtitles() {
        val address = hlsAddress.takeIf { it.isNotEmpty() }
        val onDemandSubs = currentOnDemandSubtitles
        if (address == null && onDemandSubs.isEmpty()) return
        val generation = fileGeneration
        // the files are fetched 8 at a time: one after the other a Netflix-mirror title with 62 languages took many seconds, and the subtitle chosen
        // automatically (syncSubtitles) came on only then. The language of the automatic choice is fetched and added first, and offered at once.
        val wantedLang = HlsProxy.langKey(runCatching { com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.getAutoSelectLanguageTagIETF() }.getOrNull())
        val isWanted = { s: HlsProxy.StreamSubtitle -> wantedLang != null && HlsProxy.langKey(s.language) == wantedLang }
        val hlsSubs = address?.let { HlsProxy.streamSubtitles(it) }.orEmpty()
        val seenUrls = hlsSubs.map { it.url }.toHashSet()
        val extraOnDemandSubs = onDemandSubs.mapNotNull { sub ->
            if (seenUrls.add(sub.url)) HlsProxy.StreamSubtitle(sub.url, sub.name, sub.language) else null
        }
        val all = hlsSubs + extraOnDemandSubs
        if (all.isEmpty()) return
        val sessionAddress = address ?: currentOnDemandSessionAddress
        val linkHeaders = currentLink?.let { VideoProxyRouter.normalizeHeaders(it, defaultUserAgent) }.orEmpty()
        val subs = all.filter(isWanted) + all.filterNot(isWanted)
        val firstOthers = subs.indexOfFirst { !isWanted(it) }
        val started = System.currentTimeMillis()
        val fetchMs = java.util.concurrent.atomic.AtomicLong(0)
        val files = subs.map { sub ->
            streamSubtitlesPool.submit<String?> {
                if (!hasActiveCore || generation != fileGeneration) return@submit null
                val t0 = System.currentTimeMillis()
                try {
                    if (sub.url.contains("/gen/")) sub.url else shiftedStreamSubtitle(sub.url, sessionAddress, linkHeaders)
                } finally {
                    fetchMs.addAndGet(System.currentTimeMillis() - t0)
                }
            }
        }
        val existingFiles = if (subs.isEmpty()) mutableSetOf() else existingSubtitleFiles(::getMpvPropertyString)
        for ((i, sub) in subs.withIndex()) {
            if (!hasActiveCore || generation != fileGeneration) {
                files.forEach { it.cancel(true) }
                return
            }
            // the wanted language is in: the automatic choice can take it now, the others follow
            if (i == firstOthers && i > 0) {
                Log.i(TAG, "stream subtitles in the chosen language added after ${System.currentTimeMillis() - started} ms")
                syncSubtitles()
            }
            val file = runCatching { files[i].get(30, java.util.concurrent.TimeUnit.SECONDS) }.getOrNull() ?: continue
            addStreamSubtitleIfAbsent(
                file = file,
                existingFiles = existingFiles,
                streamSubtitleTracks = streamSubtitleTracks,
                getProperty = ::getMpvPropertyString,
                subAdd = { mpvCommandResult("sub-add", it, "auto", sub.name, sub.language ?: "") },
                onFailure = { rc -> Log.w(TAG, "stream subtitle ${sub.name} not added ($rc)") },
            )
        }
        if (subs.isNotEmpty()) Log.i(TAG, "${subs.size} stream subtitles added in ${System.currentTimeMillis() - started} ms (fetches took ${fetchMs.get()} ms in all)")
    }

    /**
     * CNCVerse's whole-file subtitles (no X-TIMESTAMP-MAP) are timed ~0.85 s later than their streams: measured against the speech onsets of the
     * audio (Netflix Squid Game: 0.71-0.93 s over 5 lines, Prime Sardar 2: 0.75-1.0 s; the same with the previous libmpv). The file is fetched once
     * through the guarded HTTP client and saved locally (with cues shifted when needed); null = blocked or could not be fetched (never passed raw to mpv).
     */
    internal fun shiftedStreamSubtitle(
        url: String,
        sessionAddress: String? = null,
        headers: Map<String, String> = currentLink?.let { VideoProxyRouter.normalizeHeaders(it, defaultUserAgent) }.orEmpty(),
    ): String? {
        val sessionKey = sessionAddress?.let { HlsProxy.sessionId(it) ?: RangeProxy.sessionId(it) }
            ?: headers.entries.sortedBy { it.key.lowercase() }.joinToString("&") { "${it.key.lowercase()}=${it.value}" }
        val cacheKey = "$sessionKey|$url"
        return shiftedStreamSubs.getOrPut(cacheKey) {
            runCatching {
                val bytes = when {
                    sessionAddress != null && sessionAddress.contains("/m/") ->
                        RangeProxy.fetchSessionResource(sessionAddress, url, SUBTITLE_DOWNLOAD_LIMIT) ?: return@runCatching ""
                    sessionAddress != null ->
                        HlsProxy.fetchSessionResource(sessionAddress, url, SUBTITLE_DOWNLOAD_LIMIT) ?: return@runCatching ""
                    else -> {
                        val httpUrl = com.lagradost.desktop.net.PrivateNetworkHttp.requireAllowedHttpUrl(url)
                        val client = subtitleHttpClient(timeoutSeconds = 15)
                        client.newCall(buildSubtitleRequest(httpUrl, headers)).execute().use { response ->
                            if (!response.isSuccessful) return@runCatching ""
                            val read = response.body.byteStream().use { it.readNBytes(SUBTITLE_DOWNLOAD_LIMIT + 1) }
                            if (read.isEmpty() || read.size > SUBTITLE_DOWNLOAD_LIMIT) return@runCatching ""
                            read
                        }
                    }
                }
                val text = String(bytes, Charsets.UTF_8)
                val trimmed = text.trimStart()
                val cacheDir = java.io.File(com.lagradost.desktop.runtime.AndroidRuntime.dataDir, "cache").also { it.mkdirs() }
                if (trimmed.startsWith("WEBVTT") && !text.contains("X-TIMESTAMP-MAP")) {
                    val time = Regex("(?:(\\d+):)?(\\d{2}):(\\d{2})\\.(\\d{3})")
                    val shifted = text.lineSequence().joinToString("\n") { line ->
                        if (!line.contains("-->")) line else time.replace(line) { m ->
                            val (h, mi, s, ms) = m.destructured
                            val t = ((h.ifEmpty { "0" }.toLong() * 3600 + mi.toLong() * 60 + s.toLong()) * 1000 + ms.toLong() - STREAM_SUB_SHIFT_MS).coerceAtLeast(0)
                            "%02d:%02d:%02d.%03d".format(t / 3_600_000, t / 60_000 % 60, t / 1000 % 60, t % 1000)
                        }
                    }
                    trackTempSubtitleFile(java.io.File.createTempFile("streamsub-", ".vtt", cacheDir).apply { writeText(shifted) }).absolutePath
                } else {
                    val ext = when {
                        trimmed.startsWith("WEBVTT") -> ".vtt"
                        trimmed.startsWith("<?xml", ignoreCase = true) || trimmed.startsWith("<tt", ignoreCase = true) -> ".ttml"
                        else -> ".srt"
                    }
                    trackTempSubtitleFile(java.io.File.createTempFile("streamsub-", ext, cacheDir).apply { writeBytes(bytes) }).absolutePath
                }
            }.onFailure { err ->
                if (err is com.lagradost.desktop.net.PrivateNetworkBlockedException) {
                    Log.w(TAG, "stream subtitle blocked: ${err.message}")
                } else {
                    Log.w(TAG, "stream subtitle not fetched: ${err.message}")
                }
            }.getOrDefault("")
        }.takeIf { it.isNotEmpty() }
    }

    private val shiftedStreamSubs = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val tempSubtitleFiles = java.util.concurrent.ConcurrentHashMap.newKeySet<java.io.File>()

    private fun trackTempSubtitleFile(file: java.io.File): java.io.File {
        tempSubtitleFiles.add(file)
        return file
    }

    /** Called once the file is open: adds the external subtitles, lists the embedded ones, selects the preferred one */
    private fun syncSubtitles() {
        if (!hasActiveCore || !fileLoaded) return
        publishEmbeddedSubtitles()
        // only the wanted one is fetched: a source can list hundreds of subtitles, and fetching them all kept the workers busy for minutes
        // so that the one the viewer picked waited in the queue (the other files are fetched when they are picked)
        applySubtitleSelection()
    }

    private val pendingAdds = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.FutureTask<Int?>>()
    private val trackMapLock = Any()

    /** The mpv track of an external subtitle, added to the playing file when it is not there yet (one add per file) */
    private val externalFailedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** Downloaded copies of online subtitles by link: a link that works once (a signed one) must not be needed again after a reload */
    private val downloadedSubtitles = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun ensureExternal(sub: SubtitleData): Int? {
        val generation = fileGeneration
        externalTracks[sub.getId()]?.let { known ->
            if (known >= 0) {
                // the track must still be in mpv's list (it is not after a reload or when mpv dropped it)
                if (tracks().any { it.type == "sub" && it.external && it.id == known }) return known
                externalTracks.remove(sub.getId())
            } else if (System.currentTimeMillis() - (externalFailedAt[sub.getId()] ?: 0L) < 15_000L) {
                return null
            } else {
                // it failed a while ago (a slow server, a dropped connection): once more, instead of never
                externalTracks.remove(sub.getId())
            }
        }
        // keyed per file generation: joining an older load's in-flight download made the new file inherit its null (stale generation) and fail the subtitle
        val pendingKey = "$generation|${sub.getId()}"
        val task = java.util.concurrent.FutureTask<Int?> { addExternal(sub, generation) }
        val running = pendingAdds.putIfAbsent(pendingKey, task)
        if (running != null) {
            val id = runCatching { running.get(70, java.util.concurrent.TimeUnit.SECONDS) }.getOrNull()
            return if (generation == fileGeneration) id else null
        }
        try {
            task.run()
        } finally {
            pendingAdds.remove(pendingKey, task)
        }
        return if (generation == fileGeneration) runCatching { task.get() }.getOrNull() else null
    }

    internal fun addExternal(sub: SubtitleData, generation: Int = fileGeneration): Int? {
        var url = com.lagradost.desktop.net.UrlFix.encode(sub.getFixedUrl().trim())
        if (url.isBlank()) return null
        val isHttp = url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)
        if (!isHttp) {
            if (sub.origin != SubtitleOrigin.DOWNLOADED_FILE) {
                Log.w(TAG, "sub-add ${sub.name}: blocked non-HTTP subtitle for origin ${sub.origin}")
                synchronized(trackMapLock) {
                    if (generation == fileGeneration) {
                        externalTracks[sub.getId()] = -1
                        externalFailedAt[sub.getId()] = System.currentTimeMillis()
                    }
                }
                return null
            }
            // file: URIs (Java writes file:/C:/...) become plain paths, which is what mpv opens
            if (url.startsWith("file:", ignoreCase = true)) {
                url = runCatching { java.io.File(java.net.URI(url)).path }.getOrNull() ?: run {
                    synchronized(trackMapLock) {
                        if (generation == fileGeneration) {
                            externalTracks[sub.getId()] = -1
                            externalFailedAt[sub.getId()] = System.currentTimeMillis()
                        }
                    }
                    return null
                }
            }
        }
        fun addArgs(file: String) = arrayListOf("sub-add", file, "auto", sub.name.trim().ifBlank { "Subtitle" }).also { a -> sub.languageCode?.takeIf { it.isNotBlank() }?.let { a += it } }
        val link = url
        var webPage = false
        if (isHttp) {
            // the app's client (DNS over HTTPS, the link's headers) fetches it once and mpv opens the file: the subtitle then does not depend on the link
            // answering again when the track is switched away from and back to, or the video is reloaded
            val got = fetchOnce(sub, link)
            got.path?.let { url = it }
            // nothing usable came: mpv is not given the address (it would fetch it itself, with no limit, and a slow host held the player); the subtitle is reported as dead
            webPage = got.webPage || got.path == null
        }
        if (generation != fileGeneration) return null // another file is playing now
        var result = if (webPage) -1 else mpvCommandResult(*addArgs(url).toTypedArray())
        Log.i(TAG, "sub-add ${sub.name} (${url.take(160)}): ${if (webPage) "not a usable subtitle" else mpvErrorString(result)}")
        synchronized(trackMapLock) {
            if (generation != fileGeneration) return null // another file is playing now
            if (result < 0) { externalTracks[sub.getId()] = -1; externalFailedAt[sub.getId()] = System.currentTimeMillis(); return null }
            val taken = externalTracks.values.toSet()
            val track = tracks().lastOrNull { it.type == "sub" && it.external && it.externalFile == url && it.id !in taken } ?: run {
                externalTracks[sub.getId()] = -1
                externalFailedAt[sub.getId()] = System.currentTimeMillis()
                return null
            }
            externalTracks[sub.getId()] = track.id
            return track.id
        }
    }

    /** Fetches a subtitle file with the app's HTTP client into the cache folder; null when it is not a subtitle (a block page, an error) */
    internal class DownloadedSubtitle(val path: String?, val webPage: Boolean, val cues: Int = 0, val lastCueMs: Long = -1L, val profile: IntArray = IntArray(0), val firstCueMs: Long = -1L)

    /** What looking at an online subtitle before it is chosen found: whether it is a subtitle at all, how many cues, where the last one ends */
    class SubtitleCheck(val usable: Boolean, val cues: Int, val lastCueMs: Long, val profile: IntArray = IntArray(0), val firstCueMs: Long = -1L)

    private val subtitleChecks = java.util.concurrent.ConcurrentHashMap<String, SubtitleCheck>()

    /**
     * Fetches an online subtitle ahead of its choice (the cleaned file is kept, choosing it later does not fetch it again). StreamPlay-like
     * extensions list dozens of files per language, many of them dead links, block pages or empty files; the list can then show the working ones
     * first and leave the dead ones out. Null for what is not online. Call from a background thread.
     */
    fun checkSubtitle(sub: SubtitleData): SubtitleCheck? {
        val url = com.lagradost.desktop.net.UrlFix.encode(sub.getFixedUrl().trim())
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) return null
        subtitleChecks[url]?.let { return it }
        // one fetch per address: the check of the list and the automatic choice asked for the same file at the same moment, and it was fetched and read twice
        synchronized(fetchLocks.computeIfAbsent(url) { Any() }) {
            subtitleChecks[url]?.let { return it }
            val cached = downloadedSubtitles[url]?.takeIf { java.io.File(it).isFile }
            if (cached != null) return SubtitleCheck(true, -1, -1L)
            val got = downloadSubtitle(sub, url)
            got.path?.let { downloadedSubtitles[url] = it }
            return SubtitleCheck(got.path != null, got.cues, got.lastCueMs, got.profile, got.firstCueMs).also { subtitleChecks[url] = it }
        }
    }

    private val fetchLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /** The cleaned file of an online subtitle, fetched once however many tasks ask for it at the same time */
    private fun fetchOnce(sub: SubtitleData, url: String): DownloadedSubtitle = synchronized(fetchLocks.computeIfAbsent(url) { Any() }) {
        downloadedSubtitles[url]?.takeIf { java.io.File(it).isFile }?.let { return DownloadedSubtitle(it, false) }
        downloadSubtitle(sub, url).also { got -> got.path?.let { downloadedSubtitles[url] = it } }
    }

    /**
     * The viewer chose another subtitle encoding: the files fetched so far were read with the old one, so they are forgotten and the chosen
     * subtitle is loaded again (a file mpv opens by itself, a local one, is read with mpv's own codepage option)
     */
    fun subtitleEncodingChanged() {
        downloadedSubtitles.clear()
        subtitleChecks.clear()
        externalTracks.clear()
        externalFailedAt.clear()
        val cs = SubtitleEncoding.value()
        runCatching { setMpvProperty("sub-codepage", if (cs.isEmpty()) "auto" else cs) }
        if (fileLoaded) subtitleTask { applySubtitleSelection() }
    }

    internal fun downloadSubtitle(sub: SubtitleData, url: String): DownloadedSubtitle = try {
        val httpUrl = com.lagradost.desktop.net.PrivateNetworkHttp.requireAllowedHttpUrl(url)
        val link = currentLink
        val client = subtitleHttpClient(timeoutSeconds = 15, interceptor = link?.let { videoInterceptor(it) })
        var response = client.newCall(buildSubtitleRequest(httpUrl, sub.headers)).execute()
        try {
            // a subtitle on the video's own site that is refused (Movy: 403) is asked for again the way the video is (its headers, referer)
            fun site(u: String?) = runCatching { java.net.URI(u!!.trim()).host?.lowercase()?.split('.')?.takeLast(2)?.joinToString(".") }.getOrNull()
            if (!response.isSuccessful && link != null && site(url) != null && site(url) == site(link.url)) {
                val sent = buildMap { putAll(link.headers); if (link.referer.isNotBlank() && link.headers.keys.none { it.equals("Referer", true) }) put("Referer", link.referer); putAll(sub.headers) }
                Log.i(TAG, "subtitle refused (${response.code}): again with the video's headers")
                // the refused answer's body was never read or closed: its connection stayed taken (one per refused subtitle, dozens per title)
                runCatching { response.close() }
                val retryUrl = com.lagradost.desktop.net.PrivateNetworkHttp.requireAllowedHttpUrl(url)
                response = client.newCall(buildSubtitleRequest(retryUrl, sent)).execute()
            }
            // no more than a subtitle (or a zip of a season of them) can be: a "subtitle" link to a video or a large file was read whole into memory
            val bytes = response.body.byteStream().use { it.readNBytes(SUBTITLE_DOWNLOAD_LIMIT + 1) }
            if (bytes.size > SUBTITLE_DOWNLOAD_LIMIT) {
                Log.w(TAG, "subtitle download over ${SUBTITLE_DOWNLOAD_LIMIT / (1024 * 1024)} MB: not a subtitle")
                return DownloadedSubtitle(null, false)
            }
            val head = String(bytes, 0, minOf(bytes.size, 400), Charsets.UTF_8).trimStart()
            val html = response.header("Content-Type")?.contains("html", true) == true || head.startsWith("<!") || head.startsWith("<html", true) || head.startsWith("<meta", true)
            if (!response.isSuccessful || bytes.isEmpty() || html) {
                Log.w(TAG, "subtitle download ${response.code} ${bytes.size} bytes, ${if (html) "an HTML page, not a subtitle" else "no subtitle"}: ${head.take(100).replace(Regex("[\\s]+"), " ").trim()}")
                DownloadedSubtitle(null, html)
            } else {
                // unpacked (zip, gzip), made UTF-8, named by what it is and checked for cues: a file that only looked like a subtitle is refused here
                val clean = SubtitleFiles.normalize(bytes, sub.languageCode?.takeIf { it.isNotBlank() } ?: sub.originalName)
                if (clean == null) {
                    Log.w(TAG, "subtitle download ${bytes.size} bytes: not a usable subtitle (no cues): ${head.take(80).replace(Regex("[\\s]+"), " ").trim()}")
                    DownloadedSubtitle(null, true)
                } else {
                    Log.i(TAG, "subtitle ${clean.cues} cues (${clean.extension}) from ${bytes.size} bytes")
                    DownloadedSubtitle(trackTempSubtitleFile(java.io.File.createTempFile("subtitle-", clean.extension, java.io.File(com.lagradost.desktop.runtime.AndroidRuntime.dataDir, "cache").also { it.mkdirs() }).apply { writeBytes(clean.bytes) }).absolutePath, false, clean.cues, clean.lastCueMs, clean.profile, clean.firstCueMs)
                }
            }
        } finally {
            runCatching { response.close() }
        }
    } catch (e: com.lagradost.desktop.net.PrivateNetworkBlockedException) {
        Log.w(TAG, "subtitle download blocked: ${e.message}")
        DownloadedSubtitle(null, false)
    } catch (t: Throwable) {
        Log.w(TAG, "subtitle download failed: ${t.message}")
        DownloadedSubtitle(null, false)
    }

    private fun schedulePublishEmbeddedSubtitles() = publishEmbeddedRunner.trigger()

    private fun publishEmbeddedSubtitles() {
        if (!hasActiveCore) return
        val generation = fileGeneration
        val list = tracks().filter { it.type == "sub" && (!it.external || it.id in streamSubtitleTracks) }.map { t ->
            val language = com.lagradost.cloudstream3.utils.SubtitleHelper.fromTagToLanguageName(t.lang) ?: t.lang?.takeIf { it.isNotBlank() }
            val name = language ?: t.title?.takeIf { it.isNotBlank() } ?: "Subtitle ${t.id}"
            val suffix = t.title?.takeIf { it.isNotBlank() && !it.equals(name, true) } ?: ""
            SubtitleData(name, suffix, t.id.toString(), SubtitleOrigin.EMBEDDED_IN_VIDEO, "application/x-subrip", emptyMap(), t.lang)
        }
        val shouldPost = synchronized(embeddedLock) {
            if (!hasActiveCore || generation != fileGeneration || list == lastEmbedded) false
            else {
                lastEmbedded = list
                list.isNotEmpty()
            }
        }
        if (shouldPost) postEvent(EmbeddedSubtitlesFetchedEvent(list))
    }

    private val selectLock = Any()

    /** Makes mpv show the preferred subtitle (or none after the user chose "none") */
    private fun applySubtitleSelection() {
        if (!hasActiveCore || !fileLoaded) return
        val sub = preferredSubtitle
        if (sub == null) {
            if (subtitlesDisabled) setMpvProperty("sid", "no")
            return
        }
        val generation = fileGeneration
        val embedded = sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO
        // already on screen: nothing to do. Every batch of sources or subtitles that arrived (a source collects them for minutes) used to
        // select it again and report "loading" / "on", which popped the subtitle pill up over and over
        val known = if (embedded) sub.url.toIntOrNull() else externalTracks[sub.getId()]?.takeIf { it >= 0 }
        if (known != null && getMpvPropertyString("sid") == known.toString()) {
            // the file was opened again with this track (see watchTrackSwitch): the pill that said "loading" is told it is on
            if (embedded && reopenedWith == sub) { reopenedWith = null; postEvent(SubtitleLoadEvent(SubtitleLoadState.Loaded, sub)) }
            return
        }
        if (!embedded) postEvent(SubtitleLoadEvent(SubtitleLoadState.Loading, sub))
        val id = if (embedded) sub.url.toIntOrNull() else ensureExternal(sub)
        // another file plays or another subtitle was chosen while this one was fetched: that choice has its own task
        if (!hasActiveCore || generation != fileGeneration || preferredSubtitle != sub) return
        // one choice queues several of these tasks (the list, the choice, the file's tracks) and they run side by side: the first that got the track
        // selects it, the others have nothing left to do (each started its own watcher, and three watchers seeked the picture three times)
        if (id != null && synchronized(selectLock) { (getMpvPropertyString("sid") == id.toString()).also { if (!it) setMpvProperty("sid", id.toString()) } }) {
            // its "loading" may have gone out after the first task's "on"
            if (!embedded) postEvent(SubtitleLoadEvent(SubtitleLoadState.Loaded, sub))
            return
        }
        Log.i(TAG, "subtitle selection: ${sub.name} -> track $id")
        if (id != null) {
            // a track of the open file chosen while the picture runs: mpv re-reads the stream from here (see watchTrackSwitch)
            val before = currentPositionMs
            val running = firstFrameLogged && before > 1500 && !liveStream && !userPaused
            val watch = embedded && running
            // (the track was selected above, under the lock)
            if (watch) postEvent(SubtitleLoadEvent(SubtitleLoadState.Loading, sub))
            if (watch) watchTrackSwitch(sub, id, before)
            else {
                if (!embedded) postEvent(SubtitleLoadEvent(SubtitleLoadState.Loaded, sub))
                if (running) watchTrackSwitch(sub, id, before, reopen = false)
            }
        } else {
            Log.w(TAG, "could not load the subtitles \"${sub.name.trim()}\"")
            postEvent(SubtitleLoadEvent(SubtitleLoadState.Failed, sub))
        }
    }

    /** The track (mpv id) to select when the next file opens: part of the open, no switch in a running file (see watchTrackSwitch) */
    @Volatile
    private var openWithSid: Int? = null

    @Volatile
    private var reopenedWith: SubtitleData? = null

    /**
     * Switching to another embedded subtitle track makes mpv re-read the file from the playback position (a "refresh seek": the packets of
     * the new track were thrown away while it was not selected). On a host that is slow to answer a new range request, or that refuses
     * some of them (the "Instant Download" workers of HubCloud / 4KHDHub answer HTTP 403 to part of them), the picture stood still and
     * "loading" never ended. The pill says what is going on, and when the picture has not moved on after [SWITCH_PATIENCE_MS] the file
     * is opened again at this position with the track chosen at the open (the way a DASH audio track is changed), which needs no switch.
     */
    /** How often each kind of mpv warning came (see MPV_EVENT_LOG_MESSAGE) */
    private val repeatedLog = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val digits = Regex("""\d+""")

    /** The switch [watchTrackSwitch] is watching (file generation and subtitle): one watcher per switch */
    private var switchWatch: Pair<Int, SubtitleData>? = null

    private fun watchTrackSwitch(sub: SubtitleData, trackId: Int, positionBefore: Long, reopen: Boolean = true) {
        val generation = fileGeneration
        val key = generation to sub
        synchronized(this) { if (switchWatch == key) return; switchWatch = key }
        val began = System.currentTimeMillis()
        backgroundPool.execute {
            try {
                var nudges = 0
                while (true) {
                    Thread.sleep(400)
                    if (!hasActiveCore || isReleased || generation != fileGeneration || preferredSubtitle != sub) return@execute
                    // the viewer paused or the film ended: nothing to wait for
                    if (userPaused || isEnded || currentPositionMs - positionBefore >= 600) {
                        postEvent(SubtitleLoadEvent(SubtitleLoadState.Loaded, sub))
                        return@execute
                    }
                    val waited = System.currentTimeMillis() - began
                    // still: jump on a little, which is what the viewer had to do to get the picture going again (pausing and playing did nothing: the
                    // stream waits for a range request that never answers, and a jump sends a new one); once more a little further if that was not enough
                    if ((nudges == 0 && waited > NUDGE_MS) || (nudges == 1 && waited > NUDGE_MS * 2.4)) {
                        nudges++
                        val at = currentPositionMs.takeIf { it > 0 } ?: positionBefore
                        val target = at + if (nudges == 1) 400L else 1500L
                        Log.i(TAG, "subtitle switch: the picture stood still for ${waited / 1000.0} s, jumping on to $target ms (#$nudges)")
                        mpvCommand("seek", String.format(java.util.Locale.ROOT, "%.3f", target / 1000.0), "absolute")
                    }
                    if (waited > SWITCH_PATIENCE_MS) break
                }
                if (!reopen) return@execute
                Log.w(TAG, "subtitle track $trackId: the picture stood still for ${SWITCH_PATIENCE_MS / 1000} s after the switch, opening the file again with it")
                val ctx = currentContext ?: return@execute
                mainHandler.post {
                    if (!hasActiveCore || isReleased || generation != fileGeneration || preferredSubtitle != sub) return@post
                    openWithSid = trackId
                    reopenedWith = sub
                    loadPlayer(ctx, true, currentLink, currentUri, currentPositionMs.takeIf { it > 0 } ?: positionBefore, activeSubtitles, sub, !userPaused, false)
                }
            } catch (_: InterruptedException) {
            } finally {
                synchronized(this) { if (switchWatch == key) switchWatch = null }
            }
        }
    }

    override fun setActiveSubtitles(subtitles: Set<SubtitleData>) {
        activeSubtitles = subtitles.toMutableSet()
        if (fileLoaded) subtitleTask { syncSubtitles() }
    }

    override fun setPreferredSubtitles(subtitle: SubtitleData?): Boolean {
        preferredSubtitle = subtitle
        subtitlesDisabled = subtitle == null
        // no reload: the track is switched in the running file
        if (fileLoaded) subtitleTask { applySubtitleSelection() }
        return false
    }

    /** The address and headers of the video being played, for the previews of the seek bar (null: nothing to open, or a protected stream) */
    @Volatile
    var thumbSource: SeekThumbs.Source? = null
        private set

    /** A second subtitle shown at the same time (mpv `secondary-sid`: at the top of the picture), for two languages at once */
    @Volatile
    var secondarySubtitle: SubtitleData? = null
        private set

    fun setSecondarySubtitle(subtitle: SubtitleData?) {
        secondarySubtitle = subtitle
        // another track: the automatic choice decides again
        secondaryInPlace = null
        if (!hasActiveCore || !fileLoaded) return
        subtitleTask {
            val sub = secondarySubtitle
            if (sub == null) {
                setMpvProperty("secondary-sid", "no")
            } else {
                val embedded = sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO
                val id = if (embedded) sub.url.toIntOrNull() else ensureExternal(sub)
                if (id != null && secondarySubtitle == sub) {
                    Log.i(TAG, "second subtitle: ${sub.name.trim()} -> track $id, own places: ${secondaryKeepsPlaces()}")
                    applySecondaryPlaces()
                    setMpvProperty("secondary-sid", id.toString())
                }
            }
        }
    }

    /**
     * The second subtitle keeps the places and looks of its own track (null: only for a signs & songs track). mpv's default draws a second
     * subtitle as plain text stacked at the top and drops the positions of an ASS track, so the translated writing of the picture (a shop
     * sign, a game window, a title card) stood in a list at the top instead of where it is, as it does on the phone. Off keeps the
     * plain text at the top, which is right for a second language of the dialogue.
     */
    @Volatile
    var secondaryInPlace: Boolean? = null
        private set

    /** Signs, songs and typeset tracks are meant to be seen where the picture's writing is */
    private fun looksLikeSigns(sub: SubtitleData): Boolean =
        listOf("sign", "song", "typeset", "karaoke").any { (sub.name + " " + sub.nameSuffix + " " + sub.originalName).contains(it, ignoreCase = true) }

    fun secondaryKeepsPlaces(): Boolean = secondaryInPlace ?: secondarySubtitle?.let { looksLikeSigns(it) } ?: false

    private fun applySecondaryPlaces() = setMpvProperty("secondary-sub-ass-override", if (secondaryKeepsPlaces()) "no" else "strip")

    fun setSecondaryInPlace(value: Boolean?) {
        secondaryInPlace = value
        if (hasActiveCore && fileLoaded) subtitleTask { applySecondaryPlaces() }
    }

    override fun getCurrentPreferredSubtitle(): SubtitleData? {
        if (!hasActiveCore || !fileLoaded) return preferredSubtitle
        val sid = sidSnapshot?.toIntOrNull() ?: return null
        externalTracks.entries.firstOrNull { it.value == sid }?.key?.let { key ->
            activeSubtitles.firstOrNull { it.origin != SubtitleOrigin.EMBEDDED_IN_VIDEO && it.getId() == key }?.let { return it }
        }
        return activeSubtitles.firstOrNull { it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && it.url == sid.toString() }
            ?: lastEmbedded.firstOrNull { it.url == sid.toString() }
    }

    override fun handleEvent(event: CSPlayerEvent, source: PlayerEventSource) {
        when (event) {
            // the "pause" property observer updates the state and emits Play/Pause and Status events
            CSPlayerEvent.Play -> { userPaused = false; setMpvPropertyAsync("pause", "no") }
            CSPlayerEvent.Pause -> { userPaused = true; setMpvPropertyAsync("pause", "yes") }
            CSPlayerEvent.PlayPauseToggle -> togglePause()
            CSPlayerEvent.SeekForward -> seekTime(10000L, source)
            CSPlayerEvent.SeekBack -> seekTime(-10000L, source)
            CSPlayerEvent.Restart -> seekTo(0L, source)
            // mpv flips it itself, queued: reading the current value first waited for a busy core on the UI thread
            CSPlayerEvent.ToggleMute -> mpvCommandAsync("cycle", "mute")
            CSPlayerEvent.NextEpisode -> postEvent(EpisodeSeekEvent(1, source))
            CSPlayerEvent.PrevEpisode -> postEvent(EpisodeSeekEvent(-1, source))
            CSPlayerEvent.SkipCurrentChapter -> {
                currentActiveStamp?.let {
                    if (it.skipToNextEpisode) {
                        handleEvent(CSPlayerEvent.NextEpisode, source)
                    } else {
                        val rawTarget = it.timestamp.endMs + 500L
                        val dur = getDuration() ?: 0L
                        val target = if (dur > 0L) minOf(rawTarget, dur) else rawTarget
                        seekTo(target, source)
                    }
                    postEvent(TimestampSkippedEvent(it, source))
                }
            }
            else -> {}
        }
    }

    override fun onStop() {
        handleEvent(CSPlayerEvent.Pause)
    }

    override fun onPause() {
        handleEvent(CSPlayerEvent.Pause)
    }

    override fun onResume(context: Context) {}

    override fun release() {
        val core = synchronized(pendingPropsLock) {
            isReleased = true
            loadGeneration.incrementAndGet()
            pendingProperties.clear()
            pendingSubtitleStyle = null
            activeRef.compareAndSet(this, null)
            activeCore.getAndSet(null)
        }
        eventGeneration.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.applyStyleEvent -= styleListener
        com.lagradost.desktop.runtime.DesktopAudio.removeListener(volumeListener)
        com.lagradost.desktop.runtime.DesktopAudio.isMusicActive = false
        // the surface stays attached (the PlayerView keeps this player) and shows nothing until the next load
        surface?.clearFrame()

        val addr = playingAddress
        playingAddress = null
        VideoProxyRouter.cancel(addr)
        val audioAddrs = playingAudioAddresses
        playingAudioAddresses = emptyList()
        for (audioAddr in audioAddrs) {
            VideoProxyRouter.cancel(audioAddr)
        }
        for ((_, files) in onDemand) {
            if (files !== NO_FILES) {
                files.cancelAll()
            }
        }
        onDemand.clear()
        for (sub in currentOnDemandSubtitles) VideoProxyRouter.cancel(sub.url)
        currentOnDemandSubtitles = emptyList()
        currentOnDemandSessionAddress = null
        currentOnDemandAudioMeta = emptyMap()
        detectedManifestType = null
        clearInterceptor()
        probedManifests.clear()
        downloadedSubtitles.clear()
        subtitleChecks.clear()
        fetchLocks.clear()
        shiftedStreamSubs.clear()
        repeatedLog.clear()
        val toDelete = tempSubtitleFiles.toList()
        tempSubtitleFiles.clear()
        currentClearKeyCacheKey = null
        if (java.awt.EventQueue.isDispatchThread()) {
            softwareFallback = false
        } else {
            java.awt.EventQueue.invokeLater { if (isReleased) softwareFallback = false }
        }
        // Only this player's own stream (above): the page of the next video is made before the one that is left is let go of, and cancelling every stream
        // here cancelled the new video's first requests and took its playlist server away (it then played plain: no live start, no repairs).

        // Detach everything from the caller's thread at once; tearing the core down can block for seconds on a
        // stuck network read, which froze the whole window when leaving a video.
        fileLoaded = false
        // without a core there is nothing to wait for: [destroyed] stays what it was (done, or the close of the core before still under way)
        if (core == null) {
            if (toDelete.isNotEmpty()) teardownPool.execute { toDelete.forEach { runCatching { it.delete() } } }
            return
        }
        core.close()
        val render = synchronized(renderLock) {
            val r = core.renderContext
            core.renderContext = null
            r
        }
        if (render != null) runCatching { mpv.mpv_render_context_set_update_callback(render, null, null) }

        // Stop playback asynchronously and wake the event loop while holding the owner lease.
        runCatching { mpv.mpv_command_async(core.handle, 0L, arrayOf("stop", null)) }
        runCatching { mpv.mpv_wakeup(core.handle) }
        core.releaseLease()

        val started = System.currentTimeMillis()
        teardownPool.execute {
            try {
                // the event loop polls this core; it must exit completely before the core is destroyed (a timed join returned early while FILE_LOADED waited on mpv, freeing ctx under it)
                core.eventThread?.let { if (it !== Thread.currentThread()) it.join() }
                // wait until every active caller lease (JNA wrappers, frameRenderer, detachNativeWindow, eventThread) has released
                core.awaitDrained()
                // the render context goes before the core (render.h)
                if (render != null) mpv.mpv_render_context_free(render)
                // never on the UI thread: this call waits for mpv's core, which can be stuck on a network read for seconds
                if (core.isNative) runCatching { mpv.mpv_set_property_string(core.handle, "wid", "0") }
                mpv.mpv_terminate_destroy(core.handle)
            } catch (t: Throwable) {
                Log.w(TAG, "Error terminating mpv: ${t.message}")
            } finally {
                toDelete.forEach { runCatching { it.delete() } }
                Log.i(TAG, "core destroyed after ${System.currentTimeMillis() - started} ms")
                core.destroyed.complete(Unit)
            }
        }
    }

    /** Completes when the core is gone, together with the video window it made (a native player page must not go away before) */
    @Volatile var destroyed: java.util.concurrent.CompletableFuture<Unit> = java.util.concurrent.CompletableFuture.completedFuture(Unit)
        private set

    /** Detaches the native window (wid=0) so mpv's Direct3D 11 swapchain releases the Canvas HWND */
    fun detachNativeWindow() {
        val core = activeCore.get() ?: return
        // a release under way detaches the window itself before it destroys the core
        if (!core.isNative || isReleased) return
        if (!core.tryAcquire()) return
        try {
            // the call waits for the core: not on the UI thread. The core lease ensures destroy waits for it.
            detachPool.execute {
                try {
                    runCatching { mpv.mpv_set_property_string(core.handle, "wid", "0") }
                } finally {
                    core.releaseLease()
                }
            }
        } catch (t: Throwable) {
            core.releaseLease()
            throw t
        }
    }

    /** Loads asked of mpv, and how many had been asked when the file now open started (see MPV_EVENT_END_FILE) */
    private val loadsRequested = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var loadsAtStart = 0

    override fun isActive(): Boolean = hasActiveCore && !isReleased

    // The track list is read by one background worker when mpv reports a change: asked on the UI thread, mpv blocks the call for as long as its core is busy
    @Volatile private var tracksSnapshot: CurrentTracks? = null
    @Volatile private var sidSnapshot: String? = null
    private val tracksExecutor = idlePool(1, "MpvPlayer-Tracks")
    private val refreshTracksRunner = CoalescingRunner(tracksExecutor, onError = { Log.w(TAG, "tracks: ${it.message}") }) {
        if (!hasActiveCore) return@CoalescingRunner
        val tracks = readTracks()
        val sid = getMpvPropertyString("sid")
        if (!hasActiveCore) return@CoalescingRunner
        tracksSnapshot = tracks
        sidSnapshot = sid
        postEvent(TracksChangedEvent())
    }

    private fun refreshTracks() = refreshTracksRunner.trigger()

    override fun getVideoTracks(): CurrentTracks = tracksSnapshot ?: CurrentTracks(null, null, emptyList(), emptyList(), emptyList(), emptyList())

    private fun readTracks(): CurrentTracks {
        val count = getMpvPropertyString("track-list/count")?.toIntOrNull() ?: 0

        val videos = mutableListOf<VideoTrack>()
        val audios = mutableListOf<AudioTrack>()
        val texts = mutableListOf<TextTrack>()
        var curVideo: VideoTrack? = null
        var curAudio: AudioTrack? = null
        val curTexts = mutableListOf<TextTrack>()

        for (i in 0 until count) {
            val type = getMpvPropertyString("track-list/$i/type") ?: continue
            val id = getMpvPropertyString("track-list/$i/id") ?: i.toString()
            val title = getMpvPropertyString("track-list/$i/title") ?: getMpvPropertyString("track-list/$i/lang")
            val lang = getMpvPropertyString("track-list/$i/lang")
            val selected = getMpvPropertyString("track-list/$i/selected") == "yes"
            val codec = getMpvPropertyString("track-list/$i/codec")

            when (type) {
                "video" -> {
                    val w = getMpvPropertyString("track-list/$i/demux-w")?.toIntOrNull()
                    val h = getMpvPropertyString("track-list/$i/demux-h")?.toIntOrNull()
                    val track = VideoTrack(id, title, lang, w, h, codec)
                    videos.add(track)
                    if (selected) curVideo = track
                }
                "audio" -> {
                    val channels = getMpvPropertyString("track-list/$i/demux-channel-count")?.toIntOrNull()
                    val extFile = getMpvPropertyString("track-list/$i/external-filename")
                    val meta = extFile?.let { currentOnDemandAudioMeta[it] }
                    val resolvedLang = lang ?: meta?.language
                    val resolvedTitle = title ?: meta?.label ?: meta?.language
                    val track = AudioTrack(id, resolvedTitle, resolvedLang, codec, channels, i)
                    audios.add(track)
                    if (selected) curAudio = track
                }
                "sub" -> {
                    val track = TextTrack(id, title, lang, null)
                    texts.add(track)
                    if (selected) curTexts.add(track)
                }
            }
        }

        // an HLS stream given to the player with one of its audio languages (see HlsProxy.oneAudio): every language is listed, picking another opens it
        HlsProxy.audioRenditions(hlsAddress)?.let { (list, picked) ->
            if (list.size > 1) {
                val playing = curAudio
                audios.clear()
                // channels and codec are known only for the language that plays
                list.forEachIndexed { n, r ->
                    val here = n == picked
                    audios.add(AudioTrack("hlsaudio:$n", r.name ?: r.language ?: "Audio ${n + 1}", r.language, if (here) playing?.sampleMimeType else null, if (here) playing?.channelCount else null, null))
                }
                curAudio = audios.getOrNull(picked)
            }
        }
        // a live DASH manifest given to the player with one video quality (see DashProxy.capQuality): every quality is listed, picking another opens it
        DashProxy.liveQualities(playingAddress)?.let { (reps, given) ->
            val qualities = reps.sortedByDescending { it.bandwidth }.map { r ->
                // two qualities of the same height (two bitrates of 720p) are told apart by their bitrate
                val twin = r.height != null && reps.count { it.height == r.height } > 1
                val label = r.height?.let { h -> if (twin) "${h}p · ${"%.1f".format(r.bandwidth / 1_000_000.0)} Mb/s" else "${h}p" } ?: "${r.bandwidth / 1000} kb/s"
                VideoTrack("dash:${r.bandwidth}", label, null, null, r.height, curVideo?.sampleMimeType) }
            return CurrentTracks(qualities.firstOrNull { it.id == "dash:$given" } ?: curVideo, curAudio, curTexts, qualities, audios, texts)
        }
        // a live HLS master given to the player with one quality (see HlsProxy.liveVariant): every quality of the master is listed, picking another opens it
        HlsProxy.liveVariant(hlsAddress)?.let { playing ->
            val variants = HlsProxy.variants(hlsAddress)
            if (variants.size > 1) {
                val qualities = variants.mapIndexed { n, v -> VideoTrack("live:$n", v.height?.let { "${it}p" } ?: "Quality ${n + 1}", null, v.width, v.height, curVideo?.sampleMimeType) }
                    .sortedByDescending { (it.height ?: 0) * 10_000L + (variants.getOrNull(it.id!!.substringAfter(':').toInt())?.bandwidth ?: 0L) / 1000 }
                return CurrentTracks(qualities.firstOrNull { it.id == "live:$playing" } ?: curVideo, curAudio, curTexts, qualities, audios, texts)
            }
        }
        // an HLS master: each quality is an mpv "edition" (the track list only has the tracks of the current one), listed as video tracks
        if (getMpvPropertyString("file-format") == "hls") {
            val editions = getMpvPropertyString("edition-list/count")?.toIntOrNull() ?: 0
            if (editions > 1) {
                val current = getMpvPropertyString("current-edition")?.toIntOrNull()
                val variants = HlsProxy.variants(hlsAddress).takeIf { it.size == editions }
                val qualities = (0 until editions).map { n ->
                    val v = variants?.get(n)
                    val title = getMpvPropertyString("edition-list/$n/title")
                    VideoTrack("edition:$n", v?.height?.let { "${it}p" } ?: title, null, v?.width, v?.height, curVideo?.sampleMimeType)
                }.sortedByDescending { (it.height ?: 0) * 10_000L + (variants?.getOrNull(it.id!!.substringAfter(':').toInt())?.bandwidth ?: 0L) / 1000 }
                val currentQuality = qualities.firstOrNull { it.id == "edition:$current" }
                return CurrentTracks(currentQuality ?: curVideo, curAudio, curTexts, qualities, audios, texts)
            }
        }
        return CurrentTracks(curVideo, curAudio, curTexts, videos, audios, texts)
    }

    override fun getAspectRatio(): Rational? {
        if (currentWidth > 0 && currentHeight > 0) {
            return Rational(currentWidth, currentHeight)
        }
        return null
    }

    override fun setMaxVideoSize(width: Int, height: Int, id: String?) {
        if (id == null) return
        // a quality of a live DASH channel that was given one: opened again on the one picked
        if (id.startsWith("dash:")) {
            val bw = id.substringAfter(':').toLongOrNull() ?: return
            if (bw == DashProxy.liveQualities(playingAddress)?.second) return
            videoChosen = true
            val link = currentLink
            val ctx = currentContext
            if (link != null && ctx != null) {
                dashExact[link.url] = bw
                dashCap.remove(link.url)
                mainHandler.post { if (!isReleased && currentLink === link) loadPlayer(ctx, true, link, currentUri, null, activeSubtitles, preferredSubtitle, !userPaused, false) }
            }
            return
        }
        // a quality of a live master that was given one quality: the channel opens again on the one picked (live: at the live edge, no position)
        if (id.startsWith("live:")) {
            val n = id.substringAfter(':').toIntOrNull() ?: return
            if (n == HlsProxy.liveVariant(hlsAddress)) return
            videoChosen = true
            HlsProxy.chooseLiveVariant(hlsAddress, n)
            val link = currentLink
            val ctx = currentContext
            // a film goes on where it was; a channel at its live edge
            val at = if (HlsProxy.isLive(hlsAddress)) null else currentPositionMs
            if (link != null && ctx != null) mainHandler.post { if (!isReleased && currentLink === link) loadPlayer(ctx, true, link, currentUri, at, activeSubtitles, preferredSubtitle, !userPaused, false) }
            return
        }
        // a quality of an HLS master (see readTracks): mpv switches to that variant's streams in place
        if (id.startsWith("edition:")) {
            videoChosen = true
            // queued without waiting: switching quality while the stream buffers froze the window
            setMpvPropertyAsync("edition", id.substringAfter(':'))
            mainHandler.postDelayed({ refreshTracks() }, 500)
        } else {
            qualityLocked = true
            setMpvPropertyAsync("vid", id)
        }
    }

    /** The viewer picked a quality of this stream: the automatic best choice no longer applies */
    @Volatile private var videoChosen = false
    private var lastQualityUrl: String? = null

    /** An HLS master opens on the variant mpv picks; the best one for the policy cap is chosen instead (respecting manual [videoChosen]) */
    private fun chooseBestEdition() {
        if (videoChosen || getMpvPropertyString("file-format") != "hls") return
        val variants = HlsProxy.variants(hlsAddress)
        val editions = getMpvPropertyString("edition-list/count")?.toIntOrNull() ?: 0
        if (editions <= 1 || variants.size != editions) return
        val bestIndex = selectEditionIndex(variants, videoChosen = videoChosen) ?: return
        val best = variants.getOrNull(bestIndex) ?: return
        val current = getMpvPropertyString("current-edition")?.toIntOrNull()
        if (current != bestIndex) {
            Log.i(TAG, "HLS quality: ${best.height}p (variant ${bestIndex + 1} of ${variants.size}) instead of variant ${current?.plus(1)}")
            setMpvProperty("edition", bestIndex.toString())
        }
    }

    /** The audio track chosen for a DASH stream (its address, track id): it is part of the next open of that stream */
    @Volatile
    private var dashAudio: Pair<String, String>? = null

    override fun setPreferredAudioTrack(trackLanguage: String?, id: String?, formatIndex: Int?) {
        val link = currentLink
        val ctx = currentContext
        // an audio language the HLS stream was not given (see HlsProxy.oneAudio): it opens again with that one, a film at the same moment
        if (id != null && id.startsWith("hlsaudio:")) {
            val n = id.substringAfter(':').toIntOrNull() ?: return
            val renditions = HlsProxy.audioRenditions(hlsAddress)
            if (n == renditions?.second) return
            HlsProxy.chooseAudio(hlsAddress, n)
            // later opens of this stream (another quality, a reload) keep the language picked now
            renditions?.first?.getOrNull(n)?.language?.let { hlsAudioLanguage = it }
            val at = if (HlsProxy.isLive(hlsAddress)) null else currentPositionMs.takeIf { it > 0 }
            if (link != null && ctx != null) mainHandler.post { if (!isReleased && currentLink === link) loadPlayer(ctx, true, link, currentUri, at, activeSubtitles, preferredSubtitle, !userPaused, false) }
            return
        }
        if (id != null && link != null && ctx != null && fileLoaded && isDash(link)) {
            // ffmpeg's dash demuxer takes ~45 s to recover from the seek mpv does when a track is switched in an open file (it
            // reads the manifest again for every representation, 15 for a JIO TV channel with six audio languages), and the
            // picture stands still meanwhile. Opening the stream with the track chosen takes ~6 s and needs no seek.
            dashAudio = link.url to id
            // a live manifest counts its time from the wall clock (a start time in the billions of seconds): carry on live, not at a position
            val live = liveStream
            loadPlayer(ctx, true, link, currentUri, if (live) null else currentPositionMs.takeIf { it > 0 }, activeSubtitles, preferredSubtitle, !userPaused, false)
        } else if (id != null) {
            // queued without waiting: switching audio while the stream buffers froze the window
            setMpvPropertyAsync("aid", id)
        } else if (trackLanguage != null) {
            setMpvPropertyAsync("alang", trackLanguage)
        }
    }

    override fun getSubtitleCues(): List<SubtitleCue> = emptyList()
}
