package com.lagradost.desktop.net

import com.lagradost.desktop.runtime.LogBuffer
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NetProxyTest {
    private fun proxyAuthHeader(proxyUri: URI): String {
        val userInfo = assertNotNull(proxyUri.userInfo, "NetProxy.address must embed credentials")
        val encoded = Base64.getEncoder().encodeToString(userInfo.toByteArray(Charsets.UTF_8))
        return "Proxy-Authorization: Basic $encoded\r\n"
    }

    private fun sendRawRequest(proxyUri: URI, request: String): String {
        Socket(proxyUri.host, proxyUri.port).use { client ->
            client.soTimeout = 5_000
            val out = client.getOutputStream()
            out.write(request.toByteArray(Charsets.ISO_8859_1))
            out.flush()
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.ISO_8859_1))
            return reader.readLine() ?: ""
        }
    }

    @Test
    fun activeOneWayDownloadThroughConnectTunnelIsNotKilledByIdleClientDirection() {
        val originalTimeout = NetProxy.idleTimeoutMs
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        NetProxy.idleTimeoutMs = 250
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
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
            val authHeader = proxyAuthHeader(proxyUri)
            Socket(proxyUri.host, proxyUri.port).use { client ->
                client.soTimeout = 5_000
                val out = client.getOutputStream()
                val input = BufferedInputStream(client.getInputStream())
                out.write("CONNECT 127.0.0.1:${upstreamServer.localPort} HTTP/1.1\r\nHost: 127.0.0.1:${upstreamServer.localPort}\r\n$authHeader\r\n".toByteArray())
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
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            NetProxy.idleTimeoutMs = originalTimeout
            runCatching { upstreamServer.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun completelyIdleTunnelClosesAfterIdleTimeout() {
        val originalTimeout = NetProxy.idleTimeoutMs
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        NetProxy.idleTimeoutMs = 200
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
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
            val authHeader = proxyAuthHeader(proxyUri)
            Socket(proxyUri.host, proxyUri.port).use { client ->
                client.soTimeout = 3_000
                val out = client.getOutputStream()
                val input = BufferedInputStream(client.getInputStream())
                out.write("CONNECT 127.0.0.1:${upstreamServer.localPort} HTTP/1.1\r\nHost: 127.0.0.1:${upstreamServer.localPort}\r\n$authHeader\r\n".toByteArray())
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
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            NetProxy.idleTimeoutMs = originalTimeout
            runCatching { upstreamServer.close() }
            serverThread.join(1_000)
        }
    }

    private fun sendProxyRequest(rawRequest: String): String {
        val proxyAddr = assertNotNull(NetProxy.address, "NetProxy should start")
        val proxyUri = URI(proxyAddr)
        val authHeader = proxyAuthHeader(proxyUri)
        val authedRequest = if (rawRequest.contains("\r\n\r\n")) {
            rawRequest.replaceFirst("\r\n\r\n", "\r\n$authHeader\r\n")
        } else {
            rawRequest
        }
        Socket(proxyUri.host, proxyUri.port).use { client ->
            client.soTimeout = 5_000
            val out = client.getOutputStream()
            val input = BufferedInputStream(client.getInputStream())
            out.write(authedRequest.toByteArray(Charsets.ISO_8859_1))
            out.flush()
            val headerBuf = StringBuilder()
            while (!headerBuf.endsWith("\r\n\r\n")) {
                val b = input.read()
                if (b < 0) break
                headerBuf.append(b.toChar())
            }
            return headerBuf.toString()
        }
    }

    @Test
    fun rejectsUnauthenticatedAndInvalidCredentialRequestsWith407() {
        val canaryHit = AtomicBoolean(false)
        val canary = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val canaryThread = Thread {
            try {
                canary.accept().use { canaryHit.set(true) }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val proxyAddr = assertNotNull(NetProxy.address, "NetProxy should start")
            val proxyUri = URI(proxyAddr)
            val canaryPort = canary.localPort

            val unauthHttp = sendRawRequest(
                proxyUri,
                "GET http://127.0.0.1:$canaryPort/canary-http HTTP/1.1\r\nHost: 127.0.0.1:$canaryPort\r\nConnection: close\r\n\r\n",
            )
            assertTrue(unauthHttp.startsWith("HTTP/1.1 407"), "Expected 407 for unauthenticated HTTP GET, got: $unauthHttp")

            val unauthConnect = sendRawRequest(
                proxyUri,
                "CONNECT 127.0.0.1:$canaryPort HTTP/1.1\r\nHost: 127.0.0.1:$canaryPort\r\n\r\n",
            )
            assertTrue(unauthConnect.startsWith("HTTP/1.1 407"), "Expected 407 for unauthenticated CONNECT, got: $unauthConnect")

            val wrongToken = Base64.getEncoder().encodeToString("cs:wrongtoken".toByteArray(Charsets.UTF_8))
            val badAuthHttp = sendRawRequest(
                proxyUri,
                "GET http://127.0.0.1:$canaryPort/canary-http HTTP/1.1\r\nHost: 127.0.0.1:$canaryPort\r\nProxy-Authorization: Basic $wrongToken\r\nConnection: close\r\n\r\n",
            )
            assertTrue(badAuthHttp.startsWith("HTTP/1.1 407"), "Expected 407 for invalid credentials, got: $badAuthHttp")

            assertFalse(canaryHit.get(), "Unauthenticated or invalid-auth requests must never reach canary server")
        } finally {
            runCatching { canary.close() }
            canaryThread.join(1_000)
        }
    }

    @Test
    fun blocksPrivateLoopbackLinkLocalAndDnsRebindingRequests() {
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        val prevResolver = PrivateNetworkGuard.testResolver
        PrivateNetworkGuard.testAllowedHosts = emptySet()
        val canaryHits = AtomicInteger(0)
        val canary = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val acceptThread = Thread {
            while (!canary.isClosed) {
                val sock = try { canary.accept() } catch (_: Throwable) { break }
                canaryHits.incrementAndGet()
                runCatching { sock.close() }
            }
        }.apply { isDaemon = true; start() }
        try {
            val port = canary.localPort
            val connectLoopback = sendProxyRequest("CONNECT 127.0.0.1:$port HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n")
            assertTrue(connectLoopback.startsWith("HTTP/1.1 403"), "Expected 403 for CONNECT 127.0.0.1, got: $connectLoopback")

            val connectLocalhost = sendProxyRequest("CONNECT localhost:$port HTTP/1.1\r\nHost: localhost:$port\r\n\r\n")
            assertTrue(connectLocalhost.startsWith("HTTP/1.1 403"), "Expected 403 for CONNECT localhost, got: $connectLocalhost")

            val connectMetadata = sendProxyRequest("CONNECT 169.254.169.254:80 HTTP/1.1\r\nHost: 169.254.169.254:80\r\n\r\n")
            assertTrue(connectMetadata.startsWith("HTTP/1.1 403"), "Expected 403 for CONNECT metadata IP, got: $connectMetadata")

            val getLoopback = sendProxyRequest("GET http://127.0.0.1:$port/secret HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n")
            assertTrue(getLoopback.startsWith("HTTP/1.1 403"), "Expected 403 for HTTP GET 127.0.0.1, got: $getLoopback")

            val getPrivate = sendProxyRequest("GET http://10.0.0.1/secret HTTP/1.1\r\nHost: 10.0.0.1\r\n\r\n")
            assertTrue(getPrivate.startsWith("HTTP/1.1 403"), "Expected 403 for HTTP GET 10.0.0.1, got: $getPrivate")

            // DNS rebinding: public hostname resolving to 127.0.0.1 must be blocked
            PrivateNetworkGuard.testResolver = { arrayOf(InetAddress.getByName("127.0.0.1")) }
            val rebindConnect = sendProxyRequest("CONNECT rebind.example.invalid:$port HTTP/1.1\r\nHost: rebind.example.invalid:$port\r\n\r\n")
            assertTrue(rebindConnect.startsWith("HTTP/1.1 403"), "Expected 403 for DNS rebinding CONNECT, got: $rebindConnect")

            val rebindGet = sendProxyRequest("GET http://rebind.example.invalid:$port/secret HTTP/1.1\r\nHost: rebind.example.invalid:$port\r\n\r\n")
            assertTrue(rebindGet.startsWith("HTTP/1.1 403"), "Expected 403 for DNS rebinding GET, got: $rebindGet")

            assertEquals(0, canaryHits.get(), "Canary must receive 0 connections through NetProxy")
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            PrivateNetworkGuard.testResolver = prevResolver
            runCatching { canary.close() }
            acceptThread.join(1_000)
        }
    }

    @Test
    fun rejectsAuthenticatedPrivateNetworkHttpAndConnectWith403() {
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = emptySet()
        val canaryHit = AtomicBoolean(false)
        val canary = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val canaryThread = Thread {
            try {
                canary.accept().use { canaryHit.set(true) }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val proxyAddr = assertNotNull(NetProxy.address, "NetProxy should start")
            val proxyUri = URI(proxyAddr)
            val authHeader = proxyAuthHeader(proxyUri)
            val canaryPort = canary.localPort

            val blockedHttpTargets = listOf(
                "http://127.0.0.1:$canaryPort/secret",
                "http://[::1]:$canaryPort/secret",
                "http://localhost:$canaryPort/secret",
                "http://10.0.0.1/secret",
                "http://172.16.0.1/secret",
                "http://192.168.1.1/secret",
                "http://169.254.169.254/latest/meta-data/",
                "http://internal.local/secret",
            )
            for (target in blockedHttpTargets) {
                val status = sendRawRequest(
                    proxyUri,
                    "GET $target HTTP/1.1\r\nHost: blocked.test\r\n$authHeader" + "Connection: close\r\n\r\n",
                )
                assertTrue(status.startsWith("HTTP/1.1 403"), "Expected 403 for HTTP GET $target, got: $status")
            }

            val blockedConnectTargets = listOf(
                "127.0.0.1:$canaryPort",
                "127.0.0.1:443",
                "[::1]:443",
                "localhost:443",
                "10.0.0.1:443",
                "172.16.0.1:443",
                "192.168.1.1:443",
                "169.254.169.254:443",
                "internal.local:443",
            )
            for (target in blockedConnectTargets) {
                val status = sendRawRequest(
                    proxyUri,
                    "CONNECT $target HTTP/1.1\r\nHost: $target\r\n$authHeader\r\n",
                )
                assertTrue(status.startsWith("HTTP/1.1 403"), "Expected 403 for CONNECT $target, got: $status")
            }

            assertFalse(canaryHit.get(), "Blocked private-network requests must never reach canary server")
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            runCatching { canary.close() }
            canaryThread.join(1_000)
        }
    }

    @Test
    fun rejectsDisallowedConnectPortsAndMalformedOrNonHttpTargets() {
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = emptySet()
        try {
            val proxyAddr = assertNotNull(NetProxy.address, "NetProxy should start")
            val proxyUri = URI(proxyAddr)
            val authHeader = proxyAuthHeader(proxyUri)

            val sshConnect = sendRawRequest(
                proxyUri,
                "CONNECT example.com:22 HTTP/1.1\r\nHost: example.com:22\r\n$authHeader\r\n",
            )
            assertTrue(sshConnect.startsWith("HTTP/1.1 403"), "Expected 403 for CONNECT port 22, got: $sshConnect")

            val malformedConnect = sendRawRequest(
                proxyUri,
                "CONNECT example.com HTTP/1.1\r\nHost: example.com\r\n$authHeader\r\n",
            )
            assertTrue(malformedConnect.startsWith("HTTP/1.1 400"), "Expected 400 for CONNECT without port, got: $malformedConnect")

            val fileScheme = sendRawRequest(
                proxyUri,
                "GET file:///etc/passwd HTTP/1.1\r\nHost: localhost\r\n$authHeader\r\n",
            )
            assertTrue(fileScheme.startsWith("HTTP/1.1 400"), "Expected 400 for file:// scheme, got: $fileScheme")

            val ftpScheme = sendRawRequest(
                proxyUri,
                "GET ftp://example.com/resource HTTP/1.1\r\nHost: example.com\r\n$authHeader\r\n",
            )
            assertTrue(ftpScheme.startsWith("HTTP/1.1 400"), "Expected 400 for ftp:// scheme, got: $ftpScheme")
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
        }
    }

    @Test
    fun allowsRegisteredLocalAppPortOverHttpAndStripsProxyAuthorization() {
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = emptySet()
        val receivedHeaders = AtomicReference<String>("")
        val localAppServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val localPort = localAppServer.localPort
        val serverThread = Thread {
            try {
                localAppServer.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
                    val sb = StringBuilder()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        sb.append(line).append("\r\n")
                    }
                    receivedHeaders.set(sb.toString())
                    sock.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray(Charsets.ISO_8859_1))
                    sock.getOutputStream().flush()
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        NetProxy.allowLocalPort(localPort)
        try {
            val proxyAddr = assertNotNull(NetProxy.address, "NetProxy should start")
            val proxyUri = URI(proxyAddr)
            val authHeader = proxyAuthHeader(proxyUri)

            // Plain HTTP to registered local app port succeeds for authenticated clients
            val httpStatus = sendRawRequest(
                proxyUri,
                "GET http://127.0.0.1:$localPort/pl?h=abc HTTP/1.1\r\nHost: 127.0.0.1:$localPort\r\n$authHeader" +
                    "Proxy-Connection: keep-alive\r\nX-Test-Header: preserved\r\n\r\n",
            )
            assertTrue(httpStatus.startsWith("HTTP/1.1 200"), "Expected 200 for registered local app server, got: $httpStatus")

            val upstreamReq = receivedHeaders.get()
            assertTrue(upstreamReq.contains("GET /pl?h=abc HTTP/1.1"), upstreamReq)
            assertTrue(upstreamReq.contains("X-Test-Header: preserved"), upstreamReq)
            assertFalse(upstreamReq.contains("Proxy-Authorization", ignoreCase = true), "Proxy-Authorization must be stripped: $upstreamReq")
            assertFalse(upstreamReq.contains("Proxy-Connection", ignoreCase = true), "Proxy-Connection must be stripped: $upstreamReq")

            // CONNECT to registered local app port is still rejected with 403
            val connectStatus = sendRawRequest(
                proxyUri,
                "CONNECT 127.0.0.1:$localPort HTTP/1.1\r\nHost: 127.0.0.1:$localPort\r\n$authHeader\r\n",
            )
            assertTrue(connectStatus.startsWith("HTTP/1.1 403"), "CONNECT must remain blocked even for registered local ports, got: $connectStatus")
        } finally {
            NetProxy.disallowLocalPort(localPort)
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            runCatching { localAppServer.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun proxyAddressEmbeds128BitTokenAndNeverLogsIt() {
        val proxyAddr = assertNotNull(NetProxy.address, "NetProxy should start")
        val proxyUri = URI(proxyAddr)
        assertEquals("http", proxyUri.scheme)
        assertEquals("127.0.0.1", proxyUri.host)
        val userInfo = assertNotNull(proxyUri.userInfo)
        assertTrue(userInfo.startsWith("cs:"), "Expected cs:<token>, got: $userInfo")
        val token = userInfo.substringAfter("cs:")
        assertEquals(32, token.length, "Expected 128-bit (32 hex char) token")
        assertTrue(token.all { it in '0'..'9' || it in 'a'..'f' }, "Expected lowercase hex token")
        assertFalse(LogBuffer.snapshot().any { it.contains(token) }, "NetProxy token must never appear in LogBuffer")
    }
}
