package ru.local.shmel_tv

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.system.OsConstants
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
import java.net.InetAddress
import java.net.NetworkInterface

internal class SingBoxPlatform(
    private val vpnService: VpnService,
    private val onTunEstablished: (android.os.ParcelFileDescriptor) -> Unit
) : PlatformInterface {
    private val dnsTransport = AndroidLocalDnsTransport(vpnService)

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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }
        builder.setUnderlyingNetworks(arrayOf(dnsTransport.underlyingNetwork()))

        addPrefixes(options.getInet4Address(), builder::addAddress)
        addPrefixes(options.getInet6Address(), builder::addAddress)

        if (options.getAutoRoute()) {
            if (options.getDNSMode()?.getValue() != Libbox.DNSModeDisabled) {
                options.getDNSServerAddress().toList().forEach(builder::addDnsServer)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val ipv4Routes = options.getInet4RouteAddress().toList()
                if (ipv4Routes.isNotEmpty()) {
                    addPrefixes(ipv4Routes.iteratorAdapter(), builder::addRoute)
                } else if (options.getInet4Address().hasNext()) {
                    builder.addRoute("0.0.0.0", 0)
                }
                val ipv6Routes = options.getInet6RouteAddress().toList()
                if (ipv6Routes.isNotEmpty()) {
                    addPrefixes(ipv6Routes.iteratorAdapter(), builder::addRoute)
                } else if (options.getInet6Address().hasNext()) {
                    builder.addRoute("::", 0)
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
                addPrefixes(options.getInet4RouteRange(), builder::addRoute)
                addPrefixes(options.getInet6RouteRange(), builder::addRoute)
            }
        }

        val includePackages = options.getIncludePackage().toList()
        val excludePackages = options.getExcludePackage().toList()
        if (includePackages.isNotEmpty()) {
            includePackages.forEach(builder::addAllowedApplication)
        } else if (excludePackages.isNotEmpty()) {
            excludePackages.forEach(builder::addDisallowedApplication)
        }
        if (!options.getInet6Address().hasNext()) {
            builder.allowFamily(OsConstants.AF_INET)
        }

        val descriptor = builder.establish()
            ?: throw IOException("Не удалось создать Android VPN-интерфейс")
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

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) = Unit

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) = Unit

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
}
