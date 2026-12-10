package com.lagradost.desktop.net

import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.sun.net.httpserver.HttpServer
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CloudflarePassGuardTest {
    private var server: HttpServer? = null

    @AfterTest
    fun tearDown() {
        PrivateNetworkGuard.testAllowedHosts = emptySet()
        PrivateNetworkGuard.testResolver = null
        server?.stop(0)
        server = null
    }

    private fun startLoopbackServer(secretHits: AtomicInteger): HttpServer {
        val http = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        http.createContext("/secret") { ex ->
            secretHits.incrementAndGet()
            val body = "top-secret".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        http.createContext("/redirect") { ex ->
            ex.responseHeaders.add("Location", "http://127.0.0.1:${http.address.port}/secret")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        http.start()
        server = http
        return http
    }

    @Test
    fun publicClientRefusesDirectLoopbackConnection() {
        val hits = AtomicInteger(0)
        val http = startLoopbackServer(hits)
        val client = CloudflarePass.buildPublicClient(OkHttpClient.Builder().build())
        assertFailsWith<IOException> {
            client.newCall(Request.Builder().url("http://127.0.0.1:${http.address.port}/secret").build()).execute().close()
        }
        assertEquals(0, hits.get(), "Loopback server must never receive a request")
    }

    @Test
    fun publicClientRefusesDnsRebindingToLoopbackAtConnectTime() {
        val hits = AtomicInteger(0)
        val http = startLoopbackServer(hits)
        // Simulate a host whose DNS resolves to 127.0.0.1 at OkHttp connect time
        val reboundDns = Dns { hostname ->
            if (hostname == "rebind.example") {
                listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
            } else {
                Dns.SYSTEM.lookup(hostname)
            }
        }
        val base = OkHttpClient.Builder().dns(reboundDns).build()
        val client = CloudflarePass.buildPublicClient(base)
        assertFailsWith<IOException> {
            client.newCall(Request.Builder().url("http://rebind.example:${http.address.port}/secret").build()).execute().close()
        }
        assertEquals(0, hits.get(), "Rebound host must be refused before connecting to loopback")
    }

    @Test
    fun publicClientRefusesHttpRedirectToLoopback() {
        val hits = AtomicInteger(0)
        val http = startLoopbackServer(hits)
        // Allow only the initial hop's synthetic test hostname, NOT 127.0.0.1
        PrivateNetworkGuard.testAllowedHosts = setOf("initial-hop.test")
        val dns = Dns { hostname ->
            if (hostname == "initial-hop.test") {
                listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
            } else {
                Dns.SYSTEM.lookup(hostname)
            }
        }
        val base = OkHttpClient.Builder().followRedirects(true).dns(dns).build()
        val client = CloudflarePass.buildPublicClient(base)
        assertFailsWith<IOException> {
            client.newCall(Request.Builder().url("http://initial-hop.test:${http.address.port}/redirect").build()).execute().close()
        }
        assertEquals(0, hits.get(), "302 redirect to 127.0.0.1 must be refused before connecting")
    }

    @Test
    fun publicClientAllowsExplicitTestAllowedHost() {
        val hits = AtomicInteger(0)
        val http = startLoopbackServer(hits)
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        val client = CloudflarePass.buildPublicClient(OkHttpClient.Builder().build())
        client.newCall(Request.Builder().url("http://127.0.0.1:${http.address.port}/secret").build()).execute().use { r ->
            assertEquals(200, r.code)
        }
        assertEquals(1, hits.get())
    }
}
