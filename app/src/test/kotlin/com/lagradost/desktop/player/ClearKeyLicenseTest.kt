package com.lagradost.desktop.player

import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.sun.net.httpserver.HttpServer
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClearKeyLicenseTest {
    private val kidHex = "c94a85da7e44563f8f3a687b5bef641c"
    private val keyHex = "445450834250887830adbde7c75caa2b"
    private fun b64(hex: String) = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() })

    @Test
    fun aJwkSetGivesHexPairs() {
        val json = """{"keys":[{"kty":"oct","k":"${b64(keyHex)}","kid":"${b64(kidHex)}"}],"type":"temporary"}"""
        assertEquals(listOf(kidHex to keyHex), ClearKeyLicense.parse(json))
    }

    @Test
    fun aPlainMapAndAnArrayAreRead() {
        assertEquals(listOf(kidHex to keyHex), ClearKeyLicense.parse("""{"$kidHex":"$keyHex"}"""))
        assertEquals(listOf(kidHex to keyHex), ClearKeyLicense.parse("""[{"kid":"$kidHex","key":"$keyHex"}]"""))
        assertEquals(listOf("" to keyHex), ClearKeyLicense.parse("""{"key":"$keyHex"}"""))
    }

    @Test
    fun anAnswerWithoutKeysGivesNone() {
        assertTrue(ClearKeyLicense.parse("Access denied.").isEmpty())
        assertTrue(ClearKeyLicense.parse("""{"error":"no"}""").isEmpty())
        assertTrue(ClearKeyLicense.parse("""{"keys":[]}""").isEmpty())
    }

    @Test
    fun theManifestNamesItsKeyIds() {
        val mpd = """<ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc" cenc:default_KID="C94A85DA-7E44-563F-8F3A-687B5BEF641C"/><ContentProtection cenc:default_KID="c94a85da-7e44-563f-8f3a-687b5bef641c"/>"""
        assertEquals(listOf(kidHex), ClearKeyLicense.manifestKids(mpd))
        assertEquals("""{"kids":["${b64(kidHex)}"],"type":"temporary"}""", ClearKeyLicense.requestBody(listOf(kidHex)))
    }

    @Test
    fun fetchAsksTheWayThePhoneDoes() {
        var posted: String? = null
        var referer: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/m.mpd") { ex ->
            val body = """<MPD><ContentProtection cenc:default_KID="C94A85DA-7E44-563F-8F3A-687B5BEF641C"/></MPD>""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        server.createContext("/license") { ex ->
            posted = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            referer = ex.requestHeaders.getFirst("Referer")
            val body = """{"keys":[{"kty":"oct","k":"${b64(keyHex)}","kid":"${b64(kidHex)}"}],"type":"temporary"}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        server.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val keys = ClearKeyLicense.fetch("$base/license?id=1", "$base/m.mpd", mapOf("Referer" to "https://watch.example/"), OkHttpClient())
            assertEquals(listOf(kidHex to keyHex), keys)
            assertEquals("""{"kids":["${b64(kidHex)}"],"type":"temporary"}""", posted)
            assertEquals("https://watch.example/", referer)
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            server.stop(0)
        }
    }

    @Test
    fun aRefusedServerGivesNone() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/license") { ex -> ex.sendResponseHeaders(403, -1); ex.close() }
        server.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            assertTrue(ClearKeyLicense.fetch("http://127.0.0.1:${server.address.port}/license", null, emptyMap(), OkHttpClient()).isEmpty())
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            server.stop(0)
        }
    }

    @Test
    fun fetchBlocksLoopbackAndNonHttpUrlsByDefault() {
        val hits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            hits.incrementAndGet()
            val body = """{"keys":[{"kty":"oct","k":"${b64(keyHex)}","kid":"${b64(kidHex)}"}],"type":"temporary"}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = emptySet()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val keys = ClearKeyLicense.fetch(
                "$base/license",
                "$base/m.mpd",
                mapOf("X-Canary" to "clearkey-ssrf-test"),
                OkHttpClient(),
            )
            assertTrue(keys.isEmpty(), "Expected loopback ClearKey fetch to return no keys")
            assertEquals(0, hits.get(), "Loopback server must receive 0 requests by default")

            val fileKeys = ClearKeyLicense.fetch(
                "file:///etc/hosts",
                "file:///etc/hosts",
                emptyMap(),
                OkHttpClient(),
            )
            assertTrue(fileKeys.isEmpty(), "Expected file:// ClearKey fetch to return no keys")
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            server.stop(0)
        }
    }

    @Test
    fun fetchBlocksRedirectsToLoopbackTargets() {
        val canaryHits = AtomicInteger(0)
        val canary = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        canary.createContext("/") { ex ->
            canaryHits.incrementAndGet()
            val body = """{"keys":[{"kty":"oct","k":"${b64(keyHex)}","kid":"${b64(kidHex)}"}],"type":"temporary"}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        canary.start()

        val redirectHits = AtomicInteger(0)
        val redirectServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        redirectServer.createContext("/") { ex ->
            redirectHits.incrementAndGet()
            ex.responseHeaders.add("Location", "http://127.0.0.1:${canary.address.port}/redirected")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        redirectServer.start()

        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("public-redirect.example")
        try {
            val client = OkHttpClient.Builder()
                .dns(Dns { host ->
                    if (host.equals("public-redirect.example", ignoreCase = true)) {
                        listOf(InetAddress.getByName("127.0.0.1"))
                    } else {
                        Dns.SYSTEM.lookup(host)
                    }
                })
                .build()
            val base = "http://public-redirect.example:${redirectServer.address.port}"
            val keys = ClearKeyLicense.fetch(
                "$base/license",
                "$base/m.mpd",
                mapOf("X-Canary" to "clearkey-redirect-test"),
                client,
            )
            assertTrue(keys.isEmpty(), "Expected redirected ClearKey fetch to return no keys")
            assertTrue(redirectHits.get() > 0, "Initial request should reach the redirect server")
            assertEquals(0, canaryHits.get(), "Loopback redirect target must receive 0 requests")
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            redirectServer.stop(0)
            canary.stop(0)
        }
    }

    @Test
    fun shouldFetchClearKeyLicenseHandlesEmptyAndWhitespaceKeys() {
        val emptyKeyLink = kotlinx.coroutines.runBlocking {
            com.lagradost.cloudstream3.utils.newDrmExtractorLink(
                "test", "Empty Key", "https://cdn.example/live.mpd",
                com.lagradost.cloudstream3.utils.ExtractorLinkType.DASH,
                com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID,
            ) {
                key = ""
                licenseUrl = "https://lic.example/ck"
            }
        }
        val blankKeyLink = kotlinx.coroutines.runBlocking {
            com.lagradost.cloudstream3.utils.newDrmExtractorLink(
                "test", "Blank Key", "https://cdn.example/live.mpd",
                com.lagradost.cloudstream3.utils.ExtractorLinkType.DASH,
                com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID,
            ) {
                key = "   "
                licenseUrl = "https://lic.example/ck"
            }
        }
        val inlineKeyLink = kotlinx.coroutines.runBlocking {
            com.lagradost.cloudstream3.utils.newDrmExtractorLink(
                "test", "Inline Key", "https://cdn.example/live.mpd",
                com.lagradost.cloudstream3.utils.ExtractorLinkType.DASH,
                com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID,
            ) {
                key = keyHex
                licenseUrl = "https://lic.example/ck"
            }
        }
        assertTrue(MpvPlayer.shouldFetchClearKeyLicense(emptyKeyLink))
        assertTrue(MpvPlayer.shouldFetchClearKeyLicense(blankKeyLink))
        kotlin.test.assertFalse(MpvPlayer.shouldFetchClearKeyLicense(inlineKeyLink))
        kotlin.test.assertFalse(MpvPlayer.shouldFetchClearKeyLicense(null))
    }

    @Test
    fun fetchSendsExplicitKidWhenManifestUrlIsNull() {
        var posted: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/license") { ex ->
            posted = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val body = """{"keys":[{"kty":"oct","k":"${b64(keyHex)}","kid":"${b64(kidHex)}"}],"type":"temporary"}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val keys = ClearKeyLicense.fetch(
                licenseUrl = "http://127.0.0.1:${server.address.port}/license",
                manifestUrl = null,
                headers = emptyMap(),
                client = OkHttpClient(),
                explicitKid = kidHex,
            )
            assertEquals(listOf(kidHex to keyHex), keys)
            assertEquals("""{"kids":["${b64(kidHex)}"],"type":"temporary"}""", posted)
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            server.stop(0)
        }
    }

    @Test
    fun buildDemuxerLavfOptionsUsesNativePluralKeysOnWindowsAndOmitsThemOnLinux() {
        val byKid = listOf(kidHex to keyHex, "0123456789abcdef0123456789abcdef" to "fedcba9876543210fedcba9876543210")
        val winOpts = MpvPlayer.buildDemuxerLavfOptions(keyHex, byKid, isWindows = true, proxyDecrypt = false)
        assertTrue(winOpts.contains("cenc_decryption_keys="), winOpts)
        assertTrue(winOpts.contains("decryption_keys="), winOpts)

        val linuxProxyOpts = MpvPlayer.buildDemuxerLavfOptions(keyHex, byKid, isWindows = false, proxyDecrypt = true)
        kotlin.test.assertFalse(linuxProxyOpts.contains("decryption_key"), linuxProxyOpts)
        kotlin.test.assertFalse(linuxProxyOpts.contains("decryption_keys"), linuxProxyOpts)

        val linuxSingleOpts = MpvPlayer.buildDemuxerLavfOptions(keyHex, byKid, isWindows = false, proxyDecrypt = false)
        assertTrue(linuxSingleOpts.contains("decryption_key=$keyHex"), linuxSingleOpts)
        kotlin.test.assertFalse(linuxSingleOpts.contains("decryption_keys="), linuxSingleOpts)
        kotlin.test.assertFalse(linuxSingleOpts.contains("cenc_decryption_keys="), linuxSingleOpts)
    }

    @Test
    fun cacheKeyIsolatesChannelsSharingLicenseUrl() {
        ClearKeyLicense.clearCache()
        try {
            val sharedLicense = "https://lic.example/clearkey"
            val keysA = listOf("11111111111111111111111111111111" to "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
            val keysB = listOf("22222222222222222222222222222222" to "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
            val keysC = listOf("33333333333333333333333333333333" to "cccccccccccccccccccccccccccccccc")
            val keysD = listOf("44444444444444444444444444444444" to "dddddddddddddddddddddddddddddddd")

            val keyA = ClearKeyLicense.cacheKey(
                licenseUrl = sharedLicense,
                manifestUrl = "https://cdn.example/chA/live.mpd",
                explicitKid = "11111111111111111111111111111111",
                keyRequestParameters = mapOf("X-Channel" to "A"),
                headers = mapOf("Authorization" to "Bearer tokA", "Cookie" to "sid=1"),
            )
            val keyB = ClearKeyLicense.cacheKey(
                licenseUrl = sharedLicense,
                manifestUrl = "https://cdn.example/chB/live.mpd",
                explicitKid = "11111111111111111111111111111111",
                keyRequestParameters = mapOf("X-Channel" to "A"),
                headers = mapOf("Authorization" to "Bearer tokA", "Cookie" to "sid=1"),
            )
            val keyC = ClearKeyLicense.cacheKey(
                licenseUrl = sharedLicense,
                manifestUrl = "https://cdn.example/chA/live.mpd",
                explicitKid = "22222222222222222222222222222222",
                keyRequestParameters = mapOf("X-Channel" to "A"),
                headers = mapOf("Authorization" to "Bearer tokA", "Cookie" to "sid=1"),
            )
            val keyD = ClearKeyLicense.cacheKey(
                licenseUrl = sharedLicense,
                manifestUrl = "https://cdn.example/chA/live.mpd",
                explicitKid = "11111111111111111111111111111111",
                keyRequestParameters = mapOf("X-Channel" to "A"),
                headers = mapOf("Authorization" to "Bearer tokB", "Cookie" to "sid=1"),
            )

            ClearKeyLicense.remember(keyA, keysA)
            ClearKeyLicense.remember(keyB, keysB)
            ClearKeyLicense.remember(keyC, keysC)
            ClearKeyLicense.remember(keyD, keysD)

            assertEquals(keysA, ClearKeyLicense.cached(keyA))
            assertEquals(keysB, ClearKeyLicense.cached(keyB))
            assertEquals(keysC, ClearKeyLicense.cached(keyC))
            assertEquals(keysD, ClearKeyLicense.cached(keyD))

            // Invalidating one channel's composite key must not evict sibling channels
            ClearKeyLicense.invalidate(keyA)
            kotlin.test.assertNull(ClearKeyLicense.cached(keyA))
            assertEquals(keysB, ClearKeyLicense.cached(keyB))
            assertEquals(keysC, ClearKeyLicense.cached(keyC))
            assertEquals(keysD, ClearKeyLicense.cached(keyD))
        } finally {
            ClearKeyLicense.clearCache()
        }
    }

    @Test
    fun mpvPlayerClearKeyCacheKeyIsolatesSharedLicenseEndpoint() {
        val linkA = kotlinx.coroutines.runBlocking {
            com.lagradost.cloudstream3.utils.newDrmExtractorLink(
                "test", "Channel A", "https://cdn.example/chA.mpd",
                com.lagradost.cloudstream3.utils.ExtractorLinkType.DASH,
                com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID,
            ) {
                key = ""
                licenseUrl = "https://lic.example/shared"
                kid = kidHex
                keyRequestParameters = hashMapOf("X-Token" to "alpha")
            }
        }
        val linkB = kotlinx.coroutines.runBlocking {
            com.lagradost.cloudstream3.utils.newDrmExtractorLink(
                "test", "Channel B", "https://cdn.example/chB.mpd",
                com.lagradost.cloudstream3.utils.ExtractorLinkType.DASH,
                com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID,
            ) {
                key = ""
                licenseUrl = "https://lic.example/shared"
                kid = kidHex
                keyRequestParameters = hashMapOf("X-Token" to "alpha")
            }
        }
        val linkC = kotlinx.coroutines.runBlocking {
            com.lagradost.cloudstream3.utils.newDrmExtractorLink(
                "test", "Channel A Alt Token", "https://cdn.example/chA.mpd",
                com.lagradost.cloudstream3.utils.ExtractorLinkType.DASH,
                com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID,
            ) {
                key = ""
                licenseUrl = "https://lic.example/shared"
                kid = kidHex
                keyRequestParameters = hashMapOf("X-Token" to "beta")
            }
        }
        val kA = MpvPlayer.clearKeyCacheKey(linkA, mapOf("Cookie" to "a=1"))
        val kB = MpvPlayer.clearKeyCacheKey(linkB, mapOf("Cookie" to "a=1"))
        val kC = MpvPlayer.clearKeyCacheKey(linkC, mapOf("Cookie" to "a=1"))
        val kCookie = MpvPlayer.clearKeyCacheKey(linkA, mapOf("Cookie" to "a=2"))

        kotlin.test.assertNotNull(kA)
        kotlin.test.assertNotEquals(kA, kB)
        kotlin.test.assertNotEquals(kA, kC)
        kotlin.test.assertNotEquals(kA, kCookie)
    }

    private fun buildPsshBox(version: Int, kidsHex: List<String>, data: ByteArray = ByteArray(0)): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        // 8B header + 4B version/flags + 16B systemId + (if v1: 4B kidCount + 16B*kids) + 4B dataSize + data
        val total = 8 + 4 + 16 + (if (version >= 1) 4 + kidsHex.size * 16 else 0) + 4 + data.size
        fun writeU32(v: Int) {
            out.write((v ushr 24) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        writeU32(total)
        out.write("pssh".toByteArray(Charsets.ISO_8859_1))
        out.write(version and 0xFF)
        out.write(0); out.write(0); out.write(0)
        // ClearKey system ID: e2719d58-a985-b3c9-781a-b030af78d30e
        out.write(CencDecryptor.hexToBytes("e2719d58a985b3c9781ab030af78d30e")!!)
        if (version >= 1) {
            writeU32(kidsHex.size)
            for (k in kidsHex) out.write(CencDecryptor.hexToBytes(k)!!)
        }
        writeU32(data.size)
        out.write(data)
        return out.toByteArray()
    }

    @Test
    fun manifestKidsExtractsVersion1PsshKeyIdsWhenDefaultKidIsAbsent() {
        val kid1 = "0123456789abcdef0123456789abcdef"
        val kid2 = "fedcba9876543210fedcba9876543210"
        val psshV1B64 = java.util.Base64.getEncoder().encodeToString(buildPsshBox(1, listOf(kid1, kid2)))
        val psshV0B64 = java.util.Base64.getEncoder().encodeToString(buildPsshBox(0, emptyList(), ByteArray(16)))
        val mpd = """
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" xmlns:cenc="urn:mpeg:cenc:2013">
              <Period>
                <AdaptationSet>
                  <ContentProtection schemeIdUri="urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e">
                    <cenc:pssh>
                      $psshV1B64
                    </cenc:pssh>
                  </ContentProtection>
                  <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed">
                    <cenc:pssh>$psshV0B64</cenc:pssh>
                  </ContentProtection>
                  <ContentProtection schemeIdUri="urn:uuid:1077efec-c0b2-4d02-ace3-3c1e52e2fb4b">
                    <cenc:pssh>not-valid-base64!!!</cenc:pssh>
                  </ContentProtection>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        assertEquals(listOf(kid1, kid2), ClearKeyLicense.manifestKids(mpd))

        // When default_KID is also present, results are combined and deduplicated
        val combinedMpd = """
            <MPD>
              <ContentProtection cenc:default_KID="01234567-89AB-CDEF-0123-456789ABCDEF"/>
              <ContentProtection><cenc:pssh>$psshV1B64</cenc:pssh></ContentProtection>
            </MPD>
        """.trimIndent()
        assertEquals(listOf(kid1, kid2), ClearKeyLicense.manifestKids(combinedMpd))
    }
}
