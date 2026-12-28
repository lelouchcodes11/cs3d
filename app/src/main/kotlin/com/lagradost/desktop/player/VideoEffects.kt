package com.lagradost.desktop.player

import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Upscaler
import com.lagradost.desktop.ui.fluent.UpscalerEffectiveState
import com.lagradost.desktop.ui.fluent.UpscalerStatus

/**
 * Curated picture look presets combining mpv GPU color adjustments (`brightness`, `contrast`,
 * `saturation`, `gamma`) with live upscaling inside the unified Player > Video effects panel.
 */
enum class VideoLookPreset(
    val label: String,
    val detail: String,
    val brightness: Int,
    val contrast: Int,
    val saturation: Int,
    val gamma: Int,
) {
    Default("Original", "No color adjustments.", 0, 0, 0, 0),
    AnimeColors("Anime colors", "Richer cel colors with subtle punch.", 2, 6, 18, 2),
    DeepBlack("Deep black", "Deeper shadows and cinema contrast.", -4, 10, 4, -4),
    Cinema("Cinema", "Balanced contrast for films and series.", -2, 6, 4, -2),
    Vivid("Vivid", "Brighter highlights and stronger color.", 3, 8, 16, 0),
}

object VideoEffects {
    fun matchingPreset(
        brightness: Int = Appearance.videoBrightness,
        contrast: Int = Appearance.videoContrast,
        saturation: Int = Appearance.videoSaturation,
        gamma: Int = Appearance.videoGamma,
    ): VideoLookPreset? = VideoLookPreset.entries.firstOrNull {
        it.brightness == brightness &&
            it.contrast == contrast &&
            it.saturation == saturation &&
            it.gamma == gamma
    }

    fun applyPreset(preset: VideoLookPreset) {
        Appearance.videoBrightness = preset.brightness
        Appearance.videoContrast = preset.contrast
        Appearance.videoSaturation = preset.saturation
        Appearance.videoGamma = preset.gamma
        Appearance.save()
        MpvPlayer.active?.applyVideoAdjust()
    }

    /** Short status label for PlayerMenu > More settings > Video effects */
    fun summary(
        upscalerStatus: UpscalerStatus,
        brightness: Int = Appearance.videoBrightness,
        contrast: Int = Appearance.videoContrast,
        saturation: Int = Appearance.videoSaturation,
        gamma: Int = Appearance.videoGamma,
    ): String {
        val parts = ArrayList<String>(2)
        if (upscalerStatus.state == UpscalerEffectiveState.Active && upscalerStatus.effectiveMode != Upscaler.Off) {
            parts.add(upscalerStatus.effectiveShortModeLabel)
        }
        val preset = matchingPreset(brightness, contrast, saturation, gamma)
        when {
            preset == null -> parts.add("Custom")
            preset != VideoLookPreset.Default -> parts.add(preset.label)
        }
        return if (parts.isEmpty()) "Default" else parts.joinToString(" · ")
    }
}
