package androidx.webkit

import android.content.Context
import android.content.pm.PackageInfo
import android.webkit.WebView

/**
 * Compatibility shim for AndroidX WebKit `ScriptHandler`.
 */
fun interface ScriptHandler {
    fun remove()
}

/**
 * Compatibility shim for AndroidX WebKit `WebViewFeature`.
 */
object WebViewFeature {
    const val VISUAL_STATE_CALLBACK = "VISUAL_STATE_CALLBACK"
    const val OFF_SCREEN_PRERASTER = "OFF_SCREEN_PRERASTER"
    const val SAFE_BROWSING_ENABLE = "SAFE_BROWSING_ENABLE"
    const val START_SAFE_BROWSING = "START_SAFE_BROWSING"
    const val RECEIVE_WEB_RESOURCE_ERROR = "RECEIVE_WEB_RESOURCE_ERROR"
    const val RECEIVE_HTTP_ERROR = "RECEIVE_HTTP_ERROR"
    const val SHOULD_OVERRIDE_WITH_REDIRECTS = "SHOULD_OVERRIDE_WITH_REDIRECTS"
    const val DOCUMENT_START_SCRIPT = "DOCUMENT_START_SCRIPT"
    const val MUTE_AUDIO = "MUTE_AUDIO"
    const val WEB_MESSAGE_LISTENER = "WEB_MESSAGE_LISTENER"
    const val FORCE_DARK = "FORCE_DARK"
    const val ALGORITHMIC_DARKENING = "ALGORITHMIC_DARKENING"

    @JvmStatic
    fun isFeatureSupported(feature: String): Boolean = when (feature) {
        DOCUMENT_START_SCRIPT,
        MUTE_AUDIO,
        RECEIVE_WEB_RESOURCE_ERROR,
        RECEIVE_HTTP_ERROR,
        SHOULD_OVERRIDE_WITH_REDIRECTS,
        VISUAL_STATE_CALLBACK,
        -> true
        else -> false
    }
}

/**
 * Compatibility shim for AndroidX WebKit `WebViewCompat`.
 */
object WebViewCompat {
    @JvmStatic
    fun addDocumentStartJavaScript(
        webView: WebView,
        script: String,
        allowedOriginRules: Set<String>,
    ): ScriptHandler {
        val remover = webView.addDocumentStartScript(script, allowedOriginRules)
        return ScriptHandler { remover() }
    }

    @JvmStatic
    fun setAudioMuted(webView: WebView, mute: Boolean) {
        webView.setAudioMuted(mute)
    }

    @JvmStatic
    fun isAudioMuted(webView: WebView): Boolean = webView.isAudioMuted()

    @JvmStatic
    fun getCurrentWebViewPackage(context: Context): PackageInfo? = WebView.getCurrentWebViewPackage()
}
