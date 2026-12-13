package com.lagradost.desktop.player

import android.util.Log
import com.lagradost.desktop.runtime.ui.MpvSurfaceView
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The standard video player draws every frame with the CPU (mpv's software renderer into a bitmap that the window shows). A fast PC does that in a few
 * milliseconds; a weak one (an old dual-core, a very small chip, a video that can only be decoded in software) shows the picture at 10 to 15 frames a
 * second and drops the rest: "the video hangs". Every five seconds the numbers of the surface and the drop counters of mpv are looked at; two slow
 * windows in a row lower the cost by one step:
 *
 *  1. smooth motion off (it makes the window draw on every refresh) and frames may be dropped in the decoder, not only at the end;
 *  2. frames are rendered with at most about 1.1 million pixels (a little more than 1280 x 860, the graphics card enlarges them) and the decoder takes
 *     its fast paths;
 *  3. at most about 0.56 million pixels (960 x 585) and the loop filter is skipped on frames that no other frame refers to.
 *
 * The steps stay for the rest of the run of the app (the PC does not get faster), also for the next videos. When the video is still slow after the last
 * step the viewer is told once that the GPU player does the work on the graphics card.
 */
class PlaybackGovernor(
    private val surface: MpvSurfaceView,
    private val isPlaying: () -> Boolean,
    private val onStep: (Int) -> Unit,
    private val onStillSlow: () -> Unit,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onUpscalerStep: ((com.lagradost.desktop.ui.fluent.Upscaler) -> Unit)? = null,
    private val clockNs: () -> Long = System::nanoTime,
) {
    companion object {
        private const val TAG = "PlaybackGovernor"
        const val MAX_LEVEL = 3

        @Volatile
        private var stepped = 0

        /** The step reached in this run of the app; a new video starts there (never below 1 on Low-end PC mode or restricted graphics: no frame blending, frames may be dropped) */
        val level: Int get() = SoftwarePlaybackPolicy.effectiveGovernorLevel(stepped)

        /** True when low-end mode or a runtime governor step-down signals background workers to defer/pause */
        val isOverloaded: Boolean get() = level > 0

        /** Runtime upscaler ceiling set after consecutive frame-drop windows on a native GPU core (never mutates Appearance.upscaler) */
        @Volatile
        var upscalerCap: com.lagradost.desktop.ui.fluent.Upscaler? = null
            private set

        @Volatile
        private var suggested = false

        /** Effective upscaler after both Low-end PC mode capping and any native GPU governor step-down */
        fun effectiveUpscaler(
            requested: com.lagradost.desktop.ui.fluent.Upscaler = com.lagradost.desktop.ui.fluent.Appearance.upscaler,
            lowEndActive: Boolean = com.lagradost.desktop.ui.fluent.Appearance.light,
        ): com.lagradost.desktop.ui.fluent.Upscaler = requested.resolveEffective(
            lowEndActive = lowEndActive,
            governorCap = upscalerCap,
        )

        /** Dev: set the step by hand (`/player?perf=2`), 0 undoes them for the next video */
        fun force(value: Int) {
            stepped = value.coerceIn(0, MAX_LEVEL)
            if (value <= 0) {
                upscalerCap = null
                suggested = false
            }
        }
    }

    private data class MpvSample(val dropped: Long, val fps: Double?, val cache: Boolean)

    @Volatile
    private var appliedTo: MpvPlayer? = null
    private val appliedMpv = HashMap<String, String>()
    private var appliedLevel = -1
    private var appliedPolicyKey: Triple<Int, Boolean, Boolean>? = null
    private var lastSerial = -1
    private var lastDropped = -1L
    private var lastNativeSampleNs = -1L
    private var slowWindows = 0

    init {
        applySurface(level)
    }

    /** The last decision, for the diagnostics */
    @Volatile
    var lastNote = "not looked at yet"
        private set

    private fun applySurface(l: Int) {
        // the surface part first, it needs no core
        val budget = SoftwarePlaybackPolicy.compute(governorLevel = l)
        if (surface.smoothAllowed != budget.smoothAllowed) surface.smoothAllowed = budget.smoothAllowed
        if (surface.qualityCapPixels != budget.qualityCapPixels) surface.qualityCapPixels = budget.qualityCapPixels
    }

    private fun setMpvOption(player: MpvPlayer, key: String, target: String, defaultValue: String) {
        val current = appliedMpv[key] ?: defaultValue
        if (current != target) {
            player.setMpvProperty(key, target)
            appliedMpv[key] = target
        }
    }

    private fun applyMpv(player: MpvPlayer, l: Int) {
        if (player !== appliedTo) {
            appliedTo = player
            appliedMpv.clear()
            appliedMpv.putAll(player.initialGovernorMpvOptions)
        }
        val hwdec = MpvPlayer.resolveHwdec(
            decoder = com.lagradost.desktop.ui.fluent.Appearance.videoDecoder,
            useNative = player.native,
        )
        val budget = SoftwarePlaybackPolicy.compute(governorLevel = l, hwdec = hwdec)
        // an unchanged option is not set again: setting a decoder option makes mpv restart the decoder (a hitch in the picture)
        setMpvOption(player, "framedrop", budget.framedrop, "vo")
        setMpvOption(player, "vd-lavc-fast", if (budget.vdLavcFast) "yes" else "no", "no")
        setMpvOption(player, "vd-lavc-skiploopfilter", budget.vdLavcSkipLoopFilter, "default")
    }

    private fun apply(player: MpvPlayer?) {
        val l = level
        applySurface(l)
        if (player != null) {
            applyMpv(player, l)
        } else if (appliedTo != null) {
            appliedTo = null
            appliedMpv.clear()
        }
        appliedLevel = l
        appliedPolicyKey = Triple(l, com.lagradost.desktop.ui.fluent.Appearance.light, com.lagradost.desktop.platform.Graphics.policy.restricted)
    }

    private suspend fun sampleMpv(p: MpvPlayer): MpvSample = withContext(ioDispatcher) {
        val dropped = (p.getMpvPropertyString("frame-drop-count")?.toLongOrNull() ?: 0L) +
            (p.getMpvPropertyString("decoder-frame-drop-count")?.toLongOrNull() ?: 0L)
        val fps = p.getMpvPropertyString("container-fps")?.toDoubleOrNull()?.takeIf { it > 1.0 }
            ?: p.getMpvPropertyString("estimated-vf-fps")?.toDoubleOrNull()?.takeIf { it > 1.0 }
        val cache = p.getMpvPropertyString("paused-for-cache") == "yes"
        MpvSample(dropped, fps, cache)
    }

    private suspend fun checkNative(p: MpvPlayer) {
        val nowNs = clockNs()
        val sample = sampleMpv(p)
        val prevNs = lastNativeSampleNs
        lastNativeSampleNs = nowNs
        val before = lastDropped
        lastDropped = sample.dropped
        val fps = sample.fps
        val cache = sample.cache
        val secs = if (prevNs > 0L) (nowNs - prevNs) / 1_000_000_000.0 else 0.0
        val playing = withContext(mainDispatcher) { isPlaying() }
        // paused, loading, waiting for the network, or nothing to compare with: not a measure of GPU load
        if (before < 0 || prevNs <= 0L || !playing || cache || fps == null || secs <= 0.0) {
            slowWindows = 0
            lastNote = "GPU player: not measured (playing=$playing cache=$cache fps=$fps)"
            return
        }
        val dropDelta = (sample.dropped - before).coerceAtLeast(0L)
        val dropRatio = dropDelta / (fps * secs)
        val currentEffective = effectiveUpscaler()
        val behind = dropRatio > 0.10
        lastNote = "GPU player level $level (${currentEffective.name}): %.0f fps, %d dropped in %.1f s (%.0f %%)".format(fps, dropDelta, secs, dropRatio * 100)
        if (!behind) { slowWindows = 0; return }
        if (++slowWindows < 2) return
        slowWindows = 0
        val nextUpscaler = com.lagradost.desktop.ui.fluent.Upscaler.stepDown(currentEffective)
        if (nextUpscaler != null) {
            upscalerCap = nextUpscaler
            if (level < MAX_LEVEL) stepped = level + 1
            val newLevel = level
            Log.w(TAG, "GPU playback overloaded ($lastNote): upscaler -> ${nextUpscaler.name}, level $newLevel")
            withContext(ioDispatcher) {
                p.applyUpscaler(nextUpscaler)
                applyMpv(p, newLevel)
            }
            appliedLevel = newLevel
            lastDropped = -1L
            lastNativeSampleNs = -1L
            withContext(mainDispatcher) {
                if (onUpscalerStep != null) onUpscalerStep.invoke(nextUpscaler) else onStep(newLevel)
            }
        } else if (level < MAX_LEVEL) {
            stepped = level + 1
            val newLevel = level
            Log.w(TAG, "GPU playback still overloaded at Off ($lastNote): level $newLevel")
            withContext(ioDispatcher) { applyMpv(p, newLevel) }
            appliedLevel = newLevel
            lastDropped = -1L
            lastNativeSampleNs = -1L
            withContext(mainDispatcher) { onStep(newLevel) }
        }
    }

    /** Called about every five seconds while a video page is open */
    suspend fun check() {
        val p = MpvPlayer.active ?: return
        // a new core (another source, a reload) or a step/policy change from outside: the state of the steps is put on it
        val l = level
        val policyKey = Triple(l, com.lagradost.desktop.ui.fluent.Appearance.light, com.lagradost.desktop.platform.Graphics.policy.restricted)
        if (p !== appliedTo || appliedLevel != l || appliedPolicyKey != policyKey) {
            withContext(mainDispatcher) { applySurface(l) }
            withContext(ioDispatcher) { applyMpv(p, l) }
            appliedLevel = l
            appliedPolicyKey = policyKey
            lastDropped = -1L
            lastNativeSampleNs = -1L
            slowWindows = 0
        }
        if (p.native) {
            checkNative(p)
            return
        }
        val serial = surface.stats.windowSerial
        if (serial == lastSerial) return
        lastSerial = serial

        val sample = sampleMpv(p)
        val before = lastDropped
        lastDropped = sample.dropped
        val fps = sample.fps
        val cache = sample.cache
        val secs = surface.stats.windowSeconds
        val playing = withContext(mainDispatcher) { isPlaying() }
        // paused, loading, waiting for the network, or nothing to compare with: not a measure of this PC
        if (before < 0 || !playing || cache || fps == null || secs <= 0.0) {
            slowWindows = 0
            lastNote = "not measured (playing=$playing cache=$cache fps=$fps)"
            return
        }
        val interval = 1000.0 / fps
        val dropRatio = (sample.dropped - before).coerceAtLeast(0) / (fps * secs)
        val cpu = surface.stats.windowCpuMs
        val behind = dropRatio > 0.10
        val heavy = cpu > interval * 0.70
        lastNote = "level $level: %.0f fps film, %d dropped in %.1f s (%.0f %%), render %.1f ms of %.1f ms".format(fps, sample.dropped - before, secs, dropRatio * 100, cpu, interval)
        if (!(behind || heavy)) { slowWindows = 0; return }
        if (++slowWindows < 2) return
        slowWindows = 0
        if (level < MAX_LEVEL) {
            stepped = level + 1
            val newLevel = level
            Log.w(TAG, "the video is too heavy for this PC ($lastNote): step $newLevel")
            withContext(mainDispatcher) { applySurface(newLevel) }
            withContext(ioDispatcher) { applyMpv(p, newLevel) }
            appliedLevel = newLevel
            lastDropped = -1L
            withContext(mainDispatcher) { onStep(newLevel) }
        } else if (!suggested) {
            suggested = true
            Log.w(TAG, "still too heavy after the last step ($lastNote)")
            withContext(mainDispatcher) { onStillSlow() }
        }
    }
}
