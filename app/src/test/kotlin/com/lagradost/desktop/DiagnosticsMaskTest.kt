package com.lagradost.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsMaskTest {
    @Test
    fun masksQueryAndPathSecrets() {
        val masked = Diagnostics.mask("GET https://example.com/get.php?username=me&password=mySecret123&token=abcXYZ")
        assertFalse(masked.contains("mySecret123"), masked)
        assertFalse(masked.contains("abcXYZ"), masked)
        assertTrue(masked.contains("password=…"), masked)
        assertTrue(masked.contains("token=…"), masked)
    }

    @Test
    fun masksStremioEncodedJsonAndDebridKeys() {
        val encoded = "manifest https://pengu.uk/%7B%22auth_token%22%3A%22W8zK1InQyHdLHpm5Tsk1mFKsyFlwlu-FblWFFSgVFIU%22%7D/manifest.json: timeout"
        val maskedEncoded = Diagnostics.mask(encoded)
        assertFalse(maskedEncoded.contains("W8zK1InQyHdLHpm5"), maskedEncoded)
        assertTrue(maskedEncoded.contains("pengu.uk"), maskedEncoded)

        val debrid = "https://torrentio.strem.fun/providers=yts|realdebrid=SUPERSECRETKEY123/stream/movie/tt1.json"
        val maskedDebrid = Diagnostics.mask(debrid)
        assertFalse(maskedDebrid.contains("SUPERSECRETKEY123"), maskedDebrid)
        assertTrue(maskedDebrid.contains("realdebrid=…/stream/movie/tt1.json"), maskedDebrid)

        val json = """{"auth_token":"secret_val_42","ok":true}"""
        val maskedJson = Diagnostics.mask(json)
        assertFalse(maskedJson.contains("secret_val_42"), maskedJson)
        assertTrue(maskedJson.contains("\"auth_token\":\"…\""), maskedJson)
    }

    @Test
    fun masksBasicAuthUrlsAndBearerHeaders() {
        val iptv = "Failed to open http://myuser:mypass99@tv.example.com:8080/live/123.m3u8"
        val maskedIptv = Diagnostics.mask(iptv)
        assertFalse(maskedIptv.contains("myuser"), maskedIptv)
        assertFalse(maskedIptv.contains("mypass99"), maskedIptv)
        assertTrue(maskedIptv.contains("http://…:…@tv.example.com:8080/live/123.m3u8"), maskedIptv)

        val bearer = "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig"
        val maskedBearer = Diagnostics.mask(bearer)
        assertFalse(maskedBearer.contains("eyJhbGci"), maskedBearer)
        assertEquals("Authorization: Bearer …", maskedBearer)
    }

    @Test
    fun leavesOrdinaryLinesUntouched() {
        val plain = "11-19 17:56:13.215 I MpvPlayer: timing: first frame 2407 ms after loadfile"
        assertEquals(plain, Diagnostics.mask(plain))
    }

    @Test
    fun masksSignInCodesAndCookieHeaders() {
        val redirect = Diagnostics.mask("opened cloudstreamapp://anilist?code=def50200a1b2c3&state=x")
        assertFalse(redirect.contains("def50200a1b2c3"), redirect)
        assertTrue(redirect.contains("?code=…&state=x"), redirect)
        // not an address: stays as it is
        assertEquals("the sandbox program ended (exit code=1)", Diagnostics.mask("the sandbox program ended (exit code=1)"))

        val cookie = Diagnostics.mask("--> GET https://site.example/x\nCookie: cf_clearance=abc123; PHPSESSID=zz9")
        assertFalse(cookie.contains("abc123"), cookie)
        assertFalse(cookie.contains("zz9"), cookie)
        assertTrue(cookie.contains("Cookie: …"), cookie)
        val apiKey = Diagnostics.mask("X-Api-Key: 0123456789abcdef")
        assertEquals("X-Api-Key: …", apiKey)
    }

    @Test
    fun everyLogLineIsMaskedBeforeItIsKept() {
        com.lagradost.desktop.runtime.LogBuffer.add(4, "MaskTest", "loading https://example.com/a.m3u8?token=SHOULD_NOT_STAY")
        val kept = com.lagradost.desktop.runtime.LogBuffer.snapshot().filter { it.contains("MaskTest") }
        assertTrue(kept.isNotEmpty())
        assertFalse(kept.any { it.contains("SHOULD_NOT_STAY") }, kept.joinToString("\n"))
    }
}
