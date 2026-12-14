package com.lagradost.desktop.player

import com.lagradost.desktop.platform.Graphics
import com.lagradost.desktop.ui.fluent.Appearance

/**
 * Centralized, pure playback budget policy for the `vo=libmpv` software rendering pipeline and
 * automatic stream quality selectors.
 *
 * Computes proactive limits before the first frame renders on low-end (`Appearance.light`),
 * safe-graphics (`Graphics.policy.restricted`), software-decoded (`hwdec == "no"`), or
 * governor-stepped sessions while leaving capable hardware with hardware decoding untouched.
 *
 * Never mutates user preferences (`Appearance.smoothMotion`, `Appearance.upscaler`, etc.).
 */
object SoftwarePlaybackPolicy {
    const val CONSTRAINED_HEIGHT_CAP = 720
    const val SOFTWARE_FALLBACK_HEIGHT_CAP = 1080
    const val DEFAULT_MIN_DISPLAY_HEIGHT = 1080

    const val PROACTIVE_QUALITY_CAP_PIXELS = 1_100_000L
    const val LEVEL_2_QUALITY_CAP_PIXELS = 1_100_000L
    const val LEVEL_3_QUALITY_CAP_PIXELS = 560_000L

    data class PlaybackBudget(
        val constrained: Boolean,
        val softwareDecode: Boolean,
        val effectiveGovernorLevel: Int,
        val autoHeightCap: Int,
        val qualityCapPixels: Long,
        val smoothAllowed: Boolean,
        val allowSeekThumbs: Boolean,
        val zimgScaler: String?,
        val swsScaler: String?,
        val vdLavcThreads: Int?,
        val framedrop: String,
        val vdLavcFast: Boolean,
        val vdLavcSkipLoopFilter: String,
    )

    /** Maximum display height across attached screens (at least 1080, falling back to 1080 in headless environments). */
    fun currentDisplayHeight(): Int = runCatching {
        java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.maxOf { it.displayMode.height }
    }.getOrDefault(DEFAULT_MIN_DISPLAY_HEIGHT).coerceAtLeast(DEFAULT_MIN_DISPLAY_HEIGHT)

    /** Effective governor floor combining reactive [stepped] level with Low-end PC mode and safe graphics. */
    fun effectiveGovernorLevel(
        stepped: Int,
        light: Boolean = Appearance.light,
        graphicsPolicy: Graphics.CapabilityPolicy = Graphics.policy,
    ): Int = maxOf(
        stepped.coerceIn(0, PlaybackGovernor.MAX_LEVEL),
        graphicsPolicy.minGovernorLevel.coerceIn(0, PlaybackGovernor.MAX_LEVEL),
        if (light || graphicsPolicy.restricted) 1 else 0,
    )

    private fun defaultResolvedHwdec(graphicsPolicy: Graphics.CapabilityPolicy): String =
        MpvPlayer.resolveHwdec(
            decoder = Appearance.videoDecoder,
            useNative = false,
            hwdecAllowed = graphicsPolicy.hwdecAllowed,
        )

    /**
     * Computes a complete [PlaybackBudget] from hardware, graphics, and governor state.
     * Pure function when all parameters are supplied explicitly.
     */
    fun compute(
        light: Boolean = Appearance.light,
        graphicsPolicy: Graphics.CapabilityPolicy = Graphics.policy,
        governorLevel: Int = PlaybackGovernor.level,
        hwdec: String = defaultResolvedHwdec(graphicsPolicy),
        logicalCpus: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
        displayHeight: Int = currentDisplayHeight(),
    ): PlaybackBudget {
        val cpus = logicalCpus.coerceAtLeast(1)
        val effectiveLevel = effectiveGovernorLevel(
            stepped = governorLevel,
            light = light,
            graphicsPolicy = graphicsPolicy,
        )
        val softwareDecode = hwdec.equals("no", ignoreCase = true) || !graphicsPolicy.hwdecAllowed
        val constrained = light || graphicsPolicy.restricted || effectiveLevel >= 1
        val proactiveConstrained = light || graphicsPolicy.restricted

        val effectiveDisplay = displayHeight.coerceAtLeast(DEFAULT_MIN_DISPLAY_HEIGHT)
        val autoHeightCap = when {
            light || graphicsPolicy.restricted || effectiveLevel >= 2 ->
                minOf(displayHeight.coerceAtLeast(CONSTRAINED_HEIGHT_CAP), CONSTRAINED_HEIGHT_CAP)
            effectiveLevel >= 1 || softwareDecode ->
                minOf(effectiveDisplay, SOFTWARE_FALLBACK_HEIGHT_CAP)
            else -> effectiveDisplay
        }

        val qualityCapPixels = when {
            effectiveLevel >= 3 -> LEVEL_3_QUALITY_CAP_PIXELS
            effectiveLevel >= 2 -> LEVEL_2_QUALITY_CAP_PIXELS
            proactiveConstrained -> PROACTIVE_QUALITY_CAP_PIXELS
            else -> 0L
        }

        val smoothAllowed = effectiveLevel < 1
        val allowSeekThumbs = !light && !graphicsPolicy.restricted && effectiveLevel <= 0

        val useFastScalers = constrained || softwareDecode
        val zimgScaler = if (useFastScalers) "bilinear" else null
        val swsScaler = if (useFastScalers) "fast-bilinear" else null

        val vdLavcThreads = when {
            light -> cpus.coerceIn(1, 2)
            graphicsPolicy.restricted || softwareDecode || effectiveLevel >= 1 -> cpus.coerceIn(1, 4)
            else -> null
        }

        val framedrop = if (effectiveLevel >= 1) "decoder+vo" else "vo"
        val vdLavcFast = effectiveLevel >= 2 || (softwareDecode && proactiveConstrained)
        val vdLavcSkipLoopFilter = if (effectiveLevel >= 3) "nonref" else "default"

        return PlaybackBudget(
            constrained = constrained,
            softwareDecode = softwareDecode,
            effectiveGovernorLevel = effectiveLevel,
            autoHeightCap = autoHeightCap,
            qualityCapPixels = qualityCapPixels,
            smoothAllowed = smoothAllowed,
            allowSeekThumbs = allowSeekThumbs,
            zimgScaler = zimgScaler,
            swsScaler = swsScaler,
            vdLavcThreads = vdLavcThreads,
            framedrop = framedrop,
            vdLavcFast = vdLavcFast,
            vdLavcSkipLoopFilter = vdLavcSkipLoopFilter,
        )
    }

    /**
     * Automatic maximum stream height for HLS/DASH quality selectors.
     * Manual quality selections always bypass this cap.
     */
    fun autoHeightCap(
        light: Boolean = Appearance.light,
        graphicsPolicy: Graphics.CapabilityPolicy = Graphics.policy,
        governorLevel: Int = PlaybackGovernor.level,
        hwdec: String = defaultResolvedHwdec(graphicsPolicy),
        logicalCpus: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
        displayHeight: Int = currentDisplayHeight(),
    ): Int = compute(
        light = light,
        graphicsPolicy = graphicsPolicy,
        governorLevel = governorLevel,
        hwdec = hwdec,
        logicalCpus = logicalCpus,
        displayHeight = displayHeight,
    ).autoHeightCap
}
