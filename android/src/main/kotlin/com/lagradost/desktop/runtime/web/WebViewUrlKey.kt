package com.lagradost.desktop.runtime.web

import java.net.IDN
import java.net.URI
import java.util.Locale

/**
 * Canonicalizes HTTP/HTTPS URLs so caller-provided URLs match the normalized URLs Chromium and
 * WebView2 pass back to interception callbacks (trailing slash on bare origins, lowercased
 * scheme/host, Punycode IDN hosts, stripped default ports, resolved dot segments, no #fragment).
 *
 * Non-HTTP URLs and malformed strings fall back to the trimmed raw string without throwing.
 */
internal object WebViewUrlKey {

    fun canonicalize(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return trimmed

        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return trimmed
        if (scheme != "http" && scheme != "https") return trimmed

        val authority = extractAuthority(uri) ?: return trimmed
        val normalizedHost = normalizeHost(authority.host) ?: return trimmed
        val effectivePort = when {
            authority.port < 0 -> -1
            scheme == "http" && authority.port == 80 -> -1
            scheme == "https" && authority.port == 443 -> -1
            else -> authority.port
        }

        val normalizedPath = normalizePath(uri.rawPath)
        val rawQuery = uri.rawQuery

        return buildString(trimmed.length + 1) {
            append(scheme)
            append("://")
            if (authority.rawUserInfo != null) {
                append(authority.rawUserInfo)
                append('@')
            }
            append(normalizedHost)
            if (effectivePort >= 0) {
                append(':')
                append(effectivePort)
            }
            append(normalizedPath)
            if (rawQuery != null) {
                append('?')
                append(rawQuery)
            }
        }
    }

    private data class Authority(val rawUserInfo: String?, val host: String, val port: Int)

    private fun extractAuthority(uri: URI): Authority? {
        val uriHost = uri.host
        if (uriHost != null) {
            return Authority(uri.rawUserInfo, uriHost, uri.port)
        }
        val rawAuthority = uri.rawAuthority ?: return null
        val atIdx = rawAuthority.lastIndexOf('@')
        val rawUserInfo = if (atIdx >= 0) rawAuthority.substring(0, atIdx) else null
        val hostPort = if (atIdx >= 0) rawAuthority.substring(atIdx + 1) else rawAuthority
        if (hostPort.isEmpty()) return null

        if (hostPort.startsWith("[")) {
            val closeBracket = hostPort.indexOf(']')
            if (closeBracket < 0) return null
            val host = hostPort.substring(0, closeBracket + 1)
            val rest = hostPort.substring(closeBracket + 1)
            val port = when {
                rest.isEmpty() || rest == ":" -> -1
                rest.startsWith(":") -> rest.substring(1).toIntOrNull()?.takeIf { it in 0..65535 } ?: return null
                else -> return null
            }
            return Authority(rawUserInfo, host, port)
        }

        val colonIdx = hostPort.lastIndexOf(':')
        val host: String
        val port: Int
        if (colonIdx >= 0) {
            host = hostPort.substring(0, colonIdx)
            val portStr = hostPort.substring(colonIdx + 1)
            port = if (portStr.isEmpty()) -1 else portStr.toIntOrNull()?.takeIf { it in 0..65535 } ?: return null
        } else {
            host = hostPort
            port = -1
        }
        if (host.isEmpty()) return null
        return Authority(rawUserInfo, host, port)
    }

    private fun normalizeHost(host: String): String? {
        if (host.isEmpty()) return null
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.lowercase(Locale.ROOT)
        }
        val ascii = runCatching { IDN.toASCII(host) }.getOrNull() ?: return null
        if (ascii.isEmpty()) return null
        return ascii.lowercase(Locale.ROOT)
    }

    /**
     * RFC 3986 remove_dot_segments with an empty path normalized to "/".
     * Preserves percent-encoding in [rawPath] and clamps ".." at root "/".
     */
    private fun normalizePath(rawPath: String?): String {
        if (rawPath.isNullOrEmpty()) return "/"
        var input: String = rawPath
        val output = ArrayList<String>()
        while (input.isNotEmpty()) {
            when {
                input.startsWith("../") -> input = input.substring(3)
                input.startsWith("./") -> input = input.substring(2)
                input.startsWith("/./") -> input = "/" + input.substring(3)
                input == "/." -> input = "/"
                input.startsWith("/../") -> {
                    input = "/" + input.substring(4)
                    if (output.isNotEmpty()) output.removeAt(output.lastIndex)
                }
                input == "/.." -> {
                    input = "/"
                    if (output.isNotEmpty()) output.removeAt(output.lastIndex)
                }
                input == "." || input == ".." -> input = ""
                else -> {
                    val nextSlash = input.indexOf('/', startIndex = if (input.startsWith("/")) 1 else 0)
                    if (nextSlash < 0) {
                        output.add(input)
                        input = ""
                    } else {
                        output.add(input.substring(0, nextSlash))
                        input = input.substring(nextSlash)
                    }
                }
            }
        }
        val result = output.joinToString("")
        return if (result.isEmpty()) "/" else result
    }
}
