package com.lagradost.desktop.runtime.web

import com.lagradost.desktop.runtime.AndroidRuntime
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Only synthetic cookies in a fresh temporary data folder; never reads the user's app data. */
class WebCookiesTest {
    private val url = "https://example.invalid/account"
    private val old = WebCookie("session", "synthetic-old", "example.invalid", httpOnly = true, secure = true)
    private val fresh = old.copy(value = "synthetic-new")

    @BeforeTest fun setup() {
        AndroidRuntime.init(Files.createTempDirectory("web-cookies-test").toFile())
        WebCookies.backend = null
        WebCookies.removeAll()
    }

    @AfterTest fun teardown() { WebCookies.backend = null }

    private fun browser(answer: List<WebCookie>?) = object : WebCookies.BrowserBackend {
        override fun push(cookie: WebCookie) {}
        override fun delete(cookie: WebCookie) {}
        override fun deleteAll() {}
        override fun readCookies(complete: (List<WebCookie>?) -> Unit) { complete(answer) }
    }

    @Test fun ajaxLoginReadUsesLiveHttpOnlyCookies() {
        WebCookies.put(old)
        WebCookies.backend = browser(listOf(fresh))
        assertEquals("session=synthetic-new", WebCookies.freshHeader(url))
        assertTrue(WebCookies.all().single().httpOnly)
    }

    @Test fun failedReadIsNotReportedAsASuccessfulStaleLogin() {
        WebCookies.put(old)
        WebCookies.backend = browser(null)
        assertNull(WebCookies.freshHeader(url))
        assertEquals(listOf(old), WebCookies.all())
    }

    @Test fun onTheBrowserThreadTheCopiedJarAnswers() {
        WebCookies.put(old)
        // the browser's own thread cannot wait for a live read: the jar (copied from the browser every 1.5 s) answers, as getCookie does on Android
        WebCookies.backend = object : WebCookies.BrowserBackend {
            override fun push(cookie: WebCookie) {}
            override fun delete(cookie: WebCookie) {}
            override fun deleteAll() {}
            // the live read gives nothing in time (an answer that never came would hold the shared read for the next test)
            override fun readCookies(complete: (List<WebCookie>?) -> Unit) { complete(null) }
            override fun canWaitForCookies(): Boolean = false
        }
        assertEquals("session=synthetic-old", WebCookies.freshHeader(url))
    }

    @Test fun addressesWithSpacesAndForeignHostsGetTheirCookies() {
        WebCookies.put(old)
        assertEquals("session=synthetic-old", WebCookies.header("https://example.invalid/search?q=one piece|x"))
        assertEquals("xn--bcher-kva.example", WebCookies.cookieUri("https://bücher.example/a b")?.host)
    }

    @Test fun flushOnTheUiThreadDoesNotWaitForABusyBrowserButStillSaves() {
        WebCookies.put(old)
        // a browser busy with a page: it never answers the cookie read
        WebCookies.backend = object : WebCookies.BrowserBackend {
            override fun push(cookie: WebCookie) {}
            override fun delete(cookie: WebCookie) {}
            override fun deleteAll() {}
            override fun readCookies(complete: (List<WebCookie>?) -> Unit) {}
        }
        var took = 0L
        java.awt.EventQueue.invokeAndWait {
            val t0 = System.nanoTime()
            WebCookies.flush()
            took = (System.nanoTime() - t0) / 1_000_000
        }
        assertTrue(took < 50, "the UI thread waited $took ms")
        if (!System.getProperty("os.name").startsWith("Windows")) return
        val file = java.io.File(AndroidRuntime.dataDir, "web/cookies.bin")
        val deadline = System.currentTimeMillis() + 5_000
        while (!file.isFile && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertTrue(file.isFile, "the jar was saved by the writer thread")
    }

    @Test fun noBrowserUsesPersistedJarWithoutStartingOne() {
        WebCookies.put(old)
        assertEquals("session=synthetic-old", WebCookies.freshHeader(url))
        assertNull(WebCookies.backend)
    }

    @Test fun olderSnapshotCannotUndoLocalRenewalOrDeletion() {
        val beforeRenewal = WebCookies.beginBrowserRead()
        WebCookies.put(fresh)
        assertFalse(WebCookies.replaceAll(listOf(old), beforeRenewal))
        val beforeDeletion = WebCookies.beginBrowserRead()
        WebCookies.removeAll()
        assertFalse(WebCookies.replaceAll(listOf(old), beforeDeletion))
        assertTrue(WebCookies.all().isEmpty())
    }

    @Test fun outOfOrderAndReplacedBrowserAnswersAreRejected() {
        val first = WebCookies.beginBrowserRead()
        val second = WebCookies.beginBrowserRead()
        assertTrue(WebCookies.replaceAll(listOf(fresh), second))
        assertFalse(WebCookies.replaceAll(listOf(old), first))
        val disconnected = WebCookies.beginBrowserRead()
        WebCookies.backend = browser(emptyList())
        assertFalse(WebCookies.replaceAll(emptyList(), disconnected))
        assertEquals(listOf(fresh), WebCookies.all())
    }

    @Test fun pathDomainSecureAndExpiryScopeRemainIntact() {
        WebCookies.put(old.copy(path = "/account"))
        WebCookies.put(WebCookie("expired", "synthetic", "example.invalid", expires = 1))
        assertEquals("session=synthetic-old", WebCookies.header(url))
        assertEquals("session=synthetic-old", WebCookies.header("$url/settings"))
        assertNull(WebCookies.header("https://example.invalid/accounting"))
        assertNull(WebCookies.header("https://other.invalid/account"))
        assertNull(WebCookies.header("http://example.invalid/account"))
    }

    @Test fun flushWritesEncryptedJarInTheTemporaryFolder() {
        if (!System.getProperty("os.name").startsWith("Windows")) return
        WebCookies.backend = browser(listOf(fresh))
        WebCookies.flush()
        val bytes = java.io.File(AndroidRuntime.dataDir, "web/cookies.bin").readBytes()
        val plain = String(com.sun.jna.platform.win32.Crypt32Util.cryptUnprotectData(bytes), Charsets.UTF_8)
        assertTrue(plain.contains("synthetic-new"))
        assertFalse(String(bytes, Charsets.UTF_8).contains("synthetic-new"))
    }

    @Test fun flushPersistsAndRestoresEncryptedJarWithOwnerOnlyPermissionsOnNonWindows() {
        if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) return
        WebCookies.backend = browser(listOf(fresh))
        WebCookies.flush()

        val jarFile = java.io.File(AndroidRuntime.dataDir, "web/cookies.bin")
        val keyFile = java.io.File(AndroidRuntime.dataDir, "web/cookies.key")
        assertTrue(jarFile.isFile, "cookies.bin should be written")
        assertTrue(keyFile.isFile, "cookies.key should be created")
        assertEquals(32, keyFile.readBytes().size, "AES-256 key should be 32 bytes")

        val bytes = jarFile.readBytes()
        assertFalse(String(bytes, Charsets.UTF_8).contains("synthetic-new"), "cookies.bin must not store plaintext")
        assertFalse(String(bytes, Charsets.UTF_8).contains("example.invalid"), "cookies.bin must not store plaintext domain")

        val expectedPerms = java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")
        assertEquals(expectedPerms, Files.getPosixFilePermissions(keyFile.toPath()), "cookies.key must be 0600")
        assertEquals(expectedPerms, Files.getPosixFilePermissions(jarFile.toPath()), "cookies.bin must be 0600")

        // Simulate app restart by clearing in-memory jar and reloading from disk
        WebCookies.backend = null
        WebCookies.resetLoadedForTest()
        val restored = WebCookies.all()
        assertEquals(listOf(fresh), restored)
        assertEquals("session=synthetic-new", WebCookies.freshHeader(url))
    }

    @Test fun aesGcmCipherUsesRandomIvAndRejectsTampering() {
        val dir = Files.createTempDirectory("aes-gcm-cipher-test").toFile()
        val keyFile = java.io.File(dir, "web/cookies.key")
        val cipher = WebCookies.AesGcmCookieCipher { keyFile }
        val plain = """[{"n":"cf_clearance","v":"secret-token","d":".example.invalid"}]""".toByteArray(Charsets.UTF_8)

        val c1 = cipher.encrypt(plain)
        val c2 = cipher.encrypt(plain)
        assertFalse(c1.contentEquals(c2), "Each encryption must use a fresh random IV")
        assertEquals(String(plain, Charsets.UTF_8), String(cipher.decrypt(c1), Charsets.UTF_8))
        assertEquals(String(plain, Charsets.UTF_8), String(cipher.decrypt(c2), Charsets.UTF_8))

        val tampered = c1.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
        assertTrue(runCatching { cipher.decrypt(tampered) }.isFailure, "Tampered ciphertext must fail GCM authentication")

        val badHeader = c1.copyOf()
        badHeader[0] = 0
        assertTrue(runCatching { cipher.decrypt(badHeader) }.isFailure, "Invalid header must be rejected")
    }
}
