package com.lagradost.desktop.runtime.web

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Shared browser identity helpers used across JCEF and WebView2 engines so `User-Agent`,
 * `Sec-CH-UA*` client hints (`userAgentMetadata`), `navigator.platform`, and mobile device
 * metrics stay aligned from one source of truth.
 */
internal object BrowserIdentity {
    private val CHROME_VERSION_RE = Regex("""(?:Chrome|Chromium|CriOS)/(\d+(?:\.\d+)*)""")
    private val EDGE_VERSION_RE = Regex("""Edg(?:A|iOS)?/(\d+(?:\.\d+)*)""")
    private val ANDROID_VERSION_RE = Regex("""Android\s+(\d+(?:\.\d+)*)""", RegexOption.IGNORE_CASE)
    private val ANDROID_MODEL_RE = Regex(""";\s*([^;()]+?)\s+Build/""", RegexOption.IGNORE_CASE)
    private val MACOS_VERSION_RE = Regex("""Mac OS X\s+(\d+[_.]\d+(?:[_.]\d+)?)""", RegexOption.IGNORE_CASE)

    /** Returns true when [ua] represents a mobile browser (Android or Mobile token). */
    fun isMobileUserAgent(ua: String): Boolean =
        ua.contains("Mobile", ignoreCase = true) || ua.contains("Android", ignoreCase = true)

    /**
     * Derives the default Chromium desktop User-Agent string matching the host operating system
     * (`Windows`, `Linux`, or `macOS`) so it aligns with native `Sec-CH-UA-Platform` and `navigator.platform`.
     */
    fun defaultChromiumUserAgent(
        chromeVersion: String = JcefRuntime.CHROME_VERSION,
        osName: String = System.getProperty("os.name").orEmpty(),
    ): String {
        val major = chromeVersion.substringBefore('.')
        val platformToken = when {
            osName.startsWith("Windows", ignoreCase = true) -> "Windows NT 10.0; Win64; x64"
            osName.contains("Mac", ignoreCase = true) || osName.contains("Darwin", ignoreCase = true) ->
                "Macintosh; Intel Mac OS X 10_15_7"
            osName.contains("Linux", ignoreCase = true) -> "X11; Linux x86_64"
            else -> "Windows NT 10.0; Win64; x64"
        }
        return "Mozilla/5.0 ($platformToken) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$major.0.0.0 Safari/537.36"
    }

    /**
     * Builds CDP `Emulation.setUserAgentOverride` parameters including structured `userAgentMetadata`
     * for `Sec-CH-UA*` client hints and `navigator.userAgentData`.
     */
    fun userAgentOverrideParams(
        ua: String,
        defaultChromeVersion: String = JcefRuntime.CHROME_VERSION,
    ): JSONObject {
        val chromeMatch = CHROME_VERSION_RE.find(ua)?.groupValues?.get(1)
        val defaultMajor = defaultChromeVersion.substringBefore('.')
        val fullVersion = when {
            chromeMatch == null -> defaultChromeVersion
            chromeMatch == "$defaultMajor.0.0.0" -> defaultChromeVersion
            chromeMatch.count { it == '.' } < 3 -> "$chromeMatch.0.0.0".split('.').take(4).joinToString(".")
            else -> chromeMatch
        }
        val majorVersion = fullVersion.substringBefore('.')
        val edgeMatch = EDGE_VERSION_RE.find(ua)?.groupValues?.get(1)

        val mobile = isMobileUserAgent(ua)
        val platform: String
        val navigatorPlatform: String
        val platformVersion: String
        val architecture: String
        val model: String
        when {
            ua.contains("Android", ignoreCase = true) -> {
                platform = "Android"
                navigatorPlatform = "Linux armv81"
                val rawVer = ANDROID_VERSION_RE.find(ua)?.groupValues?.get(1) ?: "14"
                platformVersion = normalizeThreePartVersion(rawVer)
                architecture = ""
                model = ANDROID_MODEL_RE.find(ua)?.groupValues?.get(1)?.trim()
                    ?: if (ua.contains("; K)")) "K" else ""
            }
            ua.contains("Windows", ignoreCase = true) -> {
                platform = "Windows"
                navigatorPlatform = "Win32"
                platformVersion = when {
                    ua.contains("Windows NT 6.1", ignoreCase = true) -> "6.1.0"
                    ua.contains("Windows NT 6.3", ignoreCase = true) -> "6.3.0"
                    else -> "10.0.0"
                }
                architecture = if (ua.contains("ARM64", ignoreCase = true) || ua.contains("aarch64", ignoreCase = true)) "arm" else "x86"
                model = ""
            }
            ua.contains("Mac OS X", ignoreCase = true) || ua.contains("Macintosh", ignoreCase = true) -> {
                platform = "macOS"
                navigatorPlatform = "MacIntel"
                val rawVer = MACOS_VERSION_RE.find(ua)?.groupValues?.get(1)?.replace('_', '.') ?: "14.0.0"
                platformVersion = normalizeThreePartVersion(rawVer)
                architecture = if (ua.contains("ARM", ignoreCase = true) || ua.contains("Apple", ignoreCase = true)) "arm" else "x86"
                model = ""
            }
            ua.contains("Linux", ignoreCase = true) || ua.contains("X11", ignoreCase = true) -> {
                platform = "Linux"
                val isArm = ua.contains("aarch64", ignoreCase = true) || ua.contains("arm", ignoreCase = true)
                navigatorPlatform = if (isArm) "Linux aarch64" else "Linux x86_64"
                platformVersion = "6.5.0"
                architecture = if (isArm) "arm" else "x86"
                model = ""
            }
            else -> {
                platform = "Windows"
                navigatorPlatform = "Win32"
                platformVersion = "10.0.0"
                architecture = if (mobile) "" else "x86"
                model = ""
            }
        }

        val brandList = mutableListOf(
            "Not:A-Brand" to ("99" to "99.0.0.0"),
            "Chromium" to (majorVersion to fullVersion),
        )
        if (edgeMatch != null) {
            val edgeFull = if (edgeMatch.count { it == '.' } < 3) "$edgeMatch.0.0.0".split('.').take(4).joinToString(".") else edgeMatch
            brandList.add("Microsoft Edge" to (edgeFull.substringBefore('.') to edgeFull))
        } else {
            brandList.add("Google Chrome" to (majorVersion to fullVersion))
        }

        val brands = JSONArray()
        val fullVersionList = JSONArray()
        for ((brand, versions) in brandList) {
            brands.put(JSONObject().put("brand", brand).put("version", versions.first))
            fullVersionList.put(JSONObject().put("brand", brand).put("version", versions.second))
        }

        val metadata = JSONObject()
            .put("brands", brands)
            .put("fullVersionList", fullVersionList)
            .put("fullVersion", fullVersion)
            .put("platform", platform)
            .put("platformVersion", platformVersion)
            .put("architecture", architecture)
            .put("model", model)
            .put("mobile", mobile)

        return JSONObject()
            .put("userAgent", ua)
            .put("platform", navigatorPlatform)
            .put("userAgentMetadata", metadata)
    }

    /** Builds CDP `Emulation.setDeviceMetricsOverride` parameters for a given viewport and mobile flag. */
    fun deviceMetricsOverrideParams(
        widthPx: Int,
        heightPx: Int,
        scale: Double,
        mobile: Boolean,
    ): JSONObject = JSONObject()
        .put("width", max(1, (widthPx / scale).roundToInt()))
        .put("height", max(1, (heightPx / scale).roundToInt()))
        .put("deviceScaleFactor", scale)
        .put("mobile", mobile)

    private fun normalizeThreePartVersion(raw: String): String {
        val parts = raw.split('.').filter { it.isNotEmpty() }
        return when (parts.size) {
            0 -> "0.0.0"
            1 -> "${parts[0]}.0.0"
            2 -> "${parts[0]}.${parts[1]}.0"
            else -> "${parts[0]}.${parts[1]}.${parts[2]}"
        }
    }
}
