package com.holos.reader.remote

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import android.system.ErrnoException
import android.system.OsConstants
import java.io.IOException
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

internal fun isReaderPhysicalLan(caps: NetworkCapabilities): Boolean =
    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
        (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))

internal fun readerOnLink(hasLocalPrefix: Boolean, bestPrefix: Int?, allBestRoutesDirect: Boolean): Boolean =
    hasLocalPrefix && bestPrefix != null && bestPrefix > 0 && allBestRoutesDirect

internal fun readerLanPolicyDenied(err: Throwable): Boolean =
    generateSequence(err) { it.cause }.take(8).any {
        it is SecurityException || it is ErrnoException && it.errno in setOf(OsConstants.EACCES, OsConstants.EPERM)
    }

/**
 * Re-check on every request; never fall back to the default network, a VPN, or a gateway route.
 * Bind the socket before connecting so route changes fail closed rather than use another network.
 */
internal fun androidDirectLanSocket(context: Context, address: InetAddress): Socket {
    val manager = context.getSystemService(ConnectivityManager::class.java)
        ?: throw ReaderApiException(ReaderApiProblem.DIRECT_LAN_REQUIRED)
    val defaultVpn = ReaderLanDiagnostics.active && manager.activeNetwork?.let(manager::getNetworkCapabilities)
        ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    @Suppress("DEPRECATION") val local = manager.allNetworks.filter { network ->
        val caps = manager.getNetworkCapabilities(network) ?: return@filter false
        isReaderPhysicalLan(caps)
    }
    val eligible = local.filter { network ->
        val link = manager.getLinkProperties(network) ?: return@filter false
        val localPrefix = link.linkAddresses.any { sharedReaderPrefix(it.address, address, it.prefixLength) }
        val matchingRoutes = link.routes.filter { it.destination.contains(address) }
        val bestPrefix = matchingRoutes.maxOfOrNull { it.destination.prefixLength }
        val direct = matchingRoutes.filter { it.destination.prefixLength == bestPrefix }.all {
            !it.hasGateway() && (Build.VERSION.SDK_INT < 33 || it.type == RouteInfo.RTN_UNICAST)
        }
        readerOnLink(localPrefix, bestPrefix, direct)
    }
    val network = eligible.singleOrNull()
    if (network == null) {
        ReaderLanDiagnostics.route(if (eligible.isEmpty()) "no_direct_route" else "ambiguous_route", defaultVpn, local.size, eligible.size)
        throw ReaderApiException(ReaderApiProblem.DIRECT_LAN_REQUIRED)
    }
    return try {
        // Android/netd can reject this bind (e.g. its current VPN policy). Never use an
        // unbound/default socket if the system rejects it.
        network.socketFactory.createSocket().also {
            ReaderLanDiagnostics.route("socket_bound", defaultVpn, local.size, eligible.size)
        }
    } catch (err: Exception) {
        val denied = readerLanPolicyDenied(err)
        ReaderLanDiagnostics.route(if (denied) "bind_denied" else "bind_failed", defaultVpn, local.size, eligible.size)
        if (denied) throw ReaderApiException(ReaderApiProblem.LAN_POLICY_DENIED)
        if (err is IOException) throw err
        throw ReaderApiException(ReaderApiProblem.NETWORK)
    }
}
