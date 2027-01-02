package ru.local.shmel_tv

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.util.Log
import io.nekohasekai.libbox.ExchangeContext
import io.nekohasekai.libbox.Func
import io.nekohasekai.libbox.LocalDNSTransport
import java.io.IOException
import java.net.InetAddress
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean

internal class AndroidLocalDnsTransport(vpnService: VpnService) : LocalDNSTransport {
    private val connectivityManager =
        vpnService.getSystemService(ConnectivityManager::class.java)
    private val networkBeforeVpn = connectivityManager.activeNetwork
        ?.takeIf(::isPhysicalInternetNetwork)

    override fun raw(): Boolean = false

    fun underlyingNetwork(): Network =
        currentUnderlyingNetwork()
            ?: throw IOException("Нет физического подключения для системного DNS")

    fun underlyingInterfaceName(): String? =
        currentUnderlyingNetwork()
            ?.let(connectivityManager::getLinkProperties)
            ?.interfaceName

    fun currentUnderlyingNetwork(): Network? =
        findUnderlyingNetwork()
            ?: networkBeforeVpn?.takeIf(::isPhysicalInternetNetwork)

    fun dnsServers(): List<InetAddress> {
        val servers = connectivityManager.getLinkProperties(underlyingNetwork())
            ?.dnsServers
            .orEmpty()
            .distinct()
        if (servers.isEmpty()) {
            throw IOException("Физическая сеть не предоставила DNS-серверы")
        }
        return servers
    }

    override fun exchange(context: ExchangeContext, message: ByteArray) {
        throw IOException("Raw DNS exchange is disabled for the Android system resolver")
    }

    override fun lookup(context: ExchangeContext, network: String, domain: String) {
        val physicalNetwork = try {
            underlyingNetwork()
        } catch (exception: IOException) {
            TunnelState.dnsStatus.value = "Android DNS: нет физической сети"
            throw exception
        }
        TunnelState.dnsStatus.value = "DNS sing-box передан Android ($network)"
        val cancelled = AtomicBoolean(false)
        context.onCancel(object : Func {
            override fun invoke() {
                cancelled.set(true)
            }
        })
        if (cancelled.get()) return
        try {
            val addresses = physicalNetwork.getAllByName(domain)
                .filter {
                    when {
                        network.endsWith("4") -> it is Inet4Address
                        network.endsWith("6") -> it is Inet6Address
                        else -> true
                    }
                }
                .map { it.hostAddress }
            if (cancelled.get()) return
            if (addresses.isEmpty()) {
                TunnelState.dnsStatus.value =
                    "Android DNS: нет записей типа $network (пустой ответ)"
                context.success("")
            } else {
                TunnelState.dnsStatus.value =
                    "Android DNS: получен ответ для типа $network (${addresses.size})"
                context.success(addresses.joinToString("\n"))
            }
        } catch (_: UnknownHostException) {
            if (!cancelled.get()) {
                val message =
                    "Android DNS не смог разрешить запрос типа $network. " +
                        "Системный резолвер вернул временную ошибку; браузеру отправлен SERVFAIL."
                TunnelState.dnsStatus.value = message
                TunnelState.reportError(message)
                context.errorCode(DNS_RCODE_SERVFAIL)
            }
        } catch (exception: Exception) {
            if (!cancelled.get()) {
                Log.e(TAG, "Системный DNS-запрос завершился ошибкой", exception)
                val message =
                    "Android DNS: ошибка ${exception.javaClass.simpleName} для типа $network"
                TunnelState.dnsStatus.value = message
                TunnelState.reportError(message)
                context.errorCode(DNS_RCODE_SERVFAIL)
            }
        }
    }

    private fun findUnderlyingNetwork(): Network? {
        connectivityManager.activeNetwork
            ?.takeIf(::isPhysicalInternetNetwork)
            ?.let { return it }

        return connectivityManager.allNetworks
            .asSequence()
            .filter(::isPhysicalInternetNetwork)
            .maxByOrNull(::networkPriority)
    }

    private fun isPhysicalInternetNetwork(network: Network): Boolean {
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        return !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun networkPriority(network: Network): Int {
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return Int.MIN_VALUE
        val hasDefaultRoute = connectivityManager.getLinkProperties(network)
            ?.routes
            ?.any { it.isDefaultRoute } == true
        return (if (hasDefaultRoute) 2 else 0) +
            (if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 1 else 0)
    }

    private companion object {
        const val TAG = "AndroidLocalDns"
        const val DNS_RCODE_SERVFAIL = 2
    }
}
