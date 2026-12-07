package com.lagradost.desktop.net

import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NetProxyTest {
    @Test
    fun activeOneWayDownloadThroughConnectTunnelIsNotKilledByIdleClientDirection() {
        val originalTimeout = NetProxy.idleTimeoutMs
        NetProxy.idleTimeoutMs = 250
        val upstreamSawClientFinEarly = AtomicBoolean(false)
        val totalChunks = 8
        val chunkPayload = ByteArray(1024) { 0x42 }
        val upstreamServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            try {
                upstreamServer.accept().use { sock ->
                    val input = sock.getInputStream()
                    val req = ByteArray(64)
                    val n = input.read(req)
                    if (n <= 0) return@use
                    // Simulate a CDN/reverse proxy (Cloudflare/nginx/ALB) that aborts streaming if the client sends FIN mid-download.
                    val finWatcher = Thread {
                        try {
                            if (input.read() == -1) {
                                upstreamSawClientFinEarly.set(true)
                                runCatching { sock.close() }
                            }
                        } catch (_: Throwable) {
                        }
                    }.apply { isDaemon = true; start() }
                    val out = sock.getOutputStream()
                    for (i in 0 until totalChunks) {
                        Thread.sleep(100) // total 800 ms > idleTimeoutMs (250 ms) while client sends nothing
                        out.write(chunkPayload)
                        out.flush()
                    }
                    runCatching { sock.shutdownOutput() }
                    finWatcher.join(500)
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val proxyAddr = assertNotNull(NetProxy.address, "NetProxy should start")
            val proxyUri = URI(proxyAddr)
            Socket(proxyUri.host, proxyUri.port).use { client ->
                client.soTimeout = 5_000
                val out = client.getOutputStream()
                val input = BufferedInputStream(client.getInputStream())
                out.write("CONNECT 127.0.0.1:${upstreamServer.localPort} HTTP/1.1\r\nHost: 127.0.0.1:${upstreamServer.localPort}\r\n\r\n".toByteArray())
                out.flush()
                // Read 200 Connection Established headers
                val headerBuf = StringBuilder()
                while (!headerBuf.endsWith("\r\n\r\n")) {
                    val b = input.read()
                    assertTrue(b >= 0, "unexpected EOF before CONNECT response")
                    headerBuf.append(b.toChar())
                }
                assertTrue(headerBuf.startsWith("HTTP/1.1 200"), headerBuf.toString())

                // Send single request at t=0, then only read video bytes (never send again)
                out.write("GET /episode.mp4 HTTP/1.1\r\n\r\n".toByteArray())
                out.flush()

                val received = input.readAllBytes()
                assertFalse(upstreamSawClientFinEarly.get(), "NetProxy must not send TCP FIN on an actively streaming download")
                assertEquals(totalChunks * chunkPayload.size, received.size, "full stream should arrive without premature truncation")
            }
        } finally {
            NetProxy.idleTimeoutMs = originalTimeout
            runCatching { upstreamServer.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun completelyIdleTunnelClosesAfterIdleTimeout() {
        val originalTimeout = NetProxy.idleTimeoutMs
        NetProxy.idleTimeoutMs = 200
        val upstreamServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            try {
                upstreamServer.accept().use { sock ->
                    val input = sock.getInputStream()
                    val buf = ByteArray(64)
                    if (input.read(buf) <= 0) return@use
                    // Send 1 byte so first-byte tunnel check completes, then go completely silent
                    sock.getOutputStream().write(0x55)
                    sock.getOutputStream().flush()
                    // Wait until proxy closes the idle tunnel
                    while (input.read() != -1) { }
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val proxyAddr = assertNotNull(NetProxy.address, "NetProxy should start")
            val proxyUri = URI(proxyAddr)
            Socket(proxyUri.host, proxyUri.port).use { client ->
                client.soTimeout = 3_000
                val out = client.getOutputStream()
                val input = BufferedInputStream(client.getInputStream())
                out.write("CONNECT 127.0.0.1:${upstreamServer.localPort} HTTP/1.1\r\nHost: 127.0.0.1:${upstreamServer.localPort}\r\n\r\n".toByteArray())
                out.flush()
                val headerBuf = StringBuilder()
                while (!headerBuf.endsWith("\r\n\r\n")) {
                    val b = input.read()
                    assertTrue(b >= 0)
                    headerBuf.append(b.toChar())
                }
                out.write("HELLO".toByteArray())
                out.flush()
                assertEquals(0x55, input.read())
                // Both sides now silent: tunnel must close after ~200 ms instead of hanging until 3_000 ms client timeout
                assertEquals(-1, input.read(), "idle tunnel should close cleanly after idleTimeoutMs")
            }
        } finally {
            NetProxy.idleTimeoutMs = originalTimeout
            runCatching { upstreamServer.close() }
            serverThread.join(1_000)
        }
    }
}
