package com.lagradost.desktop

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.desktop.player.ExternalPlayers
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DesktopPlatformUriValidationTest {

    private fun testLink(url: String): ExtractorLink = runBlocking {
        newExtractorLink("untrusted-ext", "demo", url, ExtractorLinkType.VIDEO)
    }

    @Test
    fun openExternalBrowserRejectsNonHttpSchemesAndMalformedUris() {
        val rejected = listOf(
            "file:///tmp/inert-scheme-marker.txt",
            "file://localhost/etc/passwd",
            "inert-scheme://marker-host/path",
            "javascript:alert(1)",
            "\\\\host\\share\\file.exe",
            "ms-windows-store://pdp/?productid=9P9ZH5FL1BFK",
            "mailto:user@example.com",
            "data:text/html,<script>alert(1)</script>",
            "ftp://example.com/file.zip",
            "",
            "   ",
            "http:///etc/passwd",
            "https://",
            "http:example.com",
            "http://example.com/bad path",
            "https://example.com/path\r\ninjected",
            "https://example.com/path\n",
            "https://example.com/path\u0000",
            "\u0000https://example.com",
            "not a url at all",
        )
        for (url in rejected) {
            assertNull(DesktopPlatform.parseHttpUri(url), "parseHttpUri should reject: $url")
            assertFalse(DesktopPlatform.openExternalBrowser(url), "openExternalBrowser should return false for: $url")
        }
    }

    @Test
    fun openInBrowserRejectsUntrustedNonHttpExtractorLinks() {
        val rejected = listOf(
            "file:///tmp/inert-scheme-marker.txt",
            "inert-scheme://marker-host/path",
            "javascript:alert(1)",
            "\\\\host\\share\\file.exe",
            "https://example.com/bad\r\nheader",
        )
        for (url in rejected) {
            val outcome = ExternalPlayers.openInBrowser(testLink(url))
            assertFalse(outcome.ok, "openInBrowser should fail for: $url")
        }
    }

    @Test
    fun parseHttpUriAcceptsAndNormalizesValidHttpAndHttpsUrls() {
        val plain = DesktopPlatform.parseHttpUri("https://example.com/watch?v=123#t=10")
        assertNotNull(plain)
        assertEquals("https://example.com/watch?v=123#t=10", plain.toASCIIString())

        val trimmed = DesktopPlatform.parseHttpUri("  http://example.com:8080/path  ")
        assertNotNull(trimmed)
        assertEquals("http://example.com:8080/path", trimmed.toASCIIString())

        val upperScheme = DesktopPlatform.parseHttpUri("HTTPS://EXAMPLE.COM/page")
        assertNotNull(upperScheme)
        assertEquals("HTTPS://EXAMPLE.COM/page", upperScheme.toASCIIString())

        val ipv6 = DesktopPlatform.parseHttpUri("http://[::1]:8080/status")
        assertNotNull(ipv6)
        assertEquals("[::1]", ipv6.host)

        val nonAscii = DesktopPlatform.parseHttpUri("https://example.com/café")
        assertNotNull(nonAscii)
        assertEquals("https://example.com/caf%C3%A9", nonAscii.toASCIIString())

        val energyStore = DesktopPlatform.parseHttpUri(ExternalPlayers.ENERGY_STORE)
        assertNotNull(energyStore)
        assertEquals("https://apps.microsoft.com/detail/9P9ZH5FL1BFK", energyStore.toASCIIString())
    }

    @Test
    fun parseMailtoUriAcceptsValidMailtoAndRejectsInvalid() {
        val valid = DesktopPlatform.parseMailtoUri("  mailto:support@example.com?subject=Hello  ")
        assertNotNull(valid)
        assertEquals("mailto:support@example.com?subject=Hello", valid.toASCIIString())

        assertNull(DesktopPlatform.parseMailtoUri("mailto:"))
        assertNull(DesktopPlatform.parseMailtoUri("mailto:support@example.com\r\n"))
        assertNull(DesktopPlatform.parseMailtoUri("https://example.com"))
        assertNull(DesktopPlatform.parseMailtoUri("file:///tmp/test.txt"))
    }
}
