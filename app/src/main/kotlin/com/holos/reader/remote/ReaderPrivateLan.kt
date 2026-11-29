package com.holos.reader.remote

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket

/** No DNS resolution: only canonical decimal IPv4 or an unscoped numeric IPv6 literal. */
internal fun readerLiteralIp(host: String): InetAddress? {
    if (host.startsWith('[') && host.endsWith(']')) {
        val literal = host.substring(1, host.length - 1)
        // Only ULA can later pass the private check. Reject scoped and mapped forms.
        if (':' !in literal || literal.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' && it != ':' }) return null
        return runCatching { InetAddress.getByName(literal) }.getOrNull() as? Inet6Address
    }
    val octets = host.split('.')
    if (octets.size != 4) return null
    val bytes = ByteArray(4)
    for ((index, octet) in octets.withIndex()) {
        if (octet.isEmpty() || octet.length > 3 || octet.any { it !in '0'..'9' } ||
            (octet.length > 1 && octet.startsWith('0'))
        ) return null
        bytes[index] = octet.toInt().takeIf { it <= 255 }?.toByte() ?: return null
    }
    return InetAddress.getByAddress(bytes)
}

internal fun privateReaderIp(host: String): InetAddress? {
    val ip = readerLiteralIp(host) ?: return null
    val first = ip.address[0].toInt() and 0xff
    val second = ip.address[1].toInt() and 0xff
    return when (ip) {
        is Inet4Address -> ip.takeIf { first == 10 || first == 172 && second in 16..31 || first == 192 && second == 168 }
        is Inet6Address -> ip.takeIf { first == 0xfd } // Locally assigned ULA, not reserved fc00::/8.
        else -> null
    }
}

internal fun sharedReaderPrefix(first: InetAddress, second: InetAddress, prefix: Int): Boolean {
    val a = first.address
    val b = second.address
    if (a.size != b.size || prefix !in 1..a.size * 8) return false
    val complete = prefix / 8
    for (i in 0 until complete) if (a[i] != b[i]) return false
    val remainder = prefix % 8
    return remainder == 0 || (a[complete].toInt() xor b[complete].toInt()) and (0xff shl (8 - remainder) and 0xff) == 0
}

/**
 * Re-check on every request; never fall back to the default network, a VPN, or a gateway route.
 * Bind the socket before connecting so route changes fail closed rather than use another network.
 */
internal fun androidDirectLanSocket(context: Context, address: InetAddress): Socket {
    val manager = context.getSystemService(ConnectivityManager::class.java)
        ?: throw ReaderApiException(ReaderApiProblem.DIRECT_LAN_REQUIRED)
    @Suppress("DEPRECATION")
    val eligible = manager.allNetworks.filter { network ->
        val caps = manager.getNetworkCapabilities(network) ?: return@filter false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
            !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        ) return@filter false
        val link = manager.getLinkProperties(network) ?: return@filter false
        if (link.linkAddresses.none { sharedReaderPrefix(it.address, address, it.prefixLength) }) return@filter false
        val matchingRoutes = link.routes.filter { it.destination.contains(address) }
        val bestPrefix = matchingRoutes.maxOfOrNull { it.destination.prefixLength } ?: return@filter false
        bestPrefix > 0 && matchingRoutes.filter { it.destination.prefixLength == bestPrefix }.all { !it.hasGateway() }
    }
    return eligible.singleOrNull()?.socketFactory?.createSocket()
        ?: throw ReaderApiException(ReaderApiProblem.DIRECT_LAN_REQUIRED)
}
