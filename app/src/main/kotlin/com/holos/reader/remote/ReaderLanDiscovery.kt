package com.holos.reader.remote

import android.annotation.TargetApi
import android.content.Context
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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
import java.util.concurrent.Executor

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
    private val mainExecutor = Executor { main.post(it) }
    private data class ServiceKey(val name: String, val network: Network?)
    private val queue = ArrayDeque<NsdServiceInfo>()
    private val names = mutableSetOf<ServiceKey>()
    private val results = linkedMapOf<ServiceKey, List<ReaderLanCandidate>>()
    private val resolved = mutableSetOf<ServiceKey>()
    private val subscriptions = mutableMapOf<ServiceKey, () -> Unit>()
    private var started = false
    private var stopped = false
    private var resolving: ServiceKey? = null
    private val mode: String get() = when {
        Build.VERSION.SDK_INT >= 34 -> "scoped_callback"
        Build.VERSION.SDK_INT >= 33 -> "scoped_legacy_resolve"
        else -> "legacy"
    }
    private fun log(phase: String, error: Int = 0) = ReaderLanDiagnostics.browse(mode, phase, names.size, resolved.size, error)
    private fun key(service: NsdServiceInfo): ServiceKey = ServiceKey(
        service.serviceName, if (Build.VERSION.SDK_INT >= 33) service.network else null,
    )
    private val graceTimeout = Runnable { finish(false) }
    private val timeout = Runnable {
        // Legacy Android offers no public way to interrupt an in-flight NSD resolution.
        // Give it a small bounded grace period rather than reporting a PTR hit as absent.
        if ((resolving == null && subscriptions.isEmpty()) || results.isNotEmpty()) finish(false) else {
            log("resolve_grace")
            main.postDelayed(graceTimeout, 4_000L)
        }
    }

    private val discovery = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) { main.post { if (!stopped) log("browse_started") } }
        override fun onDiscoveryStopped(serviceType: String) { }
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            main.post { if (!stopped) { log("browse_start_failed", errorCode); finish(true) } }
        }
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            main.post { if (!stopped) { log("browse_stop_failed", errorCode); finish(true) } }
        }
        override fun onServiceLost(service: NsdServiceInfo) {
            main.post {
                if (stopped) return@post
                val target = key(service)
                names.remove(target)
                resolved.remove(target)
                queue.removeAll { key(it) == target }
                results.remove(target)
                subscriptions.remove(target)?.invoke()
                log("announcement_lost")
                resolveNext()
            }
        }
        override fun onServiceFound(service: NsdServiceInfo) {
            main.post {
                if (stopped || !isReaderDnsSdType(service.serviceType)) return@post
                val target = key(service)
                if (names.size >= 32 || !names.add(target)) return@post
                log("announcement")
                if (resolving != target) queue.addLast(service)
                resolveNext()
            }
        }
    }

    fun start() {
        if (stopped || started) return
        val manager = nsd ?: return finish(true)
        try {
            started = true
            if (Build.VERSION.SDK_INT >= 33) {
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                    .build()
                // Transport types are alternatives. Android owns network selection and policy.
                manager.discoverServices(READER_DNS_SD_TYPE, NsdManager.PROTOCOL_DNS_SD, request, mainExecutor, discovery)
            } else {
                manager.discoverServices(READER_DNS_SD_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery)
            }
            main.postDelayed(timeout, 8_000L)
        } catch (_: RuntimeException) {
            log("browse_exception")
            finish(true)
        }
    }

    fun cancel() {
        if (stopped) return
        stopped = true
        main.removeCallbacks(timeout)
        main.removeCallbacks(graceTimeout)
        if (started) runCatching { nsd?.stopServiceDiscovery(discovery) }
        val close = subscriptions.values.toList()
        subscriptions.clear()
        close.forEach { it() }
        queue.clear()
    }

    private fun finish(error: Boolean) {
        if (stopped) return
        log(if (resolving != null || subscriptions.isNotEmpty()) "complete_pending" else "complete")
        cancel()
        val candidates = results.values.flatten().distinctBy { it.origin.address }.take(16)
        finished(ReaderLanBrowseResult(candidates, readerLanEmptyReason(error, names.size, resolved.size)))
    }

    private fun resolveNext() {
        if (stopped || queue.isEmpty() || results.size >= 16) return
        val manager = nsd ?: return finish(true)
        if (Build.VERSION.SDK_INT >= 34) {
            while (queue.isNotEmpty() && subscriptions.size < 4 && results.size < 16) {
                resolveModern(manager, queue.removeFirst())
            }
            return
        }
        if (resolving != null) return
        val service = queue.removeFirst()
        val target = key(service)
        resolving = target
        val callback = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                main.post {
                    if (stopped) return@post
                    resolving = null
                    log("resolve_failed", errorCode)
                    resolveNext()
                }
            }
            override fun onServiceResolved(info: NsdServiceInfo) {
                main.post {
                    if (stopped) return@post
                    resolving = null
                    acceptResolution(target, info, listOfNotNull(info.host))
                    resolveNext()
                }
            }
        }
        try {
            log("resolve_started")
            manager.resolveService(service, callback)
        } catch (_: RuntimeException) {
            resolving = null
            log("resolve_exception")
            resolveNext()
        }
    }

    private fun acceptResolution(target: ServiceKey, info: NsdServiceInfo, addresses: List<InetAddress>): Boolean {
        if (target !in names) return false
        resolved.add(target)
        val candidates = readerLanCandidates(info.serviceName, info.serviceType, info.port, info.attributes, addresses).take(16)
        if (candidates.isNotEmpty()) results[target] = candidates
        log(if (candidates.isEmpty()) "resolved_incompatible" else "candidate")
        return candidates.isNotEmpty()
    }

    @TargetApi(34)
    private fun resolveModern(manager: NsdManager, service: NsdServiceInfo) {
        val target = key(service)
        lateinit var release: () -> Unit
        fun current(): Boolean = !stopped && subscriptions[target] === release
        fun close(phase: String, errorCode: Int = 0) {
            if (!current()) return
            subscriptions.remove(target)?.invoke()
            log(phase, errorCode)
            resolveNext()
        }
        val deadline = Runnable { close("resolve_timeout") }
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceUpdated(info: NsdServiceInfo) {
                if (!current()) return
                if (acceptResolution(target, info, info.hostAddresses)) close("resolve_done")
            }
            override fun onServiceLost() { close("resolve_lost") }
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) { close("resolve_failed", errorCode) }
            override fun onServiceInfoCallbackUnregistered() { close("resolve_unregistered") }
        }
        release = {
            main.removeCallbacks(deadline)
            runCatching { manager.unregisterServiceInfoCallback(callback) }
        }
        subscriptions[target] = release
        try {
            log("resolve_started")
            manager.registerServiceInfoCallback(service, mainExecutor, callback)
            main.postDelayed(deadline, 3_000L)
        } catch (_: RuntimeException) {
            subscriptions.remove(target)?.invoke()
            log("resolve_exception")
        }
    }
}
