package com.lagradost.desktop.player

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MpvRecorderTest {
    @Test
    fun dashRecordingPassesResolvedInterceptorToDashProxy() {
        val hits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/episode.mpd") { ex ->
            if (ex.requestHeaders.getFirst("X-Rec-Auth") != "ok") {
                ex.sendResponseHeaders(403, -1)
                ex.close()
                return@createContext
            }
            hits.incrementAndGet()
            val body = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static"><Period/></MPD>""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.write(body)
            ex.close()
        }
        server.start()

        val sourceName = "MpvRecorderDashTestProvider"
        val provider = object : MainAPI() {
            override var name = sourceName
            override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor = Interceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("X-Rec-Auth", "ok").build())
            }
        }
        synchronized(APIHolder.allProviders) { APIHolder.allProviders.add(provider) }

        var wrapped: String? = null
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val link = runBlocking {
                newExtractorLink(sourceName, "Test DASH", "http://127.0.0.1:${server.address.port}/episode.mpd", ExtractorLinkType.DASH)
            }
            wrapped = MpvRecorder.proxyUrlFor(link)
            assertTrue(wrapped.contains("/d/"), "DASH link should be wrapped in DashProxy: $wrapped")

            OkHttpClient().newCall(Request.Builder().url(wrapped).build()).execute().use { r ->
                assertEquals(200, r.code)
            }
            assertEquals(1, hits.get(), "Resolved interceptor should be applied to DASH proxy requests")
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            VideoProxyRouter.cancel(wrapped)
            synchronized(APIHolder.allProviders) { APIHolder.allProviders.remove(provider) }
            server.stop(0)
        }
    }

    @Test
    fun recordRejectsLoopbackPrivateLinkLocalAndFileUrls() {
        val hits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { ex ->
            hits.incrementAndGet()
            ex.sendResponseHeaders(200, 0)
            ex.close()
        }
        server.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = emptySet()
        val outFile = java.io.File.createTempFile("mpv-recorder-test-", ".mkv")
        try {
            val blocked = listOf(
                "http://127.0.0.1:${server.address.port}/canary.mp4",
                "http://169.254.169.254/latest/meta-data/",
                "http://10.0.0.1/stream.m3u8",
                "file:///etc/passwd",
            )
            for (url in blocked) {
                val link = runBlocking { newExtractorLink("test", "Blocked", url, ExtractorLinkType.VIDEO) }
                val res = MpvRecorder.record(link, outFile, { _, _ -> }, { "stop" })
                kotlin.test.assertFalse(res.ok, "MpvRecorder.record must reject: $url")
                kotlin.test.assertNotNull(res.reason, "MpvRecorder.record must provide a failure reason for: $url")
            }
            assertEquals(0, hits.get(), "Canary server must receive 0 hits from MpvRecorder.record")
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            outFile.delete()
            server.stop(0)
        }
    }
}
