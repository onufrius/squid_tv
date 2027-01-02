package ru.local.shmel_tv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SingBoxConfigTest {
    @Test
    fun httpsProxyUsesTlsAndConnectOutbound() {
        val config = SingBoxConfig.create(
            ProxySettings(protocol = "HTTPS", host = "proxy.example", port = 8443)
        )

        assertTrue(config.contains("\"type\":\"http\""))
        assertTrue(config.contains("\"tls\":{\"enabled\":true,\"server_name\":\"proxy.example\"}"))
        assertTrue(config.contains("\"final\":\"proxy\""))
    }

    @Test
    fun httpProxyDoesNotEnableTls() {
        val config = SingBoxConfig.create(
            ProxySettings(protocol = "HTTP", host = "proxy.example", port = 3128)
        )

        assertTrue(config.contains("\"type\":\"http\""))
        assertFalse(config.contains("\"tls\":{\"enabled\":true}"))
    }

    @Test
    fun socksProxyIsLimitedToTcp() {
        val config = SingBoxConfig.create(
            ProxySettings(protocol = "SOCKS5", host = "proxy.example", port = 1080)
        )

        assertTrue(config.contains("\"type\":\"socks\""))
        assertTrue(config.contains("\"network\":\"tcp\""))
    }

    @Test
    fun appDnsUsesDirectOutboundWhileLocalResolverHandlesProxyNames() {
        val config = SingBoxConfig.create(
            ProxySettings(protocol = "HTTPS", host = "proxy.example", port = 8443)
        )

        assertTrue(config.contains("\"type\":\"local\",\"tag\":\"system-dns\""))
        assertTrue(config.contains("\"type\":\"direct\",\"tag\":\"dns-direct\""))
        assertTrue(config.contains("\"port\":[53,853],\"action\":\"route\",\"outbound\":\"dns-direct\""))
        assertTrue(config.contains("\"dns_mode\":\"disabled\""))
        assertTrue(config.contains("\"strategy\":\"ipv4_only\""))
        assertFalse(config.contains("\"::"))
        assertFalse(config.contains("\"inet6"))
        assertFalse(config.contains("\"action\":\"hijack-dns\""))
        assertFalse(config.contains("/dns-query"))
        assertFalse(config.contains("cloudflare-dns.com"))
        assertTrue(config.contains("\"network\":\"udp\",\"port\":443,\"action\":\"reject\""))
    }

    @Test
    fun perAppRoutingIncludesSelectedApps() {
        val config = SingBoxConfig.create(
            ProxySettings(
                protocol = "HTTPS",
                host = "proxy.example",
                port = 443,
                perAppRoutingEnabled = true,
                tunneledApps = setOf("com.example.video")
            )
        )

        assertTrue(config.contains("\"include_package\":[\"com.example.video\"]"))
        assertFalse(config.contains("\"exclude_package\""))
    }

    @Test
    fun invalidProxyCredentialsAreRejected() {
        try {
            SingBoxConfig.create(
                ProxySettings(
                    protocol = "HTTPS",
                    host = "proxy.example",
                    username = "user"
                )
            )
            throw AssertionError("Expected incomplete credentials to be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("оба поля"))
        }
    }

    @Test
    fun credentialsAreEscapedInJson() {
        val config = SingBoxConfig.create(
            ProxySettings(
                protocol = "HTTPS",
                host = "proxy.example",
                username = "user\"name",
                password = "pa\\ssword"
            )
        )

        assertTrue(config.contains("\"username\":\"user\\\"name\""))
        assertTrue(config.contains("\"password\":\"pa\\\\ssword\""))
    }
}
