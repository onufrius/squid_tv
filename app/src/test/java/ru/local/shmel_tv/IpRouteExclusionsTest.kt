package ru.local.shmel_tv

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IpRouteExclusionsTest {
    @Test
    fun legacyAndroidUsesOnlyDnsAddressItCanExcludeFromTheTunnel() {
        val dnsServers = listOf(
            InetAddress.getByName("192.0.2.53"),
            InetAddress.getByName("192.0.2.54"),
            InetAddress.getByName("2001:db8::53"),
            InetAddress.getByName("2001:db8::54")
        )

        val configuredDnsServers = dnsServersForVpn(dnsServers, supportsRouteExclusions = false)
        val routes = excludeIpAddresses(
            listOf(IpRoute(InetAddress.getByName("0.0.0.0"), 0)),
            configuredDnsServers
        )

        assertEquals(listOf(InetAddress.getByName("192.0.2.53")), configuredDnsServers)
        assertTrue(routes.size <= 32)
        assertFalse(routes.any { ipRouteContains(it, configuredDnsServers.single()) })
    }

    @Test
    fun modernAndroidConfiguresAllIpv4DnsAddressesForExclusion() {
        val dnsServers = listOf(
            InetAddress.getByName("192.0.2.53"),
            InetAddress.getByName("192.0.2.54"),
            InetAddress.getByName("2001:db8::53")
        )

        assertEquals(
            listOf(
                InetAddress.getByName("192.0.2.53"),
                InetAddress.getByName("192.0.2.54")
            ),
            dnsServersForVpn(dnsServers, supportsRouteExclusions = true)
        )
    }

    @Test
    fun excludesIpv4DnsServerFromDefaultRouteWithoutExcludingNeighbors() {
        val dnsServer = InetAddress.getByName("192.0.2.53")
        val neighbor = InetAddress.getByName("192.0.2.54")

        val routes = excludeIpAddresses(
            listOf(IpRoute(InetAddress.getByName("0.0.0.0"), 0)),
            listOf(dnsServer)
        )

        assertFalse(routes.any { ipRouteContains(it, dnsServer) })
        assertTrue(routes.any { ipRouteContains(it, neighbor) })
    }

}
