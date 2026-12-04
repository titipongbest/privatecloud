package com.pocketcloud.shared

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Resolves the device's public WAN IPv4 address so two phones behind the same AP-isolated
 * or dual-band (2.4GHz/5GHz) Wi-Fi router can auto-discover each other without LAN packets.
 */
object PublicIpResolver {
    private val stunHosts = listOf(
        "stun.l.google.com" to 19302,
        "stun.cloudflare.com" to 3478
    )

    private val httpsFallbacks = listOf(
        "https://api.ipify.org",
        "https://checkip.amazonaws.com"
    )

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .build()

    suspend fun resolvePublicIpv4(): String? = withContext(Dispatchers.IO) {
        for ((host, port) in stunHosts) {
            val ip = runCatching { queryStunIpv4(host, port) }.getOrNull()
            if (!ip.isNullOrBlank()) return@withContext ip
        }
        for (url in httpsFallbacks) {
            val ip = runCatching {
                httpClient.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val text = resp.body?.string()?.trim() ?: return@use null
                    if (LanSubnetUtils.parseIpv4ToInt(text) != null) text else null
                }
            }.getOrNull()
            if (!ip.isNullOrBlank()) return@withContext ip
        }
        null
    }

    private fun queryStunIpv4(host: String, port: Int): String? {
        val target = InetAddress.getAllByName(host).firstOrNull { it is Inet4Address } ?: return null
        val txId = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val req = ByteArray(20)
        // Binding Request 0x0001, length 0x0000, Magic Cookie 0x2112A442
        req[0] = 0x00
        req[1] = 0x01
        req[2] = 0x00
        req[3] = 0x00
        req[4] = 0x21
        req[5] = 0x12
        req[6] = 0xA4.toByte()
        req[7] = 0x42
        System.arraycopy(txId, 0, req, 8, 12)

        DatagramSocket().use { sock ->
            sock.soTimeout = 1500
            sock.send(DatagramPacket(req, req.size, target, port))
            val buf = ByteArray(512)
            val reply = DatagramPacket(buf, buf.size)
            sock.receive(reply)
            if (reply.length < 20) return null
            // Binding Success Response 0x0101
            if (buf[0] != 0x01.toByte() || buf[1] != 0x01.toByte()) return null
            val msgLen = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
            var idx = 20
            val end = minOf(reply.length, 20 + msgLen)
            while (idx + 4 <= end) {
                val attrType = ((buf[idx].toInt() and 0xFF) shl 8) or (buf[idx + 1].toInt() and 0xFF)
                val attrLen = ((buf[idx + 2].toInt() and 0xFF) shl 8) or (buf[idx + 3].toInt() and 0xFF)
                val valStart = idx + 4
                if (valStart + attrLen > end) break
                // XOR-MAPPED-ADDRESS (0x0020)
                if (attrType == 0x0020 && attrLen >= 8 && buf[valStart + 1] == 0x01.toByte()) {
                    val b0 = (buf[valStart + 4].toInt() xor 0x21) and 0xFF
                    val b1 = (buf[valStart + 5].toInt() xor 0x12) and 0xFF
                    val b2 = (buf[valStart + 6].toInt() xor 0xA4) and 0xFF
                    val b3 = (buf[valStart + 7].toInt() xor 0x42) and 0xFF
                    return "$b0.$b1.$b2.$b3"
                }
                // MAPPED-ADDRESS (0x0001)
                if (attrType == 0x0001 && attrLen >= 8 && buf[valStart + 1] == 0x01.toByte()) {
                    val b0 = buf[valStart + 4].toInt() and 0xFF
                    val b1 = buf[valStart + 5].toInt() and 0xFF
                    val b2 = buf[valStart + 6].toInt() and 0xFF
                    val b3 = buf[valStart + 7].toInt() and 0xFF
                    return "$b0.$b1.$b2.$b3"
                }
                val padded = (attrLen + 3) and -4
                idx = valStart + padded
            }
        }
        return null
    }
}
