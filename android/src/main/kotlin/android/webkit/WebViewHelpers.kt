package android.webkit

import android.net.Uri
import java.nio.charset.Charset
import java.util.Base64
import java.util.UUID

internal data class DecodedWebData(
    val mimeType: String,
    val charsetName: String?,
    val contentType: String,
    val bytes: ByteArray,
)

/**
 * Shared payload encoder/decoder for [WebView.loadData], [WebView.loadDataWithBaseURL],
 * [WebView2Engine], and [JcefWebViewEngine].
 */
internal object WebViewDataPayload {
    fun resolveCharset(encoding: String?): Charset {
        val trimmed = encoding?.trim()
        if (trimmed.isNullOrEmpty()) return Charsets.UTF_8
        return runCatching { Charset.forName(trimmed) }.getOrDefault(Charsets.UTF_8)
    }

    fun isBase64Encoding(encoding: String?): Boolean =
        "base64".equals(encoding?.trim(), ignoreCase = true)

    fun toDataUrl(data: String, mimeType: String?, encoding: String?): String {
        val mime = mimeType?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() } ?: "text/html"
        return if (isBase64Encoding(encoding)) {
            val normalized = data.filterNot { it.isWhitespace() }
            "data:$mime;base64,$normalized"
        } else {
            val encoded = Base64.getEncoder().encodeToString(data.toByteArray(Charsets.UTF_8))
            "data:$mime;charset=utf-8;base64,$encoded"
        }
    }

    fun decode(data: String, mimeType: String?, encoding: String?): DecodedWebData {
        val rawMime = mimeType?.trim()?.takeIf { it.isNotEmpty() } ?: "text/html"
        val baseMime = rawMime.substringBefore(';').trim().ifEmpty { "text/html" }
        if (isBase64Encoding(encoding)) {
            val bytes = runCatching { Base64.getMimeDecoder().decode(data) }
                .getOrElse { data.toByteArray(Charsets.UTF_8) }
            return DecodedWebData(
                mimeType = baseMime,
                charsetName = null,
                contentType = rawMime,
                bytes = bytes,
            )
        }
        val charset = resolveCharset(encoding)
        val charsetName = charset.name()
        val contentType = if (rawMime.contains("charset=", ignoreCase = true)) {
            rawMime
        } else {
            "$rawMime; charset=$charsetName"
        }
        return DecodedWebData(
            mimeType = baseMime,
            charsetName = charsetName,
            contentType = contentType,
            bytes = data.toByteArray(charset),
        )
    }
}

/**
 * Synthetic HTTPS origin for inline `data:text/html` pages so synchronous XMLHttpRequest calls
 * to the page's `@JavascriptInterface` bridge work on both WebView2 and JCEF while preserving
 * fail-closed `PrivateNetworkGuard` enforcement.
 */
internal class InlineHtmlPage(
    val origin: String,
    val dataUrl: String,
    val mimeType: String,
    val charsetName: String?,
    val contentType: String,
    val bytes: ByteArray,
) {
    val documentUrl: String = "$origin/document"
    val bridgePrefix: String = "$origin/__cs_bridge"

    fun isBridgeRequest(url: String, browserId: Any): Boolean =
        url.startsWith("$bridgePrefix/$browserId/")

    fun toCanonicalBridgeUrl(url: String): String =
        JsBridge.ORIGIN + url.removePrefix(bridgePrefix)

    companion object {
        const val HOST_SUFFIX = ".cloudstream-inline.invalid"
        private val INLINE_HTML = Regex("text/html(?:;\\s*charset=([A-Za-z0-9._-]+))?(;\\s*base64)?", RegexOption.IGNORE_CASE)

        fun parse(url: String): InlineHtmlPage? {
            if (!url.startsWith("data:", ignoreCase = true)) return null
            val comma = url.indexOf(',')
            if (comma < 5) return null
            val format = INLINE_HTML.matchEntire(url.substring(5, comma).trim()) ?: return null
            val rawCharset = format.groupValues[1].ifBlank { null }
            val isBase64 = format.groupValues[2].isNotEmpty()
            val body = url.substring(comma + 1)
            val charset = WebViewDataPayload.resolveCharset(rawCharset)
            val bytes = if (isBase64) {
                runCatching { Base64.getMimeDecoder().decode(body) }.getOrNull() ?: return null
            } else {
                Uri.decode(body).toByteArray(charset)
            }
            val charsetName = if (isBase64 && rawCharset == null) null else charset.name()
            val contentType = if (charsetName != null) "text/html; charset=$charsetName" else "text/html"
            val origin = "https://${UUID.randomUUID()}$HOST_SUFFIX"
            return InlineHtmlPage(
                origin = origin,
                dataUrl = url,
                mimeType = "text/html",
                charsetName = charsetName,
                contentType = contentType,
                bytes = bytes,
            )
        }
    }
}

/**
 * Shared reflection checks for [WebChromeClient] overrides across WebView2 and RemoteEngine.
 */
internal object WebChromeClientCompat {
    fun overridesConsoleMessage(client: WebChromeClient?): Boolean {
        if (client == null) return false
        return isOverridden(client, "onConsoleMessage", ConsoleMessage::class.java) ||
            isOverridden(
                client,
                "onConsoleMessage",
                String::class.java,
                Int::class.javaPrimitiveType!!,
                String::class.java,
            )
    }

    private fun isOverridden(client: WebChromeClient, name: String, vararg types: Class<*>): Boolean = try {
        client.javaClass.getMethod(name, *types).declaringClass != WebChromeClient::class.java
    } catch (_: NoSuchMethodException) {
        false
    }
}
