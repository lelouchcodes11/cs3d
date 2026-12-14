package com.lagradost.desktop

import com.lagradost.cloudstream3.BuildConfig

/**
 * What the app says about itself and where its people are. New versions come from the GitHub releases of [REPO]; the updater
 * (update/UpdateCheck.kt) downloads and installs them from there.
 */
object AppInfo {
    const val REPO = "lelouchcodes11/cs3d"
    const val REPO_URL = "https://github.com/$REPO"
    const val RELEASES_URL = "$REPO_URL/releases"

    /** CS3D Web: the extensions in a browser, through the CS3D engine on the computer */
    const val WEB_APP_URL = "https://cs3d-web.vercel.app"

    /** News, new versions, help and feedback */
    const val TELEGRAM_URL = "https://t.me/cs3d_official"

    /** The community server: chat, help, ideas */
    const val DISCORD_URL = "https://discord.gg/9XJQx8eYSG"

    /** The product name with its system: "CloudStream for Windows", or "for Linux" on the experimental Linux build */
    val productName: String = when {
        DesktopPlatform.isWindows -> "CloudStream for Windows"
        DesktopPlatform.isMac -> "CloudStream for macOS"
        else -> "CloudStream for Linux"
    }

    /** Donations from India (UPI and cards) */
    const val DONATE_URL = "https://razorpay.me/@lelouch11"

    /** Donations from anywhere else: Buy Me a Coffee takes international cards */
    const val DONATE_INTL_URL = "https://buymeacoffee.com/lelouchcodes11"

    val version: String = BuildConfig.DESKTOP_VERSION

    /** 0.x versions and suffixed builds (e.g. 1.5.0-beta.1) are pre-releases */
    val isPreRelease: Boolean get() = version.startsWith("0.") || version.contains('-')
}
