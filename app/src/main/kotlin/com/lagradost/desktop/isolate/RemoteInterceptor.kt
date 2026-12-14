package com.lagradost.desktop.isolate

import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.desktop.net.PrivateNetworkBlockedException
import com.lagradost.desktop.net.PrivateNetworkHttp
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import java.util.Base64

/**
 * The video interceptor of an extension that runs in the sandbox (`MainAPI.getVideoInterceptor`: code that changes the requests of a video or answers some of
 * them itself). The player's proxies run it like any other interceptor, but it does not go on to the network: the request goes to the sandbox, where the
 * extension's own interceptor runs around a request that the sandbox makes, and the answer (status, headers, then the body piece by piece, on request) comes
 * back as the response. The video never reaches the extension's code in this process.
 */
class RemoteInterceptor(private val api: RemoteMainAPI, private val link: ExtractorLink) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val description = serializeRequest(request)
        val reply = runBlocking { api.callHost("interceptOpen", 180_000, "link" to IsolationSerde.write(link, ExtractorLink::class.java), "request" to description) }
        val id = reply.get("id").asLong()
        IsolatedHost.onInterceptorOpened(id)
        try {
            val linkLoopbackOrigin = loopbackOriginOf(link.url)
            val finalUrlNode = reply.get("finalUrl")?.takeIf { !it.isNull }
            val finalRequest = if (finalUrlNode != null) {
                val validatedFinal = validateReportedUrl(finalUrlNode.asText(), linkLoopbackOrigin)
                request.newBuilder().url(validatedFinal).build()
            } else {
                request
            }

            var prior: Response? = null
            val priorNode = reply.get("priorResponses")
            if (priorNode != null && priorNode.isArray) {
                val limit = minOf(priorNode.size(), WorkerInterceptors.MAX_PRIOR_RESPONSES)
                for (i in 0 until limit) {
                    val hop = priorNode.get(i)
                    val hopUrlText = hop?.get("url")?.takeIf { !it.isNull && it.isTextual }?.asText()
                        ?: throw PrivateNetworkBlockedException("Blocked redirect hop with missing URL")
                    val validatedHopUrl = validateReportedUrl(hopUrlText, linkLoopbackOrigin)
                    val hopHeadersBuilder = Headers.Builder()
                    hop.get("setCookies")?.takeIf { it.isArray }?.take(64)?.forEach { cookieNode ->
                        if (cookieNode.isTextual) {
                            hopHeadersBuilder.addUnsafeNonAscii("Set-Cookie", cookieNode.asText())
                        }
                    }
                    prior = Response.Builder()
                        .request(Request.Builder().url(validatedHopUrl).build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(hop.get("code")?.asInt() ?: 302)
                        .message(hop.get("message")?.asText().orEmpty())
                        .headers(hopHeadersBuilder.build())
                        .priorResponse(prior)
                        .build()
                }
            }

            val headers = Headers.Builder().also { b -> reply.get("headers").forEach { pair -> b.addUnsafeNonAscii(pair.get(0).asText(), pair.get(1).asText()) } }.build()
            val length = reply.get("contentLength")?.asLong(-1) ?: -1
            return Response.Builder()
                .request(finalRequest)
                .protocol(Protocol.HTTP_1_1)
                .code(reply.get("code").asInt())
                .message(reply.get("message")?.asText().orEmpty())
                .headers(headers)
                .priorResponse(prior)
                .body(RemoteSource(api, id).buffer().asResponseBody(headers["Content-Type"]?.toMediaTypeOrNull(), length))
                .build()
        } catch (t: Throwable) {
            IsolatedHost.onInterceptorClosed(id)
            runCatching { runBlocking { api.callRaw("interceptClose", mapper.createObjectNode().put("id", id), 10_000) } }
            throw t
        }
    }

    internal companion object {
        private fun isLoopbackHost(host: String): Boolean {
            val h = host.lowercase().removePrefix("[").removeSuffix("]")
            return h == "localhost" || h == "::1" || h.startsWith("127.")
        }

        private fun loopbackOriginOf(url: String): HttpUrl? {
            val parsed = url.trim().toHttpUrlOrNull() ?: return null
            if (parsed.scheme != "http" && parsed.scheme != "https") return null
            return parsed.takeIf { isLoopbackHost(it.host) }
        }

        internal fun validateReportedUrl(rawUrl: String, linkLoopbackOrigin: HttpUrl?): HttpUrl {
            val httpUrl = rawUrl.trim().toHttpUrlOrNull()
                ?: throw PrivateNetworkBlockedException("Blocked invalid or non-HTTP worker URL")
            if (PrivateNetworkHttp.isAllowedHttpUrl(httpUrl)) return httpUrl
            if (linkLoopbackOrigin != null &&
                httpUrl.scheme == linkLoopbackOrigin.scheme &&
                httpUrl.host == linkLoopbackOrigin.host &&
                httpUrl.port == linkLoopbackOrigin.port
            ) {
                return httpUrl
            }
            throw PrivateNetworkBlockedException("Blocked private-network worker URL: ${httpUrl.host}")
        }

        fun serializeRequest(request: Request): com.fasterxml.jackson.databind.node.ObjectNode =
            mapper.createObjectNode().put("url", request.url.toString()).put("method", request.method).also { n ->
                n.set<com.fasterxml.jackson.databind.JsonNode>(
                    "headers",
                    mapper.createArrayNode().also { a ->
                        for (i in 0 until request.headers.size) {
                            a.add(mapper.createArrayNode().add(request.headers.name(i)).add(request.headers.value(i)))
                        }
                    },
                )
                request.body?.let { b ->
                    b.contentType()?.toString()?.let { n.put("contentType", it) }
                    val buffer = Buffer()
                    b.writeTo(buffer)
                    if (buffer.size <= 1_048_576) n.put("body", Base64.getEncoder().encodeToString(buffer.readByteArray()))
                }
            }
    }

    /**
     * The body of the answer: a piece of up to a megabyte is asked for when the player reads on, and handed out as the reader asks. The reader (okio) asks
     * for 8 KB at a time: a call per read made a 2 MB video segment ~250 calls to the sandbox (Kisskh: the first segment took more than 20 s).
     */
    private class RemoteSource(private val api: RemoteMainAPI, private val id: Long) : Source {
        private var done = false
        private var closed = false
        private val pending = Buffer()

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (closed) return -1
            if (pending.size == 0L) {
                if (done) return -1
                val reply = runBlocking { api.callRaw("interceptRead", mapper.createObjectNode().put("id", id).put("max", PIECE), 120_000) }
                if (reply.get("eof")?.asBoolean() == true) { done = true; return -1 }
                val bytes = reply.get("data")?.binaryValue() ?: Base64.getDecoder().decode(reply.get("data").asText())
                pending.write(bytes)
                if (reply.get("last")?.asBoolean() == true) done = true
            }
            return pending.read(sink, minOf(byteCount, pending.size))
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() {
            if (closed) return
            closed = true
            IsolatedHost.onInterceptorClosed(id)
            runCatching { runBlocking { api.callRaw("interceptClose", mapper.createObjectNode().put("id", id), 10_000) } }
        }

        private companion object {
            const val PIECE = 1_048_576
        }
    }
}
