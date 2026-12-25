package ru.local.shmel_tv

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class ProxyBridgeTest {
    @Test
    fun quicInitialForUdp443GetsVersionNegotiationResponse() {
        val initial = byteArrayOf(
            0xc0.toByte(), 0x00, 0x00, 0x00, 0x01, 0x04, 1, 2, 3, 4, 0x03, 5, 6, 7
        )
        val request = byteArrayOf(
            0, 0, 0, 1, 192.toByte(), 0, 2, 1, 1, 0xbb.toByte()
        ) + initial

        val response = QuicTcpFallback.createSocksUdpResponse(request, request.size)

        assertEquals(true, response != null)
        assertEquals(
            listOf(0x80, 0, 0, 0, 0, 3, 5, 6, 7, 4, 1, 2, 3, 4,
                0, 0, 0, 1, 107, 51, 67, 207),
            response!!.drop(10).map { it.toInt() and 0xff }
        )
    }

    @Test
    fun quicFallbackDoesNotAnswerOtherUdpPorts() {
        val request = byteArrayOf(
            0, 0, 0, 1, 192.toByte(), 0, 2, 1, 0, 80,
            0xc0.toByte(), 0, 0, 0, 1, 0, 0
        )

        assertEquals(null, QuicTcpFallback.createSocksUdpResponse(request, request.size))
    }

    @Test
    fun quicV2InitialGetsVersionNegotiationResponse() {
        val initial = byteArrayOf(
            0xd0.toByte(), 0x6b, 0x33, 0x43, 0xcf.toByte(),
            0x02, 8, 9, 0x01, 10
        )
        val request = byteArrayOf(
            0, 0, 0, 1, 192.toByte(), 0, 2, 1, 1, 0xbb.toByte()
        ) + initial

        val response = QuicTcpFallback.createSocksUdpResponse(request, request.size)

        assertEquals(true, response != null)
        assertEquals(
            listOf(0x80, 0, 0, 0, 0, 1, 10, 2, 8, 9,
                0, 0, 0, 1, 107, 51, 67, 207),
            response!!.drop(10).map { it.toInt() and 0xff }
        )
    }

    @Test
    fun quicGreaseInitialGetsVersionNegotiationResponse() {
        val initial = byteArrayOf(
            0xc0.toByte(), 0x1a, 0x2b, 0x3c, 0x4d,
            0x08, 1, 2, 3, 4, 5, 6, 7, 8,
            0x04, 9, 10, 11, 12
        )
        val request = byteArrayOf(
            0, 0, 0, 1, 192.toByte(), 0, 2, 1, 1, 0xbb.toByte()
        ) + initial

        val response = QuicTcpFallback.createSocksUdpResponse(request, request.size)

        assertEquals(true, response != null)
        assertEquals(
            listOf(0x80, 0, 0, 0, 0, 4, 9, 10, 11, 12, 8, 1, 2, 3, 4, 5, 6, 7, 8,
                0, 0, 0, 1, 107, 51, 67, 207),
            response!!.drop(10).map { it.toInt() and 0xff }
        )
    }

    @Test
    fun nativeTunnelAcceptsBooleanSuccess() {
        assertEquals(true, nativeTunnelStartSucceeded(true))
        assertEquals(false, nativeTunnelStartSucceeded(false))
    }

    @Test
    fun nativeTunnelAcceptsLegacyNumericSuccess() {
        assertEquals(true, nativeTunnelStartSucceeded(0))
        assertEquals(false, nativeTunnelStartSucceeded(1))
    }

    @Test
    fun healthCheckAcceptsSuccessfulConnectResponse() {
        val result = healthCheckWithResponse(
            "HTTP/1.1 200 Connection established\r\nContent-Length: 0\r\n\r\n"
        )

        assertEquals("Подключено", result.status)
    }

    @Test
    fun healthCheckUsesRequestedConnectTarget() {
        val requestLine = AtomicReference<String>()
        val result = healthCheckWithResponse(
            "HTTP/1.1 200 Connection established\r\nContent-Length: 0\r\n\r\n",
            targetHost = "www.youtube.com",
            requestLine = requestLine
        )

        assertEquals("Подключено", result.status)
        assertEquals("CONNECT www.youtube.com:443 HTTP/1.1", requestLine.get())
    }

    @Test
    fun healthCheckReportsForbiddenConnectResponse() {
        val result = healthCheckWithResponse(
            "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n"
        )

        assertEquals("Ошибка прокси (403)", result.status)
    }

    @Test
    fun healthCheckReportsProxyAuthorizationFailure() {
        val result = healthCheckWithResponse(
            "HTTP/1.1 407 Proxy Authentication Required\r\nContent-Length: 0\r\n\r\n"
        )

        assertEquals("Ошибка авторизации (407)", result.status)
    }

    @Test
    fun healthCheckRejectsBadGatewayResponse() {
        val result = healthCheckWithResponse(
            "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n"
        )

        assertEquals("Нет связи с прокси", result.status)
        assertEquals("Прокси не установил CONNECT-туннель: HTTP 502", result.reason)
    }

    @Test
    fun healthCheckRejectsRedirectResponse() {
        val result = healthCheckWithResponse(
            "HTTP/1.1 302 Found\r\nLocation: https://example.com/\r\nContent-Length: 0\r\n\r\n"
        )

        assertEquals("Нет связи с прокси", result.status)
        assertEquals("Прокси не установил CONNECT-туннель: HTTP 302", result.reason)
    }

    @Test
    fun httpConnectTunnelAcceptsSuccessfulResponse() {
        withHttpProxyResponse("HTTP/1.1 200 Connection established\r\n\r\n") { socket ->
            ProxyBridge.establishHttpConnectTunnel(
                socket,
                "dns.google",
                443,
                username = "",
                password = ""
            )
        }
    }

    @Test
    fun httpConnectTunnelRejectsForbiddenResponse() {
        withHttpProxyResponse("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n") { socket ->
            try {
                ProxyBridge.establishHttpConnectTunnel(
                    socket,
                    "dns.google",
                    443,
                    username = "",
                    password = ""
                )
                fail("Expected CONNECT rejection")
            } catch (exception: IOException) {
                assertEquals("Прокси отклонил CONNECT: HTTP 403", exception.message)
            }
        }
    }

    private fun healthCheckWithResponse(
        response: String,
        targetHost: String = "example.com",
        requestLine: AtomicReference<String>? = null
    ): ProxyHealthCheckResult {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val responder = thread(isDaemon = true) {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    requestLine?.set(reader.readLine())
                    while (reader.readLine()?.isNotEmpty() == true) Unit
                    socket.getOutputStream().apply {
                        write(response.toByteArray(Charsets.US_ASCII))
                        flush()
                    }
                }
            }
            val result = ProxyBridge.healthCheck(
                ProxySettings(host = "127.0.0.1", port = server.localPort),
                { true },
                targetHost = targetHost
            )
            responder.join(5_000)
            return result
        }
    }

    private fun withHttpProxyResponse(response: String, action: (Socket) -> Unit) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val responder = thread(isDaemon = true) {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    while (reader.readLine()?.isNotEmpty() == true) Unit
                    socket.getOutputStream().apply {
                        write(response.toByteArray(Charsets.US_ASCII))
                        flush()
                    }
                }
            }
            Socket().use { socket ->
                socket.connect(InetAddress.getLoopbackAddress().let {
                    java.net.InetSocketAddress(it, server.localPort)
                })
                action(socket)
            }
            responder.join(5_000)
        }
    }
}
