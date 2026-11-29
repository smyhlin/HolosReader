package com.holos.reader.remote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

internal const val READER_DNS_SD_TYPE = "_holosreader._tcp."

// Legacy Android returns "._holosreader._tcp" for resolved records; API revisions may
// retain the trailing dot or local DNS-SD domain. Accept only this specific service.
internal fun isReaderDnsSdType(type: String): Boolean {
    val service = type.trimEnd('.').removePrefix(".").removeSuffix(".local")
    return service.equals(READER_DNS_SD_TYPE.removeSuffix("."), ignoreCase = true)
}

internal data class ReaderLanCandidate(val name: String, val origin: ReaderOrigin)

internal enum class ReaderLanEmptyReason { START_FAILED, NO_ANNOUNCEMENTS, UNRESOLVED, INCOMPATIBLE }

internal fun readerLanEmptyReason(failed: Boolean, discovered: Int, resolved: Int): ReaderLanEmptyReason = when {
    failed -> ReaderLanEmptyReason.START_FAILED
    discovered == 0 -> ReaderLanEmptyReason.NO_ANNOUNCEMENTS
    resolved < discovered -> ReaderLanEmptyReason.UNRESOLVED
    else -> ReaderLanEmptyReason.INCOMPATIBLE
}

internal data class ReaderLanBrowseResult(val candidates: List<ReaderLanCandidate>, val emptyReason: ReaderLanEmptyReason)

private fun Map<String, ByteArray>.text(key: String): String? = this[key]?.let { bytes ->
    if (bytes.isEmpty() || bytes.size > 255) return null
    runCatching {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    }.getOrNull()?.takeIf { it.all { c -> c in '!'..'~' } }
}

internal fun readerLanCandidates(
    name: String,
    type: String,
    port: Int,
    attributes: Map<String, ByteArray>,
    addresses: List<InetAddress>,
): List<ReaderLanCandidate> {
    if (!isReaderDnsSdType(type) || port !in 1..65535 ||
        attributes.text("api") != "1") return emptyList()
    val label = name.filter { c -> !Character.isISOControl(c) && Character.getType(c) != Character.FORMAT.toInt() }
        .trim().take(64).ifEmpty { "Holos Reader" }
    return when (attributes.text("scheme")) {
        "https" -> {
            // TXT 'host' is the certificate identity, not the numeric address returned by resolution.
            // An explicitly advertised IP identity must match one of the resolved IPs.
            val identity = attributes.text("host") ?: return emptyList()
            val origin = runCatching {
                val uri = URI("https", null, identity, port, null, null, null)
                ReaderOrigin.parse(uri.toASCIIString())
            }.getOrNull() ?: return emptyList()
            val literal = readerLiteralIp(requireNotNull(origin.uri.host))
            if (literal != null && literal !in addresses) return emptyList()
            listOf(ReaderLanCandidate(label, origin))
        }
        "http" -> addresses.asSequence().mapNotNull { ip ->
            val value = ip.hostAddress ?: return@mapNotNull null
            val host = if (ip is Inet6Address) "[$value]" else value
            runCatching { ReaderOrigin.parsePrivateLanAddress("$host:$port") }.getOrNull()
        }.distinctBy { it.address }.map { ReaderLanCandidate(label, it) }.toList()
        else -> emptyList()
    }
}

/** Foreground, one-shot DNS-SD browse. Resolution never connects to an endpoint. */
@Suppress("DEPRECATION") // API 29+ fallback, only one resolution active per browse.
internal class ReaderLanDiscovery(
    context: Context,
    private val finished: (ReaderLanBrowseResult) -> Unit,
) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<NsdServiceInfo>()
    private val names = mutableSetOf<String>()
    private val results = linkedMapOf<String, List<ReaderLanCandidate>>()
    private val resolved = mutableSetOf<String>()
    private var started = false
    private var stopped = false
    private var resolving: String? = null
    private val graceTimeout = Runnable { finish(false) }
    private val timeout = Runnable {
        // Legacy Android offers no public way to interrupt an in-flight NSD resolution.
        // Give it a small bounded grace period rather than reporting a PTR hit as absent.
        if (resolving == null || results.isNotEmpty()) finish(false) else main.postDelayed(graceTimeout, 4_000L)
    }

    private val discovery = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) { }
        override fun onDiscoveryStopped(serviceType: String) { }
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { main.post { finish(true) } }
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { main.post { finish(true) } }
        override fun onServiceLost(service: NsdServiceInfo) {
            main.post {
                if (stopped) return@post
                names.remove(service.serviceName)
                resolved.remove(service.serviceName)
                queue.removeAll { it.serviceName == service.serviceName }
                results.remove(service.serviceName)
            }
        }
        override fun onServiceFound(service: NsdServiceInfo) {
            main.post {
                if (stopped || !isReaderDnsSdType(service.serviceType) ||
                    names.size >= 32 || !names.add(service.serviceName)
                ) return@post
                if (resolving != service.serviceName) queue.addLast(service)
                resolveNext()
            }
        }
    }

    fun start() {
        if (stopped || started) return
        val manager = nsd ?: return finish(true)
        try {
            started = true
            manager.discoverServices(READER_DNS_SD_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery)
            main.postDelayed(timeout, 8_000L)
        } catch (_: RuntimeException) {
            finish(true)
        }
    }

    fun cancel() {
        if (stopped) return
        stopped = true
        main.removeCallbacks(timeout)
        main.removeCallbacks(graceTimeout)
        if (started) runCatching { nsd?.stopServiceDiscovery(discovery) }
        queue.clear()
    }

    private fun finish(error: Boolean) {
        if (stopped) return
        cancel()
        val candidates = results.values.flatten().distinctBy { it.origin.address }.take(16)
        finished(ReaderLanBrowseResult(candidates, readerLanEmptyReason(error, names.size, resolved.size)))
    }

    private fun resolveNext() {
        if (stopped || resolving != null || queue.isEmpty() || results.size >= 16) return
        val service = queue.removeFirst()
        val manager = nsd ?: return finish(true)
        resolving = service.serviceName
        val callback = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                main.post { resolving = null; resolveNext() }
            }
            override fun onServiceResolved(info: NsdServiceInfo) {
                main.post {
                    if (stopped) return@post
                    resolving = null
                    if (service.serviceName in names) {
                        resolved.add(service.serviceName)
                        val addresses = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
                        val candidates = readerLanCandidates(info.serviceName, info.serviceType, info.port, info.attributes, addresses).take(16)
                        if (candidates.isNotEmpty()) results[service.serviceName] = candidates
                    }
                    resolveNext()
                }
            }
        }
        try {
            manager.resolveService(service, callback)
        } catch (_: RuntimeException) {
            resolving = null
            resolveNext()
        }
    }
}
