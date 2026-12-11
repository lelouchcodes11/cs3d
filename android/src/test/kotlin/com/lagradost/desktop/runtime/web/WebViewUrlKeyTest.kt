package com.lagradost.desktop.runtime.web

import kotlin.test.Test
import kotlin.test.assertEquals

class WebViewUrlKeyTest {

    @Test
    fun canonicalizesBareOriginAndQuery() {
        assertEquals("https://example.com/", WebViewUrlKey.canonicalize("https://example.com"))
        assertEquals("http://example.com/", WebViewUrlKey.canonicalize("http://example.com"))
        assertEquals("https://example.com/?a=1&b=2", WebViewUrlKey.canonicalize("https://example.com?a=1&b=2"))
        assertEquals("https://example.com/", WebViewUrlKey.canonicalize("  https://example.com  "))
    }

    @Test
    fun lowercasesSchemeAndHostWhilePreservingPathAndQueryCase() {
        assertEquals(
            "https://example.com/Case/Path?Key=Val",
            WebViewUrlKey.canonicalize("HTTPS://Example.COM/Case/Path?Key=Val"),
        )
    }

    @Test
    fun stripsDefaultPortsAndKeepsNonDefaultPorts() {
        assertEquals("http://example.com/", WebViewUrlKey.canonicalize("http://example.com:80"))
        assertEquals("https://example.com/", WebViewUrlKey.canonicalize("https://example.com:443"))
        assertEquals("http://example.com:443/", WebViewUrlKey.canonicalize("http://example.com:443"))
        assertEquals("https://example.com:80/", WebViewUrlKey.canonicalize("https://example.com:80"))
        assertEquals("https://example.com:8443/api", WebViewUrlKey.canonicalize("https://Example.COM:8443/api"))
    }

    @Test
    fun stripsFragments() {
        assertEquals("https://example.com/", WebViewUrlKey.canonicalize("https://example.com#top"))
        assertEquals("https://example.com/a/b?x=1", WebViewUrlKey.canonicalize("https://example.com/a/b?x=1#section"))
    }

    @Test
    fun normalizesDotSegments() {
        assertEquals("https://example.com/b", WebViewUrlKey.canonicalize("https://example.com/a/../b"))
        assertEquals("https://example.com/a/b", WebViewUrlKey.canonicalize("https://example.com/a/./b"))
        assertEquals("https://example.com/a/", WebViewUrlKey.canonicalize("https://example.com/a/b/.."))
        assertEquals("https://example.com/a/", WebViewUrlKey.canonicalize("https://example.com/a/."))
        assertEquals("https://example.com/b", WebViewUrlKey.canonicalize("https://example.com/../../b"))
        assertEquals(
            "https://example.com/b?q=1",
            WebViewUrlKey.canonicalize("https://example.com/a/../b?q=1#frag"),
        )
    }

    @Test
    fun convertsNonAsciiHostsToPunycode() {
        assertEquals(
            "https://xn--bcher-kva.example/",
            WebViewUrlKey.canonicalize("https://bücher.example"),
        )
        assertEquals(
            "https://xn--bcher-kva.example/b",
            WebViewUrlKey.canonicalize("HTTPS://Bücher.EXAMPLE:443/a/../b#section"),
        )
        assertEquals(
            "http://xn--mller-kva.de:8080/test",
            WebViewUrlKey.canonicalize("http://MÜLLER.DE:8080/test"),
        )
        assertEquals(
            "https://xn--r8jz45g.jp/",
            WebViewUrlKey.canonicalize("https://例え.jp:443"),
        )
    }

    @Test
    fun canonicalizesIpv6Hosts() {
        assertEquals("http://[2001:db8::1]/test", WebViewUrlKey.canonicalize("HTTP://[2001:DB8::1]:80/test"))
        assertEquals("https://[::1]:8443/", WebViewUrlKey.canonicalize("https://[::1]:8443"))
    }

    @Test
    fun fallsBackSafelyForNonHttpAndMalformedUrls() {
        assertEquals("about:blank", WebViewUrlKey.canonicalize("  about:blank  "))
        assertEquals("data:text/html,<h1>Hi</h1>", WebViewUrlKey.canonicalize("data:text/html,<h1>Hi</h1>"))
        assertEquals("javascript:void(0)", WebViewUrlKey.canonicalize("javascript:void(0)"))
        assertEquals("file:///etc/hosts", WebViewUrlKey.canonicalize("file:///etc/hosts"))
        assertEquals("https://bad host/path", WebViewUrlKey.canonicalize("  https://bad host/path  "))
        assertEquals("http://example.com:notaport/a", WebViewUrlKey.canonicalize("http://example.com:notaport/a"))
        assertEquals("http://", WebViewUrlKey.canonicalize("http://"))
        assertEquals("", WebViewUrlKey.canonicalize("   "))
    }
}
