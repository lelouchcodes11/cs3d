package com.lagradost.desktop.net

import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A name that is no host name must fail like an unknown host (an IOException OkHttp reports to the caller), not end a dispatcher thread in crash.log */
class UsableAddressesTest {
    private val savedLookup = UsableAddresses.publicLookup
    private val savedEnabled = UsableAddresses.publicDnsEnabled

    @AfterTest
    fun tearDown() {
        UsableAddresses.publicLookup = savedLookup
        UsableAddresses.publicDnsEnabled = savedEnabled
        Quarantine.clearAllForTest()
    }

    @Test
    fun aHostPatternUsedAsAnAddressIsAnUnknownHost() {
        // the SecurityManager of the app throws this from its permission check for "*.m4uplay.*"
        val dns = UsableAddresses.wrap(Dns { throw IllegalArgumentException("invalid host wildcard specification") })
        assertFailsWith<UnknownHostException> { dns.lookup("*.m4uplay.*") }
    }

    @Test
    fun fallsBackToPublicDnsWhenConnectTimeoutQuarantinesSystemAddress() {
        val sinkV4 = InetAddress.getByName("49.44.79.236")
        val sinkV6 = InetAddress.getByName("2405:200:1607:2820:41::36")
        val realV4 = InetAddress.getByName("3.175.86.103")
        UsableAddresses.publicDnsEnabled = { true }
        UsableAddresses.publicLookup = { listOf(realV4) }
        val dns = UsableAddresses.wrap(Dns { listOf(sinkV6, sinkV4) })

        // First connect times out on the IPv4 sinkhole even when system DNS returned a dual-stack pair
        Quarantine.mark("api.themoviedb.org", sinkV4, connectTimeout = true)
        val resolved = dns.lookup("api.themoviedb.org")
        assertEquals("3.175.86.103", resolved.first().hostAddress)
    }

    @Test
    fun detectsSinkholeIpAcrossMultipleHostsAndBypassesImmediatelyForNewHosts() {
        val sink = InetAddress.getByName("49.44.79.236")
        val real = InetAddress.getByName("104.17.89.107")
        UsableAddresses.publicDnsEnabled = { true }
        UsableAddresses.publicLookup = { listOf(real) }

        Quarantine.mark("blocked-a.example", sink, connectTimeout = true)
        assertFalse(Quarantine.isSinkhole(sink))
        Quarantine.mark("blocked-b.example", sink, connectTimeout = true)
        assertTrue(Quarantine.isSinkhole(sink))

        // Third unrelated host pointing to the same sinkhole IP bypasses it on the very first lookup
        val dns = UsableAddresses.wrap(Dns { listOf(sink) })
        val resolved = dns.lookup("blocked-c.example")
        assertEquals(listOf("104.17.89.107"), resolved.map { it.hostAddress })

        // A successful connect clears sinkhole status
        Quarantine.clear("blocked-c.example", sink)
        assertFalse(Quarantine.isSinkhole(sink))
    }
}
