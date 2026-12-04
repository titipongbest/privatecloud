package com.pocketcloud.client

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import com.pocketcloud.shared.LanSubnetUtils
import okhttp3.Dns
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import javax.net.SocketFactory

data class ClientLanInterface(
    val ip: String,
    val address: Inet4Address,
    val prefixLength: Int,
    val broadcast: InetAddress?,
    val network: Network?,
    val gatewayIps: List<String>,
    val priority: Int
)

/**
 * Ensures LAN/Wi-Fi/Hotspot TCP & UDP sockets on Android route directly out the Wi-Fi or SoftAP
 * interface instead of being hijacked by 4G/5G Mobile Data (when Wi-Fi lacks internet) or VPN apps.
 */
object LanNetworkRouter {

    private fun isCellularOrInternal(rawName: String, cellularNames: Set<String>): Boolean {
        val name = rawName.lowercase()
        if (name in cellularNames) return true
        return name.startsWith("v4-") ||
            name.contains("rmnet") ||
            name.contains("ccmni") ||
            name.startsWith("seth") ||
            name.startsWith("pdp") ||
            name.startsWith("clat") ||
            name.startsWith("wwan") ||
            name.startsWith("umts") ||
            name.startsWith("cdma") ||
            name.startsWith("epdg") ||
            name.startsWith("ipsec") ||
            name.startsWith("dummy")
    }

    private fun classifyPriority(rawName: String, addr: Inet4Address, prefix: Int, isVpn: Boolean): Int? {
        val name = rawName.lowercase()
        if (isVpn || name.startsWith("tun") || name.startsWith("wg") || name.startsWith("ppp")) {
            return if (LanSubnetUtils.isTailscaleCgnat(addr) || prefix in 8..28) 3 else null
        }
        return when {
            name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") ||
                name.startsWith("wlan1") || name.startsWith("wlan2") || name.contains("ap_br") ||
                name.startsWith("wifi_br") || name.startsWith("p2p") ||
                name.startsWith("rndis") || name.startsWith("ncm") -> 1
            name.startsWith("wlan") || name.startsWith("wifi") || name.startsWith("mlan") -> 0
            name.startsWith("eth") -> 2
            LanSubnetUtils.isTailscaleCgnat(addr) -> 3
            prefix in 8..29 -> 4
            else -> null
        }
    }

    @Volatile
    private var cachedInterfaces: List<ClientLanInterface> = emptyList()
    @Volatile
    private var cachedAtMs: Long = 0L

    fun collectLanInterfaces(context: Context, forceRefresh: Boolean = false): List<ClientLanInterface> {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedInterfaces.isNotEmpty() && now - cachedAtMs < 2000L) {
            return cachedInterfaces
        }
        val fresh = collectLanInterfacesUncached(context)
        cachedInterfaces = fresh
        cachedAtMs = now
        return fresh
    }

    @Suppress("DEPRECATION")
    private fun collectLanInterfacesUncached(context: Context): List<ClientLanInterface> {
        val appCtx = context.applicationContext
        val byIp = HashMap<String, ClientLanInterface>()
        val cellularNames = mutableSetOf<String>()

        runCatching {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            for (net in cm?.allNetworks.orEmpty()) {
                val caps = cm?.getNetworkCapabilities(net) ?: continue
                val lp = cm.getLinkProperties(net) ?: continue
                val ifaceName = lp.interfaceName?.lowercase().orEmpty()
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    if (ifaceName.isNotBlank()) {
                        cellularNames.add(ifaceName)
                        cellularNames.add("v4-$ifaceName")
                    }
                    continue
                }
                val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                val prio = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 2
                    isVpn -> 3
                    else -> 4
                }

                val gateways = linkedSetOf<String>()
                for (route in lp.routes) {
                    val gw = route.gateway
                    if (gw is Inet4Address && !gw.isLoopbackAddress && !gw.isAnyLocalAddress) {
                        gw.hostAddress?.let { gateways.add(it) }
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    lp.dhcpServerAddress?.hostAddress?.let { gateways.add(it) }
                }
                lp.dnsServers.filterIsInstance<Inet4Address>().forEach { dns ->
                    if (dns.isSiteLocalAddress) dns.hostAddress?.let { gateways.add(it) }
                }

                for (la in lp.linkAddresses) {
                    val addr = la.address
                    if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                    if (LanSubnetUtils.isCarrierClatOrBenchmark(addr)) continue
                    val prefix = la.prefixLength.takeIf { it in 1..32 } ?: 24
                    if (isVpn && prefix >= 30 && !LanSubnetUtils.isTailscaleCgnat(addr)) continue
                    val ip = addr.hostAddress ?: continue
                    byIp[ip] = ClientLanInterface(
                        ip = ip,
                        address = addr,
                        prefixLength = prefix,
                        broadcast = LanSubnetUtils.computeBroadcast(addr, prefix),
                        network = if (isVpn) null else net,
                        gatewayIps = gateways.toList(),
                        priority = prio
                    )
                }
            }
        }

        // Supplement with NetworkInterface for SoftAP/Hotspot host & exact kernel broadcast
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (iface in interfaces.toList()) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val ifaceName = iface.name ?: continue
                if (isCellularOrInternal(ifaceName, cellularNames)) continue

                for (ia in iface.interfaceAddresses) {
                    val addr = ia.address
                    if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                    if (LanSubnetUtils.isCarrierClatOrBenchmark(addr)) continue
                    val prefix = ia.networkPrefixLength.toInt().takeIf { it in 1..32 } ?: 24
                    val prio = classifyPriority(ifaceName, addr, prefix, isVpn = false) ?: continue
                    val ip = addr.hostAddress ?: continue
                    val bcast = ia.broadcast ?: LanSubnetUtils.computeBroadcast(addr, prefix)

                    val existing = byIp[ip]
                    if (existing == null) {
                        byIp[ip] = ClientLanInterface(
                            ip = ip,
                            address = addr,
                            prefixLength = prefix,
                            broadcast = bcast,
                            network = null,
                            gatewayIps = emptyList(),
                            priority = prio
                        )
                    } else if (ia.broadcast != null || prio < existing.priority) {
                        byIp[ip] = existing.copy(
                            prefixLength = prefix,
                            broadcast = ia.broadcast ?: existing.broadcast,
                            priority = minOf(existing.priority, prio)
                        )
                    }
                }
            }
        }

        return byIp.values.sortedWith(compareBy<ClientLanInterface> { it.priority }.thenBy { it.ip })
    }

    fun bindTcpSocketForTarget(context: Context, socket: Socket, targetAddr: InetAddress) {
        if (targetAddr.isLoopbackAddress) return
        val target4 = targetAddr as? Inet4Address ?: return
        if (LanSubnetUtils.isTailscaleCgnat(target4)) {
            // Let Tailscale VPN handle 100.64.0.0/10
            return
        }

        val interfaces = collectLanInterfaces(context)
        // 1. Exact subnet match on Wi-Fi, Hotspot, or Ethernet
        val subnetMatch = interfaces.firstOrNull { iface ->
            iface.priority <= 2 && LanSubnetUtils.isSameSubnet(iface.address, target4, iface.prefixLength)
        }
        if (subnetMatch != null) {
            if (subnetMatch.network != null) {
                runCatching { subnetMatch.network.bindSocket(socket) }
            } else {
                // Mobile Hotspot host interface (ap0/swlan0): bind source IP directly
                runCatching { socket.bind(InetSocketAddress(subnetMatch.address, 0)) }
            }
            return
        }

        // 2. Any RFC1918 private LAN target (e.g. multi-VLAN Wi-Fi 10.x / 192.168.x) -> bind to primary Wi-Fi/Ethernet
        if (target4.isSiteLocalAddress) {
            val primaryLan = interfaces.firstOrNull { it.priority <= 2 && it.network != null }
            if (primaryLan?.network != null) {
                runCatching { primaryLan.network.bindSocket(socket) }
            }
        }
    }

    fun createSocketFactory(context: Context): SocketFactory {
        val appCtx = context.applicationContext
        return object : SocketFactory() {
            private fun newLanSocket(): Socket = object : Socket() {
                override fun connect(endpoint: SocketAddress?, timeout: Int) {
                    val inetAddr = (endpoint as? InetSocketAddress)?.address
                    if (inetAddr != null && !inetAddr.isLoopbackAddress && !isBound) {
                        bindTcpSocketForTarget(appCtx, this, inetAddr)
                    }
                    super.connect(endpoint, timeout)
                }
            }

            override fun createSocket(): Socket = newLanSocket()
            override fun createSocket(host: String, port: Int): Socket =
                newLanSocket().apply { connect(InetSocketAddress(host, port)) }
            override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
                newLanSocket().apply {
                    bind(InetSocketAddress(localHost, localPort))
                    connect(InetSocketAddress(host, port))
                }
            override fun createSocket(host: InetAddress, port: Int): Socket =
                newLanSocket().apply { connect(InetSocketAddress(host, port)) }
            override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
                newLanSocket().apply {
                    bind(InetSocketAddress(localAddress, localPort))
                    connect(InetSocketAddress(address, port))
                }
        }
    }

    val directLanProxySelector: ProxySelector = object : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            val host = uri?.host?.lowercase().orEmpty()
            if (host == "localhost" ||
                host == "127.0.0.1" ||
                host.endsWith(".local") ||
                host.endsWith(".lan") ||
                LanSubnetUtils.parseIpv4ToInt(host) != null
            ) {
                return listOf(Proxy.NO_PROXY)
            }
            return ProxySelector.getDefault()?.select(uri) ?: listOf(Proxy.NO_PROXY)
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {}
    }

    fun createWifiAwareDns(context: Context): Dns {
        val appCtx = context.applicationContext
        return object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (hostname.endsWith(".local", ignoreCase = true) ||
                    hostname.endsWith(".lan", ignoreCase = true) ||
                    !hostname.contains('.')
                ) {
                    val wifiNet = collectLanInterfaces(appCtx)
                        .firstOrNull { it.priority <= 2 && it.network != null }?.network
                    if (wifiNet != null) {
                        val resolved = runCatching { wifiNet.getAllByName(hostname).toList() }.getOrNull()
                        if (!resolved.isNullOrEmpty()) return resolved
                    }
                }
                return Dns.SYSTEM.lookup(hostname)
            }
        }
    }
}
