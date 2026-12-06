package com.pocketcloud.client

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.pocketcloud.shared.CloudClientConnector
import com.pocketcloud.shared.CloudCrypto
import com.pocketcloud.shared.CloudProtocol
import com.pocketcloud.shared.DiscoveryBeacon
import com.pocketcloud.shared.LanSubnetUtils
import com.pocketcloud.shared.PingResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class DiscoveredServer(
    val serviceName: String,
    val address: String, // e.g. "https://192.168.1.42:8080" or "K7M-9P2"
    val cloudId: String = "",
    val source: String = "Wi-Fi",
    val tlsCertSha256: String = ""
)

/**
 * 4-Layer Discovery Engine for Android:
 * 1) Android NSD (mDNS) with serialized resolveMutex, TXT "ips"/"cid"/"fp" fallback, and API 34+ callbacks
 * 2) Per-interface bound UDP Broadcast & Gateway Probe on port 45678
 * 3) Bound CIDR Subnet + Hotspot Gateway TCP/HTTPS (/api/ping) Scanner
 * 4) Same-Router Cloud WAN Auto-Discovery (defeats AP Isolation & 2.4GHz/5GHz Band Isolation!)
 */
class NsdDiscoveryManager(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var scope: CoroutineScope? = null
    private var udpListenSocket: DatagramSocket? = null
    // Runs inline on NsdManager's own background HandlerThread: zero thread leaks and never throws RejectedExecutionException on stop!
    private val callbackExecutor = Executor { runnable -> runCatching { runnable.run() } }
    private val activeInfoCallbacks = CopyOnWriteArrayList<Any>()
    private val resolveMutex = Mutex()

    private val pingClient: OkHttpClient = run {
        val tls = com.pocketcloud.shared.TlsCertManager.createClientTlsConfig(allowTofuForPrivateHost = true)
        OkHttpClient.Builder()
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(1500, TimeUnit.MILLISECONDS)
            .proxySelector(LanNetworkRouter.directLanProxySelector)
            .socketFactory(LanNetworkRouter.createSocketFactory(appContext))
            .sslSocketFactory(tls.sslSocketFactory, tls.trustManager)
            .hostnameVerifier(tls.hostnameVerifier)
            .build()
    }

    private val _servers = MutableStateFlow<List<DiscoveredServer>>(emptyList())
    val servers: StateFlow<List<DiscoveredServer>> = _servers.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _localIp = MutableStateFlow("")
    val localIp: StateFlow<String> = _localIp.asStateFlow()

    private val _scanStatus = MutableStateFlow("")
    val scanStatus: StateFlow<String> = _scanStatus.asStateFlow()

    fun startDiscovery() {
        stopDiscovery()
        _servers.value = emptyList()
        _isScanning.value = true

        val lanInterfaces = LanNetworkRouter.collectLanInterfaces(appContext)
        val primary = lanInterfaces.firstOrNull()
        _localIp.value = if (primary != null) "${primary.ip}/${primary.prefixLength}" else ""
        _scanStatus.value = if (primary != null) {
            "กำลังสแกน Wi-Fi (${primary.ip}) + Cloud Auto-Discovery..."
        } else {
            "กำลังค้นหาผ่าน Cloud Auto-Discovery..."
        }

        val scanScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = scanScope

        acquireMulticastLock()
        startNsdDiscovery(scanScope)
        startUdpDiscovery(scanScope)
        startSubnetPingScan(scanScope, lanInterfaces)
        startSameWanCloudDiscovery(scanScope)
    }

    fun stopDiscovery() {
        val listener = discoveryListener
        discoveryListener = null
        if (listener != null) {
            runCatching { nsdManager?.stopServiceDiscovery(listener) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            for (cb in activeInfoCallbacks) {
                @Suppress("UNCHECKED_CAST")
                runCatching {
                    nsdManager?.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback)
                }
            }
        }
        activeInfoCallbacks.clear()

        runCatching { udpListenSocket?.close() }
        udpListenSocket = null
        scope?.cancel()
        scope = null
        releaseMulticastLock()
        _isScanning.value = false
    }

    fun release() {
        stopDiscovery()
    }

    private fun addDiscovered(server: DiscoveredServer) {
        if (server.address.isBlank()) return
        _servers.update { current ->
            val cleanNewCode = CloudCrypto.normalizeCloudCode(server.cloudId)
            val existingIdx = current.indexOfFirst { existing ->
                existing.address.equals(server.address, ignoreCase = true) ||
                    (cleanNewCode.isNotBlank() &&
                        CloudCrypto.normalizeCloudCode(existing.cloudId) == cleanNewCode)
            }
            if (existingIdx < 0) {
                current + server
            } else {
                val existing = current[existingIdx]
                val newIsDirect = server.address.startsWith("https://", ignoreCase = true) ||
                    server.address.startsWith("http://", ignoreCase = true)
                val existingIsDirect = existing.address.startsWith("https://", ignoreCase = true) ||
                    existing.address.startsWith("http://", ignoreCase = true)
                if (!existingIsDirect && newIsDirect) {
                    current.toMutableList().apply {
                        set(
                            existingIdx,
                            server.copy(
                                cloudId = server.cloudId.ifBlank { existing.cloudId },
                                tlsCertSha256 = server.tlsCertSha256.ifBlank { existing.tlsCertSha256 }
                            )
                        )
                    }
                } else if (existing.cloudId.isBlank() && server.cloudId.isNotBlank() ||
                    existing.tlsCertSha256.isBlank() && server.tlsCertSha256.isNotBlank()
                ) {
                    current.toMutableList().apply {
                        set(
                            existingIdx,
                            existing.copy(
                                cloudId = existing.cloudId.ifBlank { server.cloudId },
                                tlsCertSha256 = existing.tlsCertSha256.ifBlank { server.tlsCertSha256 }
                            )
                        )
                    }
                } else {
                    current
                }
            }
        }
    }

    private fun acquireMulticastLock() {
        runCatching {
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wm?.createMulticastLock("PocketCloud::ClientDiscoveryLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
    }

    // Layer 1: Android NSD / mDNS
    private fun startNsdDiscovery(scanScope: CoroutineScope) {
        val manager = nsdManager ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                val normType = service.serviceType.trimEnd('.')
                if (normType.equals(CloudProtocol.NSD_SERVICE_TYPE, ignoreCase = true) ||
                    normType.contains("_pocketcloud", ignoreCase = true)
                ) {
                    resolveNsdService(manager, service, scanScope)
                }
            }
            override fun onServiceLost(service: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        discoveryListener = listener
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.discoverServices(
                    CloudProtocol.NSD_SERVICE_TYPE,
                    NsdManager.PROTOCOL_DNS_SD,
                    null as Network?,
                    callbackExecutor,
                    listener
                )
            } else {
                manager.discoverServices(
                    CloudProtocol.NSD_SERVICE_TYPE,
                    NsdManager.PROTOCOL_DNS_SD,
                    listener
                )
            }
        }
    }

    private fun resolveNsdService(manager: NsdManager, service: NsdServiceInfo, scanScope: CoroutineScope) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                    handleResolvedNsd(serviceInfo)
                }
                override fun onServiceLost() {}
                override fun onServiceInfoCallbackUnregistered() {}
            }
            activeInfoCallbacks.add(cb)
            runCatching {
                manager.registerServiceInfoCallback(service, callbackExecutor, cb)
            }
        } else {
            scanScope.launch {
                repeat(4) { attempt ->
                    val outcome = resolveMutex.withLock {
                        withTimeoutOrNull(3000L) {
                            suspendCancellableCoroutine<Pair<NsdServiceInfo?, Int>> { cont ->
                                @Suppress("DEPRECATION")
                                val listener = object : NsdManager.ResolveListener {
                                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                                        if (cont.isActive) cont.resume(null to errorCode)
                                    }
                                    override fun onServiceResolved(info: NsdServiceInfo) {
                                        if (cont.isActive) cont.resume(info to -1)
                                    }
                                }
                                runCatching { manager.resolveService(service, listener) }
                                    .onFailure {
                                        if (cont.isActive) cont.resume(null to NsdManager.FAILURE_INTERNAL_ERROR)
                                    }
                            }
                        }
                    }
                    val resolved = outcome?.first
                    if (resolved != null) {
                        handleResolvedNsd(resolved)
                        return@launch
                    }
                    if (outcome?.second == NsdManager.FAILURE_ALREADY_ACTIVE) {
                        delay(180L * (attempt + 1))
                    } else {
                        return@launch
                    }
                }
            }
        }
    }

    private fun handleResolvedNsd(info: NsdServiceInfo) {
        val port = info.port
        if (port <= 0) return
        val localIfaces = LanNetworkRouter.collectLanInterfaces(appContext)

        val directIpv4 = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.hostAddresses.filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress }?.hostAddress
        } else {
            @Suppress("DEPRECATION")
            (info.host as? Inet4Address)?.takeIf { !it.isLoopbackAddress }?.hostAddress
        }

        val txtIps = info.attributes["ips"]?.let { String(it, StandardCharsets.UTF_8) }
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            .orEmpty()
        val cid = info.attributes["cid"]?.let { String(it, StandardCharsets.UTF_8).trim() }.orEmpty()
        val fp = info.attributes["fp"]?.let { String(it, StandardCharsets.UTF_8).trim() }.orEmpty()
        val isTls = info.attributes["tls"]?.let { String(it, StandardCharsets.UTF_8).trim() } != "0"
        val scheme = if (isTls) "https" else "http"

        val chosenIp = directIpv4 ?: txtIps.firstOrNull { candidate ->
            localIfaces.any { LanSubnetUtils.isSameSubnet(it.address, candidate, it.prefixLength) }
        } ?: txtIps.firstOrNull()

        if (!chosenIp.isNullOrBlank()) {
            addDiscovered(
                DiscoveredServer(
                    serviceName = info.serviceName,
                    address = "$scheme://$chosenIp:$port",
                    cloudId = cid,
                    source = if (isTls) "Wi-Fi HTTPS (NSD)" else "Wi-Fi (NSD)",
                    tlsCertSha256 = fp
                )
            )
        } else if (cid.isNotBlank()) {
            addDiscovered(
                DiscoveredServer(
                    serviceName = info.serviceName,
                    address = CloudCrypto.formatCloudCodeDisplay(cid),
                    cloudId = cid,
                    source = "Cloud (NSD)",
                    tlsCertSha256 = fp
                )
            )
        }
    }

    // Layer 2: Per-interface bound UDP Probe + Passive Beacon Listener
    private fun startUdpDiscovery(scanScope: CoroutineScope) {
        // 2a. Passive listener on port 45678
        scanScope.launch {
            try {
                val ds = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(CloudProtocol.DISCOVERY_UDP_PORT))
                }
                udpListenSocket = ds
                val buf = ByteArray(1024)
                while (isActive && !ds.isClosed) {
                    val pkt = DatagramPacket(buf, buf.size)
                    ds.receive(pkt)
                    parseBeaconPacket(pkt, "Wi-Fi (UDP)")
                }
            } catch (_: Exception) {
            }
        }

        // 2b. Re-collect LAN interfaces dynamically every cycle and send bound UDP probes
        scanScope.launch {
            val probeBytes = CloudProtocol.DISCOVERY_PROBE_TEXT.toByteArray(StandardCharsets.UTF_8)
            while (isActive) {
                val interfaces = LanNetworkRouter.collectLanInterfaces(appContext)
                val primary = interfaces.firstOrNull()
                _localIp.value = if (primary != null) "${primary.ip}/${primary.prefixLength}" else ""

                for (iface in interfaces) {
                    runCatching {
                        DatagramSocket(null).use { probeSock ->
                            probeSock.reuseAddress = true
                            probeSock.broadcast = true
                            probeSock.soTimeout = 900
                            runCatching { iface.network?.bindSocket(probeSock) }
                            runCatching { probeSock.bind(InetSocketAddress(iface.address, 0)) }

                            val targets = linkedSetOf<InetAddress>()
                            iface.broadcast?.let { targets.add(it) }
                            iface.gatewayIps.forEach { gw ->
                                runCatching { targets.add(InetAddress.getByName(gw)) }
                            }
                            runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }

                            for (target in targets) {
                                runCatching {
                                    probeSock.send(
                                        DatagramPacket(
                                            probeBytes,
                                            probeBytes.size,
                                            target,
                                            CloudProtocol.DISCOVERY_UDP_PORT
                                        )
                                    )
                                }
                            }

                            val deadline = System.currentTimeMillis() + 900
                            val buf = ByteArray(1024)
                            while (isActive && System.currentTimeMillis() < deadline) {
                                val pkt = DatagramPacket(buf, buf.size)
                                val ok = runCatching { probeSock.receive(pkt); true }.getOrDefault(false)
                                if (!ok) break
                                parseBeaconPacket(pkt, "Wi-Fi (UDP)")
                            }
                        }
                    }
                }
                delay(2200)
            }
        }
    }

    private fun parseBeaconPacket(pkt: DatagramPacket, source: String) {
        val text = String(pkt.data, pkt.offset, pkt.length, StandardCharsets.UTF_8).trim()
        if (!text.startsWith("{")) return
        val beacon = runCatching {
            CloudProtocol.json.decodeFromString<DiscoveryBeacon>(text)
        }.getOrNull() ?: return
        if (beacon.app != "PocketCloud" || beacon.port <= 0) return
        val host = (pkt.address as? Inet4Address)?.hostAddress ?: return
        val scheme = if (beacon.tls) "https" else "http"
        addDiscovered(
            DiscoveredServer(
                serviceName = beacon.deviceName.ifBlank { "PocketCloud ($host)" },
                address = "$scheme://$host:${beacon.port}",
                cloudId = beacon.cloudId,
                source = if (beacon.tls) "Wi-Fi HTTPS (UDP)" else source,
                tlsCertSha256 = beacon.tlsCertSha256
            )
        )
    }

    // Layer 3: Bound CIDR Subnet + Hotspot Gateway TCP/HTTPS (/api/ping) Scanner
    private fun startSubnetPingScan(
        scanScope: CoroutineScope,
        initialInterfaces: List<ClientLanInterface>
    ) {
        scanScope.launch {
            try {
                // Fast priority pass: check loopback (same-device testing) and Hotspot/Router gateways FIRST (<50ms!)
                val priorityTargets = linkedSetOf("127.0.0.1")
                for (iface in initialInterfaces.take(2)) {
                    priorityTargets.addAll(iface.gatewayIps)
                    priorityTargets.add(iface.ip)
                }
                for (fastIp in priorityTargets) {
                    if (!isActive) return@launch
                    val matchingIface = initialInterfaces.firstOrNull {
                        fastIp != "127.0.0.1" && LanSubnetUtils.isSameSubnet(it.address, fastIp, it.prefixLength)
                    }
                    if (isBoundTcpPortOpen(fastIp, CloudProtocol.DEFAULT_PORT, 500, matchingIface)) {
                        probeHttpPing(fastIp, CloudProtocol.DEFAULT_PORT)
                    } else if (isBoundTcpPortOpen(fastIp, CloudProtocol.DEFAULT_PORT + 1, 500, matchingIface)) {
                        probeHttpPing(fastIp, CloudProtocol.DEFAULT_PORT + 1)
                    }
                }

                // Full CIDR subnet scan using pre-collected interfaces (zero Binder IPC inside loop!)
                val subnetPairs = mutableListOf<Pair<String, ClientLanInterface>>()
                val seen = priorityTargets.toMutableSet()
                for (iface in initialInterfaces.take(2)) {
                    val generated = LanSubnetUtils.generateScanTargets(
                        localAddr = iface.address,
                        prefixLength = iface.prefixLength,
                        priorityGateways = iface.gatewayIps,
                        maxHosts = 512
                    )
                    for (ip in generated) {
                        if (seen.add(ip)) {
                            subnetPairs.add(ip to iface)
                        }
                    }
                }

                // Keep semaphore at 24 so Dispatchers.IO always has plenty of free threads for OkHttp/UDP/Cloud!
                val semaphore = Semaphore(24)
                val pass1Jobs = subnetPairs.map { (candidateIp, iface) ->
                    launch {
                        semaphore.withPermit {
                            if (!isActive) return@withPermit
                            if (isBoundTcpPortOpen(candidateIp, CloudProtocol.DEFAULT_PORT, 650, iface)) {
                                probeHttpPing(candidateIp, CloudProtocol.DEFAULT_PORT)
                            }
                        }
                    }
                }
                pass1Jobs.joinAll()

                // Pass 2: Fallback port (8081) only if nothing found yet on 8080
                if (_servers.value.isEmpty() && isActive) {
                    val pass2Jobs = subnetPairs.take(254).map { (candidateIp, iface) ->
                        launch {
                            semaphore.withPermit {
                                if (!isActive) return@withPermit
                                if (isBoundTcpPortOpen(candidateIp, CloudProtocol.DEFAULT_PORT + 1, 600, iface)) {
                                    probeHttpPing(candidateIp, CloudProtocol.DEFAULT_PORT + 1)
                                }
                            }
                        }
                    }
                    pass2Jobs.joinAll()
                }
                updateScanSummary()
            } finally {
                _isScanning.value = false
            }
        }
    }

    // Layer 4: Same-Router Cloud WAN Auto-Discovery (defeats AP Isolation & 2.4GHz/5GHz split!)
    private fun startSameWanCloudDiscovery(scanScope: CoroutineScope) {
        scanScope.launch {
            runCatching {
                CloudClientConnector.discoverSameWanServers(durationMs = 4500L) { beacon ->
                    addDiscovered(
                        DiscoveredServer(
                            serviceName = beacon.deviceName.ifBlank { "PocketCloud" },
                            address = CloudCrypto.formatCloudCodeDisplay(beacon.cloudCode),
                            cloudId = beacon.cloudCode,
                            source = "Cloud (Wi-Fi เดียวกัน)"
                        )
                    )
                    updateScanSummary()
                }
            }
            updateScanSummary()
        }
    }

    private fun updateScanSummary() {
        val count = _servers.value.size
        _scanStatus.value = if (count > 0) {
            "พบเครื่อง Server $count เครื่อง แตะเพื่อเลือกเชื่อมต่อได้เลย"
        } else {
            "สแกนครบแล้ว — สามารถกด \"สแกน QR\" หรือกรอกรหัส Cloud ID 6 ตัวจากหน้า Server ได้ทันที"
        }
    }

    private fun isBoundTcpPortOpen(
        ip: String,
        port: Int,
        timeoutMs: Int,
        iface: ClientLanInterface?
    ): Boolean {
        return runCatching {
            Socket().use { socket ->
                val addr = InetAddress.getByName(ip)
                if (!addr.isLoopbackAddress && iface != null) {
                    if (iface.network != null) {
                        runCatching { iface.network.bindSocket(socket) }
                    } else {
                        runCatching { socket.bind(InetSocketAddress(iface.address, 0)) }
                    }
                }
                socket.connect(InetSocketAddress(addr, port), timeoutMs)
                true
            }
        }.getOrDefault(false)
    }

    private fun probeHttpPing(ip: String, port: Int) {
        // Prefer encrypted HTTPS ping first; fall back to HTTP only for loopback test harnesses
        val schemes = if (ip == "127.0.0.1") listOf("https", "http") else listOf("https")
        for (scheme in schemes) {
            val req = Request.Builder()
                .url("$scheme://$ip:$port/api/ping")
                .get()
                .build()
            val matched = runCatching {
                pingClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use false
                    val body = resp.body?.string() ?: return@use false
                    val ping = CloudProtocol.json.decodeFromString<PingResponse>(body)
                    if (ping.ok && ping.app == "PocketCloud") {
                        val certFp = (resp.handshake?.peerCertificates?.firstOrNull() as? java.security.cert.X509Certificate)
                            ?.let { com.pocketcloud.shared.TlsCertManager.sha256Hex(it) }
                            .orEmpty()
                        addDiscovered(
                            DiscoveredServer(
                                serviceName = ping.deviceName.ifBlank { "PocketCloud ($ip)" },
                                address = "$scheme://$ip:$port",
                                source = if (ip == "127.0.0.1") "เครื่องเดียวกัน (TLS)" else "Wi-Fi HTTPS (LAN Scan)",
                                tlsCertSha256 = certFp
                            )
                        )
                        true
                    } else false
                }
            }.getOrDefault(false)
            if (matched) return
        }
    }
}
