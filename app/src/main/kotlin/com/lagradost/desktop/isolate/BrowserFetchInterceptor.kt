package com.lagradost.desktop.isolate

import com.lagradost.cloudstream3.mapper
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * In the sandbox: a Cloudflare check that refuses a GET is passed on to the app's browser (see [BrowserFetch]), which has the handshake that the clearance belongs to, and the
 * request is answered with what the browser's page shows. Cloudflare accepts the clearance of a check passed in a browser for the first request of this client and refuses the
 * next ones, so an extension that did pass the check (AnimePahe) still got a 403 for its search. Any other answer is left as it is.
 */
internal object BrowserFetchInterceptor : Interceptor {
    internal const val FETCH_TIMEOUT_MS = com.lagradost.desktop.net.CheckWindow.ATTENDED_MS + 45_000L
    internal const val MAX_REQUEST_BODY_BYTES = 1_048_576L

    internal fun buildFetchPayload(request: okhttp3.Request): com.fasterxml.jackson.databind.node.ObjectNode? {
        val method = request.method.trim().uppercase(java.util.Locale.ROOT)
        if (method != "GET" && method != "POST") return null
        var bodyText: String? = null
        if (method == "POST") {
            val reqBody = request.body
            if (reqBody != null) {
                if (reqBody.isOneShot()) return null
                val declared = runCatching { reqBody.contentLength() }.getOrDefault(-1L)
                if (declared > MAX_REQUEST_BODY_BYTES) return null
                val buf = okio.Buffer()
                if (runCatching { reqBody.writeTo(buf) }.isFailure || buf.size > MAX_REQUEST_BODY_BYTES) return null
                bodyText = buf.readUtf8()
            }
        }
        val rawHeaders = LinkedHashMap<String, String>()
        for (i in 0 until request.headers.size) {
            val name = request.headers.name(i)
            if (!rawHeaders.containsKey(name)) rawHeaders[name] = request.headers.value(i)
        }
        val bodyContentType = request.body?.contentType()?.toString()
        if (bodyContentType != null && rawHeaders.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
            rawHeaders["Content-Type"] = bodyContentType
        }
        val safeHeaders = BrowserFetch.sanitizeHeaders(rawHeaders)
        val payload = mapper.createObjectNode()
            .put("url", request.url.toString())
            .put("method", method)
        if (safeHeaders.isNotEmpty()) {
            payload.set<com.fasterxml.jackson.databind.JsonNode>("headers", mapper.valueToTree(safeHeaders))
        }
        if (bodyText != null) {
            payload.put("body", bodyText)
        }
        return payload
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        val method = request.method.trim().uppercase(java.util.Locale.ROOT)
        if ((method != "GET" && method != "POST") || (response.code != 403 && response.code != 503)) return response
        if (response.header("Server")?.contains("cloudflare", ignoreCase = true) != true) return response
        val challenged = response.header("cf-mitigated").equals("challenge", ignoreCase = true) ||
            runCatching { response.peekBody(4096).string().let { it.contains("Just a moment", true) || it.contains("challenge-platform", true) || it.contains("cf-chl", true) } }.getOrDefault(false)
        if (!challenged) return response
        val payload = buildFetchPayload(request) ?: return response
        val reply = ExtensionWorker.askApp("fetch", payload, FETCH_TIMEOUT_MS) ?: return response
        // 0: the rules do not let the app open a page for this site; 403: no clearance came (the extension's own answer to that is better than an empty one)
        val code = reply.get("code")?.asInt() ?: 0
        if (code == 0 || code == 403 || code == 503) return response
        val type = reply.get("type")?.asText().orEmpty().ifBlank { "text/html" }
        val text = reply.get("text")?.asText().orEmpty()
        response.close()
        return Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(code).message(if (code == 200) "OK" else "from the browser")
            .header("Content-Type", type)
            .body(text.toResponseBody(type.toMediaTypeOrNull()))
            .build()
    }
}
