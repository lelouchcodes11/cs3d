package com.lagradost.desktop.isolate

import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A page made for an extension in the sandbox may not be a way to this PC's own services or the home network */
class PrivateNetworkGuardTest {
    @AfterTest
    fun tearDown() {
        PrivateNetworkGuard.testResolver = null
        PrivateNetworkGuard.testAllowedHosts = emptySet()
    }

    @Test
    fun thisPcAndItsNetworkAreRefused() {
        for (url in listOf(
            "http://127.0.0.1:8080/", "http://localhost/", "http://foo.localhost/", "http://[::1]/", "http://0.0.0.0/", "http://192.168.1.1/admin", "http://10.0.0.5/", "http://172.16.0.9/",
            "http://169.254.169.254/latest/meta-data/", "http://100.64.0.1/", "http://[fd00::1]/", "http://[fe80::1]/", "http://printer.local/", "http://router.lan/", "http://intranet/",
            "http://2130706433/", "http://0x7f000001/", "http://127.1/", "http://[::ffff:127.0.0.1]/", "ws://127.0.0.1:9/", "file:///C:/Users/", "javascript:alert(1)", "ftp://example.com/",
        )) assertFalse(PrivateNetworkGuard.isAllowed(url), "$url must be refused")
    }

    @Test
    fun publicAddressesAndPagesWithoutANetworkAreAllowed() {
        for (url in listOf("https://8.8.8.8/", "http://93.184.216.34/page", "https://[2606:4700:4700::1111]/", "about:blank", "data:text/html,<p>hi</p>", "blob:https://example.com/x")) {
            assertTrue(PrivateNetworkGuard.isAllowed(url), "$url must be allowed")
        }
    }

    @Test
    fun dnsErrorsAndEmptyResponsesFailClosed() {
        PrivateNetworkGuard.testResolver = { host ->
            when (host) {
                "fail-dns-marker.invalid" -> throw UnknownHostException(host)
                "empty-dns-marker.example" -> emptyArray()
                else -> InetAddress.getAllByName(host)
            }
        }
        assertFalse(PrivateNetworkGuard.isAllowed("http://fail-dns-marker.invalid/"), "UnknownHostException must fail closed")
        assertFalse(PrivateNetworkGuard.isAllowed("http://empty-dns-marker.example/"), "Empty DNS answer must fail closed")
    }

    @Test
    fun slowLookupOnSwingEdtFailsClosedWithoutFreezing() {
        PrivateNetworkGuard.testResolver = { host ->
            if (host == "slow-private-marker.example") {
                Thread.sleep(1_400)
                arrayOf(InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)))
            } else {
                InetAddress.getAllByName(host)
            }
        }
        val edtSlowAllowed = AtomicBoolean(true)
        var elapsedMs = 0L
        SwingUtilities.invokeAndWait {
            val start = System.nanoTime()
            edtSlowAllowed.set(PrivateNetworkGuard.isAllowed("http://slow-private-marker.example/"))
            elapsedMs = (System.nanoTime() - start) / 1_000_000L
        }
        assertFalse(edtSlowAllowed.get(), "Slow lookup exceeding UI_WAIT_MS on EDT must fail closed")
        assertTrue(elapsedMs < 1_300L, "EDT must not block for full slow lookup (took ${elapsedMs}ms)")
    }

    @Test
    fun dnsRebindingIsNotMaskedByPositiveCache() {
        val calls = AtomicInteger(0)
        PrivateNetworkGuard.testResolver = { host ->
            if (host == "rebind-marker.example") {
                if (calls.getAndIncrement() == 0) {
                    arrayOf(InetAddress.getByAddress(host, byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
                } else {
                    arrayOf(InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)))
                }
            } else {
                InetAddress.getAllByName(host)
            }
        }
        val rebindFirst = PrivateNetworkGuard.isAllowed("http://rebind-marker.example/")
        val rebindSecond = PrivateNetworkGuard.isAllowed("http://rebind-marker.example/")
        assertTrue(rebindFirst, "First resolution to public IP 93.184.216.34 should be allowed")
        assertFalse(rebindSecond, "Second resolution rebound to 127.0.0.1 must be refused immediately")
    }

    @Test
    fun resolvePublicReturnsOnlyValidatedPublicAddresses() {
        val publicAddr = InetAddress.getByAddress("pub.example", byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val privateAddr = InetAddress.getByAddress("mixed.example", byteArrayOf(127, 0, 0, 1))
        PrivateNetworkGuard.testResolver = { host ->
            when (host) {
                "pub.example" -> arrayOf(publicAddr)
                "mixed.example" -> arrayOf(publicAddr, privateAddr)
                "fail.example" -> throw UnknownHostException(host)
                else -> emptyArray()
            }
        }
        assertEquals(listOf(publicAddr), PrivateNetworkGuard.resolvePublic("pub.example"))
        assertEquals(emptyList(), PrivateNetworkGuard.resolvePublic("mixed.example"))
        assertEquals(emptyList(), PrivateNetworkGuard.resolvePublic("fail.example"))
        assertEquals(emptyList(), PrivateNetworkGuard.resolvePublic("localhost"))
        assertEquals(emptyList(), PrivateNetworkGuard.resolvePublic("printer.local"))
    }

    @Test
    fun testAllowedHostsStillWorks() {
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        assertTrue(PrivateNetworkGuard.isAllowed("http://127.0.0.1:8080/page"))
    }
}
