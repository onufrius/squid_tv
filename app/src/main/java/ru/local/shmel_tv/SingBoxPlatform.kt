package ru.local.shmel_tv

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.system.OsConstants
import android.util.Log
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterface as SingBoxNetworkInterface
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.RoutePrefix
import io.nekohasekai.libbox.RoutePrefixIterator
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException

internal class SingBoxPlatform(
    private val vpnService: VpnService,
    private val onTunEstablished: (android.os.ParcelFileDescriptor) -> Unit
) : PlatformInterface {
    private val dnsTransport = AndroidLocalDnsTransport(vpnService)
    private val connectivityManager =
        vpnService.getSystemService(ConnectivityManager::class.java)
    @Volatile private var defaultInterfaceListener: InterfaceUpdateListener? = null
    @Volatile private var defaultInterfaceCallback: ConnectivityManager.NetworkCallback? = null

    override fun localDNSTransport(): LocalDNSTransport = dnsTransport

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        if (!vpnService.protect(fd)) {
            throw IOException("Не удалось защитить соединение sing-box от VPN-маршрутизации")
        }
    }

    override fun openTun(options: TunOptions): Int {
        val builder = vpnService.Builder()
            .setSession("Shmel_TV")
            .setMtu(options.getMTU())
        var routeStatus = "auto_route disabled"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        addPrefixes(options.getInet4Address(), builder::addAddress)
        addPrefixes(options.getInet6Address(), builder::addAddress)

        if (options.getAutoRoute()) {
            val dnsServers = dnsTransport.dnsServers()
            dnsServers.forEach(builder::addDnsServer)
            TunnelState.dnsStatus.value =
                "DNS вне прокси: ${dnsServers.joinToString { it.hostAddress }}"
            val ipv4Routes: List<IpRoute>
            val ipv6Routes: List<IpRoute>
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ipv4Routes = options.getInet4RouteAddress().toList().map {
                    IpRoute(InetAddress.getByName(it.address()), it.prefix())
                }
                ipv6Routes = options.getInet6RouteAddress().toList().map {
                    IpRoute(InetAddress.getByName(it.address()), it.prefix())
                }
                options.getInet4RouteExcludeAddress().toList().forEach {
                    builder.excludeRoute(
                        android.net.IpPrefix(InetAddress.getByName(it.address()), it.prefix())
                    )
                }
                options.getInet6RouteExcludeAddress().toList().forEach {
                    builder.excludeRoute(
                        android.net.IpPrefix(InetAddress.getByName(it.address()), it.prefix())
                    )
                }
            } else {
                ipv4Routes = options.getInet4RouteRange().toList().map {
                    IpRoute(InetAddress.getByName(it.address()), it.prefix())
                }
                ipv6Routes = options.getInet6RouteRange().toList().map {
                    IpRoute(InetAddress.getByName(it.address()), it.prefix())
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                dnsServers.forEach {
                    builder.excludeRoute(android.net.IpPrefix(it, it.address.size * 8))
                }
            }
            val legacyDnsRouteExclusions = if (
                Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
            ) {
                legacyDnsRouteExclusions(dnsServers)
            } else {
                emptyList()
            }
            val hasIpv4Exclusions = options.getInet4RouteExcludeAddress().hasNext()
            val hasIpv6Exclusions = options.getInet6RouteExcludeAddress().hasNext()
            val appliedIpv4Routes = applyRoutes(
                ipv4Routes,
                options.getInet4Address().hasNext(),
                hasIpv4Exclusions,
                InetAddress.getByName("0.0.0.0"),
                legacyDnsRouteExclusions.filterIsInstance<Inet4Address>(),
                builder
            )
            val appliedIpv6Routes = applyRoutes(
                ipv6Routes,
                options.getInet6Address().hasNext(),
                hasIpv6Exclusions,
                InetAddress.getByName("::"),
                legacyDnsRouteExclusions.filterIsInstance<Inet6Address>(),
                builder
            )
            routeStatus = buildString {
                append("IPv4: ")
                append(
                    routeSummary(
                        appliedIpv4Routes,
                        options.getInet4Address().hasNext(),
                        hasIpv4Exclusions,
                        "0.0.0.0/0"
                    )
                )
                append("; IPv6: ")
                append(
                    routeSummary(
                        appliedIpv6Routes,
                        options.getInet6Address().hasNext(),
                        hasIpv6Exclusions,
                        "::/0"
                    )
                )
                append("; DNS вне TUN: ")
                append(dnsServers.joinToString { it.hostAddress })
            }
        }

        val includePackages = options.getIncludePackage().toList()
        val excludePackages = options.getExcludePackage().toList()
        if (includePackages.isNotEmpty()) {
            includePackages.forEach(builder::addAllowedApplication)
        } else if (excludePackages.isNotEmpty()) {
            excludePackages.forEach(builder::addDisallowedApplication)
        }
        val descriptor = builder.establish()
            ?: throw IOException("Не удалось создать Android VPN-интерфейс")
        TunnelState.tunRouteStatus.value = routeStatus
        onTunEstablished(descriptor)
        return descriptor.fd
    }

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int
    ): ConnectionOwner {
        throw UnsupportedOperationException("Определение владельца соединения отключено")
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {
        closeDefaultInterfaceMonitor(defaultInterfaceListener)
        if (listener == null) return
        defaultInterfaceListener = listener
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = publishDefaultInterface()

            override fun onLost(network: Network) = publishDefaultInterface()

            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: android.net.LinkProperties
            ) = publishDefaultInterface()
        }
        connectivityManager.registerNetworkCallback(
            NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build(),
            callback
        )
        defaultInterfaceCallback = callback
        publishDefaultInterface()
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {
        val callback = defaultInterfaceCallback
        defaultInterfaceCallback = null
        if (callback != null) {
            connectivityManager.unregisterNetworkCallback(callback)
        }
        defaultInterfaceListener = null
    }

    private fun publishDefaultInterface() {
        val listener = defaultInterfaceListener ?: return
        val name = dnsTransport.underlyingInterfaceName()
        if (name.isNullOrBlank()) {
            listener.updateDefaultInterface("", -1, false, false)
            return
        }
        val networkInterface = try {
            NetworkInterface.getByName(name)
        } catch (exception: SocketException) {
            Log.e(TAG, "Не удалось получить индекс физического интерфейса $name", exception)
            TunnelState.reportError("Не удалось определить физический интерфейс $name")
            return
        }
        if (networkInterface == null) {
            TunnelState.reportError("Физический интерфейс $name не найден")
            return
        }
        listener.updateDefaultInterface(name, networkInterface.index, false, false)
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val connectivity = vpnService.getSystemService(ConnectivityManager::class.java)
        val interfaces = mutableListOf<SingBoxNetworkInterface>()
        val systemInterfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        connectivity.allNetworks.forEach { network ->
            val properties = connectivity.getLinkProperties(network) ?: return@forEach
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return@forEach
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@forEach
            val name = properties.interfaceName ?: return@forEach
            val systemInterface = systemInterfaces.firstOrNull { it.name == name } ?: return@forEach
            val type = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                else -> Libbox.InterfaceTypeOther
            }
            val flags = if (
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            ) {
                OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            } else {
                0
            }
            val singBoxInterface = SingBoxNetworkInterface().apply {
                setIndex(systemInterface.index)
                setMTU(systemInterface.mtu)
                setName(name)
                setAddresses(systemInterface.interfaceAddresses.map {
                    "${it.address.hostAddress}/${it.networkPrefixLength}"
                }.iteratorAdapter())
                setFlags(flags)
                setType(type)
                setDNSServer(properties.dnsServers.mapNotNull { it.hostAddress }.iteratorAdapter())
                setGateway(properties.routes
                    .filter { it.destination.prefixLength == 0 }
                    .mapNotNull { it.gateway?.hostAddress }
                    .iteratorAdapter())
                setMetered(!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            }
            interfaces += singBoxInterface
        }
        return NetworkInterfaceIteratorAdapter(interfaces)
    }

    override fun underNetworkExtension(): Boolean = false

    override fun underAppStore(): Boolean = false

    override fun includeAllNetworks(): Boolean = false

    override fun readWIFIState(): WIFIState = WIFIState("", "")

    override fun clearDNSCache() = Unit

    override fun sendNotification(notification: io.nekohasekai.libbox.Notification) = Unit

    override fun cancelNotification(identifier: String, typeID: Int) = Unit

    override fun startNeighborMonitor(listener: NeighborUpdateListener?) = Unit

    override fun closeNeighborMonitor(listener: NeighborUpdateListener?) = Unit

    override fun registerMyInterface(name: String) = Unit

    override fun usePlatformShell(): Boolean = false

    override fun checkPlatformShell() {
        throw UnsupportedOperationException("Оболочка платформы не поддерживается")
    }

    override fun openShellSession(
        user: PlatformUser,
        command: String,
        environ: StringIterator,
        term: String,
        rows: Int,
        cols: Int
    ): ShellSession {
        throw UnsupportedOperationException("Оболочка платформы не поддерживается")
    }

    override fun lookupUser(username: String): PlatformUser {
        throw UnsupportedOperationException("Пользователи платформы не поддерживаются")
    }

    override fun lookupSFTPServer(): String {
        throw UnsupportedOperationException("SFTP платформы не поддерживается")
    }

    override fun readSystemSSHHostKey(): String {
        throw UnsupportedOperationException("SSH платформы не поддерживается")
    }

    override fun tailscaleHostname(): String = "Shmel_TV"

    override fun usePlatformBridge(): Boolean = false

    override fun createBridge(options: BridgeOptions): BridgeSession {
        throw UnsupportedOperationException("Сетевой мост платформы не поддерживается")
    }

    private fun addPrefixes(
        prefixes: RoutePrefixIterator,
        add: (String, Int) -> Unit
    ) {
        while (prefixes.hasNext()) {
            val prefix = prefixes.next()
            add(prefix.address(), prefix.prefix())
        }
    }

    private fun routeSummary(
        routes: List<IpRoute>,
        hasAddress: Boolean,
        hasExclusions: Boolean,
        fallbackRoute: String
    ): String = when {
        routes.isNotEmpty() -> routes.joinToString {
            "${it.address.hostAddress}/${it.prefixLength}"
        }
        hasAddress && !hasExclusions -> fallbackRoute
        hasAddress -> "no routes; exclusions present"
        else -> "disabled"
    }

    private fun applyRoutes(
        routes: List<IpRoute>,
        hasAddress: Boolean,
        hasExclusions: Boolean,
        fallbackAddress: InetAddress,
        dnsServers: List<InetAddress>,
        builder: VpnService.Builder
    ): List<IpRoute> {
        val requestedRoutes = when {
            routes.isNotEmpty() -> routes
            hasAddress && !hasExclusions -> listOf(IpRoute(fallbackAddress, 0))
            else -> emptyList()
        }
        val appliedRoutes = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            excludeIpAddresses(requestedRoutes, dnsServers)
        } else {
            requestedRoutes
        }
        appliedRoutes.forEach { builder.addRoute(it.address, it.prefixLength) }
        return requestedRoutes
    }

    private fun List<RoutePrefix>.iteratorAdapter(): RoutePrefixIterator =
        RoutePrefixIteratorAdapter(this)

    private fun List<String>.iteratorAdapter(): StringIterator = StringIteratorAdapter(this)

    private fun RoutePrefixIterator.toList(): List<RoutePrefix> = buildList {
        while (hasNext()) add(next())
    }

    private fun StringIterator.toList(): List<String> = buildList {
        while (hasNext()) add(next())
    }

    private class StringIteratorAdapter(private val values: List<String>) : StringIterator {
        private var index = 0

        override fun len(): Int = values.size

        override fun hasNext(): Boolean = index < values.size

        override fun next(): String = values[index++]
    }

    private class RoutePrefixIteratorAdapter(
        private val values: List<RoutePrefix>
    ) : RoutePrefixIterator {
        private var index = 0

        override fun hasNext(): Boolean = index < values.size

        override fun next(): RoutePrefix = values[index++]
    }

    private class NetworkInterfaceIteratorAdapter(
        private val values: List<SingBoxNetworkInterface>
    ) : NetworkInterfaceIterator {
        private var index = 0

        override fun hasNext(): Boolean = index < values.size

        override fun next(): SingBoxNetworkInterface = values[index++]
    }

    private companion object {
        const val TAG = "SingBoxPlatform"
    }
}
