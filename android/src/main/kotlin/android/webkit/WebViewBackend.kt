package android.webkit

import android.view.MotionEvent
import com.lagradost.desktop.runtime.web.wv2.WebView2Runtime

/** The browser engine behind one android.webkit.WebView: WebView2 (Windows' own Edge engine), or bundled Chromium (JCEF) where it is missing */
internal interface WebViewBackend {
    val title: String?
    val progress: Int
    val originalUrl: String?
    val contentHeight: Int

    fun clientChanged()
    fun load(url: String, headers: Map<String, String>, postData: ByteArray?)
    fun loadDataAt(baseUrl: String, data: String, mime: String, encoding: String)
    fun reload()
    fun stopLoading()
    fun canGoBack(): Boolean
    fun canGoForward(): Boolean
    fun goBack()
    fun goForward()
    fun clearCache()
    fun clearStorage(origin: String?)
    fun find(text: String)
    fun findNext(forward: Boolean)
    fun clearMatches()
    fun evaluate(script: String, callback: ValueCallback<String>?)
    fun addJavascriptInterface(obj: Any, name: String)
    fun removeJavascriptInterface(name: String)
    fun dispatchMouse(event: MotionEvent)
    fun applyUserAgent(ua: String)
    fun layoutChanged()
    fun visibilityChanged()
    fun attachedChanged(isAttached: Boolean)
    fun uiComponent(): java.awt.Component?
    fun destroy()
    fun currentUrl(): String?

    /** The colour shown where the page draws nothing (WebView.setBackgroundColor; opaque colours only) */
    fun pageBackground(argb: Int) {}

    /** Registers a script to run at document start (matching `WebViewCompat.addDocumentStartJavaScript`). Returns a removal handle. */
    fun addDocumentStartScript(script: String, allowedOriginRules: Set<String>): () -> Unit = {}

    /** Sets per-view audio mute state (WebView2 launches muted globally via `--mute-audio`). */
    fun setAudioMuted(muted: Boolean) {}

    /** Returns whether this WebView's audio is muted. */
    fun isAudioMuted(): Boolean = true

    companion object {
        internal fun wrapDocumentStartScript(script: String, allowedOriginRules: Set<String>): String {
            if (allowedOriginRules.isEmpty() || "*" in allowedOriginRules) return script
            val rulesJson = org.json.JSONArray(allowedOriginRules.toList()).toString()
            return buildString {
                append("(function(){try{var o=(window.location&&window.location.origin)||'';var rs=")
                append(rulesJson)
                append(";var ok=false;for(var i=0;i<rs.length;i++){var r=String(rs[i]||'');if(r==='*'||r===o){ok=true;break;}if(r.indexOf('://*.')!==-1){var p=r.split('://*.');var pre=p[0]+'://';var suf='.'+p[1];if(o.indexOf(pre)===0&&o.length>pre.length+suf.length&&o.lastIndexOf(suf)===o.length-suf.length){ok=true;break;}}}if(!ok)return;}catch(_e){return;}\n")
                append(script)
                append("\n})();")
            }
        }
        fun create(view: WebView): WebViewBackend {
            // the extension sandbox: the page lives in the app
            RemoteBrowsers.factory?.let { factory ->
                val id = "r" + RemoteBrowsers.serial.incrementAndGet()
                factory.create(id, view)?.let { return RemoteEngine(view, it, id) }
            }
            WebBrowserGate.unavailable?.invoke()
            return if (WebView2Runtime.isAvailable) WebView2Engine(view) else JcefWebViewEngine(view)
        }
    }
}

/** Set in the extension sandbox process, which has no browser of its own (see [RemoteBrowsers]): called when the app cannot make a page for a view either (it tells the app which extension asked, and throws) */
object WebBrowserGate {
    @Volatile
    var unavailable: (() -> Unit)? = null
}
