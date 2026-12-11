package android.media

/** Minimal Android SDK ABI stubs for extensions probing device codec capabilities (e.g. HDR/HEVC/AV1 support). */
open class MediaCodecInfo internal constructor(
    private val codecName: String = "",
    private val encoder: Boolean = false,
    private val types: Array<String> = emptyArray(),
    private val hwAccelerated: Boolean = false,
) {
    open fun getName(): String = codecName
    open fun getCanonicalName(): String = codecName
    open fun isEncoder(): Boolean = encoder
    open fun getSupportedTypes(): Array<String> = types.copyOf()
    open fun isHardwareAccelerated(): Boolean = hwAccelerated
    open fun isSoftwareOnly(): Boolean = !hwAccelerated
    open fun isVendor(): Boolean = false
    open fun isAlias(): Boolean = false
    open fun getCapabilitiesForType(type: String): CodecCapabilities =
        CodecCapabilities(if (type.startsWith("video/", ignoreCase = true)) VideoCapabilities() else null)

    open class CodecCapabilities @JvmOverloads constructor(
        private val videoCapabilities: VideoCapabilities? = VideoCapabilities(),
    ) {
        @JvmField var colorFormats: IntArray = IntArray(0)
        @JvmField var profileLevels: Array<CodecProfileLevel> = emptyArray()
        open fun isFeatureSupported(name: String): Boolean = false
        open fun isFeatureRequired(name: String): Boolean = false
        open fun getVideoCapabilities(): VideoCapabilities? = videoCapabilities
    }

    open class VideoCapabilities {
        open fun isSizeSupported(width: Int, height: Int): Boolean =
            width > 0 && height > 0 && width <= 7680 && height <= 4320

        open fun areSizeAndRateSupported(width: Int, height: Int, frameRate: Double): Boolean =
            isSizeSupported(width, height) && frameRate >= 0.0

        open fun getWidthAlignment(): Int = 2
        open fun getHeightAlignment(): Int = 2
    }

    open class CodecProfileLevel {
        @JvmField var profile: Int = 0
        @JvmField var level: Int = 0
    }
}

open class MediaCodecList(private val kind: Int = REGULAR_CODECS) {
    open fun getCodecInfos(): Array<MediaCodecInfo> = DEFAULT_CODECS.copyOf()
    open fun findDecoderForFormat(format: Any?): String? = null
    open fun findEncoderForFormat(format: Any?): String? = null

    companion object {
        const val REGULAR_CODECS = 0
        const val ALL_CODECS = 1

        private val DEFAULT_CODECS: Array<MediaCodecInfo> = arrayOf(
            MediaCodecInfo("c2.desktop.avc.decoder", false, arrayOf("video/avc"), true),
            MediaCodecInfo("c2.desktop.hevc.decoder", false, arrayOf("video/hevc"), true),
            MediaCodecInfo("c2.desktop.av1.decoder", false, arrayOf("video/av01"), true),
            MediaCodecInfo("c2.desktop.vp9.decoder", false, arrayOf("video/x-vnd.on2.vp9"), true),
            MediaCodecInfo("c2.desktop.aac.decoder", false, arrayOf("audio/mp4a-latm"), false),
        )

        @JvmStatic fun getCodecCount(): Int = DEFAULT_CODECS.size
        @JvmStatic fun getCodecInfoAt(index: Int): MediaCodecInfo = DEFAULT_CODECS[index]
    }
}
