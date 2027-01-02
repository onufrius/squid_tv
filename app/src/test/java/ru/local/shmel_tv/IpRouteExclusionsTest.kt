package ru.local.shmel_tv

import java.net.InetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IpRouteExclusionsTest {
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

    @Test
    fun excludesIpv6DnsServerFromDefaultRoute() {
        val dnsServer = InetAddress.getByName("2001:db8::53")
        val neighbor = InetAddress.getByName("2001:db8::54")

        val routes = excludeIpAddresses(
            listOf(IpRoute(InetAddress.getByName("::"), 0)),
            listOf(dnsServer)
        )

        assertFalse(routes.any { ipRouteContains(it, dnsServer) })
        assertTrue(routes.any { ipRouteContains(it, neighbor) })
    }
}
