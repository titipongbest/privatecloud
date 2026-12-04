package com.pocketcloud.shared

import java.net.Inet4Address
import java.net.InetAddress

object LanSubnetUtils {
    fun ipv4ToInt(addr: Inet4Address): Int {
        val b = addr.address
        return ((b[0].toInt() and 0xFF) shl 24) or
            ((b[1].toInt() and 0xFF) shl 16) or
            ((b[2].toInt() and 0xFF) shl 8) or
            (b[3].toInt() and 0xFF)
    }

    fun parseIpv4ToInt(ip: String): Int? {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return null
        val b0 = parts[0].toIntOrNull()?.takeIf { it in 0..255 } ?: return null
        val b1 = parts[1].toIntOrNull()?.takeIf { it in 0..255 } ?: return null
        val b2 = parts[2].toIntOrNull()?.takeIf { it in 0..255 } ?: return null
        val b3 = parts[3].toIntOrNull()?.takeIf { it in 0..255 } ?: return null
        return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
    }

    fun intToIpv4String(v: Int): String =
        "${(v ushr 24) and 0xFF}.${(v ushr 16) and 0xFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"

    fun intToInet4(v: Int): Inet4Address =
        InetAddress.getByAddress(
            byteArrayOf(
                ((v ushr 24) and 0xFF).toByte(),
                ((v ushr 16) and 0xFF).toByte(),
                ((v ushr 8) and 0xFF).toByte(),
                (v and 0xFF).toByte()
            )
        ) as Inet4Address

    fun prefixMask(prefixLength: Int): Int {
        val p = prefixLength.coerceIn(0, 32)
        return if (p == 0) 0 else (-1 shl (32 - p))
    }

    fun computeBroadcast(addr: Inet4Address, prefixLength: Int): Inet4Address? {
        if (prefixLength !in 8..30) return null
        val mask = prefixMask(prefixLength)
        val bcastInt = (ipv4ToInt(addr) and mask) or mask.inv()
        return intToInet4(bcastInt)
    }

    fun isSameSubnet(local: Inet4Address, target: Inet4Address, prefixLength: Int): Boolean {
        if (prefixLength !in 1..32) return false
        val mask = prefixMask(prefixLength)
        return (ipv4ToInt(local) and mask) == (ipv4ToInt(target) and mask)
    }

    fun isSameSubnet(local: Inet4Address, targetIp: String, prefixLength: Int): Boolean {
        if (prefixLength !in 1..32) return false
        val targetInt = parseIpv4ToInt(targetIp) ?: return false
        val mask = prefixMask(prefixLength)
        return (ipv4ToInt(local) and mask) == (targetInt and mask)
    }

    fun isTailscaleCgnat(addr: Inet4Address): Boolean {
        val v = ipv4ToInt(addr)
        // 100.64.0.0/10 -> top 10 bits 01100100_01 = 0x64400000 mask 0xFFC00000
        return (v and -0x400000) == 0x64400000
    }

    fun isCarrierClatOrBenchmark(addr: Inet4Address): Boolean {
        val b = addr.address
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        val b2 = b[2].toInt() and 0xFF
        // 192.0.0.0/24 (464XLAT 192.0.0.4) or 198.18.0.0/15 (VPN fake-IP)
        if (b0 == 192 && b1 == 0 && b2 == 0) return true
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return true
        return false
    }

    /**
     * Generates ordered host IPs to scan for any subnet (/24, /23, /22, /20, /16):
     * - Prioritizes gateway / Hotspot host IPs (.1, DHCP server) FIRST (<20ms hit on Hotspot!)
     * - Scans all hosts for /22../30 (up to 1,022 hosts, e.g., Deco/eero mesh /22, /23, /24)
     * - Scans local /24 + nearby /24 blocks for huge /8../21 networks
     */
    fun generateScanTargets(
        localAddr: Inet4Address,
        prefixLength: Int,
        priorityGateways: List<String> = emptyList(),
        maxHosts: Int = 1024
    ): List<String> {
        val p = prefixLength.coerceIn(8, 30)
        val mask = prefixMask(p)
        val selfInt = ipv4ToInt(localAddr)
        val netInt = selfInt and mask
        val bcastInt = netInt or mask.inv()
        val firstHost = netInt + 1
        val lastHost = bcastInt - 1
        if (firstHost > lastHost) return emptyList()

        val ordered = linkedSetOf<String>()
        priorityGateways.filter { it.isNotBlank() }.forEach { ordered.add(it) }
        ordered.add(intToIpv4String(netInt + 1))
        ordered.add(intToIpv4String((selfInt and -256) + 1))

        val totalHosts = (lastHost.toLong() - firstHost.toLong() + 1L)
        if (totalHosts <= maxHosts) {
            val local24Start = maxOf(firstHost, selfInt and -256)
            val local24End = minOf(lastHost, (selfInt and -256) or 0xFF)
            for (ip in local24Start..local24End) {
                if (ip != selfInt) ordered.add(intToIpv4String(ip))
            }
            for (ip in firstHost..lastHost) {
                if (ip != selfInt) ordered.add(intToIpv4String(ip))
            }
        } else {
            val myBlock = (selfInt ushr 8)
            val minBlock = (firstHost ushr 8)
            val maxBlock = (lastHost ushr 8)
            for (b in minBlock..maxBlock) {
                val gw = (b shl 8) + 1
                if (gw in firstHost..lastHost && gw != selfInt) ordered.add(intToIpv4String(gw))
                if (ordered.size >= maxHosts / 4) break
            }
            for (delta in listOf(0, -1, 1, -2, 2)) {
                val b = myBlock + delta
                if (b !in minBlock..maxBlock) continue
                for (host in 1..254) {
                    val candidate = (b shl 8) or host
                    if (candidate in firstHost..lastHost && candidate != selfInt) {
                        ordered.add(intToIpv4String(candidate))
                        if (ordered.size >= maxHosts) return ordered.toList()
                    }
                }
            }
        }
        return ordered.toList()
    }
}
