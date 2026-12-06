package com.pocketcloud.server

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.pocketcloud.shared.LanSubnetUtils
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

data class LocalLanInterface(
    val ip: String,
    val address: Inet4Address,
    val prefixLength: Int,
    val broadcast: InetAddress?,
    val network: Network?,
    val priority: Int
)

object NetworkUtils {

    private fun isCellularOrInternalInterface(rawName: String, cellularNames: Set<String>): Boolean {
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

    private fun classifyPriority(rawName: String, addr: Inet4Address, prefixLength: Int, isVpn: Boolean): Int? {
        val name = rawName.lowercase()
        if (isVpn || name.startsWith("tun") || name.startsWith("wg") || name.startsWith("ppp")) {
            return if (LanSubnetUtils.isTailscaleCgnat(addr) || prefixLength in 8..28) 3 else null
        }
        return when {
            name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") ||
                name.startsWith("wlan1") || name.startsWith("wlan2") || name.contains("ap_br") ||
                name.startsWith("wifi_br") || name.startsWith("p2p") ||
                name.startsWith("rndis") || name.startsWith("ncm") -> 1
            name.startsWith("wlan") || name.startsWith("wifi") || name.startsWith("mlan") -> 0
            name.startsWith("eth") -> 2
            LanSubnetUtils.isTailscaleCgnat(addr) -> 3
            prefixLength in 8..29 -> 4
            else -> null
        }
    }

    @Suppress("DEPRECATION")
    fun getLocalLanInterfaces(context: Context? = null): List<LocalLanInterface> {
        val byIp = HashMap<String, LocalLanInterface>()
        val cellularIfaceNames = mutableSetOf<String>()

        if (context != null) {
            runCatching {
                val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                for (net in cm?.allNetworks.orEmpty()) {
                    val caps = cm?.getNetworkCapabilities(net) ?: continue
                    val lp = cm.getLinkProperties(net) ?: continue
                    val ifaceName = lp.interfaceName?.lowercase().orEmpty()
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                        if (ifaceName.isNotBlank()) {
                            cellularIfaceNames.add(ifaceName)
                            cellularIfaceNames.add("v4-$ifaceName")
                        }
                        continue
                    }
                    val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    val basePriority = when {
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 2
                        isVpn -> 3
                        else -> 4
                    }

                    for (la in lp.linkAddresses) {
                        val addr = la.address
                        if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                        if (LanSubnetUtils.isCarrierClatOrBenchmark(addr)) continue
                        val prefix = la.prefixLength.takeIf { it in 1..32 } ?: 24
                        if (isVpn && prefix >= 30 && !LanSubnetUtils.isTailscaleCgnat(addr)) continue
                        val ip = addr.hostAddress ?: continue
                        val bcast = LanSubnetUtils.computeBroadcast(addr, prefix)
                        byIp[ip] = LocalLanInterface(
                            ip = ip,
                            address = addr,
                            prefixLength = prefix,
                            broadcast = bcast,
                            network = if (isVpn) null else net,
                            priority = basePriority
                        )
                    }
                }
            }
        }

        // Supplement with NetworkInterface (essential for Mobile Hotspot ap0/swlan0/wlan1 and exact kernel broadcast)
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (iface in interfaces.toList()) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val ifaceName = iface.name ?: continue
                if (isCellularOrInternalInterface(ifaceName, cellularIfaceNames)) continue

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
                        byIp[ip] = LocalLanInterface(
                            ip = ip,
                            address = addr,
                            prefixLength = prefix,
                            broadcast = bcast,
                            network = null,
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

        return byIp.values.sortedWith(compareBy<LocalLanInterface> { it.priority }.thenBy { it.ip })
    }

    fun getLocalIpAddresses(context: Context? = null): List<String> =
        getLocalLanInterfaces(context).map { it.ip }

    fun getCandidateDirectUrls(context: Context? = null, port: Int): List<String> {
        val urls = linkedSetOf<String>()
        for (ip in getLocalIpAddresses(context)) {
            urls.add("https://$ip:$port")
        }
        // Include Global Unicast IPv6 addresses for direct 5G / IPv6 Fiber reachability when unfirewalled
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (iface in interfaces.toList()) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet6Address &&
                        !addr.isLoopbackAddress &&
                        !addr.isLinkLocalAddress &&
                        !addr.isSiteLocalAddress &&
                        !addr.isMulticastAddress
                    ) {
                        val rawHost = addr.hostAddress?.substringBefore('%') ?: continue
                        if (!rawHost.startsWith("fc", ignoreCase = true) &&
                            !rawHost.startsWith("fd", ignoreCase = true)
                        ) {
                            urls.add("https://[$rawHost]:$port")
                        }
                    }
                }
            }
        }
        return urls.toList()
    }
}
