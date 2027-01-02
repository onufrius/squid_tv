package ru.local.shmel_tv

import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetAddress

internal data class IpRoute(val address: InetAddress, val prefixLength: Int)

internal fun legacyDnsRouteExclusions(dnsServers: List<InetAddress>): List<InetAddress> =
    dnsServers.filterIsInstance<Inet4Address>().take(1)

internal fun excludeIpAddresses(
    routes: List<IpRoute>,
    excludedAddresses: List<InetAddress>
): List<IpRoute> {
    var result = routes
    for (excluded in excludedAddresses) {
        result = result.flatMap { route ->
            if (!ipRouteContains(route, excluded)) {
                listOf(route)
            } else {
                val bitCount = excluded.address.size * 8
                val excludedValue = BigInteger(1, excluded.address)
                (route.prefixLength + 1..bitCount).map { prefixLength ->
                    val bitIndex = bitCount - prefixLength
                    val siblingValue = if (excludedValue.testBit(bitIndex)) {
                        excludedValue.clearBit(bitIndex)
                    } else {
                        excludedValue.setBit(bitIndex)
                    }
                    val hostBitCount = bitCount - prefixLength
                    val networkValue = siblingValue.shiftRight(hostBitCount)
                        .shiftLeft(hostBitCount)
                    IpRoute(
                        addressFromBigInteger(networkValue, bitCount / 8),
                        prefixLength
                    )
                }
            }
        }
    }
    return result
}

internal fun ipRouteContains(route: IpRoute, address: InetAddress): Boolean {
    if (route.address.address.size != address.address.size) return false
    val bitCount = address.address.size * 8
    require(route.prefixLength in 0..bitCount)
    val hostBitCount = bitCount - route.prefixLength
    val routeValue = BigInteger(1, route.address.address)
    val addressValue = BigInteger(1, address.address)
    return routeValue.shiftRight(hostBitCount) == addressValue.shiftRight(hostBitCount)
}

private fun addressFromBigInteger(value: BigInteger, byteCount: Int): InetAddress {
    val source = value.toByteArray()
    val sourceOffset = (source.size - byteCount).coerceAtLeast(0)
    val copiedBytes = source.size - sourceOffset
    val address = ByteArray(byteCount)
    System.arraycopy(source, sourceOffset, address, byteCount - copiedBytes, copiedBytes)
    return InetAddress.getByAddress(address)
}
