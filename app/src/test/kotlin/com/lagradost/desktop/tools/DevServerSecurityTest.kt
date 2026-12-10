package com.lagradost.desktop.tools

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DevServerSecurityTest {
    private var previousDataProp: String? = null
    private lateinit var dataDir: File

    @BeforeTest
    fun setUp() {
        previousDataProp = System.getProperty("cloudstream.data")
        dataDir = File.createTempFile("devserver-sec", "").also {
            it.delete()
            it.mkdirs()
        }
        System.setProperty("cloudstream.data", dataDir.absolutePath)
    }

    @AfterTest
    fun tearDown() {
        DevServer.stop()
        if (previousDataProp == null) {
            System.clearProperty("cloudstream.data")
        } else {
            System.setProperty("cloudstream.data", previousDataProp!!)
        }
        dataDir.deleteRecursively()
    }

    private fun rawHttpStatus(port: Int, path: String, vararg headers: String): Int {
        Socket(InetAddress.getByName("127.0.0.1"), port).use { sock ->
            sock.soTimeout = 3000
            val out = sock.getOutputStream().bufferedWriter(Charsets.ISO_8859_1)
            out.write("GET $path HTTP/1.1\r\n")
            for (h in headers) {
                out.write("$h\r\n")
            }
            out.write("Connection: close\r\n\r\n")
            out.flush()
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
            val statusLine = reader.readLine() ?: error("empty HTTP response")
            return statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                ?: error("unexpected status line: $statusLine")
        }
    }

    @Test
    fun rejectsNonLoopbackHostCrossSiteAndUnauthenticatedRequests() {
        DevServer.start(0)
        val port = DevServer.boundPort()
        assertTrue(port > 0, "DevServer should bind an ephemeral port")

        val tokenFile = DevServer.tokenFile(port)
        assertTrue(tokenFile.isFile, "devserver-$port.token must be created in dataDir")
        val token = tokenFile.readText(Charsets.UTF_8).trim()
        assertTrue(token.length >= 32, "token should be high entropy hex")

        // On POSIX filesystems, token file should be owner-only (0600)
        runCatching { Files.getPosixFilePermissions(tokenFile.toPath()) }.getOrNull()?.let { perms ->
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                perms,
                "token file should have 0600 permissions",
            )
        }

        // 1. Non-loopback Host -> 421
        assertEquals(
            421,
            rawHttpStatus(
                port,
                "/log",
                "Host: evil.example",
                "Origin: https://evil.example",
                "Sec-Fetch-Site: cross-site",
                "Authorization: Bearer $token",
            ),
        )
        assertEquals(
            421,
            rawHttpStatus(
                port,
                "/log",
                "Host: evil.example",
                "Authorization: Bearer $token",
            ),
        )

        // 2. Duplicate Host headers -> 421 (or 400 if rejected at HTTP parser layer)
        val dupHostStatus = rawHttpStatus(
            port,
            "/log",
            "Host: 127.0.0.1:$port",
            "Host: evil.example",
            "Authorization: Bearer $token",
        )
        assertTrue(dupHostStatus == 421 || dupHostStatus == 400, "duplicate Host must be rejected, got $dupHostStatus")

        // 3. Foreign Origin or cross-site Sec-Fetch-Site -> 403
        assertEquals(
            403,
            rawHttpStatus(
                port,
                "/log",
                "Host: 127.0.0.1:$port",
                "Origin: https://evil.example",
                "Authorization: Bearer $token",
            ),
        )
        assertEquals(
            403,
            rawHttpStatus(
                port,
                "/log",
                "Host: 127.0.0.1:$port",
                "Sec-Fetch-Site: cross-site",
                "Authorization: Bearer $token",
            ),
        )

        // 4. Missing, blank, malformed, or wrong token -> 401
        assertEquals(401, rawHttpStatus(port, "/log", "Host: 127.0.0.1:$port"))
        assertEquals(401, rawHttpStatus(port, "/log", "Host: 127.0.0.1:$port", "Authorization: Bearer wrong-token"))
        assertEquals(401, rawHttpStatus(port, "/log", "Host: 127.0.0.1:$port", "Authorization: Bearer   "))
        assertEquals(401, rawHttpStatus(port, "/log", "Host: 127.0.0.1:$port", "Authorization: Basic dGVzdA=="))
        assertEquals(401, rawHttpStatus(port, "/log", "Host: 127.0.0.1:$port", "X-DevServer-Token:   "))
        assertEquals(401, rawHttpStatus(port, "/log", "Host: 127.0.0.1:$port", "X-DevServer-Token: wrong-token"))
        assertEquals(
            401,
            rawHttpStatus(
                port,
                "/log",
                "Host: 127.0.0.1:$port",
                "X-DevServer-Token: $token",
                "X-DevServer-Token: $token",
            ),
        )

        // 5. Valid loopback Host + valid token -> 200
        assertEquals(
            200,
            rawHttpStatus(
                port,
                "/log",
                "Host: 127.0.0.1:$port",
                "Authorization: Bearer $token",
            ),
        )
        assertEquals(
            200,
            rawHttpStatus(
                port,
                "/log",
                "Host: localhost:$port",
                "X-DevServer-Token: $token",
            ),
        )

        // 6. Clean stop removes token file and restart rotates token
        DevServer.stop()
        assertFalse(tokenFile.exists(), "token file must be deleted on stop")

        DevServer.start(port)
        val rotatedToken = DevServer.tokenFile(port).readText(Charsets.UTF_8).trim()
        assertNotEquals(token, rotatedToken, "each start should generate a fresh token")
        assertEquals(
            401,
            rawHttpStatus(port, "/log", "Host: 127.0.0.1:$port", "Authorization: Bearer $token"),
        )
        assertEquals(
            200,
            rawHttpStatus(port, "/log", "Host: 127.0.0.1:$port", "Authorization: Bearer $rotatedToken"),
        )
    }

    @Test
    fun burstSaveRejectsTraversalAndAbsolutePaths() {
        val base = DevServer.burstOutputDir()

        // Valid relative paths resolve strictly inside devserver-burst/
        val valid = DevServer.resolveBurstSaveFile("frame.png", base)
        assertNotNull(valid)
        assertTrue(valid.canonicalPath.startsWith(base.canonicalPath + File.separator))

        val nested = DevServer.resolveBurstSaveFile("run1/frame.png", base)
        assertNotNull(nested)
        assertTrue(nested.canonicalPath.startsWith(base.canonicalPath + File.separator))

        // Invalid paths must be rejected
        for (bad in listOf(
            "",
            "   ",
            ".",
            "..",
            "../escape.png",
            "sub/../../escape.png",
            "/tmp/escape.png",
            "\\Windows\\escape.png",
            "C:\\escape.png",
            "C:/escape.png",
            "foo\u0000.png",
        )) {
            assertNull(DevServer.resolveBurstSaveFile(bad, base), "expected rejection for '$bad'")
        }

        // End-to-end HTTP check: /burst?save= traversal returns HTTP 400 before running capture
        DevServer.start(0)
        val port = DevServer.boundPort()
        val token = DevServer.tokenFile(port).readText(Charsets.UTF_8).trim()
        assertEquals(
            400,
            rawHttpStatus(
                port,
                "/burst?n=0&save=../escape.png",
                "Host: 127.0.0.1:$port",
                "Authorization: Bearer $token",
            ),
        )
        assertEquals(
            400,
            rawHttpStatus(
                port,
                "/burst?n=0&save=/tmp/escape.png",
                "Host: 127.0.0.1:$port",
                "X-DevServer-Token: $token",
            ),
        )
    }
}
