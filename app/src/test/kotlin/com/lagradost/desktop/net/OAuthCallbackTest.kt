package com.lagradost.desktop.net

import java.awt.EventQueue
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OAuthCallbackTest {
    private data class HttpResponse(val status: Int, val body: String)

    @BeforeTest
    fun setUp() {
        OAuthCallback.clock = System::currentTimeMillis
        OAuthCallback.windowMs = 15 * 60_000L
        OAuthCallback.postConsumeShutdownDelayMs = 2_000L
        OAuthCallback.disarm()
        assertTrue(OAuthCallback.start(), "OAuthCallback loopback server should start")
    }

    @AfterTest
    fun tearDown() {
        OAuthCallback.clock = System::currentTimeMillis
        OAuthCallback.windowMs = 15 * 60_000L
        OAuthCallback.postConsumeShutdownDelayMs = 2_000L
        OAuthCallback.disarm()
        OAuthCallback.stop()
    }

    private fun sendRawRequest(
        method: String,
        path: String,
        host: String? = "localhost:${OAuthCallback.PORT}",
        origin: String? = null,
        nonce: String? = null,
        body: String? = null,
    ): HttpResponse {
        val bodyBytes = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val headers = StringBuilder()
        headers.append("$method $path HTTP/1.1\r\n")
        if (host != null) headers.append("Host: $host\r\n")
        if (origin != null) headers.append("Origin: $origin\r\n")
        if (nonce != null) headers.append("X-OAuth-Nonce: $nonce\r\n")
        if (body != null) {
            headers.append("Content-Type: text/plain\r\n")
            headers.append("Content-Length: ${bodyBytes.size}\r\n")
        }
        headers.append("Connection: close\r\n\r\n")

        Socket("127.0.0.1", OAuthCallback.PORT).use { socket ->
            socket.soTimeout = 5_000
            val out = socket.getOutputStream()
            out.write(headers.toString().toByteArray(Charsets.ISO_8859_1))
            if (bodyBytes.isNotEmpty()) out.write(bodyBytes)
            out.flush()

            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val statusLine = reader.readLine() ?: error("Empty HTTP response")
            val status = statusLine.split(" ").getOrNull(1)?.toIntOrNull()
                ?: error("Malformed status line: $statusLine")
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }
            val respBody = reader.readText()
            return HttpResponse(status, respBody)
        }
    }

    private fun flushEdt() {
        EventQueue.invokeAndWait {}
    }

    private fun extractNonce(html: String): String? {
        val match = Regex("\"X-OAuth-Nonce\"\\s*:\\s*\"([A-Za-z0-9_-]+)\"").find(html)
        return match?.groupValues?.getOrNull(1)
    }

    @Test
    fun rejectsUnarmedPostWithNullOrigin() {
        val inertBody = "anilistlogin\n\n#access_token=inert-marker&expires_in=60"
        val res = sendRawRequest(
            method = "POST",
            path = "/_cb",
            host = "localhost:${OAuthCallback.PORT}",
            origin = "null",
            body = inertBody,
        )
        assertEquals(403, res.status, "Origin: null must be rejected with HTTP 403")
    }

    @Test
    fun rejectsMissingBlankAndForeignOrigins() {
        val invoked = AtomicInteger(0)
        assertTrue(OAuthCallback.arm { invoked.incrementAndGet() })
        val getRes = sendRawRequest(method = "GET", path = "/anilistlogin")
        val nonce = extractNonce(getRes.body)
        assertNotNull(nonce)

        val badOrigins = listOf(
            null,
            "",
            "   ",
            "null",
            "NULL",
            "https://evil.example",
            "https://localhost:${OAuthCallback.PORT}",
            "http://localhost:${OAuthCallback.PORT}/extra",
            "http://localhost:${OAuthCallback.PORT + 1}",
            "http://localhost",
            "http://127.0.0.1:${OAuthCallback.PORT}@evil.example",
        )
        val body = "anilistlogin\n\n#access_token=inert-marker&expires_in=60"
        for (badOrigin in badOrigins) {
            val res = sendRawRequest(
                method = "POST",
                path = "/_cb",
                origin = badOrigin,
                nonce = nonce,
                body = body,
            )
            assertEquals(403, res.status, "Origin '$badOrigin' must be rejected with HTTP 403")
        }
        flushEdt()
        assertEquals(0, invoked.get(), "No callback handler should run for rejected origins")
    }

    @Test
    fun validatesExactLoopbackHostAndPort() {
        assertTrue(OAuthCallback.isAllowedHost("localhost:${OAuthCallback.PORT}"))
        assertTrue(OAuthCallback.isAllowedHost("LOCALHOST:${OAuthCallback.PORT}"))
        assertTrue(OAuthCallback.isAllowedHost("127.0.0.1:${OAuthCallback.PORT}"))
        assertTrue(OAuthCallback.isAllowedHost("[::1]:${OAuthCallback.PORT}"))

        assertFalse(OAuthCallback.isAllowedHost(null))
        assertFalse(OAuthCallback.isAllowedHost(""))
        assertFalse(OAuthCallback.isAllowedHost("localhost"))
        assertFalse(OAuthCallback.isAllowedHost("localhost:${OAuthCallback.PORT + 1}"))
        assertFalse(OAuthCallback.isAllowedHost("http://localhost:${OAuthCallback.PORT}"))
        assertFalse(OAuthCallback.isAllowedHost("https://localhost:${OAuthCallback.PORT}"))
        assertFalse(OAuthCallback.isAllowedHost("localhost:${OAuthCallback.PORT}/path"))
        assertFalse(OAuthCallback.isAllowedHost("evil.example:${OAuthCallback.PORT}"))

        val res = sendRawRequest(
            method = "GET",
            path = "/anilistlogin",
            host = "http://localhost:${OAuthCallback.PORT}",
        )
        assertEquals(421, res.status, "Host with URL prefix must be rejected with HTTP 421")
    }

    @Test
    fun rejectsUnarmedGetAndPostEvenForKnownServices() {
        val getRes = sendRawRequest(method = "GET", path = "/anilistlogin")
        assertEquals(409, getRes.status, "Unarmed GET /<service> must return HTTP 409")
        assertNull(extractNonce(getRes.body), "Unarmed GET must not issue a nonce")
        assertFalse(getRes.body.contains("fetch("), "Unarmed GET must not render callback script")

        val postRes = sendRawRequest(
            method = "POST",
            path = "/_cb",
            origin = "http://localhost:${OAuthCallback.PORT}",
            body = "anilistlogin\n\n#access_token=inert-marker&expires_in=60",
        )
        assertEquals(409, postRes.status, "Unarmed POST /_cb must return HTTP 409 even for known services")
    }

    @Test
    fun enforcesOneTimeNonceAndConsumesArmedState() {
        val captured = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
        val count = AtomicInteger(0)
        assertTrue(
            OAuthCallback.arm { link ->
                count.incrementAndGet()
                captured.set(link)
                latch.countDown()
            }
        )

        val body = "anilistlogin\n\n#access_token=inert-marker&expires_in=60"

        // Armed but before GET /<service> has issued a nonce
        val noNonceRes = sendRawRequest(
            method = "POST",
            path = "/_cb",
            origin = "http://localhost:${OAuthCallback.PORT}",
            body = body,
        )
        assertEquals(403, noNonceRes.status, "Missing nonce must be rejected with HTTP 403")

        val getRes = sendRawRequest(method = "GET", path = "/anilistlogin")
        assertEquals(200, getRes.status)
        val nonce = extractNonce(getRes.body)
        assertNotNull(nonce, "Armed GET /<service> must embed a nonce")

        // Wrong nonce is rejected without disarming the active flow
        val wrongNonceRes = sendRawRequest(
            method = "POST",
            path = "/_cb",
            origin = "http://localhost:${OAuthCallback.PORT}",
            nonce = "wrong-nonce",
            body = body,
        )
        assertEquals(403, wrongNonceRes.status, "Mismatched nonce must be rejected with HTTP 403")

        // Valid nonce succeeds
        val okRes = sendRawRequest(
            method = "POST",
            path = "/_cb",
            origin = "http://localhost:${OAuthCallback.PORT}",
            nonce = nonce,
            body = body,
        )
        assertEquals(200, okRes.status)
        assertTrue(latch.await(3, TimeUnit.SECONDS), "Armed handler must be invoked")
        assertEquals("http://localhost:${OAuthCallback.PORT}/anilistlogin#access_token=inert-marker&expires_in=60", captured.get())

        // Replay with the same nonce is rejected as unarmed (409) and handler is not invoked again
        val replayRes = sendRawRequest(
            method = "POST",
            path = "/_cb",
            origin = "http://localhost:${OAuthCallback.PORT}",
            nonce = nonce,
            body = body,
        )
        assertEquals(409, replayRes.status, "Replayed POST /_cb must be rejected with HTTP 409")
        flushEdt()
        assertEquals(1, count.get(), "Handler must only be invoked once")
    }

    @Test
    fun rejectsExpiredArmedWindowAndClearsHandler() {
        var now = 1_000_000L
        OAuthCallback.clock = { now }
        val invoked = AtomicInteger(0)
        assertTrue(OAuthCallback.arm { invoked.incrementAndGet() })

        val getRes = sendRawRequest(method = "GET", path = "/mallogin")
        assertEquals(200, getRes.status)
        val nonce = extractNonce(getRes.body)
        assertNotNull(nonce)

        // Advance past the 15-minute window
        now += 15 * 60_000L + 1L

        val expiredRes = sendRawRequest(
            method = "POST",
            path = "/_cb",
            origin = "http://localhost:${OAuthCallback.PORT}",
            nonce = nonce,
            body = "mallogin\n?code=abc&state=RequestID1\n",
        )
        assertEquals(409, expiredRes.status, "Expired armed window must be rejected with HTTP 409")
        flushEdt()
        assertEquals(0, invoked.get(), "Expired handler must not be invoked")
    }

    @Test
    fun staysUnboundUntilArmAndStopsAfterConsumption() {
        OAuthCallback.stop()
        assertFalse(OAuthCallback.isListening(), "Loopback servers must be stopped before arm()")
        val connectBeforeArm = runCatching { Socket("127.0.0.1", OAuthCallback.PORT).close() }
        assertTrue(connectBeforeArm.isFailure, "Port ${OAuthCallback.PORT} must not accept connections before arm()")

        OAuthCallback.postConsumeShutdownDelayMs = 50L
        val captured = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
        assertTrue(OAuthCallback.arm { link ->
            captured.set(link)
            latch.countDown()
        })
        assertTrue(OAuthCallback.isListening(), "arm() must bind loopback servers lazily")

        val getRes = sendRawRequest(method = "GET", path = "/simkl")
        assertEquals(200, getRes.status)
        val nonce = extractNonce(getRes.body)
        assertNotNull(nonce)

        val postRes = sendRawRequest(
            method = "POST",
            path = "/_cb",
            origin = "http://localhost:${OAuthCallback.PORT}",
            nonce = nonce,
            body = "simkl\n?code=xyz\n",
        )
        assertEquals(200, postRes.status)
        assertTrue(latch.await(3, TimeUnit.SECONDS), "Callback handler should run")
        assertEquals("http://localhost:${OAuthCallback.PORT}/simkl?code=xyz", captured.get())

        val deadline = System.currentTimeMillis() + 3_000L
        while (OAuthCallback.isListening() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
        }
        assertFalse(OAuthCallback.isListening(), "Loopback servers must stop cleanly after callback consumption")
    }

    @Test
    fun stopsLoopbackServersAfterArmedWindowExpires() {
        OAuthCallback.stop()
        assertFalse(OAuthCallback.isListening())

        OAuthCallback.windowMs = 100L
        assertTrue(OAuthCallback.arm { })
        assertTrue(OAuthCallback.isListening(), "arm() must bind loopback servers")

        val deadline = System.currentTimeMillis() + 3_000L
        while (OAuthCallback.isListening() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
        }
        assertFalse(OAuthCallback.isListening(), "Loopback servers must stop automatically after window expiry")
    }
}
